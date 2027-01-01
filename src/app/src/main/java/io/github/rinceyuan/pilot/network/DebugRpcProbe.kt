package io.github.rinceyuan.pilot.network

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.util.Log
import androidx.core.content.ContextCompat
import io.github.rinceyuan.pilot.BuildConfig
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject

/**
 * Debug/lite-only (BuildConfig.DEV_TOOLS) probe for discovering host RPC shapes against the live Copilot CLI host:
 *
 *   adb shell am broadcast -a io.github.rinceyuan.pilot.DEBUG_RPC --es method getSessionUsage \
 *       --es params '{"channel":"$SESSION"}' [--ez notify true]
 *
 * `--es method pilot/dropSocket` cancels the WebSocket locally to simulate a network drop.
 *
 * `--es method pilot/hostRpc --es params '{"envId":"<host env id>","method":"listSessions","params":{...}}'` runs
 * one RPC on a throwaway connection to any online host (not just the attached one). Instead of `method`/`params`,
 * `"calls":[{"method":..,"params":{..},"notify":true,"waitMs":3000}, ...]` runs a sequence on that connection
 * (e.g. subscribe a session, dispatch an action, wait, read back); `$CLIENT` in their params is that connection's
 * client id (e.g. for `reconnect`), and with `--es out` each call's result is saved as `<index>-<out>`.
 *
 * `--es out name.json` also writes the full result to `<external files>/probe/name.json` (logcat splits
 * and interleaves large results).
 *
 * `$SESSION` / `$CHAT` expand to the current subscription. Results and errors go to logcat tag
 * `PilotProbe` (and therefore to the persistent debug log). Senders must hold `android.permission.DUMP`
 * (granted to the adb shell only), so other apps cannot reach the host through this receiver.
 */
internal object DebugRpcProbe {
    const val ACTION = "io.github.rinceyuan.pilot.DEBUG_RPC"
    private const val TAG = "PilotProbe"
    private val json = Json { ignoreUnknownKeys = true }

    /** Saved sign-in token, for host probes before the main client has connected anywhere. */
    private var savedToken: () -> String? = { null }

