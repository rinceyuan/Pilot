package io.github.rinceyuan.pilot.service

import android.content.Context
import android.util.Log
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import io.github.rinceyuan.pilot.data.EnvironmentInfo
import io.github.rinceyuan.pilot.data.SessionAttention
import io.github.rinceyuan.pilot.data.SessionSummary
import io.github.rinceyuan.pilot.data.TokenStore
import io.github.rinceyuan.pilot.data.applyDisposedSessionState
import io.github.rinceyuan.pilot.data.computeSessionAttentionUpdates
import io.github.rinceyuan.pilot.data.enrichSessionTitles
import io.github.rinceyuan.pilot.data.isPlaceholderSessionTitle
import io.github.rinceyuan.pilot.data.newlyTriggeredAttention
import io.github.rinceyuan.pilot.network.CmcApiClient
import io.github.rinceyuan.pilot.network.CmcAuthException
import io.github.rinceyuan.pilot.network.ResilientDns
import io.github.rinceyuan.pilot.ui.filterRemovedOrArchivedSessions
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import okhttp3.OkHttpClient
import java.io.File
import java.util.concurrent.TimeUnit

internal data class PinnedBackgroundRefreshOutcome(
    val updatedObservedStates: Map<String, String>,
    val updatedPendingAttention: Map<String, SessionAttention>,
    val newlyTriggered: List<Pair<SessionSummary, SessionAttention>>
)

internal fun isSessionPinnedByIds(
    session: SessionSummary,
    pinnedTaskIds: Set<String>,
    localPinnedSessionIds: Set<String>
): Boolean {
    val tid = session.taskId
    if (!tid.isNullOrBlank() && tid in pinnedTaskIds) return true
    return session.id in localPinnedSessionIds
}

internal fun selectPinnedSessions(
    sessions: List<SessionSummary>,
    pinnedTaskIds: Set<String>,
    localPinnedSessionIds: Set<String>,
    maxCount: Int = TokenStore.MAX_PINNED_BG_SESSIONS
): List<SessionSummary> {
    if (sessions.isEmpty() || (pinnedTaskIds.isEmpty() && localPinnedSessionIds.isEmpty())) return emptyList()
    return sessions
        .filter { isSessionPinnedByIds(it, pinnedTaskIds, localPinnedSessionIds) }
        .take(maxCount.coerceAtLeast(0))
}

/**
 * Merges fresh cloud sessions with cached host-only live sessions (those without a cloud record on
 * still-online hosts) so a background REST refresh never wipes locally discovered host sessions from
 * the cold-start dashboard cache.
 */
internal fun mergeDashboardSessionsPreservingHostOnly(
    freshCloudSessions: List<SessionSummary>,
    previousCachedSessions: List<SessionSummary>,
    onlineHostIds: Set<String>
): List<SessionSummary> {
    val uniqueFresh = freshCloudSessions.distinctBy { it.id }
    if (previousCachedSessions.isEmpty() || onlineHostIds.isEmpty()) return uniqueFresh
    val freshIds = uniqueFresh.mapTo(HashSet()) { it.id }
    val preservedHostOnly = previousCachedSessions.filter { s ->
        s.id !in freshIds &&
            s.taskId.isNullOrBlank() &&
            s.isLiveCapable &&
            s.environmentId in onlineHostIds
    }.distinctBy { it.id }
    return if (preservedHostOnly.isEmpty()) uniqueFresh else uniqueFresh + preservedHostOnly
}

/**
 * Pure transition evaluator for Option A background pinned-session checks.
 * Seeds missing baselines from [previousSnapshotSessions] so the first background run compares
 * against the last snapshot the user actually saw instead of missing transitions or false-alerting.
 */
