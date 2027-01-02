package io.github.rinceyuan.pilot.network

import android.util.Log
import io.github.rinceyuan.pilot.data.ConnectionPhase
import io.github.rinceyuan.pilot.data.EnvironmentInfo
import io.github.rinceyuan.pilot.data.SessionSummary
import io.github.rinceyuan.pilot.data.TRIMMED_HISTORY_CURSOR
import io.github.rinceyuan.pilot.data.TokenStore
import io.github.rinceyuan.pilot.data.isPlaceholderSessionTitle
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.isActive
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put

internal const val PINNED_PREWARM_COOLDOWN_MS = 30_000L
internal const val PINNED_PREWARM_FAILURE_COOLDOWN_MS = 120_000L
private const val PINNED_PREWARM_DEBOUNCE_MS = 1_200L
private const val PINNED_PREWARM_RPC_TIMEOUT_MS = 12_000L
private const val PINNED_PREWARM_STREAMING_CAP_MS = 30_000L

/**
 * The sessions the user opened last, also prewarmed (like pinned and 待办 / 未读 ones) when they change. Device: a
 * session prewarmed within 5 min opened in 1.1 s (p50, p90 2.3 s); one left alone 5-30 min took 3.1 s (p90 10 s),
 * mostly the host waking it. A session watched until its turn ended is never 未读, so it was not prewarmed.
 */
internal class RecentlyOpenedSessions(
    private val maxCount: Int = 4,
    private val windowMs: Long = 3 * 60 * 60_000L
) {
    private val openedAtById = LinkedHashMap<String, Long>()

    @Synchronized
    fun note(sessionId: String, nowMs: Long) {
        openedAtById.remove(sessionId)
        openedAtById[sessionId] = nowMs
        while (openedAtById.size > maxCount) openedAtById.remove(openedAtById.keys.first())
    }

    /** For saving across restarts: id to when it was opened or left. */
    @Synchronized
    fun entries(): Map<String, Long> = LinkedHashMap(openedAtById)

    /** Restores [entries] (oldest first by time), keeping the newest [maxCount]. */
    @Synchronized
    fun restore(entries: Map<String, Long>) {
        openedAtById.clear()
        entries.entries.sortedBy { it.value }.takeLast(maxCount).forEach { openedAtById[it.key] = it.value }
    }

    /** Newest first. */
    @Synchronized
    fun ids(nowMs: Long): List<String> =
        openedAtById.entries.filter { nowMs - it.value < windowMs }.map { it.key }.asReversed()

    @Synchronized
    fun contains(sessionId: String, nowMs: Long): Boolean =
        openedAtById[sessionId]?.let { nowMs - it < windowMs } == true
}

/**
 * States where a turn has settled (finished or paused for user input), making a single incremental
 * `fromSeq` prewarm high-value instead of chasing an actively streaming turn.
 */
internal fun isSettledStateForPrewarm(state: String?): Boolean {
    val s = state?.trim()?.lowercase().orEmpty()
    if (s.isEmpty()) return false
    if (s == "in_progress" || s == "queued" || s == "disposed" || s == "unknown") return false
    return s == "idle" ||
        s == "completed" ||
        s == "failed" ||
        s == "cancelled" ||
        s == "canceled" ||
        s.contains("wait") ||
        s.contains("attention") ||
        s.contains("approval") ||
        s.contains("input")
}

internal fun shouldPrewarmPinnedSession(
    session: SessionSummary,
    isPinned: Boolean,
    activeChatSessionId: String?,
    cached: CachedSessionSnapshot?,
    hostEnv: EnvironmentInfo?,
    lastAttemptAtMs: Long,
    lastFailureAtMs: Long,
    nowMs: Long,
    requireNewerThanCache: Boolean
): Boolean {
    if (!isPinned || !session.isLiveCapable) return false
    if (session.id == activeChatSessionId) return false
    if (!isSettledStateForPrewarm(session.state)) return false
    val env = hostEnv ?: return false
    if (env.status != "online" || env.findAuthHpkeKey() == null) return false
    val snap = cached ?: return false
    if (!snap.canIncrementalReplayFor(env.id)) return false
    if (lastFailureAtMs > 0L && nowMs - lastFailureAtMs < PINNED_PREWARM_FAILURE_COOLDOWN_MS) return false
    if (lastAttemptAtMs > 0L && nowMs - lastAttemptAtMs < PINNED_PREWARM_COOLDOWN_MS) return false
    if (requireNewerThanCache) {
        val updatedInstant = parseIsoInstantOrNull(session.lastUpdatedAt) ?: return false
        if (updatedInstant.toEpochMilli() <= snap.cachedAtMs) return false
    }
    return true
}