    fun register(context: Context, scope: CoroutineScope, client: AhpSessionClient, token: () -> String? = { null }) {
        if (!BuildConfig.DEV_TOOLS) return
        savedToken = token
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(ctx: Context, intent: Intent) {
                val method = intent.getStringExtra("method")?.takeIf { it.isNotBlank() } ?: return
                val raw = intent.getStringExtra("params") ?: "{}"
                val notify = intent.getBooleanExtra("notify", false)
                val timeoutMs = intent.getLongExtra("timeout", 15_000L)
                val outFile = intent.getStringExtra("out")?.takeIf { it.matches(Regex("[A-Za-z0-9._-]+")) }
                    ?.let { java.io.File(ctx.getExternalFilesDir("probe"), it) }
                scope.launch { run(client, method, raw, notify, timeoutMs, outFile) }
            }
        }
        // Only the adb shell (which holds DUMP) may drive the probe; other apps on the device cannot.
        ContextCompat.registerReceiver(
            context,
            receiver,
            IntentFilter(ACTION),
            android.Manifest.permission.DUMP,
            null,
            ContextCompat.RECEIVER_EXPORTED
        )
        Log.i(TAG, "debug RPC probe registered")
    }

    private suspend fun run(
        client: AhpSessionClient,
        method: String,
        raw: String,
        notify: Boolean,
        timeoutMs: Long,
        outFile: java.io.File?
    ) {
        if (method == "pilot/hostRpc") {
            runCatching { hostRpc(client, raw, timeoutMs, outFile) }
                .onFailure { Log.w(TAG, "<< hostRpc failed: ${it.javaClass.simpleName}: ${it.message}") }
            return
        }
        if (method == "pilot/dropSocket") {
            // Simulates a network drop (socket failure) to exercise the reconnect paths.
            Log.i(TAG, "<< $method cancelled=${client.webSocket?.let { it.cancel(); true } ?: false}")
            return
        }
        // An unresolved placeholder used to go out as "ahp-session:/" and made the host try to resume "".
        if (("\$SESSION" in raw && client.currentSessionUri == null) || ("\$CHAT" in raw && client.currentChatUri == null)) {
            Log.w(TAG, "$method needs \$SESSION/\$CHAT but no session is attached; not sent")
            return
        }
        val expanded = raw
            .replace("\$SESSION", client.currentSessionUri.orEmpty())
            .replace("\$CHAT", client.currentChatUri.orEmpty())
        val params = runCatching { json.parseToJsonElement(expanded).jsonObject }.getOrElse {
            Log.w(TAG, "bad params JSON for $method: ${it.message} :: $expanded")
            return
        }
        Log.i(TAG, ">> $method ${params.toString().take(800)}")
        if (notify) {
            Log.i(TAG, "<< $method notify sent=${client.rpcNotify(method, params)}")
            return
        }
        val result = runCatching { client.rpcCall(method, params, timeoutMs = timeoutMs) }
        result.onSuccess { res ->
            val body = res.toString()
            outFile?.let { f ->
                runCatching { f.parentFile?.mkdirs(); f.writeText(body) }
                    .onSuccess { Log.i(TAG, "<< $method saved ${body.length} chars to ${f.absolutePath}") }
                    .onFailure { Log.w(TAG, "<< $method save failed: ${it.message}") }
            }
            logChunked("<< $method OK ", body)
        }
            .onFailure { Log.w(TAG, "<< $method ERROR ${it.javaClass.simpleName}: ${it.message}") }
    }

    private suspend fun hostRpc(main: AhpSessionClient, raw: String, timeoutMs: Long, outFile: java.io.File?) {
        val req = json.parseToJsonElement(raw).jsonObject
        val envId = req["envId"]?.let { (it as? kotlinx.serialization.json.JsonPrimitive)?.content } ?: error("envId missing")
        val rpcMethod = req["method"]?.let { (it as? kotlinx.serialization.json.JsonPrimitive)?.content } ?: "listSessions"
        val rpcParams = (req["params"] as? kotlinx.serialization.json.JsonObject)
            ?: kotlinx.serialization.json.buildJsonObject { put("channel", kotlinx.serialization.json.JsonPrimitive("ahp-root://")) }
        val token = main.lastAuthToken ?: savedToken() ?: error("not signed in")
        val env = main.api.listEnvironments(token).firstOrNull { it.id == envId } ?: error("host $envId not found")
        val probe = AhpSessionClient(main.wsHttp, main.api, main.json)
        try {
            val reconnectAs = req["reconnectAs"] as? kotlinx.serialization.json.JsonObject
            if (reconnectAs != null) {
                // Resume an earlier client's identity (AWPS reconnect + AHP reconnect + re-authenticate), as the
                // main client's fast reconnect does: `{"clientId":..,"seq":..,"subscriptions":[..]}`.
                val prevId = (reconnectAs["clientId"] as kotlinx.serialization.json.JsonPrimitive).content
                val seq = (reconnectAs["seq"] as? kotlinx.serialization.json.JsonPrimitive)?.content?.toLongOrNull() ?: 0L
                val conn = probe.api.reconnectEnvironment(token, env.id, prevId)
                probe.openSocketAndJoinGroups(conn)
                val result = probe.rpcCall(
                    "reconnect",
                    kotlinx.serialization.json.buildJsonObject {
                        put("channel", kotlinx.serialization.json.JsonPrimitive("ahp-root://"))
                        put("clientId", kotlinx.serialization.json.JsonPrimitive(conn.clientId))
                        put("lastSeenServerSeq", kotlinx.serialization.json.JsonPrimitive(seq))
                        put("subscriptions", reconnectAs["subscriptions"] ?: kotlinx.serialization.json.JsonArray(emptyList()))
                    },
                    timeoutMs = timeoutMs
                ).jsonObject
                Log.i(TAG, "<< reconnectAs $prevId -> ${conn.clientId} type=${result["type"]} keys=${result.keys}")
                val challenge = ((result["_meta"] as? kotlinx.serialization.json.JsonObject)?.get("copilot.authChallenge")
                    as? kotlinx.serialization.json.JsonObject)?.get("challenge")
                    ?.let { (it as? kotlinx.serialization.json.JsonPrimitive)?.content }
                val key = env.findAuthHpkeKey()
                if (challenge != null && key != null) {
                    val sealed = io.github.rinceyuan.pilot.crypto.HpkeSealer.sealAuthToken(
                        keyId = key.keyId, publicKeyBase64Url = key.publicKey, challenge = challenge, oauthToken = token
                    )
                    probe.rpcCall(
                        "authenticate",
                        kotlinx.serialization.json.buildJsonObject {
                            put("channel", kotlinx.serialization.json.JsonPrimitive("ahp-root://"))
                            put("resource", kotlinx.serialization.json.JsonPrimitive("https://api.github.com"))
                            put("token", kotlinx.serialization.json.JsonPrimitive(sealed))
                        },
                        timeoutMs = timeoutMs
                    )
                    Log.i(TAG, "<< reconnectAs re-authenticated")
                } else {
                    Log.w(TAG, "<< reconnectAs: no auth challenge in reconnect result")
                }
            } else {
                probe.ensureConnected(token, env, subscribeRoot = false)
            }
            val calls = (req["calls"] as? kotlinx.serialization.json.JsonArray)?.mapNotNull { it as? kotlinx.serialization.json.JsonObject }
            if (calls != null) {
                calls.forEachIndexed { i, call ->
                    val m = (call["method"] as? kotlinx.serialization.json.JsonPrimitive)?.content ?: return@forEachIndexed
                    // `$CLIENT` is this probe connection's client id (what `reconnect` needs).
                    val p = ((call["params"] as? kotlinx.serialization.json.JsonObject) ?: kotlinx.serialization.json.JsonObject(emptyMap()))
                        .toString().replace("\$CLIENT", probe.lastReconnectClientId.orEmpty())
                        .let { json.parseToJsonElement(it).jsonObject }
                    Log.i(TAG, ">> hostRpc[$i] $m $p")
                    if ((call["notify"] as? kotlinx.serialization.json.JsonPrimitive)?.content == "true") {
                        Log.i(TAG, "<< hostRpc[$i] $m notify sent=${probe.rpcNotify(m, p)}")
                    } else {
                        runCatching { probe.rpcCall(m, p, timeoutMs = timeoutMs).toString() }
                            .onSuccess { body ->
                                outFile?.let { f -> runCatching { f.parentFile?.mkdirs(); java.io.File(f.parentFile, "$i-${f.name}").writeText(body) } }
                                logChunked("<< hostRpc[$i] $m OK ", body)
                            }
                            .onFailure { Log.w(TAG, "<< hostRpc[$i] $m ERROR ${it.message}") }
                    }
                    (call["waitMs"] as? kotlinx.serialization.json.JsonPrimitive)?.content?.toLongOrNull()
                        ?.let { kotlinx.coroutines.delay(it) }
                }
                return
            }
            Log.i(TAG, ">> hostRpc ${env.shortHostName} $rpcMethod $rpcParams")
            val body = probe.rpcCall(rpcMethod, rpcParams, timeoutMs = timeoutMs).toString()
            outFile?.let { f -> runCatching { f.parentFile?.mkdirs(); f.writeText(body) } }
            logChunked("<< hostRpc $rpcMethod OK ", body)
        } finally {
            runCatching { probe.disconnect() }
        }
    }

    private fun logChunked(prefix: String, body: String) {
        val chunk = 3_000
        val parts = (body.length + chunk - 1) / chunk
        for (i in 0 until parts.coerceAtLeast(1)) {
            Log.i(TAG, "$prefix[${i + 1}/$parts] ${body.substring(i * chunk, minOf(body.length, (i + 1) * chunk))}")
        }
    }
}