internal fun evaluatePinnedBackgroundRefresh(
    pinnedSessions: List<SessionSummary>,
    previousObservedStates: Map<String, String>,
    previousSnapshotSessions: List<SessionSummary>,
    previousPendingAttention: Map<String, SessionAttention>,
    /** Sessions still listed and pinned (in the cloud or on this phone) that this check may not have evaluated. */
    stillPinnedIds: Set<String> = emptySet()
): PinnedBackgroundRefreshOutcome {
    val pinnedIds = pinnedSessions.mapTo(HashSet()) { it.id }
    val snapshotStatesById = previousSnapshotSessions.associate { it.id to it.state }
    val baselineStates = LinkedHashMap<String, String>(previousObservedStates)
    for (s in pinnedSessions) {
        if (s.id !in baselineStates) {
            snapshotStatesById[s.id]?.let { baselineStates[s.id] = it }
        }
    }

    val scopedPrevAttention = previousPendingAttention.filterKeys { it in pinnedIds }
    val nextAttention = computeSessionAttentionUpdates(
        previousStates = baselineStates,
        updatedSessions = pinnedSessions,
        activeChatSessionId = null,
        currentAttention = scopedPrevAttention
    )
    val triggeredPairs = newlyTriggeredAttention(scopedPrevAttention, nextAttention)
    val sessionsById = pinnedSessions.associateBy { it.id }
    val newlyTriggered = triggeredPairs.mapNotNull { (id, level) ->
        sessionsById[id]?.let { it to level }
    }

    val updatedStates = LinkedHashMap<String, String>()
    for (s in pinnedSessions) {
        updatedStates[s.id] = s.state
    }
    // Sessions this check did not evaluate (pinned only on this phone, or past the background cap) keep their entry:
    // dropped, the app's alert for them was cancelled and its badge lost although nothing about them was known.
    // One no longer listed or pinned (archived or deleted elsewhere, unpinned) is gone and its alert with it.
    // Their last observed state stays too: dropped, the next check that evaluates them seeded its baseline from the
    // dashboard snapshot this check saves (already finished), and their completion was never alerted.
    for ((id, state) in previousObservedStates) {
        if (id !in pinnedIds && id in stillPinnedIds) updatedStates[id] = state
    }
    val carried = previousPendingAttention.filterKeys { it !in pinnedIds && it in stillPinnedIds }
    return PinnedBackgroundRefreshOutcome(
        updatedObservedStates = updatedStates,
        updatedPendingAttention = carried + nextAttention,
        newlyTriggered = newlyTriggered
    )
}

/**
 * Schedules or cancels the unique WorkManager periodic background check for pinned sessions (Option A).
 * Idempotent: tracks the last applied schedule signature so frequent dashboard refreshes do not
 * churn WorkManager unnecessarily.
 */
object PinnedSessionRefreshScheduler {
    internal const val UNIQUE_WORK_NAME = "pilot_pinned_session_bg_refresh"
    private const val TAG = "PinnedBgScheduler"

    private data class ScheduleSignature(
        val active: Boolean,
        val intervalMinutes: Int
    )

    private val lock = Any()
    @Volatile
    private var lastApplied: ScheduleSignature? = null

    fun syncSchedule(
        context: Context,
        enabled: Boolean,
        intervalMinutes: Int,
        hasToken: Boolean,
        hasPinnedSessions: Boolean,
        force: Boolean = false
    ) {
        val cleanInterval = intervalMinutes.coerceIn(
            TokenStore.MIN_PINNED_BG_REFRESH_INTERVAL_MINUTES,
            TokenStore.MAX_PINNED_BG_REFRESH_INTERVAL_MINUTES
        )
        val shouldRun = enabled && hasToken && hasPinnedSessions
        val desired = ScheduleSignature(active = shouldRun, intervalMinutes = if (shouldRun) cleanInterval else 0)
        synchronized(lock) {
            if (!force && lastApplied == desired) return
            val wm = runCatching { WorkManager.getInstance(context.applicationContext) }.getOrNull() ?: return
            if (!shouldRun) {
                wm.cancelUniqueWork(UNIQUE_WORK_NAME)
                Log.d(TAG, "Cancelled pinned background refresh (enabled=$enabled, hasToken=$hasToken, hasPinned=$hasPinnedSessions)")
            } else {
                val constraints = Constraints.Builder()
                    .setRequiredNetworkType(NetworkType.CONNECTED)
                    .setRequiresBatteryNotLow(true)
                    .build()
                val request = PeriodicWorkRequestBuilder<PinnedSessionRefreshWorker>(
                    cleanInterval.toLong(),
                    TimeUnit.MINUTES
                )
                    .setConstraints(constraints)
                    .build()
                wm.enqueueUniquePeriodicWork(
                    UNIQUE_WORK_NAME,
                    ExistingPeriodicWorkPolicy.UPDATE,
                    request
                )
                Log.i(TAG, "Scheduled pinned background refresh every ${cleanInterval}m")
            }
            lastApplied = desired
        }
    }

