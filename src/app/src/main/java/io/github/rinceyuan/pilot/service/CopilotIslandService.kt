package io.github.rinceyuan.pilot.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.RemoteInput
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.drawable.Icon
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.provider.Settings
import androidx.core.content.ContextCompat
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import io.github.rinceyuan.pilot.MainActivity
import io.github.rinceyuan.pilot.R
import io.github.rinceyuan.pilot.data.ConnectionPhase
import io.github.rinceyuan.pilot.data.SessionAttention
import java.util.concurrent.ConcurrentHashMap

data class IslandStatusSnapshot(
    val sessionTitle: String,
    val phase: ConnectionPhase,
    val isGenerating: Boolean,
    val isCompacting: Boolean = false,
    val isWaitingForApproval: Boolean = false,
    val isWaitingForInput: Boolean = false,
    val hasTurns: Boolean,
    val activeToolName: String?,
    val usagePercent: Int?,
    val isReconnecting: Boolean,
    val isPausedForScreenOff: Boolean = false,
    /** Label of the background work a finished-but-open turn waits on (can last hours). */
    val waitingOnBackground: String? = null
)

internal data class RenderedIslandVisualState(
    val title: String,
    val shortChip: String,
    val content: String,
    val isIndeterminate: Boolean,
    val progressPercent: Int?,
    val coarseStatusKey: String
)

internal fun renderIslandVisualState(
    snap: IslandStatusSnapshot,
    isScreenInteractive: Boolean
): RenderedIslandVisualState {
    if (snap.isPausedForScreenOff) {
        return RenderedIslandVisualState(
            title = snap.sessionTitle.ifBlank { "Copilot CLI" },
            shortChip = "休眠中",
            content = "息屏省电中 · 解锁后自动恢复实时连接",
            isIndeterminate = false,
            progressPercent = 100,
            coarseStatusKey = "PAUSED"
        )
    }
    val (shortChip, coarseStatusKey) = when {
        snap.isReconnecting || snap.phase == ConnectionPhase.CONNECTING -> "重连中" to "RECONNECTING"
        snap.phase == ConnectionPhase.ERROR || snap.phase == ConnectionPhase.DISCONNECTED -> "已断开" to "DISCONNECTED"
        snap.isWaitingForApproval -> "待审批" to "APPROVAL"
        snap.isWaitingForInput -> "待回复" to "INPUT"
        snap.isCompacting -> "压缩中" to "COMPACTING"
        snap.waitingOnBackground != null -> "等后台" to "WAITING_BACKGROUND"
        snap.isGenerating -> "执行中" to "GENERATING"
        snap.hasTurns -> "已完成" to "COMPLETED"
        else -> "已连接" to "CONNECTED"
    }

    val title = snap.sessionTitle.ifBlank { "Copilot CLI" }
    val isIndeterminate = snap.isCompacting ||
        snap.isGenerating ||
        snap.isReconnecting ||
        snap.phase == ConnectionPhase.CONNECTING

    // While screen is off, collapse rapid tool-name flip-flops and usage ticks so Super Island / AOD / SubScreen
    // are never woken for micro-updates; only coarse status transitions re-post.
    val visibleToolName = if (isScreenInteractive) snap.activeToolName?.takeIf { it.isNotBlank() } else null
    val visibleUsagePercent = if (isScreenInteractive && !isIndeterminate) snap.usagePercent else null

    val content = when {
        snap.isReconnecting -> "网络波动，正在自动重连宿主机..."
        snap.phase == ConnectionPhase.CONNECTING -> "正在通过 HPKE 隧道连接宿主机..."
        snap.phase == ConnectionPhase.ERROR || snap.phase == ConnectionPhase.DISCONNECTED ->
            "连接已断开，点击返回重连"
        snap.isWaitingForApproval ->
            "有工具调用等待权限审批 · 点击确认"
        snap.isWaitingForInput ->
            "Copilot 正在等待你的输入/选择 · 点击回复"
        snap.isCompacting ->
            "正在压缩对话历史，释放上下文窗口..."
        snap.waitingOnBackground != null ->
            "等待后台任务结束：${snap.waitingOnBackground}"
        snap.isGenerating && visibleToolName != null ->
            "正在执行 · $visibleToolName"
        snap.isGenerating ->
            if (isScreenInteractive) "Copilot 正在思考并生成回复..." else "Copilot 正在执行任务..."
        visibleUsagePercent != null ->
            "实时已连接 · 上下文 $visibleUsagePercent% · 点击返回"
        else ->
            "实时已连接 · 点击返回对话"
    }

    val progressPercent = if (isIndeterminate) {
        null
    } else {
        (visibleUsagePercent ?: 100).coerceIn(1, 100)
    }

    return RenderedIslandVisualState(
        title = title,
        shortChip = shortChip,
        content = content,
        isIndeterminate = isIndeterminate,
        progressPercent = progressPercent,
        coarseStatusKey = coarseStatusKey
    )
}