/**
 * Option B: runs a strictly isolated, short-lived AHP incremental `reconnect(lastSeenServerSeq)`
 * probe to advance [sessionUri]'s cached snapshot (`turns` + `lastServerSeq`) without touching the
 * main client's active socket, `_state`, `parkedPool`, or active-client presence.
 *
 * Guarantees:
 * - Never falls back to a full multi-MB `chat/subscribe`.
 * - Closes the probe WebSocket BEFORE reducing `result["actions"]`, making `(turns, lastServerSeq)`
 *   100% atomic with zero OkHttp-thread race.
 * - Commits strictly monotonically (`newSeq >= existing.lastServerSeq`) and aborts if the user
 *   opened [sessionUri], cleared caches, or evicted the snapshot while the probe was in flight.
 */
/** One prewarm per session at a time (see [prewarmPinnedSessionSnapshot]). */
private val prewarmLocks = java.util.concurrent.ConcurrentHashMap<String, kotlinx.coroutines.sync.Mutex>()

/** A prewarm that received this much (~2 MB) is not repeated on mobile data. */
internal const val PREWARM_HEAVY_CHARS = 2L * 1024 * 1024
internal const val ALERT_TEXT_MAX_PREWARM_CHARS = 16L * 1024 * 1024

/** A snapshot cached this recently is as good as a new probe. */
private const val PREWARM_REUSE_MS = 3_000L

/**
 * Catches [sessionUri]'s cached snapshot up with the host. Callers racing for the same session share one probe:
 * device logs showed the background prewarmer and an alert-text fill each replaying the same actions from the same seq
 * within 2 s (14 of 48 prewarms), so a waiter reuses the snapshot the first one just cached.
 */
internal suspend fun AhpSessionClient.prewarmPinnedSessionSnapshot(
    token: String,
    env: EnvironmentInfo,
    sessionUri: String
): CachedSessionSnapshot? {
    val lock = prewarmLocks.getOrPut(sessionUri) { kotlinx.coroutines.sync.Mutex() }
    val contended = lock.isLocked
    return lock.withLock {
        if (contended) {
            loadCachedSessionSnapshot(sessionUri)
                ?.takeIf { System.currentTimeMillis() - it.cachedAtMs < PREWARM_REUSE_MS }
                ?.let { return@withLock it }
        }
        // Opened meanwhile: a caller waiting on this lock (an alert-text fill) started a new probe right after the
        // open cancelled the first, competing with the open for the host again.
        sessionOpenedAtMs[sessionUri]?.let { openedAt ->
            if (System.currentTimeMillis() - openedAt < PREWARM_AFTER_OPEN_MS) {
                onDiagEvent?.invoke("PinnedPrewarm", "skipped $sessionUri: the session is being opened")
                return@withLock null
            }
        }
        // A probe that just failed is not repeated at once: device, an alert-text fill started a second 12 s
        // timeout right after the prewarm's, still holding the host when the user opened the session.
        prewarmFailedAtMs[sessionUri]?.let { failedAt ->
            val agoMs = System.currentTimeMillis() - failedAt
            if (agoMs < PREWARM_RETRY_AFTER_FAILURE_MS) {
                onDiagEvent?.invoke("PinnedPrewarm", "skipped $sessionUri: its last prewarm failed ${agoMs / 1000}s ago")
                return@withLock null
            }
        }
        hostSlowAtMs[env.id]?.let { slowAt ->
            val agoMs = System.currentTimeMillis() - slowAt
            if (agoMs < HOST_SLOW_BACKOFF_MS) {
                onDiagEvent?.invoke("PinnedPrewarm", "skipped $sessionUri: its host timed out ${agoMs / 1000}s ago")
                return@withLock null
            }
        }
        // Run as a child the user's open can cancel (cancelPrewarmProbe) without cancelling the caller's loop.
        val probe = backfillScope.async { probePinnedSessionSnapshot(token, env, sessionUri) }
        prewarmProbeJobs[sessionUri] = probe
        try {
            probe.await()
        } catch (ce: CancellationException) {
            if (!probe.isCancelled || !currentCoroutineContext().isActive) throw ce
            onDiagEvent?.invoke("PinnedPrewarm", "cancelled $sessionUri: the session was opened")
            null
        } finally {
            prewarmProbeJobs.remove(sessionUri, probe)
            // The caller went away (its loop cancelled): the probe runs outside it, so stop it too.
            if (!currentCoroutineContext().isActive) probe.cancel()
        }
    }
}

/** In-flight prewarm probes by session, so opening the session stops its probe at once. */
private val prewarmProbeJobs = java.util.concurrent.ConcurrentHashMap<String, kotlinx.coroutines.Deferred<CachedSessionSnapshot?>>()