    fun cancel(context: Context) {
        synchronized(lock) {
            lastApplied = ScheduleSignature(active = false, intervalMinutes = 0)
            runCatching { WorkManager.getInstance(context.applicationContext).cancelUniqueWork(UNIQUE_WORK_NAME) }
        }
    }
}

/**
 * Option A: lightweight periodic WorkManager worker that checks Mission Control REST state for
 * pinned sessions only, updates the cold-start dashboard snapshot, and dispatches OS notifications
 * when a pinned session completes or requires attention while the app is backgrounded or killed.
 */
class PinnedSessionRefreshWorker(
    appContext: Context,
    params: WorkerParameters
) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result {
        val tokenStore = TokenStore(applicationContext)
        val token = tokenStore.token
        if (token.isNullOrBlank() || !tokenStore.isPinnedBgRefreshEnabled()) {
            PinnedSessionRefreshScheduler.cancel(applicationContext)
            return Result.success()
        }

        // Foreground app or live in-process TaskFeed already handles real-time state updates and notifications.
        if (isForegroundAppActive || isTaskFeedLive) {
            Log.d(
                TAG,
                "Skipped background check: foreground=$isForegroundAppActive taskFeedLive=$isTaskFeedLive"
            )
            return Result.success()
        }

        val bgDns = ResilientDns(
            cacheFile = File(applicationContext.noBackupFilesDir, "diag/dns_cache_bg.txt")
        )
        val okHttp = OkHttpClient.Builder()
            .dns(bgDns)
            .connectTimeout(12, TimeUnit.SECONDS)
            .readTimeout(20, TimeUnit.SECONDS)
            .writeTimeout(12, TimeUnit.SECONDS)
            .callTimeout(30, TimeUnit.SECONDS)
            .build()

        return try {
            val api = CmcApiClient(okHttp)
            val prevSnapshot = tokenStore.loadDashboardSnapshot()

            val (envs, sessions, pins, activeTasks) = coroutineScope {
                val envsDef = async { api.listEnvironments(token) }
                val sessionsDef = async { api.listSessions(token, pageSize = 50) }
                val pinsDef = async {
                    runCatching { api.listPinnedTaskIds(token) }
                        .getOrElse { err ->
                            if (err is CancellationException) throw err
                            if (err is CmcAuthException) throw err
                            prevSnapshot?.pinnedTaskIds.orEmpty()
                        }
                }
                val tasksDef = async {
                    runCatching { api.listActiveTasksSummary(token, pageSize = 100) }
                        .getOrElse { err ->
                            if (err is CancellationException) throw err
                            if (err is CmcAuthException) throw err
                            null
                        }
                }
                Quadruple(envsDef.await(), sessionsDef.await(), pinsDef.await(), tasksDef.await())
            }
            // The app came to the foreground during the fetch (e.g. from a notification): it owns the snapshot,
            // badges and alerts now. Saved from here, results from before it opened a session brought a
            // cleared badge and its notification back.
            if (isForegroundAppActive || isTaskFeedLive) {
                Log.d(TAG, "Dropped background check: app became active during the fetch")
                return Result.success()
            }

            val onlineHostIds = envs
                .filter { it.kind == "user-local" && it.status == "online" }
                .mapTo(HashSet()) { it.id }

            val visibleCloudSessions = filterRemovedOrArchivedSessions(
                sessions = sessions,
                activeTasks = activeTasks,
                localDeletedKeys = tokenStore.getDeletedSessionKeys(),
                onlineHostIds = onlineHostIds
            )
            val prevTitlesById = prevSnapshot?.sessions
                ?.filter { !isPlaceholderSessionTitle(it.name) }
                ?.associate { it.id to it.name }
                .orEmpty()
            val enrichedSessions = enrichSessionTitles(visibleCloudSessions, prevTitlesById)
            val (normalizedSessions, revivedIds) = applyDisposedSessionState(
                enrichedSessions,
                tokenStore.getDisposedSessions()
            )
            if (revivedIds.isNotEmpty()) {
                tokenStore.unmarkDisposedSessions(revivedIds)
            }

            val mergedForSnapshot = mergeDashboardSessionsPreservingHostOnly(
                freshCloudSessions = normalizedSessions,
                previousCachedSessions = prevSnapshot?.sessions.orEmpty(),
                onlineHostIds = onlineHostIds
            )
            tokenStore.saveDashboardSnapshot(envs, mergedForSnapshot, pins)
            tokenStore.setLastPinnedBgRefreshAtMs(System.currentTimeMillis())

            if (pins.isEmpty()) {
                // Sessions pinned only on this phone keep their badge state (the path below carries them too).
                val localPins = tokenStore.getLocalPinnedSessionIds()
                tokenStore.savePinnedObservedStates(tokenStore.getPinnedObservedStates().filterKeys { it in localPins })
                tokenStore.savePendingPinnedAttention(tokenStore.getPendingPinnedAttention().filterKeys { it in localPins })
                PinnedSessionRefreshScheduler.cancel(applicationContext)
                return Result.success()
            }

            val pinnedSessions = selectPinnedSessions(
                sessions = mergedForSnapshot,
                pinnedTaskIds = pins,
                localPinnedSessionIds = emptySet(),
                maxCount = TokenStore.MAX_PINNED_BG_SESSIONS
            )

            val outcome = evaluatePinnedBackgroundRefresh(
                pinnedSessions = pinnedSessions,
                previousObservedStates = tokenStore.getPinnedObservedStates(),
                previousSnapshotSessions = prevSnapshot?.sessions.orEmpty(),
                previousPendingAttention = tokenStore.getPendingPinnedAttention(),
                stillPinnedIds = selectPinnedSessions(
                    sessions = mergedForSnapshot,
                    pinnedTaskIds = pins,
                    localPinnedSessionIds = tokenStore.getLocalPinnedSessionIds(),
                    maxCount = Int.MAX_VALUE
                ).mapTo(HashSet()) { it.id }
            )
            val previousPending = tokenStore.getPendingPinnedAttention()
            tokenStore.savePinnedObservedStates(outcome.updatedObservedStates)
            tokenStore.savePendingPinnedAttention(outcome.updatedPendingAttention)
            // A session no longer waiting (running again) loses its alert, as in the app (reconcileSessionAttention):
            // kept, it blocked that session's next alert of the same kind (no sound, nothing on the band).
            for (id in previousPending.keys - outcome.updatedPendingAttention.keys) {
                CopilotIslandService.cancelCrossHostSessionAlert(applicationContext, id)
            }

            val envsById = envs.associateBy { it.id }
            for ((session, level) in outcome.newlyTriggered) {
                val hostName = session.environmentId?.let { envsById[it]?.shortHostName }
                CopilotIslandService.notifyCrossHostSessionAttention(
                    context = applicationContext,
                    sessionId = session.id,
                    hostName = hostName,
                    sessionTitle = session.displayTitle,
                    attention = level
                )
            }

            Log.i(
                TAG,
                "Pinned background refresh done: pinned=${pinnedSessions.size}, alerts=${outcome.newlyTriggered.size}"
            )
            Result.success()
        } catch (ce: CancellationException) {
            throw ce
        } catch (auth: CmcAuthException) {
            Log.w(TAG, "Pinned background refresh auth error (HTTP ${auth.code}): ${auth.message}")
            if (auth.code == 401) {
                // Stop retrying with a revoked token; next successful login/refresh will re-schedule.
                PinnedSessionRefreshScheduler.cancel(applicationContext)
            }
            Result.success()
        } catch (t: Throwable) {
            Log.w(TAG, "Pinned background refresh failed (attempt=$runAttemptCount): ${t.message}")
            if (runAttemptCount < MAX_RETRIES) Result.retry() else Result.success()
        } finally {
            runCatching { okHttp.connectionPool.evictAll() }
            runCatching { okHttp.dispatcher.executorService.shutdown() }
        }
    }

    private data class Quadruple<A, B, C, D>(val first: A, val second: B, val third: C, val fourth: D)

    companion object {
        private const val TAG = "PinnedBgWorker"
        private const val MAX_RETRIES = 1

        /** Updated by MainViewModel so background checks skip redundant work while foreground TaskFeed is live. */
        @Volatile
        internal var isForegroundAppActive: Boolean = false

        @Volatile
        internal var isTaskFeedLive: Boolean = false
    }
}
