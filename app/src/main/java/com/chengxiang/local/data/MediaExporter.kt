package com.chengxiang.local.data

import android.content.ContentValues
import android.content.Context
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Environment
import android.provider.MediaStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

object MediaExporter {
    /**
     * Publishes a finished file into MediaStore. We intentionally do not leave
     * IS_PENDING behind: several ColorOS/OPPO gallery builds never clear a
     * failed pending update, so the file is written but invisible.
     */
    suspend fun export(context: Context, file: File, displayName: String, mime: String): Uri =
        withContext(Dispatchers.IO) {
            require(file.exists() && file.length() > 0) { "输出文件为空，无法导出" }
            val isVideo = mime.startsWith("video/")
            val collection = if (isVideo)
                MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
            else
                MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
            // DCIM is indexed by virtually every OEM gallery. Pictures/Movies on
            // ColorOS sometimes needs a manual refresh; DCIM/澄像 is more reliable.
            val relative = Environment.DIRECTORY_DCIM + "/澄像"
            val now = System.currentTimeMillis()
            val values = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, displayName)
                put(MediaStore.MediaColumns.MIME_TYPE, mime)
                put(MediaStore.MediaColumns.RELATIVE_PATH, relative)
                put(MediaStore.MediaColumns.DATE_ADDED, now / 1000)
                put(MediaStore.MediaColumns.DATE_MODIFIED, now / 1000)
                if (isVideo) put(MediaStore.Video.Media.DATE_TAKEN, now)
                else put(MediaStore.Images.Media.DATE_TAKEN, now)
            }
            val resolver = context.contentResolver
            val uri = resolver.insert(collection, values) ?: error("无法在相册创建文件")
            try {
                resolver.openOutputStream(uri)?.use { out ->
                    file.inputStream().use { it.copyTo(out) }
                } ?: error("无法写入相册文件")
                val size = resolver.query(uri, arrayOf(MediaStore.MediaColumns.SIZE), null, null, null)
                    ?.use { c -> if (c.moveToFirst()) c.getLong(0) else 0L } ?: 0L
                if (size <= 0L) error("相册文件写入为 0 字节")
                resolver.notifyChange(uri, null)
                // Extra scan for OEM galleries that ignore notifyChange.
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
