package com.chengxiang.local.data

import android.content.Context
import com.chengxiang.local.engine.NcnnModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.util.zip.ZipInputStream

object ModelRepository {
    const val PACK_URL =
        "https://github.com/nihui/realcugan-ncnn-vulkan/releases/download/20220728/realcugan-ncnn-vulkan-20220728-windows.zip"

    fun modelRoot(context: Context): File = File(context.filesDir, "models/realcugan")

    fun findModel(context: Context, scale: Int, denoise: Boolean): NcnnModel? {
        val root = modelRoot(context)
        val params = root.walkTopDown().filter { it.extension == "param" }.toList()
        val wanted = params.filter {
            val n = it.nameWithoutExtension
            n.startsWith("up${scale}x") && if (denoise) n.contains("denoise") else !n.contains("denoise")
        }.ifEmpty { params.filter { it.nameWithoutExtension.startsWith("up${scale}x") } }
        val p = wanted.firstOrNull() ?: return null
        val b = File(p.parentFile, p.nameWithoutExtension + ".bin")
        if (!b.exists()) return null
        return NcnnModel(p.nameWithoutExtension, p.absolutePath, b.absolutePath, scale)
    }

    suspend fun download(context: Context, onProgress: (Int, Long, Long) -> Unit): Int = withContext(Dispatchers.IO) {
        val root = modelRoot(context)
        root.mkdirs()
        val client = OkHttpClient.Builder()
            .connectTimeout(30, java.util.concurrent.TimeUnit.SECONDS)
            .readTimeout(180, java.util.concurrent.TimeUnit.SECONDS)
            .build()
        val req = Request.Builder().url(PACK_URL)
            .header("User-Agent", "ChengXiang-Android")
            .build()
        val zipFile = File(context.cacheDir, "realcugan-models.zip")
        if (zipFile.exists()) zipFile.delete()
        onProgress(0, 0L, 0L)
        var downloaded = 0L
        var totalSize = 0L
        client.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) error("模型下载失败 HTTP ${resp.code}")
            val body = resp.body ?: error("模型包响应为空")
            val total = body.contentLength()
            totalSize = total
            val expected = if (total > 0) total else 48L * 1024 * 1024
            var read = 0L
            var lastPct = -1
            body.byteStream().use { input ->
                zipFile.outputStream().use { out ->
                    val buf = ByteArray(64 * 1024)
                    while (true) {
                        val n = input.read(buf)
                        if (n < 0) break
                        out.write(buf, 0, n)
                        read += n
                        val pct = ((read * 80) / expected).toInt().coerceIn(0, 80)
                        if (pct != lastPct) { lastPct = pct; onProgress(pct, read, total) }
                    }
                }
            }
            if (read < 1024) error("模型包下载不足，请重试")
            if (total > 0 && read < total) error("模型包下载不完整：$read/$total")
            downloaded = read
        }
        onProgress(82, downloaded, totalSize)
        var params = 0
        ZipInputStream(java.io.BufferedInputStream(zipFile.inputStream())).use { zip ->
            while (true) {
                val entry = zip.nextEntry ?: break
                val name = entry.name
                if ((name.endsWith(".param") || name.endsWith(".bin")) &&
                    name.contains("models-se/")) {
                    val dst = File(root, File(name).name)
                    dst.outputStream().use { out -> zip.copyTo(out, 64 * 1024) }
                    if (dst.extension == "param") params++
                }
            }
        }
        zipFile.delete()
        onProgress(100, downloaded, totalSize)
        params
    }

}