/** The user opens [sessionUri]: its probe would only compete with the open for the same host (device: 33.6 s open). */
internal fun cancelPrewarmProbe(sessionUri: String) {
    sessionOpenedAtMs[sessionUri] = System.currentTimeMillis()
    prewarmProbeJobs.remove(sessionUri)?.cancel()
}

internal fun notePrewarmOpenEnded(sessionUri: String) {
    sessionOpenedAtMs.remove(sessionUri)
}

/** Sessions being opened, since when (cancelPrewarmProbe until notePrewarmOpenEnded); no prewarm of them starts. */
private val sessionOpenedAtMs = java.util.concurrent.ConcurrentHashMap<String, Long>()

private const val PREWARM_AFTER_OPEN_MS = 30_000L

/** When each session's last prewarm failed (a timeout, the relay closed, ...). */
internal val prewarmFailedAtMs = java.util.concurrent.ConcurrentHashMap<String, Long>()

private const val PREWARM_RETRY_AFTER_FAILURE_MS = 2 * 60_000L

/**
 * Sessions whose last full-handshake prewarm was told the session or chat channel is missing from the cached seq, and
 * when. The host answers the same for that seq every time (device: one chat twice within 6 s, another three times in
 * half an hour, each a full handshake for nothing), so the next try waits for a newer seq (an open) or this long.
 */
private val prewarmMissingFromSeq = java.util.concurrent.ConcurrentHashMap<String, Pair<Long, Long>>()

private const val PREWARM_MISSING_RETRY_MS = 20 * 60_000L

/**
 * Hosts that recently left a request unanswered (「宿主机响应超时」), and when. Their background catch-ups wait: device,
 * a busy host timed out three prewarms of two chats (14-27 s each) while the user's opens of it waited 20-41 s behind
 * them. The user's own opens still go through.
 */
private val hostSlowAtMs = java.util.concurrent.ConcurrentHashMap<String, Long>()

internal const val HOST_SLOW_BACKOFF_MS = 2 * 60_000L

internal fun noteHostSlow(envId: String?) {
    if (!envId.isNullOrBlank()) hostSlowAtMs[envId] = System.currentTimeMillis()
}

internal fun isHostTimeout(t: Throwable?): Boolean = t?.message?.contains("宿主机响应超时") == true

