package io.github.rinceyuan.pilot.data

import android.content.Context
import io.github.rinceyuan.pilot.ui.image.ImageStudioSession
import io.github.rinceyuan.pilot.ui.image.ImageStudioTurn
import io.github.rinceyuan.pilot.ui.image.StudioReferenceImage
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File

/**
 * Local disk store for multi-session AI Image Studio threads (supporting multi-image references).
 * Persists metadata in `filesDir/image_studio/sessions.json` and image blobs under `filesDir/image_studio/blobs/`,
 * capped to the latest [MAX_SESSIONS] sessions with automatic orphan-blob cleanup.
 */
class ImageStudioStore(context: Context) {
    private val rootDir = File(context.filesDir, "image_studio")
    private val blobsDir = File(rootDir, "blobs")
    private val indexFile = File(rootDir, "sessions.json")
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    // Saves run on pool threads: they share the tmp file and each sweeps blobs by its own list.
    private val ioLock = Any()
    private var savedVersion = 0L

    @Serializable
    private data class StoredRef(
        val id: String,
        val blob: String,
        val mimeType: String = "image/jpeg",
        val label: String = "参考图"
    )

    @Serializable
    private data class StoredTurn(
        val id: String,
        val prompt: String,
        val styleLabel: String? = null,
        val isEdit: Boolean = false,
        val sizeLabel: String = "1:1 方形",
        val sourceRefs: List<StoredRef> = emptyList(),
        // Backward-compat fields from v1 single-reference schema
        val sourceBlob: String? = null,
        val sourceLabel: String? = null,
        val resultBlob: String? = null,
        val errorMessage: String? = null
    )

    @Serializable
    private data class StoredSession(
        val id: String,
        val title: String,
        val updatedAtMs: Long,
        val turns: List<StoredTurn> = emptyList(),
        val refs: List<StoredRef> = emptyList(),
        // Backward-compat fields from v1 single-reference schema
        val referenceBlob: String? = null,
        val referenceLabel: String? = null
    )

    /** Null when the history exists but could not be read: callers must then not save over it. */
    fun loadAll(): List<ImageStudioSession>? = synchronized(ioLock) { loadAllLocked() }

    private fun loadAllLocked(): List<ImageStudioSession>? = try {
        if (!indexFile.exists()) return emptyList()
        val stored = json.decodeFromString<List<StoredSession>>(indexFile.readText())
        stored.sortedByDescending { it.updatedAtMs }.take(MAX_SESSIONS).map { s ->
            val sessionRefs = s.refs.mapNotNull { r ->
                readBlob(r.blob)?.let { bytes ->
                    StudioReferenceImage(id = r.id, bytes = bytes, mimeType = r.mimeType, label = r.label)
                }
            }.ifEmpty {
                readBlob(s.referenceBlob)?.let { bytes ->
                    listOf(StudioReferenceImage(bytes = bytes, mimeType = detectMime(bytes), label = s.referenceLabel ?: "参考图"))
                }.orEmpty()
            }
            ImageStudioSession(
                id = s.id,
                title = s.title,
                updatedAtMs = s.updatedAtMs,
                turns = s.turns.map { t ->
                    val turnRefs = t.sourceRefs.mapNotNull { r ->
                        readBlob(r.blob)?.let { bytes ->
                            StudioReferenceImage(id = r.id, bytes = bytes, mimeType = r.mimeType, label = r.label)
                        }
                    }.ifEmpty {
                        readBlob(t.sourceBlob)?.let { bytes ->
                            listOf(StudioReferenceImage(bytes = bytes, mimeType = detectMime(bytes), label = t.sourceLabel ?: "参考图"))
                        }.orEmpty()
                    }
                    ImageStudioTurn(
                        id = t.id,
                        prompt = t.prompt,
                        styleLabel = t.styleLabel,
                        isEdit = t.isEdit,
                        sizeLabel = t.sizeLabel,
                        sourceImages = turnRefs,
                        resultBytes = readBlob(t.resultBlob),
                        isLoading = false,
                        errorMessage = t.errorMessage
                    )
                },
                references = sessionRefs
            )
        }
    } catch (e: Throwable) {
        // Includes OutOfMemoryError from reading every blob.
        if (e is VirtualMachineError && e !is OutOfMemoryError) throw e
        null
    }

