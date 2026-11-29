package com.chengxiang.local.data

import android.content.ContentValues
import android.content.Context
import android.media.MediaMetadataRetriever
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Environment
import android.provider.MediaStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

object MediaExporter {
    /**
     * This is intentionally the same simple MediaStore path that worked in the
     * first build. Extra OEM refresh logic was the regression: on ColorOS the
     * pending update could be skipped, leaving an invisible file.
     */
    suspend fun export(context: Context, file: File, displayName: String, mime: String): Uri =
        withContext(Dispatchers.IO) {
            require(file.exists() && file.length() > 0) { "输出文件为空，无法导出" }
            val isVideo = mime.startsWith("video/")
            val collection = if (isVideo) MediaStore.Video.Media.EXTERNAL_CONTENT_URI
            else MediaStore.Images.Media.EXTERNAL_CONTENT_URI
            // DCIM is indexed by the ColorOS gallery for videos; Pictures works for photos.
            val relative = (if (isVideo) Environment.DIRECTORY_DCIM else Environment.DIRECTORY_PICTURES) + "/澄像"
            val now = System.currentTimeMillis()
            var durationMs = 0L
            var videoW = 0
            var videoH = 0
            if (isVideo) {
                runCatching {
                    val r = MediaMetadataRetriever()
                    r.setDataSource(file.absolutePath)
                    durationMs = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
                    videoW = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)?.toIntOrNull() ?: 0
                    videoH = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)?.toIntOrNull() ?: 0
                    r.release()
                }
            }
            val values = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, displayName)
                put(MediaStore.MediaColumns.MIME_TYPE, mime)
                put(MediaStore.MediaColumns.RELATIVE_PATH, relative)
                put(MediaStore.MediaColumns.DATE_ADDED, now / 1000)
                put(MediaStore.MediaColumns.DATE_MODIFIED, now / 1000)
                put(MediaStore.MediaColumns.IS_PENDING, 1)
            }
            val resolver = context.contentResolver
            val uri = resolver.insert(collection, values) ?: error("无法创建相册文件")
            try {
                resolver.openOutputStream(uri)?.use { out ->
                    file.inputStream().use { it.copyTo(out) }
                } ?: error("无法写入相册")
                val done = ContentValues().apply {
                    put(MediaStore.MediaColumns.IS_PENDING, 0)
                    put(MediaStore.MediaColumns.DATE_MODIFIED, System.currentTimeMillis() / 1000)
                    if (isVideo) put(MediaStore.Video.Media.DATE_TAKEN, System.currentTimeMillis())
                }
                resolver.update(uri, done, null, null)
                resolver.notifyChange(uri, null)
                // Force ColorOS/OPPO gallery refresh through the published path.
                runCatching {
                    resolver.query(uri, arrayOf(MediaStore.MediaColumns.DATA), null, null, null)?.use { c ->
                        if (c.moveToFirst()) {
                            val path = c.getString(0)
                            if (!path.isNullOrBlank()) {
                                MediaScannerConnection.scanFile(context, arrayOf(path), arrayOf(mime), null)
                            }
                        }
                    }
                }
                uri
            } catch (e: Exception) {
                runCatching { resolver.delete(uri, null, null) }
                throw e
            }
        }
}