internal const val ISLAND_COSMETIC_INTERVAL_MS = 3_000L

internal fun shouldDispatchIslandUpdate(
    previous: RenderedIslandVisualState?,
    next: RenderedIslandVisualState,
    lastNotifyAtMs: Long,
    nowMs: Long,
    minCosmeticIntervalMs: Long = ISLAND_COSMETIC_INTERVAL_MS
): Boolean {
    if (previous == null) return true
    if (previous == next) return false
    if (previous.coarseStatusKey != next.coarseStatusKey) return true
    return nowMs - lastNotifyAtMs >= minCosmeticIntervalMs
}

/**
 * Foreground service that:
 * 1. Keeps the AWPS WebSocket process alive when returning to Home (prevents HyperOS socket freeze / Broken pipe).
 * 2. Publishes a live status capsule to Android 16/17 Promoted Ongoing Notifications (Live Updates)
 *    AND Xiaomi HyperOS 3/4 Super Island (`miui.focus.param`).
 */
class CopilotIslandService : Service() {

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        isRunning = true
        stopRequested = false
        ensureChannel(this)
    }

    /**
     * The process was killed with the alert still in the shade: the tap started only this service and no ViewModel
     * registered the handlers, so the approval or reply vanished with the alert and nothing said it was not sent.
     * Created here, the ViewModel carries it out or posts its "未送达" notice.
     */
    private fun ensureActionHandlers() {
        if (approvalActionHandler != null && directReplyHandler != null) return
        (application as? io.github.rinceyuan.pilot.PilotApplication)?.mainViewModel(fromBackground = true)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val action = intent?.action
        val isNotificationAction = action == ACTION_APPROVE_TOOL ||
            action == ACTION_DENY_TOOL ||
            action == ACTION_DIRECT_REPLY
        if (action == ACTION_APPROVE_TOOL || action == ACTION_DENY_TOOL) {
            val turnId = intent.getStringExtra(EXTRA_TURN_ID).orEmpty()
            val toolCallId = intent.getStringExtra(EXTRA_TOOL_CALL_ID).orEmpty()
            val approved = action == ACTION_APPROVE_TOOL
            if (turnId.isNotBlank() && toolCallId.isNotBlank()) {
                runCatching { ensureActionHandlers(); approvalActionHandler?.invoke(turnId, toolCallId, approved) }
            }
            cancelAttentionAlert(this, force = true)
        } else if (action == ACTION_DIRECT_REPLY) {
            val replyText = RemoteInput.getResultsFromIntent(intent)
                ?.getCharSequence(KEY_DIRECT_REPLY)
                ?.toString()
                ?.trim()
                .orEmpty()
            if (replyText.isNotBlank()) {
                val requestId = intent.getStringExtra(EXTRA_INPUT_REQUEST_ID)
                runCatching { ensureActionHandlers(); directReplyHandler?.invoke(replyText, requestId) }
            }
            cancelAttentionAlert(this, force = true)
        }

        // Notification actions are fired via PendingIntent.getService() (not startForegroundService()).
        // They never carry a startForeground() contract: if we are already running as a foreground
        // service, keep running without touching FGS; otherwise stop cleanly so Android 12+ never
        // throws ForegroundServiceStartNotAllowedException while backgrounded.
        if (isNotificationAction) {
            if (!inForeground || latestSnapshot == null) {
                stopSelf(startId)
            }
            return START_NOT_STICKY
        }

        val snap = latestSnapshot
        val shouldStop = action == ACTION_STOP || snap == null
        val displaySnap = snap ?: IslandStatusSnapshot(
            sessionTitle = "Copilot CLI",
            phase = ConnectionPhase.DISCONNECTED,
            isGenerating = false,
            hasTurns = false,
            activeToolName = null,
            usagePercent = null,
            isReconnecting = false
        )

        // Always fulfill startForeground() contract after startForegroundService() before stopping
        val nowMs = System.currentTimeMillis()
        val rendered = renderIslandVisualState(displaySnap, isScreenInteractive(this))
        val notification = buildNotification(this, rendered, whenMs = nowMs)
        // The pending startForegroundService() is answered here (or failed); stop() may stop us again.
        startRequested = false
        val startedForeground = runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(
                    NOTIFICATION_ID,
                    notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
                )
            } else {
                startForeground(NOTIFICATION_ID, notification)
            }
            inForeground = true
            if (!shouldStop) {
                lastRenderedVisualState = rendered
                lastNotifyAtMs = nowMs
                lastNotificationWhenMs = nowMs
            }
            true
        }.getOrElse {
            stopSelf(startId)
            false
        }
        if (!startedForeground) {
            return START_NOT_STICKY
        }

        if (shouldStop) {
            inForeground = false
            stopRequested = true
            lastRenderedVisualState = null
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
        } else {
            stopRequested = false
        }
        return START_NOT_STICKY
    }

    override fun onTimeout(startId: Int, fgsType: Int) {
        // Android 15+ enforces a 6-hour rolling window for dataSync FGS; stop cleanly to avoid crash
        inForeground = false
        stopRequested = true
        lastRenderedVisualState = null
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        isRunning = false
        inForeground = false
        stopRequested = false
        if (latestSnapshot == null) startRequested = false
        lastRenderedVisualState = null
        super.onDestroy()
    }

    companion object {
        private const val CHANNEL_ID = "copilot_live_island"
        private const val ALERT_CHANNEL_ID = "copilot_attention_alert"
        private const val ALERT_QUIET_CHANNEL_ID = "copilot_attention_alert_on_screen"
        private const val CROSS_HOST_DONE_CHANNEL_ID = "copilot_cross_host_done"
        private const val NOTIFICATION_ID = 1001
        private const val ALERT_NOTIFICATION_ID = 1002
        private const val UNDELIVERED_NOTIFICATION_ID = 1003
        private const val CROSS_HOST_ALERT_BASE_ID = 2000
        private const val ACTION_UPDATE = "io.github.rinceyuan.pilot.action.UPDATE_ISLAND"
        private const val ACTION_STOP = "io.github.rinceyuan.pilot.action.STOP_ISLAND"
        private const val ACTION_APPROVE_TOOL = "io.github.rinceyuan.pilot.action.APPROVE_TOOL"
        private const val ACTION_DENY_TOOL = "io.github.rinceyuan.pilot.action.DENY_TOOL"
        private const val ACTION_DIRECT_REPLY = "io.github.rinceyuan.pilot.action.DIRECT_REPLY"
        private const val KEY_DIRECT_REPLY = "key_direct_reply"
        private const val EXTRA_TURN_ID = "extra_turn_id"
        private const val EXTRA_TOOL_CALL_ID = "extra_tool_call_id"
        private const val EXTRA_INPUT_REQUEST_ID = "extra_input_request_id"
        const val EXTRA_TARGET_SESSION_ID = "extra_target_session_id"

        @Volatile
        var approvalActionHandler: ((turnId: String, toolCallId: String, approved: Boolean) -> Unit)? = null

        @Volatile
        /** requestId: the ask_user request the alert was posted for (null for a plain quick reply). */
        var directReplyHandler: ((text: String, requestId: String?) -> Unit)? = null

        /** How an alert's text reaches [bandAlertSink]. */
        enum class BandAlertText {
            /** The alert's text as it will stay. */
            FINAL,
            /** Generic text; what the session concluded or asks follows as [FILLED] once it is caught up (~6 s). */
            PENDING,
            /** The text that replaces a [PENDING] one. */
            FILLED
        }

        /** Also receives each attention alert (title, body, its session id if known), e.g. to mirror it to the band. */
        @Volatile
        var bandAlertSink: ((title: String, body: String, sessionId: String?, text: BandAlertText, completed: Boolean) -> Unit)? = null

        @Volatile
        private var isRunning = false

        @Volatile
        private var inForeground = false

        @Volatile
        private var startRequested = false

        @Volatile
        private var stopRequested = false

        @Volatile
        private var latestSnapshot: IslandStatusSnapshot? = null

        @Volatile
        private var lastRenderedVisualState: RenderedIslandVisualState? = null

        @Volatile
        private var lastNotifyAtMs: Long = 0L

        @Volatile
        private var lastNotificationWhenMs: Long = 0L

        @Volatile
        private var lastAttentionAlertKey: String? = null

        @Volatile
        private var hasPostedAttentionAlert: Boolean = false

        private val activeCrossHostAlerts = ConcurrentHashMap<String, String>()

        @Volatile
        private var sequenceCounter = 1

        private fun isScreenInteractive(context: Context): Boolean {
            val pm = context.getSystemService(PowerManager::class.java) ?: return true
            return runCatching { pm.isInteractive }.getOrDefault(true)
        }

        private val mainHandler by lazy { Handler(Looper.getMainLooper()) }

        @Volatile
        private var pendingTrailingFlush: Runnable? = null

        private fun cancelTrailingFlush() {
            pendingTrailingFlush?.let { mainHandler.removeCallbacks(it) }
            pendingTrailingFlush = null
        }

        /**
         * A throttled cosmetic change must still land eventually; otherwise the island can stay stuck
         * on stale text when no further updates arrive. Re-render the latest snapshot once the window ends.
         */
        private fun scheduleTrailingFlush(appCtx: Context, delayMs: Long) {
            if (pendingTrailingFlush != null) return
            val r = Runnable {
                pendingTrailingFlush = null
                val snap = latestSnapshot ?: return@Runnable
                if (isRunning) update(appCtx, snap)
            }
            pendingTrailingFlush = r
            mainHandler.postDelayed(r, delayMs.coerceAtLeast(50L))
        }

        fun update(context: Context, snapshot: IslandStatusSnapshot) {
            val appCtx = context.applicationContext
            val nowMs = System.currentTimeMillis()
            val rendered = renderIslandVisualState(snapshot, isScreenInteractive(appCtx))
            if ((isRunning || startRequested) && !stopRequested) {
                latestSnapshot = snapshot
                if (isRunning) {
                    val prev = lastRenderedVisualState
                    if (prev == rendered) return
                    if (!shouldDispatchIslandUpdate(prev, rendered, lastNotifyAtMs, nowMs)) {
                        scheduleTrailingFlush(appCtx, lastNotifyAtMs + ISLAND_COSMETIC_INTERVAL_MS - nowMs)
                        return
                    }
                    cancelTrailingFlush()
                    val whenMs = if (prev == null || prev.coarseStatusKey != rendered.coarseStatusKey) {
                        nowMs
                    } else {
                        lastNotificationWhenMs.takeIf { it > 0L } ?: nowMs
                    }
                    lastRenderedVisualState = rendered
                    lastNotifyAtMs = nowMs
                    lastNotificationWhenMs = whenMs
                    ensureChannel(appCtx)
                    val nm = appCtx.getSystemService(NotificationManager::class.java)
                    runCatching { nm.notify(NOTIFICATION_ID, buildNotification(appCtx, rendered, whenMs)) }
                }
                return
            }

            latestSnapshot = snapshot
            ensureChannel(appCtx)
            stopRequested = false
            startRequested = true
            val intent = Intent(appCtx, CopilotIslandService::class.java).apply {
                action = ACTION_UPDATE
            }
            val started = runCatching {
                ContextCompat.startForegroundService(appCtx, intent)
            }.isSuccess
            if (!started) {
                startRequested = false
            }
        }

        fun stop(context: Context) {
            val appCtx = context.applicationContext
            val hadServiceOrSnapshot = isRunning || startRequested || latestSnapshot != null || lastRenderedVisualState != null
            cancelTrailingFlush()
            latestSnapshot = null
            lastRenderedVisualState = null
            lastNotifyAtMs = 0L
            lastNotificationWhenMs = 0L
            cancelAttentionAlert(appCtx)
            if (!hadServiceOrSnapshot) return
            val nm = appCtx.getSystemService(NotificationManager::class.java)
            runCatching { nm.cancel(NOTIFICATION_ID) }
            // A startForegroundService() still waiting for its onStartCommand must not be stopped: that breaks its
            // startForeground() contract and the system kills the app (device log: stop -> update -> stop within
            // 7 ms, the second stop saw the destroyed instance's stale flags and brought the new one down). Its
            // onStartCommand sees latestSnapshot == null and stops right after startForeground.
            if (!startRequested && isRunning && inForeground) {
                stopRequested = true
                // The instance's onDestroy runs later; a stop() before then must not call stopService again.
                inForeground = false
                runCatching {
                    appCtx.stopService(Intent(appCtx, CopilotIslandService::class.java))
                }
            }
        }

        fun notifyAttentionNeeded(
            context: Context,
            alertKey: String,
            title: String,
            body: String,
            approvalTurnId: String? = null,
            approvalToolCallId: String? = null,
            allowDirectReply: Boolean = false,
            replyPlaceholder: String = "快捷回复 Copilot…",
            replyRequestId: String? = null,
            sessionId: String? = null,
            /** Its chat is on screen: shown in the shade only, with no heads-up banner or sound. */
            quiet: Boolean = false
        ) {
            if (alertKey == lastAttentionAlertKey && hasPostedAttentionAlert) return
            lastAttentionAlertKey = alertKey
            hasPostedAttentionAlert = true
            bandAlertSink?.invoke(title, body, sessionId, BandAlertText.FINAL, false)
            val appCtx = context.applicationContext
            ensureAlertChannel(appCtx)
            val launchIntent = Intent(appCtx, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            }
            val pendingIntent = PendingIntent.getActivity(
                appCtx,
                1,
                launchIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            val builder = Notification.Builder(appCtx, if (quiet) ALERT_QUIET_CHANNEL_ID else ALERT_CHANNEL_ID)
                .setSmallIcon(R.mipmap.ic_launcher)
                .setContentTitle(title)
                .setContentText(body)
                .setStyle(Notification.BigTextStyle().bigText(body))
                .setContentIntent(pendingIntent)
                .setAutoCancel(true)
                .setCategory(Notification.CATEGORY_REMINDER)
                .setVisibility(Notification.VISIBILITY_PUBLIC)
                .setWhen(System.currentTimeMillis())
                .setShowWhen(true)

            if (!approvalTurnId.isNullOrBlank() && !approvalToolCallId.isNullOrBlank()) {
                val approveIntent = Intent(appCtx, CopilotIslandService::class.java).apply {
                    action = ACTION_APPROVE_TOOL
                    putExtra(EXTRA_TURN_ID, approvalTurnId)
                    putExtra(EXTRA_TOOL_CALL_ID, approvalToolCallId)
                }
                val denyIntent = Intent(appCtx, CopilotIslandService::class.java).apply {
                    action = ACTION_DENY_TOOL
                    putExtra(EXTRA_TURN_ID, approvalTurnId)
                    putExtra(EXTRA_TOOL_CALL_ID, approvalToolCallId)
                }
                val approvePi = PendingIntent.getService(
                    appCtx,
                    201,
                    approveIntent,
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                )
                val denyPi = PendingIntent.getService(
                    appCtx,
                    202,
                    denyIntent,
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                )
                builder.addAction(
                    Notification.Action.Builder(
                        Icon.createWithResource(appCtx, android.R.drawable.checkbox_on_background),
                        "允许执行",
                        approvePi
                    ).build()
                )
                builder.addAction(
                    Notification.Action.Builder(
                        Icon.createWithResource(appCtx, android.R.drawable.ic_menu_close_clear_cancel),
                        "拒绝",
                        denyPi
                    ).build()
                )
            }

            if (allowDirectReply) {
                val replyIntent = Intent(appCtx, CopilotIslandService::class.java).apply {
                    action = ACTION_DIRECT_REPLY
                    // Without it a reply to an already-answered question was sent as a new prompt.
                    if (!replyRequestId.isNullOrBlank()) putExtra(EXTRA_INPUT_REQUEST_ID, replyRequestId)
                }
                val replyFlags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE
                } else {
                    PendingIntent.FLAG_UPDATE_CURRENT
                }
                val replyPi = PendingIntent.getService(
                    appCtx,
                    203,
                    replyIntent,
                    replyFlags
                )
                val remoteInput = RemoteInput.Builder(KEY_DIRECT_REPLY)
                    .setLabel(replyPlaceholder)
                    .build()
                builder.addAction(
                    Notification.Action.Builder(
                        Icon.createWithResource(appCtx, android.R.drawable.ic_menu_send),
                        "直接回复",
                        replyPi
                    ).addRemoteInput(remoteInput).build()
                )
            }

            val nm = appCtx.getSystemService(NotificationManager::class.java)
            runCatching { nm.notify(ALERT_NOTIFICATION_ID, builder.build()) }
        }

        /**
         * A notification approval / reply that could not be delivered. Separate id: the attention alert is
         * replaced or cleared on every live-state change, which removed this notice (and its text) at once.
         */
        fun notifyActionUndelivered(context: Context, title: String, body: String) {
            val appCtx = context.applicationContext
            ensureAlertChannel(appCtx)
            val launchIntent = Intent(appCtx, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            }
            val pendingIntent = PendingIntent.getActivity(
                appCtx,
                UNDELIVERED_NOTIFICATION_ID,
                launchIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            val notification = Notification.Builder(appCtx, ALERT_CHANNEL_ID)
                .setSmallIcon(R.mipmap.ic_launcher)
                .setContentTitle(title)
                .setContentText(body)
                .setStyle(Notification.BigTextStyle().bigText(body))
                .setContentIntent(pendingIntent)
                .setAutoCancel(true)
                .setCategory(Notification.CATEGORY_ERROR)
                .setVisibility(Notification.VISIBILITY_PUBLIC)
                .setWhen(System.currentTimeMillis())
                .setShowWhen(true)
                .build()
            val nm = appCtx.getSystemService(NotificationManager::class.java)
            runCatching { nm.notify(UNDELIVERED_NOTIFICATION_ID, notification) }
        }

        fun cancelAttentionAlert(context: Context, force: Boolean = false) {
            val hadAlert = hasPostedAttentionAlert || lastAttentionAlertKey != null
            lastAttentionAlertKey = null
            hasPostedAttentionAlert = false
            if (!hadAlert && !force) return
            val nm = context.applicationContext.getSystemService(NotificationManager::class.java)
            runCatching { nm.cancel(ALERT_NOTIFICATION_ID) }
        }

        // One fixed id with a per-session tag: hashing ids into slots let two sessions replace / cancel each other.
        private fun crossHostNotificationTag(sessionId: String): String = "xhost:$sessionId"

        /** When each cross-host alert was first posted, so filling in its text keeps its time. */
        private val crossHostAlertTimes = java.util.concurrent.ConcurrentHashMap<String, Long>()

        /** Text of each session's cross-host alert as last shown (generic or filled in). */
        private val crossHostAlertBodies = ConcurrentHashMap<String, String>()

        /**
         * Alerts withdrawn because the session's state flipped away, not because the user opened it: sessionId to
         * (alert key, when). Device: a session's state went completed -> in_progress -> completed within ~5 s at the
         * end of a turn, and each flip back posted (and buzzed) the same 已完成 again.
         */
        private val flapCancelledCrossHostAlerts = ConcurrentHashMap<String, Pair<String, Long>>()
        private const val CROSS_HOST_FLAP_WINDOW_MS = 60_000L
        private const val QUIET_CROSS_HOST_GROUP = "pilot_cross_host_quiet"

        /**
         * Posts a system notification for a background / cross-host session that just finished
         * or paused waiting for approval/input. Tapping the notification deep-links directly
         * into that specific session via [EXTRA_TARGET_SESSION_ID].
         */
        fun notifyCrossHostSessionAttention(
            context: Context,
            sessionId: String,
            hostName: String?,
            sessionTitle: String,
            attention: SessionAttention,
            /** What it concluded / asks (shown instead of the generic text). */
            detail: String? = null,
            /** Fill [detail] into the alert already shown: silently, and only while it is still there. */
            update: Boolean = false
        ) {
            val alertKey = "$sessionId:${attention.name}"
            val appCtx = context.applicationContext
            if (update) {
                if (activeCrossHostAlerts[sessionId] != alertKey || detail.isNullOrBlank()) return
                val nm = appCtx.getSystemService(NotificationManager::class.java)
                val shown = runCatching {
                    nm.activeNotifications.any { it.id == CROSS_HOST_ALERT_BASE_ID && it.tag == crossHostNotificationTag(sessionId) }
                }.getOrDefault(false)
                if (!shown) return
            } else {
                if (activeCrossHostAlerts[sessionId] == alertKey) return
                activeCrossHostAlerts[sessionId] = alertKey
            }
            // The same alert back within a minute of a state flip: show it again quietly, as it was.
            val flapped = !update && flapCancelledCrossHostAlerts.remove(sessionId)
                ?.takeIf { (key, at) -> key == alertKey && System.currentTimeMillis() - at < CROSS_HOST_FLAP_WINDOW_MS } != null

            val channelId = if (attention == SessionAttention.NEEDS_ATTENTION) {
                ensureAlertChannel(appCtx)
                ALERT_CHANNEL_ID
            } else {
                ensureCrossHostDoneChannel(appCtx)
                CROSS_HOST_DONE_CHANNEL_ID
            }
            // A new process (update, or killed in the background) forgets what it posted: the same 已完成 still in
            // the shade went out again, with sound and to the band (device: 45 s apart across a restart). Adopt it.
            if (!update && crossHostAlertTimes[sessionId] == null) {
                val inShade = runCatching {
                    appCtx.getSystemService(NotificationManager::class.java).activeNotifications.firstOrNull {
                        it.id == CROSS_HOST_ALERT_BASE_ID && it.tag == crossHostNotificationTag(sessionId)
                    }
                }.getOrNull()
                if (inShade != null && inShade.notification.channelId == channelId) {
                    crossHostAlertTimes[sessionId] = inShade.notification.`when`
                    return
                }
            }

            val launchIntent = Intent(appCtx, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
                putExtra(EXTRA_TARGET_SESSION_ID, sessionId)
                // Distinct data keeps each session's PendingIntent (and its extra) separate.
                data = android.net.Uri.parse("pilot://session/" + android.net.Uri.encode(sessionId))
            }
            val pendingIntent = PendingIntent.getActivity(
                appCtx,
                CROSS_HOST_ALERT_BASE_ID,
                launchIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )

            val hostPrefix = hostName?.takeIf { it.isNotBlank() }?.let { "[$it] " }.orEmpty()
            val cleanTitle = sessionTitle.ifBlank { "Copilot 会话" }
            val (title, genericBody) = when (attention) {
                SessionAttention.NEEDS_ATTENTION ->
                    "${hostPrefix}待处理 · $cleanTitle" to "宿主机上的 Copilot 会话正在等待你的审批或回复 · 点击直达"
                SessionAttention.COMPLETED ->
                    "${hostPrefix}已完成 · $cleanTitle" to "后台会话已完成运行 · 点击直达"
            }
            val body = detail?.takeIf { it.isNotBlank() }
                ?: crossHostAlertBodies[sessionId]?.takeIf { flapped }
                ?: genericBody
            crossHostAlertBodies[sessionId] = body
            val postedAt = if (update || flapped) {
                crossHostAlertTimes[sessionId] ?: System.currentTimeMillis()
            } else {
                System.currentTimeMillis().also { crossHostAlertTimes[sessionId] = it }
            }
            val completed = attention == SessionAttention.COMPLETED
            when {
                update -> bandAlertSink?.invoke(title, body, sessionId, BandAlertText.FILLED, completed)
                !flapped -> bandAlertSink?.invoke(
                    title, body, sessionId,
                    if (detail.isNullOrBlank()) BandAlertText.PENDING else BandAlertText.FINAL,
                    completed
                )
            }

            val builder = Notification.Builder(appCtx, channelId)
                .setSmallIcon(R.mipmap.ic_launcher)
                .setContentTitle(title)
                .setContentText(body)
                .setStyle(Notification.BigTextStyle().bigText(body))
                .setContentIntent(pendingIntent)
                .setAutoCancel(true)
                .setCategory(
                    if (attention == SessionAttention.NEEDS_ATTENTION) Notification.CATEGORY_REMINDER
                    else Notification.CATEGORY_STATUS
                )
                .setVisibility(Notification.VISIBILITY_PUBLIC)
                .setWhen(postedAt)
                .setShowWhen(true)
                .setOnlyAlertOnce(update)
            if (flapped) {
                // A grouped notification that alerts only through its group's summary (never posted) makes no sound.
                builder.setGroup(QUIET_CROSS_HOST_GROUP).setGroupAlertBehavior(Notification.GROUP_ALERT_SUMMARY)
            }

            val nm = appCtx.getSystemService(NotificationManager::class.java)
            runCatching { nm.notify(crossHostNotificationTag(sessionId), CROSS_HOST_ALERT_BASE_ID, builder.build()) }
        }

        fun cancelCrossHostSessionAlert(context: Context, sessionId: String, force: Boolean = false) {
            val removedKey = activeCrossHostAlerts.remove(sessionId)
            if (force) {
                flapCancelledCrossHostAlerts.remove(sessionId)
            } else if (removedKey != null) {
                flapCancelledCrossHostAlerts[sessionId] = removedKey to System.currentTimeMillis()
            }
            // Not known to this process (posted by an earlier one, or by the worker): still taken out of the shade.
            // Left there, it was adopted as current and the session's next alert of that kind was never posted.
            val nm = context.applicationContext.getSystemService(NotificationManager::class.java)
            runCatching { nm.cancel(crossHostNotificationTag(sessionId), CROSS_HOST_ALERT_BASE_ID) }
        }

        fun cancelAllCrossHostAlerts(context: Context) {
            val ids = activeCrossHostAlerts.keys.toList()
            activeCrossHostAlerts.clear()
            flapCancelledCrossHostAlerts.clear()
            val nm = context.applicationContext.getSystemService(NotificationManager::class.java) ?: return
            for (sid in ids) {
                runCatching { nm.cancel(crossHostNotificationTag(sid), CROSS_HOST_ALERT_BASE_ID) }
            }
            // Also clear alerts posted by a prior process or WorkManager before this process started.
            runCatching {
                nm.activeNotifications.orEmpty().forEach { sbn ->
                    if (sbn.id == CROSS_HOST_ALERT_BASE_ID && sbn.tag?.startsWith("xhost:") == true) {
                        nm.cancel(sbn.tag, sbn.id)
                    }
                }
            }
        }

        private fun ensureCrossHostDoneChannel(context: Context) {
            val nm = context.getSystemService(NotificationManager::class.java)
            if (nm.getNotificationChannel(CROSS_HOST_DONE_CHANNEL_ID) != null) return
            val channel = NotificationChannel(
                CROSS_HOST_DONE_CHANNEL_ID,
                "Copilot 后台会话完成提醒",
                NotificationManager.IMPORTANCE_DEFAULT
            ).apply {
                description = "其他宿主机上的 Copilot CLI 会话执行完毕时发送直达通知"
                setShowBadge(true)
            }
            nm.createNotificationChannel(channel)
        }

        private fun ensureAlertChannel(context: Context) {
            val nm = context.getSystemService(NotificationManager::class.java)
            if (nm.getNotificationChannel(ALERT_QUIET_CHANNEL_ID) == null) {
                nm.createNotificationChannel(
                    NotificationChannel(
                        ALERT_QUIET_CHANNEL_ID,
                        "Copilot 审批与提问（正在查看该对话时）",
                        NotificationManager.IMPORTANCE_LOW
                    ).apply {
                        description = "正在 App 里查看该对话时，审批与提问只放进通知栏，不弹横幅、不响铃"
                        setShowBadge(false)
                    }
                )
            }
            if (nm.getNotificationChannel(ALERT_CHANNEL_ID) != null) return
            val channel = NotificationChannel(
                ALERT_CHANNEL_ID,
                "Copilot 审批与提问强提醒",
                NotificationManager.IMPORTANCE_HIGH
            ).apply {
                description = "电脑端 Copilot CLI 需要人工审批或回答问题时立即震动提醒"
                enableVibration(true)
                setShowBadge(true)
            }
            nm.createNotificationChannel(channel)
        }

        private fun ensureChannel(context: Context) {
            val nm = context.getSystemService(NotificationManager::class.java)
            if (nm.getNotificationChannel(CHANNEL_ID) != null) return
            val channel = NotificationChannel(
                CHANNEL_ID,
                "Copilot 实时会话状态",
                NotificationManager.IMPORTANCE_DEFAULT
            ).apply {
                description = "后台保持远程会话连接，并在超级岛/实况通知中显示执行状态"
                setSound(null, null)
                enableVibration(false)
                setShowBadge(false)
                lockscreenVisibility = Notification.VISIBILITY_PUBLIC
            }
            nm.createNotificationChannel(channel)
        }

        private fun buildNotification(
            context: Context,
            visual: RenderedIslandVisualState,
            whenMs: Long
        ): Notification {
            val openIntent = Intent(context, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            }
            val contentPendingIntent = PendingIntent.getActivity(
                context,
                0,
                openIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )

            val shortChip = visual.shortChip
            val title = visual.title
            val content = visual.content

            val builder = Notification.Builder(context, CHANNEL_ID)
                .setSmallIcon(R.mipmap.ic_launcher)
                .setContentTitle(title)
                .setContentText(content)
                .setSubText("Copilot CLI")
                .setContentIntent(contentPendingIntent)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setCategory(Notification.CATEGORY_PROGRESS)
                .setVisibility(Notification.VISIBILITY_PUBLIC)
                .setWhen(whenMs)
                .setShowWhen(true)

            val extras = Bundle()

            // 1. Android 16/17 native Promoted Ongoing Notification (Live Updates / status bar chip)
            if (Build.VERSION.SDK_INT >= 36) {
                runCatching {
                    Notification.Builder::class.java
                        .getMethod("setRequestPromotedOngoing", Boolean::class.javaPrimitiveType)
                        .invoke(builder, true)
                }
                builder.setShortCriticalText(shortChip)
                val progressStyle = Notification.ProgressStyle()
                if (visual.isIndeterminate) {
                    progressStyle.setProgressIndeterminate(true)
                } else {
                    val pct = (visual.progressPercent ?: 100).coerceIn(1, 100)
                    progressStyle
                        .addProgressSegment(Notification.ProgressStyle.Segment(100))
                        .setProgress(pct)
                }
                builder.setStyle(progressStyle)
            } else {
                builder.setStyle(Notification.BigTextStyle().bigText(content))
            }
            extras.putBoolean("android.requestPromotedOngoing", true)
            extras.putString("android.shortCriticalText", shortChip)

            // 2. Xiaomi HyperOS 3/4 Super Island (焦点通知 / 超级岛)
            if (isHyperOsIslandSupported(context)) {
                val seq = sequenceCounter++
                val islandJson = buildHyperOsIslandJson(
                    title = title,
                    content = content,
                    shortChip = shortChip,
                    sequence = seq
                )
                extras.putString("miui.focus.param", islandJson)
                val pics = Bundle().apply {
                    putParcelable(
                        "miui.focus.pic_island_icon",
                        Icon.createWithResource(context, R.mipmap.ic_launcher)
                    )
                }
                extras.putBundle("miui.focus.pics", pics)
            }

            builder.addExtras(extras)
            return builder.build()
        }

        private fun isHyperOsIslandSupported(context: Context): Boolean {
            return runCatching {
                Settings.System.getInt(context.contentResolver, "notification_focus_protocol", 0) >= 3
            }.getOrDefault(false)
        }

        private fun buildHyperOsIslandJson(
            title: String,
            content: String,
            shortChip: String,
            sequence: Int
        ): String {
            return buildJsonObject {
                putJsonObject("param_v2") {
                    put("protocol", 1)
                    put("enableFloat", false)
                    put("updatable", true)
                    put("sequence", sequence)
                    put("ticker", "Pilot · $shortChip")
                    put("aodTitle", "Pilot $shortChip")
                    putJsonObject("param_island") {
                        put("islandProperty", 1)
                        putJsonObject("bigIslandArea") {
                            putJsonObject("imageTextInfoLeft") {
                                put("type", 1)
                                putJsonObject("picInfo") {
                                    put("type", 1)
                                    put("pic", "miui.focus.pic_island_icon")
                                }
                                putJsonObject("textInfo") {
                                    put("frontTitle", "Pilot")
                                    put("title", shortChip)
                                    put("content", content.take(36))
                                    put("useHighLight", true)
                                }
                            }
                        }
                        putJsonObject("smallIslandArea") {
                            putJsonObject("picInfo") {
                                put("type", 1)
                                put("pic", "miui.focus.pic_island_icon")
                            }
                        }
                    }
                    putJsonObject("baseInfo") {
                        put("title", title.take(28))
                        put("content", content.take(60))
                        put("type", 2)
                    }
                }
            }.toString()
        }
    }
}
