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

    suspend fun download(context: Context, onProgress: (Int) -> Unit): Int = withContext(Dispatchers.IO) {
        val root = modelRoot(context)
        root.mkdirs()
        val client = OkHttpClient()
        val req = Request.Builder().url(PACK_URL).build()
        client.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) error("模型下载失败 HTTP ${resp.code}")
            val body = resp.body ?: error("模型包为空")
            val total = body.contentLength()
            var read = 0L
            ZipInputStream(java.io.BufferedInputStream(body.byteStream())).use { zip ->
                while (true) {
                    val entry = zip.nextEntry ?: break
                    val name = entry.name
                    if ((name.endsWith(".param") || name.endsWith(".bin")) &&
                        name.contains("models-se/")) {
                        val dst = File(root, File(name).name)
                        dst.outputStream().use { out ->
                            val buf = ByteArray(64 * 1024)
                            while (true) {
                                val n = zip.read(buf)
                                if (n < 0) break
                                out.write(buf, 0, n); read += n
                                onProgress(if (total > 0) (read * 100 / total).toInt() else 0)
                            }
                        }
                    }
                }
            }
        }
        modelRoot(context).walkTopDown().count { it.extension == "param" }
    }
}
