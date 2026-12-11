package com.jarvis.assistant.media

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.provider.OpenableColumns
import android.util.Base64
import com.jarvis.assistant.domain.model.AttachmentKind
import com.jarvis.assistant.domain.model.ChatAttachment
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.util.UUID

data class PreparedAttachmentResult(
    val attachment: ChatAttachment,
    val base64Frames: List<String>,
    val note: String? = null
)

/**
 * Processes user-selected images, camera snapshots, and videos into bounded local JPEG files
 * and base64 payloads safe for Android 6 GB RAM constraints and online VISION API requests.
 */
class MediaAttachmentProcessor(
    private val context: Context
) {
    private val appContext = context.applicationContext
    private val cacheDir = File(appContext.filesDir, "media_cache").apply { mkdirs() }

    suspend fun prepareImageUri(uri: Uri): Result<PreparedAttachmentResult> = withContext(Dispatchers.IO) {
        runCatching {
            val (name, mime, size) = queryDisplayMeta(uri, "image_${UUID.randomUUID().toString().take(6)}.jpg")
            val decoded = decodeSampledBitmap(uri, MAX_DIMENSION_PX)
                ?: throw IllegalStateException("Unable to decode selected image '$name'.")
            val scaled = scaleBitmapBounded(decoded, MAX_DIMENSION_PX)
            if (scaled !== decoded) decoded.recycle()

            val file = File(cacheDir, "img_${UUID.randomUUID()}.jpg")
            val jpegBytes = compressBoundedJpeg(scaled, MAX_IMAGE_BYTES)
            scaled.recycle()
            FileOutputStream(file).use { it.write(jpegBytes) }

            val b64 = Base64.encodeToString(jpegBytes, Base64.NO_WRAP)
            val att = ChatAttachment(
                kind = AttachmentKind.IMAGE.name,
                uriString = uri.toString(),
                displayName = name,
                mimeType = mime.ifBlank { "image/jpeg" },
                sizeBytes = if (size > 0L) size else jpegBytes.size.toLong(),
                sampledFrameCount = 1,
                localCachePaths = listOf(file.absolutePath)
            )
            PreparedAttachmentResult(
                attachment = att,
                base64Frames = listOf(b64)
            )
        }
    }

    suspend fun prepareVideoUri(uri: Uri): Result<PreparedAttachmentResult> = withContext(Dispatchers.IO) {
        runCatching {
            val (name, mime, size) = queryDisplayMeta(uri, "video_${UUID.randomUUID().toString().take(6)}.mp4")
            if (size > MAX_VIDEO_BYTES) {
                throw IllegalArgumentException("Video exceeds 150 MB safety limit (${size / (1024 * 1024)} MB). Trim or pick a shorter clip.")
            }

            val retriever = MediaMetadataRetriever()
            val framePaths = mutableListOf<String>()
            val frameB64s = mutableListOf<String>()
            var durationMs = 0L

            try {
                retriever.setDataSource(appContext, uri)
                durationMs = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
                if (durationMs > MAX_VIDEO_DURATION_MS) {
                    throw IllegalArgumentException(
                        "Video duration (${durationMs / 1000}s) exceeds the 5-minute (${MAX_VIDEO_DURATION_MS / 1000}s) sampling limit."
                    )
                }

                val targetCount = if (durationMs <= 4_000L) 2 else MAX_VIDEO_FRAMES
                for (i in 0 until targetCount) {
                    val fraction = if (targetCount <= 1) 0.5 else (i + 0.5) / targetCount.toDouble()
                    val timeUs = ((durationMs.coerceAtLeast(1_000L)) * fraction * 1000.0).toLong()
                    val rawBmp = retriever.getFrameAtTime(timeUs, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
                        ?: continue
                    val scaled = scaleBitmapBounded(rawBmp, MAX_VIDEO_FRAME_DIM_PX)
                    if (scaled !== rawBmp) rawBmp.recycle()

                    val file = File(cacheDir, "vidframe_${UUID.randomUUID()}.jpg")
                    val bytes = compressBoundedJpeg(scaled, MAX_VIDEO_FRAME_BYTES)
                    scaled.recycle()
                    FileOutputStream(file).use { it.write(bytes) }
                    framePaths.add(file.absolutePath)
                    frameB64s.add(Base64.encodeToString(bytes, Base64.NO_WRAP))
                }
            } finally {
                runCatching { retriever.release() }
            }

            if (frameB64s.isEmpty()) {
                throw IllegalStateException("Could not extract readable video frames from '$name'.")
            }

            val att = ChatAttachment(
                kind = AttachmentKind.VIDEO.name,
                uriString = uri.toString(),
                displayName = name,
                mimeType = mime.ifBlank { "video/mp4" },
                sizeBytes = size,
                durationMs = durationMs,
                sampledFrameCount = frameB64s.size,
                localCachePaths = framePaths
            )
            PreparedAttachmentResult(
                attachment = att,
                base64Frames = frameB64s,
                note = "Extracted ${frameB64s.size} keyframe(s) across ${durationMs / 1000}s. Note: video audio track is not automatically transcribed."
            )
        }
    }

    fun loadBase64FramesFromAttachments(attachments: List<ChatAttachment>): List<String> {
        val out = mutableListOf<String>()
        for (att in attachments) {
            for (path in att.localCachePaths) {
                if (out.size >= MAX_IMAGES_PER_TURN) break
                val f = File(path)
                if (f.exists() && f.isFile && f.length() in 1L..MAX_RAW_CACHE_BYTES) {
                    val b64 = runCatching {
                        Base64.encodeToString(f.readBytes(), Base64.NO_WRAP)
                    }.getOrNull()
                    if (!b64.isNullOrBlank()) {
                        out.add(b64)
                    }
                }
            }
            if (out.size >= MAX_IMAGES_PER_TURN) break
        }
        return out
    }

    fun encodeFileToImageBase64(file: File): String? {
        if (!file.exists() || !file.isFile) return null
        val bmp = BitmapFactory.decodeFile(file.absolutePath) ?: return null
        return try {
            val scaled = scaleBitmapBounded(bmp, MAX_DIMENSION_PX)
            if (scaled !== bmp) bmp.recycle()
            val bytes = compressBoundedJpeg(scaled, MAX_IMAGE_BYTES)
            scaled.recycle()
            Base64.encodeToString(bytes, Base64.NO_WRAP)
        } catch (_: Exception) {
            runCatching { bmp.recycle() }
            null
        }
    }

    fun createCameraOutputFile(): File = File(cacheDir, "cam_${UUID.randomUUID()}.jpg")

    private fun decodeSampledBitmap(uri: Uri, maxDim: Int): Bitmap? {
        val boundsOpts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        appContext.contentResolver.openInputStream(uri)?.use { stream ->
            BitmapFactory.decodeStream(stream, null, boundsOpts)
        }
        val sampleSize = calculateInSampleSize(boundsOpts.outWidth, boundsOpts.outHeight, maxDim)
        val decodeOpts = BitmapFactory.Options().apply { inSampleSize = sampleSize }
        return appContext.contentResolver.openInputStream(uri)?.use { stream ->
            BitmapFactory.decodeStream(stream, null, decodeOpts)
        }
    }

    private fun calculateInSampleSize(width: Int, height: Int, maxDim: Int): Int {
        var inSampleSize = 1
        if (width > maxDim || height > maxDim) {
            var halfW = width / 2
            var halfH = height / 2
            while ((halfW / inSampleSize) >= maxDim && (halfH / inSampleSize) >= maxDim) {
                inSampleSize *= 2
            }
        }
        return inSampleSize.coerceAtLeast(1)
    }

    private fun scaleBitmapBounded(src: Bitmap, maxDim: Int): Bitmap {
        val maxSide = maxOf(src.width, src.height)
        if (maxSide <= maxDim || maxSide <= 0) return src
        val ratio = maxDim.toFloat() / maxSide.toFloat()
        val w = (src.width * ratio).toInt().coerceAtLeast(1)
        val h = (src.height * ratio).toInt().coerceAtLeast(1)
        return Bitmap.createScaledBitmap(src, w, h, true)
    }

    private fun compressBoundedJpeg(bitmap: Bitmap, maxBytes: Int): ByteArray {
        var quality = 82
        while (quality >= 42) {
            val out = ByteArrayOutputStream()
            bitmap.compress(Bitmap.CompressFormat.JPEG, quality, out)
            val arr = out.toByteArray()
            if (arr.size <= maxBytes || quality == 42) {
                return arr
            }
            quality -= 10
        }
        val fallback = ByteArrayOutputStream()
        bitmap.compress(Bitmap.CompressFormat.JPEG, 40, fallback)
        return fallback.toByteArray()
    }

    private fun queryDisplayMeta(uri: Uri, fallbackName: String): Triple<String, String, Long> {
        var name = fallbackName
        var size = 0L
        val mime = appContext.contentResolver.getType(uri).orEmpty()
        runCatching {
            appContext.contentResolver.query(uri, null, null, null, null)?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val nameIdx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    val sizeIdx = cursor.getColumnIndex(OpenableColumns.SIZE)
                    if (nameIdx >= 0) {
                        cursor.getString(nameIdx)?.takeIf { it.isNotBlank() }?.let { name = it }
                    }
                    if (sizeIdx >= 0 && !cursor.isNull(sizeIdx)) {
                        size = cursor.getLong(sizeIdx)
                    }
                }
            }
        }
        return Triple(name, mime, size)
    }

    companion object {
        const val MAX_IMAGES_PER_TURN = 4
        private const val MAX_DIMENSION_PX = 1024
        private const val MAX_VIDEO_FRAME_DIM_PX = 896
        private const val MAX_IMAGE_BYTES = 720_000
        private const val MAX_VIDEO_FRAME_BYTES = 420_000
        private const val MAX_RAW_CACHE_BYTES = 1_500_000L
        private const val MAX_VIDEO_BYTES = 150L * 1024L * 1024L
        private const val MAX_VIDEO_DURATION_MS = 5L * 60L * 1000L
        private const val MAX_VIDEO_FRAMES = 4
    }
}