private suspend fun AhpSessionClient.probePinnedSessionSnapshot(
    token: String,
    env: EnvironmentInfo,
    sessionUri: String
): CachedSessionSnapshot? {
    // Each early return says why: an alert's text that did not come left no trace of the reason (device: 3 alerts).
    fun skip(reason: String): CachedSessionSnapshot? {
        onDiagEvent?.invoke("PinnedPrewarm", "skipped $sessionUri: $reason")
        return null
    }
    if (currentSessionUri == sessionUri) return skip("it is the live chat")
    // Only reachable on mobile data with "prewarm on Wi-Fi only" off: a heavy chat (device: 300-1057 actions,
    // 13-17 s per prewarm) is then left to its own open.
    heavyPrewarmChars[sessionUri]?.takeIf { isMeteredNetwork() }?.let { chars ->
        onDiagEvent?.invoke("PinnedPrewarm", "skipped $sessionUri: metered, last prewarm ${chars / 1024} KB")
        return null
    }
    // Taken before the load: a forget landing between the load and these reads would otherwise pass the commit check.
    val startMemGen = snapshotCacheGeneration.get()
    val startDiskGen = snapshotDiskCache?.writeGeneration(sessionUri)
    val cached = loadCachedSessionSnapshot(sessionUri) ?: return skip("nothing cached")
    if (!cached.canIncrementalReplayFor(env.id)) {
        return skip("cache not replayable (env=${cached.envId == env.id} turns=${cached.turns.size} seq=${cached.lastServerSeq} oversized=${cached.isOversizedWithoutHistory})")
    }
    val chatUri = cached.chatUri ?: return skip("no chat")
    prewarmMissingFromSeq[sessionUri]?.let { (seq, at) ->
        val agoMs = System.currentTimeMillis() - at
        if (seq == cached.lastServerSeq && agoMs < PREWARM_MISSING_RETRY_MS) {
            return skip("the host could not replay from seq $seq ${agoMs / 1000}s ago, waits for an open")
        }
        prewarmMissingFromSeq.remove(sessionUri)
    }
    prewarmReplayDroppedAtMs[sessionUri]?.let { droppedAt ->
        if (cached.cachedAtMs <= droppedAt) {
            onDiagEvent?.invoke("PinnedPrewarm", "skipped $sessionUri: the host cut off its last prewarm, waits for an open")
            return null
        }
        prewarmReplayDroppedAtMs.remove(sessionUri, droppedAt)
    }
    // The mark above goes with the process; the persisted cut-off record does not (device: 72a7c998 cut off, the app
    // reinstalled 10 s later, and the next prewarm got cut off the same way).
    replayDropCounts[sessionUri]?.second?.let { cutOffAt ->
        if (cached.cachedAtMs <= cutOffAt && System.currentTimeMillis() - cutOffAt < AhpSessionClient.REPLAY_DROP_MEMORY_MS) {
            return skip("the host cut off a replay of it after its cache was saved, waits for an open")
        }
    }

    val probe = AhpSessionClient(wsHttp, api, json)
    val startedAtMs = System.currentTimeMillis()
    // Resumes the previous probe's client (AWPS reconnect, no initialize / authenticate first) like the main
    // client's fast reconnect: every prewarm used to open a brand-new client with the full handshake.
    // Set once the `reconnect` replay itself is under way: a failure after that is the backlog's, not the resume's.
    var replayStarted = false
    // What the snapshot is as of: live frames after the replay answer are discarded, so stamped at the commit, a
    // session updated meanwhile (its last events come seconds after it turns idle) looked already caught up.
    var replayRequestedAtMs = 0L
    suspend fun connectAndReplay(resumeClientId: String?): Triple<JsonObject, Long, String> {
        replayStarted = false
        val clientId = if (resumeClientId != null) {
            val conn = api.reconnectEnvironment(token, env.id, resumeClientId)
            probe.openSocketAndJoinGroups(conn)
            conn.clientId
        } else {
            probe.ensureConnected(token, env, subscribeRoot = false)
            probe.lastReconnectClientId?.takeIf { it.isNotBlank() } ?: throw IllegalStateException("no probe client id")
        }
        probe._state.value = LiveSessionState().withRestoredSnapshot(
            cached = cached,
            phase = ConnectionPhase.CONNECTING,
            environmentName = cached.environmentName.ifBlank { env.shortHostName }
        )
        val gate = probe.openReplayGate(setOf(cached.sessionUri, chatUri))
        val reconnectParams = buildJsonObject {
            put("channel", "ahp-root://")
            put("clientId", clientId)
            put("lastSeenServerSeq", cached.lastServerSeq)
            put("subscriptions", buildJsonArray {
                add(JsonPrimitive("ahp-root://"))
                add(JsonPrimitive(cached.sessionUri))
                add(JsonPrimitive(chatUri))
            })
        }
        replayStarted = true
        replayRequestedAtMs = System.currentTimeMillis()
        val reply = probe.rpcCall(
            "reconnect",
            reconnectParams,
            timeoutMs = PINNED_PREWARM_RPC_TIMEOUT_MS,
            maxWhileStreamingMs = PINNED_PREWARM_STREAMING_CAP_MS
        ).jsonObject
        return Triple(reply, gate, clientId)
    }
    return try {
        val resumeTicket = takePrewarmProbeClientId(env.id)?.takeIf { probeResumeSupported(env.id) }
        val resumeId = resumeTicket?.first
        var resumed = resumeId != null
        val (result, gateToken, probeClientId) = try {
            connectAndReplay(resumeId)
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            // Only a refused or broken resume is worth a full handshake: a replay the relay cut off or that timed out
            // would fail the same way again, for the same backlog (twice the data on the heaviest chats).
            val resumeRefused = t.message.orEmpty().contains("-32008")
            if (resumeId == null || (replayStarted && !resumeRefused)) throw t
            onDiagEvent?.invoke(
                "PinnedPrewarm",
                "probe resume failed env=${env.id} idAge=${(resumeTicket?.second ?: 0L) / 60_000}min (${t.message?.take(80)}); full handshake"
            )
            if (t.message.orEmpty().contains("-32008")) noteProbeResumeRefused(env.id, resumeTicket?.second ?: Long.MAX_VALUE)
            resumed = false
            probe.discardReplayGate()
            probe.closeSocketInternal()
            connectAndReplay(null)
        }
        // `reconnect` dropped this client's auth; re-bound, the next prewarm can resume it.
        val challenge = ((result["_meta"] as? JsonObject)?.get("copilot.authChallenge") as? JsonObject)
            ?.get("challenge")?.jsonPrimitive?.contentOrNull
        val hpkeKey = env.findAuthHpkeKey()
        if (challenge != null && hpkeKey != null) {
            runCatchingActive {
                probe.rpcCall(
                    "authenticate",
                    buildJsonObject {
                        put("channel", "ahp-root://")
                        put("resource", "https://api.github.com")
                        put(
                            "token",
                            io.github.rinceyuan.pilot.crypto.HpkeSealer.sealAuthToken(
                                keyId = hpkeKey.keyId,
                                publicKeyBase64Url = hpkeKey.publicKey,
                                challenge = challenge,
                                oauthToken = token
                            )
                        )
                    },
                    timeoutMs = 8_000
                )
            }.onSuccess {
                if (!probeResumeSupported(env.id)) return@onSuccess
                prewarmProbeClientIds[env.id] = probeClientId to System.currentTimeMillis()
                onPrewarmProbeClientIdsChanged?.invoke(prewarmProbeClientIds.toMap())
            }
        }

        val resultType = result["type"]?.jsonPrimitive?.contentOrNull.orEmpty()
        val missing = (result["missing"] as? JsonArray)
            ?.mapNotNull { it.jsonPrimitive.contentOrNull }
            .orEmpty()
        // A real host's replay answer carries no serverSeq; the probe's own handshake tells the host's current one.
        val seqAtConnect = probe.hostSeqAtInitialize?.takeIf { !resumed && it.first == env.id }?.second
        val restartedSinceCache = seqAtConnect != null && seqAtConnect < cached.lastServerSeq
        if (restartedSinceCache) onDiagEvent?.invoke("AhpPerf", "host restart detected at connect env=${env.id} seq ${cached.lastServerSeq} -> $seqAtConnect")
        // A resumed probe made no handshake: a snapshot answer from below the cached seq tells the restart instead.
        val snapshotBelowCache = resultType == "snapshot" && (result["snapshots"] as? JsonArray).orEmpty()
            .mapNotNull { (it as? JsonObject)?.get("fromSeq")?.jsonPrimitive?.longOrNull }
            .any { it in 1 until cached.lastServerSeq }
        val hostRestarted = probe.adoptHostSeqAfterReconnect(result, cached.lastServerSeq, env.id) || restartedSinceCache ||
            snapshotBelowCache
        if (hostRestarted) {
            // Invalidate pre-restart seqs on the main client's cache too (preserving preview turns) so
            // later prewarms and attaches do not keep trying dead sequence numbers from the old host PID.
            invalidateHostSeqs(env.id)
        }
        // A snapshot answer is already here in full: dropped, the next prewarm asked from the same old seq and got the
        // same snapshot again (device: one session skipped 3 times in 6 min, ~5 MB each), and so did the open.
        val isSnapshot = resultType == "snapshot" && !hostRestarted
        if (!isSnapshot && (resultType != "replay" || cached.sessionUri in missing || chatUri in missing || hostRestarted)) {
            probe.discardReplayGate(gateToken)
            // On a fully authenticated probe this is the host's answer for this seq, not a connection problem; an open's
            // hot replay from it would get the same (the open path marks it likewise).
            if (!resumed && !hostRestarted && resultType == "replay" && (cached.sessionUri in missing || chatUri in missing)) {
                val now = System.currentTimeMillis()
                prewarmMissingFromSeq[sessionUri] = cached.lastServerSeq to now
                markHotReplayFailed(sessionUri, cached.lastServerSeq)
            }
            onDiagEvent?.invoke(
                "PinnedPrewarm",
                "skipped $sessionUri: type=$resultType missing=${missing.size} hostRestarted=$hostRestarted resumed=$resumed"
            )
            return null
        }

        val actions = if (isSnapshot) emptyList() else (result["actions"] as? JsonArray)
            ?.mapNotNull { it as? JsonObject }
            .orEmpty()
        val replayServerSeq = if (isSnapshot) null else result["serverSeq"]?.jsonPrimitive?.longOrNull

        // Stop the probe socket BEFORE reducing `actions` so no concurrent OkHttp callback can race
        // with `_state` or `lastSeenServerSeq` while we assemble the cached snapshot.
        probe.closeSocketInternal()

        probe.connectedEnvId = env.id
        probe.currentSessionUri = cached.sessionUri
        probe.currentChatUri = chatUri
        probe.lastSeenServerSeq.set(cached.lastServerSeq)
        if (isSnapshot && !probe.applyReconnectSnapshots(result, cached.sessionUri, chatUri, cached.sessionTitle)) {
            onDiagEvent?.invoke("PinnedPrewarm", "skipped $sessionUri: type=snapshot without both channels resumed=$resumed")
            return null
        }
        for (actionParams in actions) {
            probe.handleActionParams(actionParams, bypassReplayGate = true)
        }
        probe.updateServerSeq(replayServerSeq)

        val finalState = probe._state.value
        val finalTurns = finalState.turns.takeLast(AhpSessionClient.MAX_CACHED_TURNS_PER_SESSION)
        if (finalTurns.isEmpty()) return skip("no turns after the catch-up")
        // From the replay itself: the probe's shared seq could also count a live frame that slipped in as it closed.
        val replayedSeq = actions.mapNotNull { it["serverSeq"]?.jsonPrimitive?.longOrNull }.maxOrNull() ?: 0L
        // A snapshot holds the state as of its fromSeq (applyReconnectSnapshots adopted it).
        val finalSeq = if (isSnapshot) probe.lastSeenServerSeq.get()
        else maxOf(replayedSeq, replayServerSeq ?: 0L, cached.lastServerSeq)

        val resolvedTitle = when {
            !isPlaceholderSessionTitle(finalState.sessionTitle) -> finalState.sessionTitle
            else -> cached.sessionTitle
        }
        val now = System.currentTimeMillis()
        val unchangedRecently = actions.isEmpty() &&
            finalSeq == cached.lastServerSeq &&
            (now - cached.cachedAtMs) < 5 * 60_000L
        val prewarmed = CachedSessionSnapshot(
            sessionUri = cached.sessionUri,
            chatUri = chatUri,
            envId = env.id,
            environmentName = finalState.environmentName.ifBlank { cached.environmentName },
            sessionTitle = resolvedTitle,
            workingDirectory = finalState.workingDirectory.ifBlank { cached.workingDirectory },
            turns = finalTurns,
            turnsNextCursor = if (finalState.turns.size > AhpSessionClient.MAX_CACHED_TURNS_PER_SESSION) {
                TRIMMED_HISTORY_CURSOR
            } else finalState.turnsNextCursor,
            pendingMessages = finalState.pendingMessages,
            selectedModelId = finalState.selectedModelId,
            selectedReasoningEffort = finalState.selectedReasoningEffort,
            selectedContextTier = finalState.selectedContextTier,
            selectedProviderId = finalState.selectedProviderId,
            sessionMode = finalState.sessionMode.ifBlank { cached.sessionMode },
            approvalMode = finalState.approvalMode.ifBlank { cached.approvalMode },
            effectiveApprovalMode = finalState.effectiveApprovalMode.ifBlank { cached.effectiveApprovalMode },
            usageInfo = finalState.usageInfo,
            autoModeResolution = finalState.autoModeResolution,
            checkpoints = finalState.checkpoints,
            githubReferences = finalState.githubReferences,
            changes = finalState.changes,
            changesets = finalState.changesets,
            mcpServers = finalState.mcpServers,
            isOversizedWithoutHistory = false,
            lastServerSeq = finalSeq,
            cachedAtMs = replayRequestedAtMs.takeIf { it > 0L } ?: now
        )

        if (!commitPrewarmedSnapshot(prewarmed, startMemGen, startDiskGen, writeDisk = !unchangedRecently, probeStartedAtMs = startedAtMs)) {
            onDiagEvent?.invoke("PinnedPrewarm", "not committed $sessionUri: session opened or cache changed meanwhile")
            return null
        }
        // The replay works again from this seq: a mark from an earlier failure (the host had unloaded the session)
        // made the next open skip it and download the cloud history again (device: 24 MB twice within 34 s).
        clearHotReplayFailed(sessionUri)
        prewarmMissingFromSeq.remove(sessionUri)
        noteReplayWentThrough(sessionUri, if (isSnapshot) 0L else (finalSeq - cached.lastServerSeq).coerceAtLeast(0L))
        prewarmFailedAtMs.remove(sessionUri)
        val receivedChars = probe.receivedFrameChars.get()
        if (receivedChars >= PREWARM_HEAVY_CHARS) heavyPrewarmChars[sessionUri] = receivedChars
        else heavyPrewarmChars.remove(sessionUri)
        onDiagEvent?.invoke(
            "PinnedPrewarm",
            "prewarmed $sessionUri ${if (isSnapshot) "snapshot" else "actions=${actions.size}"} seq=${cached.lastServerSeq}->$finalSeq turns=${finalTurns.size} " +
                "resumed=$resumed ms=${System.currentTimeMillis() - startedAtMs} kb=${receivedChars / 1024}"
        )
        prewarmed
    } catch (ce: CancellationException) {
        throw ce
    } catch (t: Throwable) {
        Log.d("PinnedPrewarm", "Prewarm skipped for $sessionUri: ${t.message}")
        prewarmFailedAtMs[sessionUri] = System.currentTimeMillis()
        if (isHostTimeout(t)) noteHostSlow(env.id)
        if (t is RelayClosedException) {
            // The host cuts off this backlog: an open would wait for the same cut before its full subscribe.
            prewarmReplayDroppedAtMs[sessionUri] = System.currentTimeMillis()
            markHotReplayFailed(sessionUri, cached.lastServerSeq)
            noteReplayCutOff(sessionUri)
        }
        // Only Logcat had these: a failed resume followed by nothing in the diagnostics log (device) left no trace.
        onDiagEvent?.invoke(
            "PinnedPrewarm",
            "failed $sessionUri after ${System.currentTimeMillis() - startedAtMs}ms: ${t.javaClass.simpleName} ${t.message?.take(120)}"
        )
        null
    } finally {
        runCatching { probe.disconnect(clearDiskCache = false) }
    }
}