    /** [version] orders saves requested in sequence; an older one landing later is dropped. */
    fun saveAll(sessions: List<ImageStudioSession>, version: Long) = synchronized(ioLock) {
        if (version < savedVersion) return@synchronized
        savedVersion = version
        runCatching {
            rootDir.mkdirs()
            blobsDir.mkdirs()
            val bounded = sessions
                .filter { it.turns.isNotEmpty() || it.references.isNotEmpty() }
                .sortedByDescending { it.updatedAtMs }
                .take(MAX_SESSIONS)
            val referencedBlobs = HashSet<String>()

            val stored = bounded.map { s ->
                val storedRefs = s.references.mapNotNull { r ->
                    val ext = if (r.mimeType.contains("jpeg", true)) "jpg" else "png"
                    val blob = writeBlob("ref_${r.id}.$ext", r.bytes) ?: return@mapNotNull null
                    referencedBlobs.add(blob)
                    StoredRef(id = r.id, blob = blob, mimeType = r.mimeType, label = r.label)
                }
                StoredSession(
                    id = s.id,
                    title = s.title,
                    updatedAtMs = s.updatedAtMs,
                    turns = s.turns.filterNot { it.isLoading }.map { t ->
                        val turnRefs = t.sourceImages.mapNotNull { r ->
                            val ext = if (r.mimeType.contains("jpeg", true)) "jpg" else "png"
                            val blob = writeBlob("src_${t.id}_${r.id}.$ext", r.bytes) ?: return@mapNotNull null
                            referencedBlobs.add(blob)
                            StoredRef(id = r.id, blob = blob, mimeType = r.mimeType, label = r.label)
                        }
                        val resExt = if (t.resultBytes?.let { detectMime(it) } == "image/jpeg") "jpg" else "png"
                        val resBlob = writeBlob("res_${t.id}.$resExt", t.resultBytes)?.also { referencedBlobs.add(it) }
                        StoredTurn(
                            id = t.id,
                            prompt = t.prompt,
                            styleLabel = t.styleLabel,
                            isEdit = t.isEdit,
                            sizeLabel = t.sizeLabel,
                            sourceRefs = turnRefs,
                            resultBlob = resBlob,
                            errorMessage = t.errorMessage
                        )
                    },
                    refs = storedRefs
                )
            }
            val tmp = File(rootDir, "sessions.json.tmp")
            tmp.writeText(json.encodeToString(stored))
            if (!tmp.renameTo(indexFile)) {
                indexFile.writeText(tmp.readText())
                tmp.delete()
            }
            blobsDir.listFiles()?.forEach { f ->
                if (f.name !in referencedBlobs) f.delete()
            }
        }
    }

    fun clearAll() = synchronized(ioLock) {
        runCatching { rootDir.deleteRecursively() }
    }

    private fun detectMime(bytes: ByteArray): String =
        if (bytes.size >= 2 && bytes[0] == 0xFF.toByte() && bytes[1] == 0xD8.toByte()) "image/jpeg" else "image/png"

    private fun writeBlob(name: String, bytes: ByteArray?): String? {
        if (bytes == null || bytes.isEmpty()) return null
        val file = File(blobsDir, name)
        if (!file.exists() || file.length().toInt() != bytes.size) {
            file.writeBytes(bytes)
        }
        return name
    }

    private fun readBlob(name: String?): ByteArray? {
        if (name.isNullOrBlank()) return null
        val file = File(blobsDir, name)
        // A blob that exists but can't be read (I/O error, OOM) fails the whole load: treated as missing, the next
        // save would drop it from the index and delete the file.
        return if (file.exists()) file.readBytes() else null
    }

    companion object {
        const val MAX_SESSIONS = 20
    }
}
