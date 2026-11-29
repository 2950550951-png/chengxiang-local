package com.chengxiang.local.data

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Environment
import android.provider.MediaStore
import android.media.MediaScannerConnection
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

object MediaExporter {
    suspend fun export(context: Context, file: File, displayName: String, mime: String): Uri =
        withContext(Dispatchers.IO) {
            val isVideo = mime.startsWith("video/")
            val collection = if (isVideo) MediaStore.Video.Media.EXTERNAL_CONTENT_URI
            else MediaStore.Images.Media.EXTERNAL_CONTENT_URI
            val relative = (if (isVideo) Environment.DIRECTORY_MOVIES else Environment.DIRECTORY_PICTURES) + "/澄像"
            val now = System.currentTimeMillis()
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
                resolver.openOutputStream(uri)?.use { out -> file.inputStream().use { it.copyTo(out) } }
                    ?: error("无法写入相册")
                val done = ContentValues().apply {
                    put(MediaStore.MediaColumns.IS_PENDING, 0)
                    put(MediaStore.MediaColumns.DATE_MODIFIED, System.currentTimeMillis() / 1000)
                }
                val changed = resolver.update(uri, done, null, null)
                if (changed <= 0) error("相册文件已写入，但刷新 MediaStore 失败")
                resolver.notifyChange(uri, null)
                // OEM galleries sometimes ignore MediaStore until a scan; scan the published path.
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
                resolver.delete(uri, null, null); throw e
            }
        }
}