internal fun AhpSessionClient.commitPrewarmedSnapshot(
    snapshot: CachedSessionSnapshot,
    expectedMemGen: Long,
    diskGeneration: io.github.rinceyuan.pilot.data.SessionSnapshotDiskCache.WriteGeneration?,
    writeDisk: Boolean = true,
    probeStartedAtMs: Long = 0L
): Boolean {
    if (currentSessionUri == snapshot.sessionUri) return false
    val committed = synchronized(sessionSnapshotCacheLock) {
        if (currentSessionUri == snapshot.sessionUri) return@synchronized false
        if (snapshotCacheGeneration.get() != expectedMemGen) return@synchronized false
        // The host restarted while the probe ran (found by another connection): its seq counts in the old numbering.
        val resetAt = hostSeqResetAtMs[snapshot.envId]
        if (probeStartedAtMs > 0L && resetAt != null && resetAt >= probeStartedAtMs) return@synchronized false
        val existing = sessionSnapshotCache[snapshot.sessionUri]
        if (existing != null && existing.lastServerSeq > snapshot.lastServerSeq) return@synchronized false
        sessionSnapshotCache[snapshot.sessionUri] = snapshot
        enforceSnapshotCacheByteBudget(sessionSnapshotCache, AhpSessionClient.MAX_CACHED_SNAPSHOT_TOTAL_BYTES)
        true
    }
    if (!committed) return false
    val disk = snapshotDiskCache
    if (writeDisk && disk != null && snapshot.turns.isNotEmpty()) {
        // Clear/evict checks still count from the probe's start; the ticket orders this save among those requested now.
        val now = disk.writeGeneration(snapshot.sessionUri)
        val gen = diskGeneration?.copy(ticket = now.ticket) ?: now
        backfillScope.launch {
            disk.save(snapshot, gen)
        }
    }
    return true
}

