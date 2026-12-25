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
 * Debug-build-only probe for discovering host RPC shapes against the live Copilot CLI host:
 *
 *   adb shell am broadcast -a io.github.rinceyuan.pilot.DEBUG_RPC --es method getSessionUsage \
 *       --es params '{"channel":"$SESSION"}' [--ez notify true]
 *
 * `--es method pilot/dropSocket` cancels the WebSocket locally to simulate a network drop.
 *
 * `--es method pilot/hostRpc --es params '{"envId":"<host env id>","method":"listSessions","params":{...}}'` runs
 * one RPC on a throwaway connection to any online host (not just the attached one).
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

    fun register(context: Context, scope: CoroutineScope, client: AhpSessionClient) {
        if (!BuildConfig.DEBUG) return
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
        val token = main.lastAuthToken ?: error("not signed in to a host yet")
        val env = main.api.listEnvironments(token).firstOrNull { it.id == envId } ?: error("host $envId not found")
        val probe = AhpSessionClient(main.wsHttp, main.api, main.json)
        try {
            probe.ensureConnected(token, env, subscribeRoot = false)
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
