package io.github.rinceyuan.pilot.wear

import android.content.Context
import com.xiaomi.xms.wearable.Wearable
import com.xiaomi.xms.wearable.auth.Permission
import com.xiaomi.xms.wearable.message.OnMessageReceivedListener
import com.xiaomi.xms.wearable.service.OnServiceConnectionListener
import com.xiaomi.xms.wearable.tasks.Task
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

data class WearBridgeState(
    val miFitnessInstalled: Boolean = false,
    val nodeName: String? = null,
    /** Mi Fitness granted Pilot the device permission (null = not asked yet). */
    val permitted: Boolean? = null,
    /** The Pilot band app is installed on the connected band (null = unknown). */
    val wearAppInstalled: Boolean? = null,
    val listening: Boolean = false,
    val lastHeardAtMs: Long = 0L,
    val error: String? = null
)

/**
 * Talks to Pilot's band app through Mi Fitness (Xiaomi wearable SDK). The band app is matched to Pilot by package
 * name and signing certificate, so it must be built with the same key as this APK (see wear/miband8pro/README.md).
 */
class WearBridge(
    context: Context,
    private val scope: CoroutineScope,
    private val diag: (String) -> Unit,
    private val onMessage: (WearProtocol.Incoming) -> Unit
) {
    private val appContext = context.applicationContext
    private val _state = MutableStateFlow(WearBridgeState())
    val state: StateFlow<WearBridgeState> = _state.asStateFlow()

    private val nodeApi by lazy { Wearable.getNodeApi(appContext) }
    private val messageApi by lazy { Wearable.getMessageApi(appContext) }
    private val authApi by lazy { Wearable.getAuthApi(appContext) }
    private val notifyApi by lazy { Wearable.getNotifyApi(appContext) }
    private val serviceApi by lazy { Wearable.getServiceApi(appContext) }
    private val connectMutex = Mutex()

    @Volatile private var nodeId: String? = null
    @Volatile private var listenerNodeId: String? = null
    /** connect() was asked for and stop() was not: keep listening across Mi Fitness restarts. */
    @Volatile private var wanted = false
    private var serviceListenerRegistered = false
    private var rebindJob: Job? = null
    @Volatile private var sendFailures = 0

    /**
     * Mi Fitness keeps message listeners in its own process, so they vanish when it restarts (force stop, update,
     * the band-app installer asks for that) and the band's messages are dropped ("registeredCallbackCount:0") until
     * Pilot adds its listener again. The SDK rebinds on its own; re-add the listener when it does, and keep retrying
     * (every 5 s, then every minute) while the band is not back with Mi Fitness or the notification never comes.
     */
    private val serviceListener = object : OnServiceConnectionListener {
        override fun onServiceConnected() {
            if (!wanted || listenerNodeId != null) return
            diag("Mi Fitness service connected; re-adding band listener")
            // The retry loop started on disconnect keeps going if the band is not back with Mi Fitness yet.
            scope.launch { connect() }
        }

        override fun onServiceDisconnected() {
            listenerNodeId = null
            _state.update { it.copy(listening = false) }
            diag("Mi Fitness service disconnected")
            if (!wanted) return
            rebindJob?.cancel()
            rebindJob = scope.launch {
                // Fast at first (Mi Fitness restarting), then slowly for as long as the band stays away from it.
                var attempt = 0
                while (wanted && listenerNodeId == null) {
                    delay(if (attempt < REBIND_FAST_ATTEMPTS) REBIND_INTERVAL_MS else REBIND_SLOW_INTERVAL_MS)
                    attempt++
                    if (!wanted || listenerNodeId != null) return@launch
                    if (connect()) {
                        diag("band listener restored after $attempt attempt(s)")
                        return@launch
                    }
                }
            }
        }
    }

    private val listener = OnMessageReceivedListener { _, bytes ->
        // Band link turned off: a listener added by a connect still running then must not act on band commands.
        if (!wanted) return@OnMessageReceivedListener
        val msg = WearProtocol.parse(bytes)
        sendFailures = 0
        _state.update { it.copy(lastHeardAtMs = System.currentTimeMillis()) }
        if (msg == null) {
            diag("band message not understood: ${bytes.decodeToString().take(120)}")
            return@OnMessageReceivedListener
        }
        scope.launch(Dispatchers.Main) { onMessage(msg) }
    }

    /** Treat the band app as open (Pilot just launched it) so updates are pushed before it is heard from. */
    fun markActive() {
        _state.update { it.copy(lastHeardAtMs = System.currentTimeMillis()) }
    }

    /** The band app said it is closing. */
    fun markGone() {
        _state.update { it.copy(lastHeardAtMs = 0L) }
    }

    /** The band app was heard from recently, i.e. it is probably open and worth pushing updates to. */
    fun bandActive(withinMs: Long = BAND_ACTIVE_MS): Boolean =
        System.currentTimeMillis() - _state.value.lastHeardAtMs < withinMs

    fun isMiFitnessInstalled(): Boolean = MI_FITNESS_PACKAGES.any { pkg ->
        runCatching { appContext.packageManager.getPackageInfo(pkg, 0) }.isSuccess
    }

    /**
     * Finds the connected band, checks (or with [requestPermission], asks Mi Fitness for) Pilot's permission and
     * listens for the band app's messages. Safe to call repeatedly; true once messages can flow.
     */
    suspend fun connect(requestPermission: Boolean = false): Boolean = connectMutex.withLock {
        wanted = true
        if (!serviceListenerRegistered) {
            serviceListenerRegistered = runCatching { serviceApi.registerServiceConnectionListener(serviceListener) }
                .onFailure { diag("Mi Fitness connection listener unavailable: ${it.javaClass.simpleName}") }
                .isSuccess
        }
        if (!isMiFitnessInstalled()) {
            _state.update { it.copy(miFitnessInstalled = false, listening = false, error = "未安装小米运动健康") }
            return@withLock false
        }
        _state.update { it.copy(miFitnessInstalled = true) }
        try {
            val node = withTimeout(SDK_TIMEOUT_MS) { nodeApi.connectedNodes.await() }?.firstOrNull()
            if (node == null) {
                nodeId = null
                _state.update { it.copy(nodeName = null, listening = false, error = "手环未连接小米运动健康") }
                return@withLock false
            }
            nodeId = node.id
            _state.update { it.copy(nodeName = node.name, error = null) }
            var permitted = withTimeout(SDK_TIMEOUT_MS) { authApi.checkPermission(node.id, Permission.DEVICE_MANAGER).await() } == true
            if (!permitted && requestPermission) {
                // Mi Fitness shows its own consent screen; the user may take a while to answer.
                val granted = withTimeout(PERMISSION_TIMEOUT_MS) {
                    authApi.requestPermission(node.id, Permission.DEVICE_MANAGER, Permission.NOTIFY).await()
                }
                permitted = granted.orEmpty().any { it.name == Permission.DEVICE_MANAGER.name }
                diag("band permission request -> granted=${granted.orEmpty().map { it.name }}")
            }
            _state.update { it.copy(permitted = permitted) }
            if (!permitted) {
                _state.update { it.copy(listening = false, error = "需要在小米运动健康中授权 Pilot") }
                return@withLock false
            }
            val appInstalled = runCatching {
                withTimeout(SDK_TIMEOUT_MS) { nodeApi.isWearAppInstalled(node.id).await() }
            }.getOrNull()
            _state.update { it.copy(wearAppInstalled = appInstalled) }
            if (listenerNodeId != node.id) {
                listenerNodeId?.let { old -> runCatching { messageApi.removeListener(old) } }
                // After Mi Fitness restarts it has dropped the listener, but the SDK still remembers it and refuses
                // a new one ("IllegalStateException: you have registered"): clear the SDK's record first.
                runCatching { withTimeout(SDK_TIMEOUT_MS) { messageApi.removeListener(node.id).await() } }
                try {
                    withTimeout(SDK_TIMEOUT_MS) { messageApi.addListener(node.id, listener).await() }
                } catch (e: IllegalStateException) {
                    diag("band listener still registered in the SDK; removing and adding again")
                    runCatching { messageApi.removeListener(node.id) }
                    withTimeout(SDK_TIMEOUT_MS) { messageApi.addListener(node.id, listener).await() }
                }
                // stop() ran while this connect waited on Mi Fitness: it found no listener to remove.
                if (!wanted) {
                    runCatching { messageApi.removeListener(node.id) }
                    _state.update { it.copy(listening = false) }
                    return@withLock false
                }
                listenerNodeId = node.id
                diag("band listener added node=${node.name} appInstalled=$appInstalled")
            }
            _state.update { it.copy(listening = true, error = null) }
            true
        } catch (e: kotlinx.coroutines.TimeoutCancellationException) {
            diag("band connect timed out")
            _state.update { it.copy(listening = false, error = "小米运动健康无响应") }
            false
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            diag("band connect failed: ${e.javaClass.simpleName}: ${e.message}")
            listenerNodeId = null
            _state.update { it.copy(listening = false, error = describe(e)) }
            false
        }
    }

    fun send(bytes: ByteArray) {
        val id = nodeId ?: return
        if (listenerNodeId == null) return
        scope.launch {
            runCatching { withTimeout(SDK_TIMEOUT_MS) { messageApi.sendMessage(id, bytes).await() } }
                .onSuccess { sendFailures = 0 }
                .onFailure {
                    // The band app was closed: stop pushing (and logging) until it speaks again.
                    if (++sendFailures == SEND_FAILURES_INACTIVE) {
                        _state.update { s -> s.copy(lastHeardAtMs = 0L) }
                        diag("band send failed ${sendFailures}x (${it.javaClass.simpleName}: ${it.message}); band app treated as closed")
                    } else if (sendFailures < SEND_FAILURES_INACTIVE) {
                        diag("band send failed (${bytes.size} B): ${it.javaClass.simpleName}: ${it.message}")
                    }
                }
        }
    }

    /** Opens the band app on the band (e.g. to test the link without touching the band). */
    suspend fun launchWearApp(): Result<Unit> = runCatching {
        val id = nodeId ?: error("手环未连接")
        withTimeout(SDK_TIMEOUT_MS) { nodeApi.launchWearApp(id, "pages/index").await() }
        Unit
    }

    /** A band notification (shown by the band itself, the band app need not be open). */
    suspend fun notify(title: String, body: String): Result<Unit> = runCatching {
        val id = nodeId ?: error("手环未连接")
        val title40 = WearProtocol.takeWhole(title, 40)
        val body200 = WearProtocol.takeWhole(body, WearProtocol.NOTIFY_BODY_CHARS)
        val status = withTimeout(SDK_TIMEOUT_MS) { notifyApi.sendNotify(id, title40, body200).await() }
        check(status?.isSuccess != false) { "手环通知失败 (${status?.code})" }
    }

    fun stop() {
        wanted = false
        rebindJob?.cancel()
        if (serviceListenerRegistered) {
            runCatching { serviceApi.unregisterServiceConnectionListener(serviceListener) }
            serviceListenerRegistered = false
        }
        listenerNodeId?.let { id -> runCatching { messageApi.removeListener(id) } }
        listenerNodeId = null
        // notify() checks only nodeId: an alert already on its way would still buzz the band.
        nodeId = null
        _state.update { it.copy(listening = false) }
    }

    private fun describe(e: Exception): String = when (e.javaClass.simpleName) {
        "PermissionDeniedException" -> "小米运动健康未授权 Pilot"
        "SignatureVerifyFailedException" -> "手环应用签名与 Pilot 不一致"
        "AppNotInstalledException" -> "手环上未安装 Pilot 应用"
        "DeviceDisconnectedException" -> "手环未连接"
        else -> e.message ?: e.javaClass.simpleName
    }

    private suspend fun <T> Task<T>.await(): T? = suspendCancellableCoroutine { cont ->
        addOnSuccessListener { result -> if (cont.isActive) cont.resume(result) }
        addOnFailureListener { error -> if (cont.isActive) cont.resumeWithException(error) }
    }

    companion object {
        val MI_FITNESS_PACKAGES = listOf("com.mi.health", "com.xiaomi.wearable")
        const val SDK_TIMEOUT_MS = 10_000L
        const val PERMISSION_TIMEOUT_MS = 120_000L
        const val BAND_ACTIVE_MS = 5 * 60_000L
        const val REBIND_INTERVAL_MS = 5_000L
        const val REBIND_FAST_ATTEMPTS = 24
        const val REBIND_SLOW_INTERVAL_MS = 60_000L
        const val SEND_FAILURES_INACTIVE = 3
    }
}
