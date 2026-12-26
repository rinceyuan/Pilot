package io.github.rinceyuan.pilot.network

import io.github.rinceyuan.pilot.data.ConfigCompletionItem
import io.github.rinceyuan.pilot.data.EnvironmentInfo
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

/** JSON-RPC error from the host, keeping the structured `data` payload (AHP `PermissionDeniedErrorData` etc.). */
class AhpRpcException(
    val code: Int,
    val rpcMessage: String,
    val data: JsonElement?
) : IllegalStateException("RPC $code: $rpcMessage") {
    /** `PermissionDenied` (-32009) with a `resourceRequest` that would unlock the operation. */
    fun permissionRequest(): ResourceGrant? {
        if (code != AHP_PERMISSION_DENIED) return null
        val req = (data as? JsonObject)?.get("request") as? JsonObject ?: return null
        val uri = req["uri"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() } ?: return null
        val read = req["read"]?.jsonPrimitive?.booleanOrNull
        val write = req["write"]?.jsonPrimitive?.booleanOrNull ?: false
        return ResourceGrant(uri = uri, read = read ?: !write, write = write)
    }

    companion object {
        const val AHP_PERMISSION_DENIED = -32009
    }
}

data class ResourceGrant(val uri: String, val read: Boolean, val write: Boolean)

/** Asks the host to grant this client access to [grant] (`resourceRequest`); the host may prompt locally. */
suspend fun AhpSessionClient.requestResourceAccess(grant: ResourceGrant) {
    rpcCall(
        "resourceRequest",
        buildJsonObject {
            put("channel", "ahp-root://")
            put("uri", grant.uri)
            if (grant.read) put("read", true)
            if (grant.write) put("write", true)
        },
        timeoutMs = 60_000
    )
}

/**
 * Writes [text] as a UTF-8 file [fileName] in [subdirectory] of [baseDirectory] on the host (the host's default
 * directory when blank), creating the directory. Asks [onGrantRequired] once when the host denies access.
 * Returns the file path on the host.
 */
suspend fun AhpSessionClient.writeHostTextFile(
    token: String,
    env: EnvironmentInfo,
    baseDirectory: String?,
    subdirectory: String,
    fileName: String,
    text: String,
    onGrantRequired: suspend (ResourceGrant) -> Boolean
): String {
    ensureConnected(token, env)
    val base = AhpParser.normalizeRemoteDirectoryPath(baseDirectory?.takeIf { it.isNotBlank() } ?: _state.value.defaultDirectory)
        .orEmpty().trim().trimEnd('\\', '/')
        .let { if (WINDOWS_DRIVE.containsMatchIn(it)) it.replace('/', '\\') else it }
    require(base.isNotEmpty()) { "电脑未提供可写目录" }
    val sep = if (base.contains('\\')) "\\" else "/"
    val dir = base + sep + subdirectory
    val path = dir + sep + fileName
    val bytes = text.toByteArray(Charsets.UTF_8)
    suspend fun write() {
        rpcCall("resourceMkdir", buildJsonObject { put("channel", "ahp-root://"); put("uri", toFileUri(dir)) }, timeoutMs = 15_000)
        // Chunked so a frame stays well below the relay's message size limit.
        var offset = 0
        do {
            val end = minOf(bytes.size, offset + HOST_WRITE_CHUNK_BYTES)
            rpcCall(
                "resourceWrite",
                buildJsonObject {
                    put("channel", "ahp-root://")
                    put("uri", toFileUri(path))
                    put("data", java.util.Base64.getEncoder().encodeToString(bytes.copyOfRange(offset, end)))
                    put("encoding", "base64")
                    put("contentType", "text/plain")
                    if (offset > 0) put("mode", "append")
                },
                timeoutMs = 30_000
            )
            offset = end
        } while (offset < bytes.size)
    }
    try {
        write()
    } catch (e: AhpRpcException) {
        val grant = e.permissionRequest() ?: throw e
        if (!onGrantRequired(grant)) throw e
        requestResourceAccess(grant)
        write()
    }
    return path
}

internal const val HOST_WRITE_CHUNK_BYTES = 192 * 1024
private val WINDOWS_DRIVE = Regex("^[A-Za-z]:")

/** Branch candidates for `createSession` config `checkoutBranch` in [workingDirectory]. */
suspend fun AhpSessionClient.fetchCheckoutBranches(
    token: String,
    env: EnvironmentInfo,
    workingDirectory: String,
    query: String? = null
): List<ConfigCompletionItem> {
    ensureConnected(token, env)
    val res = rpcCall(
        "sessionConfigCompletions",
        buildJsonObject {
            put("channel", "ahp-root://")
            put("provider", "copilot")
            put("workingDirectory", toFileUri(workingDirectory))
            put("config", buildJsonObject {})
            put("property", "checkoutBranch")
            query?.takeIf { it.isNotBlank() }?.let { put("query", it) }
        },
        timeoutMs = 12_000
    )
    return AhpWorkspaceParser.parseConfigCompletions(res)
}

suspend fun AhpSessionClient.addRemoteProject(token: String, env: EnvironmentInfo, path: String) {
    ensureConnected(token, env)
    rpcCall(
        "extensions/addProject",
        buildJsonObject {
            put("channel", "ahp-root://")
            put("path", path)
        },
        timeoutMs = 20_000
    )
}

/** Clones [url] on the host (`extensions/cloneProject`); the host chooses the destination. */
suspend fun AhpSessionClient.cloneRemoteProject(token: String, env: EnvironmentInfo, url: String) {
    ensureConnected(token, env)
    rpcCall(
        "extensions/cloneProject",
        buildJsonObject {
            put("channel", "ahp-root://")
            put("url", url)
        },
        timeoutMs = 300_000
    )
}

suspend fun AhpSessionClient.removeRemoteProject(token: String, env: EnvironmentInfo, id: String) {
    ensureConnected(token, env)
    rpcCall(
        "extensions/removeProject",
        buildJsonObject {
            put("channel", "ahp-root://")
            put("id", id)
        },
        timeoutMs = 20_000
    )
}

internal object AhpWorkspaceParser {
    fun parseConfigCompletions(el: JsonElement?): List<ConfigCompletionItem> =
        ((el as? JsonObject)?.get("items") as? JsonArray).orEmpty().mapNotNull { item ->
            val o = item as? JsonObject ?: return@mapNotNull null
            val value = o["value"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
            ConfigCompletionItem(
                value = value,
                label = o["label"]?.jsonPrimitive?.contentOrNull?.ifBlank { null } ?: value,
                description = o["description"]?.jsonPrimitive?.contentOrNull.orEmpty()
            )
        }
}