/**
 * Serialized, debounced coordinator for Option B pinned-session snapshot prewarming.
 * Runs at most one background probe at a time, enforces per-session cooldowns, and yields
 * immediately whenever the user opens a session or the device enters screen-off sleep.
 */
internal class PinnedSessionPrewarmer(
    private val scope: CoroutineScope,
    private val isEnabled: () -> Boolean,
    private val isNetworkAllowed: () -> Boolean,
    private val isUserAttachBusy: () -> Boolean,
    private val activeChatSessionId: () -> String?,
    private val resolveToken: () -> String?,
    private val resolveHost: (String) -> EnvironmentInfo?,
    private val isPinned: (SessionSummary) -> Boolean,
    private val loadCachedSnapshot: suspend (String) -> CachedSessionSnapshot?,
    private val runPrewarm: suspend (token: String, env: EnvironmentInfo, sessionUri: String) -> CachedSessionSnapshot?,
    private val onPrewarmed: (sessionId: String, snapshot: CachedSessionSnapshot) -> Unit = { _, _ -> },
    private val nowMs: () -> Long = { System.currentTimeMillis() }
) {
    private data class QueuedTarget(
        val session: SessionSummary,
        val requireNewerThanCache: Boolean
    )

    private val lock = Any()
    private val queue = LinkedHashMap<String, QueuedTarget>()
    private val lastAttemptAtMs = HashMap<String, Long>()
    private val lastFailureAtMs = HashMap<String, Long>()
    private var workerJob: Job? = null
    @Volatile
    private var activeSessionId: String? = null

    fun enqueue(
        sessions: List<SessionSummary>,
        requireNewerThanCache: Boolean,
        debounceMs: Long = PINNED_PREWARM_DEBOUNCE_MS
    ) {
        if (!isEnabled() || sessions.isEmpty()) return
        synchronized(lock) {
            for (session in sessions) {
                if (!isSettledStateForPrewarm(session.state)) {
                    queue.remove(session.id)
                    continue
                }
                if (!session.isLiveCapable || !isPinned(session)) continue
                if (session.id == activeChatSessionId()) continue
                val existing = queue[session.id]
                // Event-triggered requests (requireNewerThanCache=false) upgrade a dashboard check.
                val nextRequireNewer = if (existing != null) {
                    existing.requireNewerThanCache && requireNewerThanCache
                } else requireNewerThanCache
                queue[session.id] = QueuedTarget(session, nextRequireNewer)
                while (queue.size > TokenStore.MAX_PINNED_BG_SESSIONS) {
                    val oldestKey = queue.keys.firstOrNull() ?: break
                    queue.remove(oldestKey)
                }
            }
            if (queue.isNotEmpty() && workerJob?.isActive != true) {
                workerJob = scope.launch { drainLoop(debounceMs) }
            }
        }
    }

    /**
     * [sessionId] is now in [state]. A prewarm is queued with the state it had then; running again within the debounce
     * (queued turns go idle for under a second), it still ran on that stale idle: device, a heavy chat prewarmed 27 MB
     * over 21 s for a finish that lasted 50 ms, then was mid-turn again.
     */
    fun noteSessionState(sessionId: String, state: String?) {
        if (isSettledStateForPrewarm(state)) return
        synchronized(lock) { queue.remove(sessionId) }
    }

    /** [sessionId] was just caught up elsewhere (an alert text): start its cooldown and drop a queued prewarm. */
    fun noteCaughtUp(sessionId: String) {
        synchronized(lock) {
            lastAttemptAtMs[sessionId] = nowMs()
            queue.remove(sessionId)
        }
    }

    /** Immediately drops or aborts prewarming for [sessionId] when the user opens it. */
    fun cancelForSession(sessionId: String) {
        synchronized(lock) {
            queue.remove(sessionId)
            if (activeSessionId == sessionId) {
                workerJob?.cancel()
                workerJob = null
                activeSessionId = null
                if (queue.isNotEmpty()) {
                    workerJob = scope.launch { drainLoop(PINNED_PREWARM_DEBOUNCE_MS) }
                }
            }
        }
    }

    fun cancelAll(clearCooldowns: Boolean = false) {
        synchronized(lock) {
            queue.clear()
            workerJob?.cancel()
            workerJob = null
            activeSessionId = null
            if (clearCooldowns) {
                lastAttemptAtMs.clear()
                lastFailureAtMs.clear()
            }
        }
    }

    private suspend fun drainLoop(initialDelayMs: Long) {
        val myJob = currentCoroutineContext()[Job]
        try {
            drainQueue(initialDelayMs, myJob)
        } finally {
            // Returning on an empty queue leaves this job active for a moment: an enqueue in that gap saw a live
            // worker, started none, and its target waited for some later enqueue.
            synchronized(lock) {
                if (workerJob === myJob) {
                    workerJob = if (queue.isNotEmpty() && myJob?.isCancelled != true) {
                        scope.launch { drainLoop(PINNED_PREWARM_DEBOUNCE_MS) }
                    } else null
                }
            }
        }
    }

    private suspend fun drainQueue(initialDelayMs: Long, myJob: Job?) {
        if (initialDelayMs > 0L) delay(initialDelayMs)
        while (true) {
            if (!isEnabled() || !isNetworkAllowed()) {
                synchronized(lock) {
                    queue.clear()
                    if (workerJob === myJob) activeSessionId = null
                }
                return
            }
            // Yield to any foreground user attach so we never compete for bandwidth or host CPU.
            var waited = 0L
            while (isUserAttachBusy() && waited < 10_000L) {
                delay(500L)
                waited += 500L
            }
            if (isUserAttachBusy()) {
                synchronized(lock) {
                    queue.clear()
                    if (workerJob === myJob) activeSessionId = null
                }
                return
            }

            val next: QueuedTarget = synchronized(lock) {
                val it = queue.entries.iterator()
                if (!it.hasNext()) {
                    if (workerJob === myJob) activeSessionId = null
                    return
                }
                val entry = it.next()
                it.remove()
                activeSessionId = entry.key
                entry.value
            }

            try {
                val token = resolveToken()?.takeIf { it.isNotBlank() } ?: run {
                    synchronized(lock) { queue.clear() }
                    return
                }
                val session = next.session
                val sessionUri = session.ahpResourceUri?.takeIf { it.isNotBlank() } ?: continue
                val envId = session.environmentId?.takeIf { it.isNotBlank() } ?: continue
                val hostEnv = resolveHost(envId)
                val cached = loadCachedSnapshot(sessionUri)
                val now = nowMs()
                val (prevAttempt, prevFail) = synchronized(lock) {
                    (lastAttemptAtMs[session.id] ?: 0L) to (lastFailureAtMs[session.id] ?: 0L)
                }
                val eligible = shouldPrewarmPinnedSession(
                    session = session,
                    isPinned = isPinned(session),
                    activeChatSessionId = activeChatSessionId(),
                    cached = cached,
                    hostEnv = hostEnv,
                    lastAttemptAtMs = prevAttempt,
                    lastFailureAtMs = prevFail,
                    nowMs = now,
                    requireNewerThanCache = next.requireNewerThanCache
                )
                if (!eligible || hostEnv == null) continue

                synchronized(lock) { lastAttemptAtMs[session.id] = now }
                val updated = runPrewarm(token, hostEnv, sessionUri)
                if (updated != null) {
                    synchronized(lock) { lastFailureAtMs.remove(session.id) }
                    onPrewarmed(session.id, updated)
                } else if (activeChatSessionId() != session.id) {
                    synchronized(lock) { lastFailureAtMs[session.id] = nowMs() }
                }
            } finally {
                synchronized(lock) {
                    if (workerJob === myJob && activeSessionId == next.session.id) activeSessionId = null
                }
            }
        }
    }
}
