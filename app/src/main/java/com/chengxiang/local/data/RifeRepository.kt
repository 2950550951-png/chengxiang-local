package com.chengxiang.local.data

import android.content.Context
import com.chengxiang.local.engine.RifeModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.util.concurrent.TimeUnit

object RifeRepository {
    private const val BASE = "https://raw.githubusercontent.com/nihui/rife-ncnn-vulkan/master/models/rife-v4.6"
    fun dir(context: Context): File = File(context.filesDir, "models/rife-v4.6")
    fun find(context: Context): RifeModel? {
        val d = dir(context)
        val p = File(d, "flownet.param"); val b = File(d, "flownet.bin")
        return if (p.length() > 1024 && b.length() > 1_000_000) RifeModel(p.absolutePath, b.absolutePath) else null
    }
    suspend fun download(context: Context, onProgress: (Int, Long, Long) -> Unit): Boolean =
        withContext(Dispatchers.IO) {
            val d = dir(context); d.mkdirs()
            val p = File(d, "flownet.param"); val b = File(d, "flownet.bin")
            if (find(context) != null) { onProgress(100, p.length() + b.length(), p.length() + b.length()); return@withContext true }
            val client = OkHttpClient.Builder().connectTimeout(30, TimeUnit.SECONDS).readTimeout(120, TimeUnit.SECONDS).build()
            val totalExpected = 10_700_000L
            var done = 0L
            for ((url, dst) in listOf("$BASE/flownet.param" to p, "$BASE/flownet.bin" to b)) {
                val tmp = File(d, dst.name + ".part")
                if (dst.length() > 1024) { done += dst.length(); continue }
                val req = Request.Builder().url(url).header("User-Agent", "ChengXiang-Android").build()
                client.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) error("RIFE 下载失败 HTTP ${resp.code}")
                    resp.body?.byteStream()?.use { input ->
                        tmp.outputStream().use { out ->
                            val buf = ByteArray(64 * 1024)
                            while (true) {
                                val n = input.read(buf); if (n < 0) break
                                out.write(buf, 0, n); done += n
                                onProgress(((done * 100) / totalExpected).toInt().coerceIn(0, 99), done, totalExpected)
                            }
                        }
                    }
                    if (!tmp.renameTo(dst)) error("RIFE 文件保存失败")
                }
            }
            onProgress(100, done, totalExpected)
            find(context) != null
        }
}
