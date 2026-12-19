package com.aisync.modules

import android.Manifest
import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.media.ThumbnailUtils
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.util.Size
import androidx.core.content.ContextCompat
import com.aisync.crypto.AiSyncCrypto
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap

data class GalleryTransferState(
    val transferId: String,
    val direction: String, // "download" (Android->PC) | "upload" (PC->Android)
    val fileName: String,
    val transferredBytes: Long,
    val totalBytes: Long
) {
    val percent: Int
        get() = if (totalBytes > 0) ((transferredBytes * 100L) / totalBytes).toInt().coerceIn(0, 100) else 0
}

private data class MediaItemMeta(
    val id: String,
    val uri: Uri,
    val name: String,
    val mime: String,
    val sizeBytes: Long,
    val dateAddedMs: Long,
    val width: Int,
    val height: Int,
    val durationMs: Long?,
    val isVideo: Boolean
)

private class IncomingUpload(
    val transferId: String,
    val name: String,
    val mime: String,
    val expectedSize: Long,
    val expectedSha256: String,
    val tempFile: File,
    val outStream: FileOutputStream,
    val digest: MessageDigest = MessageDigest.getInstance("SHA-256"),
    var nextSeq: Long = 0L,
    var receivedBytes: Long = 0L
)

class GalleryModule(
    private val context: Context,
    private val scope: CoroutineScope,
    private val sendEvent: (JSONObject) -> Unit,
    private val onTransferState: (GalleryTransferState?) -> Unit,
    private val onReceivedNotice: (String) -> Unit
) : SyncModule {

    override val id: String = "gallery"
    override val name: String = "Galeria & Arquivos"
    override val channelId: Byte? = null
    override val isImplemented: Boolean = true

    private val activeDownloads = ConcurrentHashMap<String, Job>()
    private val cancelledIds = ConcurrentHashMap.newKeySet<String>()
    private val incomingUploads = ConcurrentHashMap<String, IncomingUpload>()
    private val uploadLock = Any()

    override fun onControlMessage(cmd: String, payload: JSONObject) {
        when (cmd) {
            "list" -> {
                val offset = payload.optInt("offset", 0).coerceAtLeast(0)
                val limit = payload.optInt("limit", 40).coerceIn(1, 100)
                val kind = payload.optString("kind", "all")
                scope.launch(Dispatchers.IO) {
                    handleList(offset, limit, kind)
                }
            }
            "download" -> {
                val mediaId = payload.optString("id", "")
                val transferId = payload.optString("transfer_id", "")
                if (mediaId.isBlank() || transferId.isBlank()) {
                    emitError(transferId.ifBlank { null }, "Parâmetros inválidos para download.")
                    return
                }
                cancelledIds.remove(transferId)
                val job = scope.launch(Dispatchers.IO) {
                    handleDownload(mediaId, transferId)
                }
                activeDownloads[transferId] = job
            }
            "upload_start" -> {
                scope.launch(Dispatchers.IO) {
                    handleUploadStart(payload)
                }
            }
            "gallery_chunk", "chunk" -> {
                handleUploadChunk(payload)
            }
            "gallery_done", "done" -> {
                scope.launch(Dispatchers.IO) {
                    handleUploadDone(payload)
                }
            }
            "cancel" -> {
                val transferId = payload.optString("transfer_id", "")
                if (transferId.isNotBlank()) {
                    handleCancel(transferId)
                }
            }
        }
    }

    override fun stop() {
        for ((_, job) in activeDownloads) {
            job.cancel()
        }
        activeDownloads.clear()
        cancelledIds.clear()
        synchronized(uploadLock) {
            for ((_, up) in incomingUploads) {
                try {
                    up.outStream.close()
                } catch (_: Exception) {
                }
                up.tempFile.delete()
            }
            incomingUploads.clear()
        }
        onTransferState(null)
    }

    private fun handleList(offset: Int, limit: Int, kind: String) {
        if (!hasAnyGalleryPermission(context)) {
            emitError(
                null,
                "Permissão de acesso à galeria negada no celular. Toque em 'Permitir acesso à galeria' no app Android."
            )
            return
        }

        try {
            val allItems = mutableListOf<MediaItemMeta>()
            val wantImages = kind == "image" || kind == "all"
            val wantVideos = kind == "video" || kind == "all"

            if (wantImages && hasImagePermission(context)) {
                allItems.addAll(queryImages())
            }
            if (wantVideos && hasVideoPermission(context)) {
                allItems.addAll(queryVideos())
            }

            allItems.sortByDescending { it.dateAddedMs }
            val total = allItems.size
            val page = if (offset >= total) {
                emptyList()
            } else {
                allItems.subList(offset, (offset + limit).coerceAtMost(total))
            }

            val itemsJson = JSONArray()
            for (item in page) {
                val thumbB64 = loadThumbnailBase64(item)
                itemsJson.put(
                    JSONObject().apply {
                        put("id", item.id)
                        put("name", item.name)
                        put("mime", item.mime)
                        put("size_bytes", item.sizeBytes)
                        put("date_added_ms", item.dateAddedMs)
                        put("width", item.width)
                        put("height", item.height)
                        if (item.durationMs != null) {
                            put("duration_ms", item.durationMs)
                        } else {
                            put("duration_ms", JSONObject.NULL)
                        }
                        if (thumbB64 != null) {
                            put("thumb_b64", thumbB64)
                        } else {
                            put("thumb_b64", JSONObject.NULL)
                        }
                    }
                )
            }

            sendEvent(
                JSONObject().apply {
                    put("type", "module_event")
                    put("module", "gallery")
                    put("event", "gallery_list")
                    put("items", itemsJson)
                    put("total", total)
                    put("offset", offset)
                    put("limit", limit)
                }
            )
        } catch (e: Exception) {
            emitError(null, "Erro ao listar galeria no celular: ${e.message ?: "falha desconhecida"}")
        }
    }

    private fun queryImages(): List<MediaItemMeta> {
        val out = mutableListOf<MediaItemMeta>()
        val projection = arrayOf(
            MediaStore.Images.Media._ID,
            MediaStore.Images.Media.DISPLAY_NAME,
            MediaStore.Images.Media.MIME_TYPE,
            MediaStore.Images.Media.SIZE,
            MediaStore.Images.Media.DATE_ADDED,
            MediaStore.Images.Media.WIDTH,
            MediaStore.Images.Media.HEIGHT
        )
        context.contentResolver.query(
            MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
            projection,
            null,
            null,
            "${MediaStore.Images.Media.DATE_ADDED} DESC"
        )?.use { cursor ->
            val idCol = cursor.getColumnIndexOrThrow(MediaStore.Images.Media._ID)
            val nameCol = cursor.getColumnIndexOrThrow(MediaStore.Images.Media.DISPLAY_NAME)
            val mimeCol = cursor.getColumnIndexOrThrow(MediaStore.Images.Media.MIME_TYPE)
            val sizeCol = cursor.getColumnIndexOrThrow(MediaStore.Images.Media.SIZE)
            val dateCol = cursor.getColumnIndexOrThrow(MediaStore.Images.Media.DATE_ADDED)
            val wCol = cursor.getColumnIndexOrThrow(MediaStore.Images.Media.WIDTH)
            val hCol = cursor.getColumnIndexOrThrow(MediaStore.Images.Media.HEIGHT)

            while (cursor.moveToNext()) {
                val rawId = cursor.getLong(idCol)
                val uri = ContentUris.withAppendedId(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, rawId)
                out.add(
                    MediaItemMeta(
                        id = "image:$rawId",
                        uri = uri,
                        name = cursor.getString(nameCol) ?: "imagem_$rawId.jpg",
                        mime = cursor.getString(mimeCol) ?: "image/jpeg",
                        sizeBytes = cursor.getLong(sizeCol).coerceAtLeast(0L),
                        dateAddedMs = cursor.getLong(dateCol) * 1000L,
                        width = cursor.getInt(wCol),
                        height = cursor.getInt(hCol),
                        durationMs = null,
                        isVideo = false
                    )
                )
            }
        }
        return out
    }

    private fun queryVideos(): List<MediaItemMeta> {
        val out = mutableListOf<MediaItemMeta>()
        val projection = arrayOf(
            MediaStore.Video.Media._ID,
            MediaStore.Video.Media.DISPLAY_NAME,
            MediaStore.Video.Media.MIME_TYPE,
            MediaStore.Video.Media.SIZE,
            MediaStore.Video.Media.DATE_ADDED,
            MediaStore.Video.Media.WIDTH,
            MediaStore.Video.Media.HEIGHT,
            MediaStore.Video.Media.DURATION
        )
        context.contentResolver.query(
            MediaStore.Video.Media.EXTERNAL_CONTENT_URI,
            projection,
            null,
            null,
            "${MediaStore.Video.Media.DATE_ADDED} DESC"
        )?.use { cursor ->
            val idCol = cursor.getColumnIndexOrThrow(MediaStore.Video.Media._ID)
            val nameCol = cursor.getColumnIndexOrThrow(MediaStore.Video.Media.DISPLAY_NAME)
            val mimeCol = cursor.getColumnIndexOrThrow(MediaStore.Video.Media.MIME_TYPE)
            val sizeCol = cursor.getColumnIndexOrThrow(MediaStore.Video.Media.SIZE)
            val dateCol = cursor.getColumnIndexOrThrow(MediaStore.Video.Media.DATE_ADDED)
            val wCol = cursor.getColumnIndexOrThrow(MediaStore.Video.Media.WIDTH)
            val hCol = cursor.getColumnIndexOrThrow(MediaStore.Video.Media.HEIGHT)
            val durCol = cursor.getColumnIndexOrThrow(MediaStore.Video.Media.DURATION)

            while (cursor.moveToNext()) {
                val rawId = cursor.getLong(idCol)
                val uri = ContentUris.withAppendedId(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, rawId)
                out.add(
                    MediaItemMeta(
                        id = "video:$rawId",
                        uri = uri,
                        name = cursor.getString(nameCol) ?: "video_$rawId.mp4",
                        mime = cursor.getString(mimeCol) ?: "video/mp4",
                        sizeBytes = cursor.getLong(sizeCol).coerceAtLeast(0L),
                        dateAddedMs = cursor.getLong(dateCol) * 1000L,
                        width = cursor.getInt(wCol),
                        height = cursor.getInt(hCol),
                        durationMs = cursor.getLong(durCol).coerceAtLeast(0L),
                        isVideo = true
                    )
                )
            }
        }
        return out
    }

    private fun loadThumbnailBase64(item: MediaItemMeta): String? {
        return try {
            val rawBmp: Bitmap? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                context.contentResolver.loadThumbnail(item.uri, Size(256, 256), null)
            } else {
                val rawId = item.id.substringAfter(':').toLongOrNull() ?: return null
                @Suppress("DEPRECATION")
                if (item.isVideo) {
                    MediaStore.Video.Thumbnails.getThumbnail(
                        context.contentResolver,
                        rawId,
                        MediaStore.Video.Thumbnails.MINI_KIND,
                        null
                    )
                } else {
                    MediaStore.Images.Thumbnails.getThumbnail(
                        context.contentResolver,
                        rawId,
                        MediaStore.Images.Thumbnails.MINI_KIND,
                        null
                    )
                }
            }
            if (rawBmp == null) return null

            val maxDim = 256
            val bmp = if (rawBmp.width > maxDim || rawBmp.height > maxDim) {
                val scale = maxDim.toFloat() / maxOf(rawBmp.width, rawBmp.height).toFloat()
                val w = (rawBmp.width * scale).toInt().coerceAtLeast(1)
                val h = (rawBmp.height * scale).toInt().coerceAtLeast(1)
                ThumbnailUtils.extractThumbnail(rawBmp, w, h)
            } else {
                rawBmp
            }

            val baos = ByteArrayOutputStream()
            bmp.compress(Bitmap.CompressFormat.JPEG, 70, baos)
            if (bmp !== rawBmp) bmp.recycle()
            rawBmp.recycle()
            AiSyncCrypto.b64Encode(baos.toByteArray())
        } catch (_: Exception) {
            null
        }
    }

    private fun resolveMediaUriAndMeta(mediaId: String): Triple<Uri, String, Long>? {
        val parts = mediaId.split(':', limit = 2)
        if (parts.size != 2) return null
        val kind = parts[0]
        val rawId = parts[1].toLongOrNull() ?: return null
        val baseUri = when (kind) {
            "image" -> MediaStore.Images.Media.EXTERNAL_CONTENT_URI
            "video" -> MediaStore.Video.Media.EXTERNAL_CONTENT_URI
            else -> return null
        }
        val uri = ContentUris.withAppendedId(baseUri, rawId)
        var name = "arquivo_$rawId"
        var size = 0L
        val proj = arrayOf(MediaStore.MediaColumns.DISPLAY_NAME, MediaStore.MediaColumns.SIZE)
        context.contentResolver.query(uri, proj, null, null, null)?.use { c ->
            if (c.moveToFirst()) {
                name = c.getString(0) ?: name
                size = c.getLong(1).coerceAtLeast(0L)
            }
        }
        return Triple(uri, name, size)
    }

    private fun handleDownload(mediaId: String, transferId: String) {
        try {
            if (!hasAnyGalleryPermission(context)) {
                emitError(transferId, "Permissão de acesso à galeria negada no celular.")
                return
            }

            val resolved = resolveMediaUriAndMeta(mediaId)
            if (resolved == null) {
                emitError(transferId, "Item de mídia não encontrado no celular.")
                return
            }
            val (uri, fileName, expectedSize) = resolved

            val stream = context.contentResolver.openInputStream(uri)
            if (stream == null) {
                emitError(transferId, "Não foi possível abrir o arquivo selecionado no celular.")
                return
            }

            stream.use { input ->
                val digest = MessageDigest.getInstance("SHA-256")
                val buf = ByteArray(CHUNK_SIZE)
                var seq = 0L
                var totalSent = 0L

                while (true) {
                    if (cancelledIds.contains(transferId)) {
                        emitError(transferId, "Transferência cancelada.")
                        return
                    }
                    val read = input.read(buf)
                    if (read <= 0) break

                    digest.update(buf, 0, read)
                    totalSent += read
                    val slice = if (read == buf.size) buf else buf.copyOf(read)
                    val eof = expectedSize > 0 && totalSent >= expectedSize

                    sendEvent(
                        JSONObject().apply {
                            put("type", "module_event")
                            put("module", "gallery")
                            put("event", "gallery_chunk")
                            put("transfer_id", transferId)
                            put("seq", seq++)
                            put("data_b64", AiSyncCrypto.b64Encode(slice))
                            put("eof", eof)
                        }
                    )

                    onTransferState(
                        GalleryTransferState(
                            transferId = transferId,
                            direction = "download",
                            fileName = fileName,
                            transferredBytes = totalSent,
                            totalBytes = expectedSize.coerceAtLeast(totalSent)
                        )
                    )
                }

                if (cancelledIds.contains(transferId)) {
                    emitError(transferId, "Transferência cancelada.")
                    return
                }

                val shaHex = digest.digest().joinToString("") { "%02x".format(it) }
                sendEvent(
                    JSONObject().apply {
                        put("type", "module_event")
                        put("module", "gallery")
                        put("event", "gallery_done")
                        put("transfer_id", transferId)
                        put("sha256_hex", shaHex)
                        put("size_bytes", totalSent)
                    }
                )
            }
        } catch (e: Exception) {
            if (!cancelledIds.contains(transferId)) {
                emitError(transferId, "Erro ao enviar arquivo para o PC: ${e.message ?: "falha de leitura"}")
            }
        } finally {
            activeDownloads.remove(transferId)
            cancelledIds.remove(transferId)
            onTransferState(null)
        }
    }

    private fun handleUploadStart(payload: JSONObject) {
        val transferId = payload.optString("transfer_id", "")
        val rawName = payload.optString("name", "")
        val mime = payload.optString("mime", "application/octet-stream").ifBlank { "application/octet-stream" }
        val sizeBytes = payload.optLong("size_bytes", 0L).coerceAtLeast(0L)
        val sha256Hex = payload.optString("sha256_hex", "").lowercase()

        if (transferId.isBlank() || rawName.isBlank() || sha256Hex.length != 64) {
            emitError(transferId.ifBlank { null }, "Metadados inválidos para envio de arquivo.")
            return
        }

        val safeName = sanitizeFileName(rawName)
        try {
            val cacheDir = File(context.cacheDir, "aisync_uploads").apply { mkdirs() }
            val tempFile = File(cacheDir, "$transferId.part")
            val outStream = FileOutputStream(tempFile)
            val incoming = IncomingUpload(
                transferId = transferId,
                name = safeName,
                mime = mime,
                expectedSize = sizeBytes,
                expectedSha256 = sha256Hex,
                tempFile = tempFile,
                outStream = outStream
            )
            synchronized(uploadLock) {
                incomingUploads.remove(transferId)?.let { old ->
                    try {
                        old.outStream.close()
                    } catch (_: Exception) {
                    }
                    old.tempFile.delete()
                }
                incomingUploads[transferId] = incoming
            }

            onTransferState(
                GalleryTransferState(
                    transferId = transferId,
                    direction = "upload",
                    fileName = safeName,
                    transferredBytes = 0L,
                    totalBytes = sizeBytes
                )
            )

            sendEvent(
                JSONObject().apply {
                    put("type", "module_event")
                    put("module", "gallery")
                    put("event", "gallery_upload_ready")
                    put("transfer_id", transferId)
                }
            )
        } catch (e: Exception) {
            emitError(transferId, "Não foi possível preparar o recebimento no celular: ${e.message}")
        }
    }

    private fun handleUploadChunk(payload: JSONObject) {
        val transferId = payload.optString("transfer_id", "")
        val seq = payload.optLong("seq", -1L)
        val dataB64 = payload.optString("data_b64", "")
        if (transferId.isBlank() || seq < 0L) return

        synchronized(uploadLock) {
            val up = incomingUploads[transferId] ?: return
            if (seq < up.nextSeq) {
                // Ignore duplicate chunk safely
                return
            }
            if (seq > up.nextSeq) {
                abortIncomingUploadLocked(transferId, "Pacote fora de ordem durante o recebimento do arquivo.")
                return
            }
            try {
                val bytes = if (dataB64.isEmpty()) ByteArray(0) else AiSyncCrypto.b64Decode(dataB64)
                if (bytes.isNotEmpty()) {
                    up.outStream.write(bytes)
                    up.digest.update(bytes)
                    up.receivedBytes += bytes.size
                }
                up.nextSeq++
                onTransferState(
                    GalleryTransferState(
                        transferId = transferId,
                        direction = "upload",
                        fileName = up.name,
                        transferredBytes = up.receivedBytes,
                        totalBytes = up.expectedSize.coerceAtLeast(up.receivedBytes)
                    )
                )
            } catch (e: Exception) {
                abortIncomingUploadLocked(transferId, "Erro ao gravar arquivo no celular: ${e.message}")
            }
        }
    }

    private fun handleUploadDone(payload: JSONObject) {
        val transferId = payload.optString("transfer_id", "")
        val up: IncomingUpload = synchronized(uploadLock) {
            incomingUploads.remove(transferId)
        } ?: return

        try {
            up.outStream.flush()
            up.outStream.close()

            val actualSha = up.digest.digest().joinToString("") { "%02x".format(it) }
            if (!actualSha.equals(up.expectedSha256, ignoreCase = true)) {
                up.tempFile.delete()
                onTransferState(null)
                emitError(transferId, "Integridade do arquivo falhou (SHA-256 divergente).")
                return
            }

            val (savedUri, finalName) = publishReceivedFile(up.tempFile, up.name, up.mime)
            up.tempFile.delete()
            onTransferState(null)
            onReceivedNotice(finalName)

            sendEvent(
                JSONObject().apply {
                    put("type", "module_event")
                    put("module", "gallery")
                    put("event", "gallery_upload_done")
                    put("transfer_id", transferId)
                    put("saved_uri", savedUri)
                    put("name", finalName)
                }
            )
        } catch (e: Exception) {
            up.tempFile.delete()
            onTransferState(null)
            emitError(transferId, "Erro ao salvar arquivo recebido: ${e.message ?: "falha de gravação"}")
        }
    }

    private fun handleCancel(transferId: String) {
        cancelledIds.add(transferId)
        activeDownloads.remove(transferId)?.cancel()
        var abortedUpload = false
        synchronized(uploadLock) {
            if (incomingUploads.containsKey(transferId)) {
                abortIncomingUploadLocked(transferId, "Transferência cancelada.")
                abortedUpload = true
            }
        }
        onTransferState(null)
        if (!abortedUpload) {
            emitError(transferId, "Transferência cancelada.")
        }
    }

    private fun abortIncomingUploadLocked(transferId: String, reason: String) {
        val up = incomingUploads.remove(transferId) ?: return
        try {
            up.outStream.close()
        } catch (_: Exception) {
        }
        up.tempFile.delete()
        onTransferState(null)
        emitError(transferId, reason)
    }

    private fun publishReceivedFile(tempFile: File, desiredName: String, mime: String): Pair<String, String> {
        val isImage = mime.startsWith("image/", ignoreCase = true)
        val isVideo = mime.startsWith("video/", ignoreCase = true)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val (collection, relativePath) = when {
                isImage -> MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY) to
                    "${Environment.DIRECTORY_PICTURES}/AI Sync"
                isVideo -> MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY) to
                    "${Environment.DIRECTORY_MOVIES}/AI Sync"
                else -> MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY) to
                    "${Environment.DIRECTORY_DOWNLOADS}/AI Sync"
            }

            val finalName = resolveUniqueMediaStoreName(collection, relativePath, desiredName)
            val values = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, finalName)
                put(MediaStore.MediaColumns.MIME_TYPE, mime)
                put(MediaStore.MediaColumns.RELATIVE_PATH, relativePath)
                put(MediaStore.MediaColumns.IS_PENDING, 1)
            }

            val uri = context.contentResolver.insert(collection, values)
                ?: throw IllegalStateException("MediaStore recusou criar o arquivo.")

            try {
                context.contentResolver.openOutputStream(uri)?.use { out ->
                    FileInputStream(tempFile).use { input ->
                        input.copyTo(out, bufferSize = 64 * 1024)
                    }
                } ?: throw IllegalStateException("Não foi possível abrir o destino no MediaStore.")

                val doneValues = ContentValues().apply {
                    put(MediaStore.MediaColumns.IS_PENDING, 0)
                }
                context.contentResolver.update(uri, doneValues, null, null)
                return uri.toString() to finalName
            } catch (e: Exception) {
                try {
                    context.contentResolver.delete(uri, null, null)
                } catch (_: Exception) {
                }
                throw e
            }
        } else {
            // API 26-28 fallback: app-scoped Downloads/AI Sync folder
            val baseDir = context.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS) ?: context.filesDir
            val destDir = File(baseDir, "AI Sync").apply { mkdirs() }
            val destFile = resolveUniqueLocalFile(destDir, desiredName)
            FileInputStream(tempFile).use { input ->
                FileOutputStream(destFile).use { output ->
                    input.copyTo(output, bufferSize = 64 * 1024)
                }
            }
            return Uri.fromFile(destFile).toString() to destFile.name
        }
    }

    private fun resolveUniqueMediaStoreName(collection: Uri, relativePath: String, desired: String): String {
        val relWithSlash = if (relativePath.endsWith("/")) relativePath else "$relativePath/"
        val existing = HashSet<String>()
        val proj = arrayOf(MediaStore.MediaColumns.DISPLAY_NAME)
        val sel = "${MediaStore.MediaColumns.RELATIVE_PATH} = ? OR ${MediaStore.MediaColumns.RELATIVE_PATH} = ?"
        val args = arrayOf(relativePath, relWithSlash)
        try {
            context.contentResolver.query(collection, proj, sel, args, null)?.use { c ->
                while (c.moveToNext()) {
                    c.getString(0)?.let { existing.add(it.lowercase()) }
                }
            }
        } catch (_: Exception) {
        }

        if (!existing.contains(desired.lowercase())) return desired
        val (stem, ext) = splitStemAndExt(desired)
        var idx = 1
        while (idx < 10_000) {
            val candidate = if (ext.isEmpty()) "$stem ($idx)" else "$stem ($idx).$ext"
            if (!existing.contains(candidate.lowercase())) return candidate
            idx++
        }
        return "${stem}_${System.currentTimeMillis()}${if (ext.isEmpty()) "" else ".$ext"}"
    }

    private fun resolveUniqueLocalFile(dir: File, desired: String): File {
        var f = File(dir, desired)
        if (!f.exists()) return f
        val (stem, ext) = splitStemAndExt(desired)
        var idx = 1
        while (idx < 10_000) {
            val candidate = if (ext.isEmpty()) "$stem ($idx)" else "$stem ($idx).$ext"
            f = File(dir, candidate)
            if (!f.exists()) return f
            idx++
        }
        return File(dir, "${stem}_${System.currentTimeMillis()}${if (ext.isEmpty()) "" else ".$ext"}")
    }

    private fun splitStemAndExt(name: String): Pair<String, String> {
        val dot = name.lastIndexOf('.')
        return if (dot > 0 && dot < name.length - 1) {
            name.substring(0, dot) to name.substring(dot + 1)
        } else {
            name to ""
        }
    }

    private fun sanitizeFileName(raw: String): String {
        val base = raw.replace('\\', '/').substringAfterLast('/')
        val cleaned = base.replace(Regex("[<>:\"/\\\\|?*\\x00-\\x1F]"), "_").trim().trim('.')
        return cleaned.ifBlank { "arquivo_recebido" }
    }

    private fun emitError(transferId: String?, message: String) {
        sendEvent(
            JSONObject().apply {
                put("type", "module_event")
                put("module", "gallery")
                put("event", "gallery_error")
                if (transferId != null) {
                    put("transfer_id", transferId)
                } else {
                    put("transfer_id", JSONObject.NULL)
                }
                put("message", message)
            }
        )
    }

    companion object {
        const val CHUNK_SIZE = 256 * 1024

        fun hasImagePermission(context: Context): Boolean {
            return when {
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE -> {
                    ContextCompat.checkSelfPermission(context, Manifest.permission.READ_MEDIA_IMAGES) == PackageManager.PERMISSION_GRANTED ||
                        ContextCompat.checkSelfPermission(context, Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED) == PackageManager.PERMISSION_GRANTED
                }
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU -> {
                    ContextCompat.checkSelfPermission(context, Manifest.permission.READ_MEDIA_IMAGES) == PackageManager.PERMISSION_GRANTED
                }
                else -> {
                    ContextCompat.checkSelfPermission(context, Manifest.permission.READ_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED
                }
            }
        }

        fun hasVideoPermission(context: Context): Boolean {
            return when {
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE -> {
                    ContextCompat.checkSelfPermission(context, Manifest.permission.READ_MEDIA_VIDEO) == PackageManager.PERMISSION_GRANTED ||
                        ContextCompat.checkSelfPermission(context, Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED) == PackageManager.PERMISSION_GRANTED
                }
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU -> {
                    ContextCompat.checkSelfPermission(context, Manifest.permission.READ_MEDIA_VIDEO) == PackageManager.PERMISSION_GRANTED
                }
                else -> {
                    ContextCompat.checkSelfPermission(context, Manifest.permission.READ_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED
                }
            }
        }

        fun hasAnyGalleryPermission(context: Context): Boolean =
            hasImagePermission(context) || hasVideoPermission(context)

        fun isPartialAccessOnly(context: Context): Boolean {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) return false
            val fullImg = ContextCompat.checkSelfPermission(context, Manifest.permission.READ_MEDIA_IMAGES) == PackageManager.PERMISSION_GRANTED
            val fullVid = ContextCompat.checkSelfPermission(context, Manifest.permission.READ_MEDIA_VIDEO) == PackageManager.PERMISSION_GRANTED
            val partial = ContextCompat.checkSelfPermission(context, Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED) == PackageManager.PERMISSION_GRANTED
            return partial && !fullImg && !fullVid
        }

        fun requiredPermissions(): Array<String> {
            return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                arrayOf(
                    Manifest.permission.READ_MEDIA_IMAGES,
                    Manifest.permission.READ_MEDIA_VIDEO
                )
            } else {
                arrayOf(Manifest.permission.READ_EXTERNAL_STORAGE)
            }
        }
    }
}
