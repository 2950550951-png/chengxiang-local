package com.chengxiang.local.data

import android.content.Context
import com.chengxiang.local.engine.NcnnModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.util.concurrent.TimeUnit
import java.util.zip.ZipInputStream

object ModelRepository {
    const val PACK_URL =
        "https://github.com/nihui/realcugan-ncnn-vulkan/releases/download/20220728/realcugan-ncnn-vulkan-20220728-windows.zip"
    private const val MB = 1024L * 1024L

    fun modelRoot(context: Context): File = File(context.filesDir, "models/realcugan")
    fun modelDir(context: Context, spec: ModelSpec): File = File(context.filesDir, "models/${spec.id}")

    fun findModel(context: Context, spec: ModelSpec, scale: Int): NcnnModel? {
        if (spec.usesCuganPack) {
            val m = findCugan(context, scale, spec.preferDenoise) ?: return null
            return m.copy(name = spec.label, inputName = "in0", outputName = "out0",
                nativeScale = m.scale)
        }
        val dir = modelDir(context, spec)
        val p = File(dir, "model.param")
        val b = File(dir, "model.bin")
        if (!p.exists() || !b.exists() || p.length() < 1024 || b.length() < 1024) return null
        if (spec.paramBytes > 0 && p.length() != spec.paramBytes) return null
        if (spec.binBytes > 0 && b.length() != spec.binBytes) return null
        if (spec.paramBytes == 0L && p.length() + b.length() < spec.sizeMb * MB * 7 / 10) return null
        return NcnnModel(spec.label, p.absolutePath, b.absolutePath, scale,
            spec.inputName, spec.outputName, spec.nativeScale)
    }

    private fun findCugan(context: Context, scale: Int, denoise: Boolean): NcnnModel? {
        val root = modelRoot(context)
        val params = root.walkTopDown().filter { it.extension == "param" }.toList()
        val wanted = params.filter {
            val n = it.nameWithoutExtension
            n.startsWith("up${scale}x") && if (denoise) n.contains("denoise") else !n.contains("denoise")
        }.ifEmpty { params.filter { it.nameWithoutExtension.startsWith("up${scale}x") } }
        val p = wanted.firstOrNull() ?: return null
        val b = File(p.parentFile, p.nameWithoutExtension + ".bin")
        if (!b.exists()) return null
        return NcnnModel(p.nameWithoutExtension, p.absolutePath, b.absolutePath, scale,
            "in0", "out0", scale)
    }

    suspend fun downloadSpec(context: Context, spec: ModelSpec,
                             onProgress: (Int, Long, Long) -> Unit): Int =
        withContext(Dispatchers.IO) {
            if (spec.usesCuganPack) return@withContext download(context, onProgress)
            val dir = modelDir(context, spec)
            dir.mkdirs()
            val p = File(dir, "model.param")
            val b = File(dir, "model.bin")
            val ready = (spec.paramBytes == 0L || p.length() == spec.paramBytes) &&
                (spec.binBytes == 0L || b.length() == spec.binBytes)
            if (ready && p.length() > 1024 && b.length() > 1024) {
                onProgress(100, p.length() + b.length(), p.length() + b.length())
                return@withContext 1
            }
            p.delete(); b.delete(); File(dir, p.name + ".part").delete(); File(dir, b.name + ".part").delete()
            val client = OkHttpClient.Builder()
                .connectTimeout(30, TimeUnit.SECONDS)
                .readTimeout(180, TimeUnit.SECONDS)
                .build()
            val expected = spec.sizeMb * MB
            var done = 0L
            var lastPct = -1
            val files = listOf(spec.paramUrl to p, spec.binUrl to b)
            for ((url, dst) in files) {
                if (url == null) error("模型文件地址缺失")
                val tmp = File(dir, dst.name + ".part")
                var offset = if (tmp.exists()) tmp.length() else 0L
                if (dst.exists() && dst.length() > 1024) { done += dst.length(); continue }
                val req = Request.Builder().url(url)
                    .header("User-Agent", "ChengXiang-Android")
                    .apply { if (offset > 0) header("Range", "bytes=$offset-") }
                    .build()
                client.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) error("模型下载失败 HTTP ${resp.code}")
                    val body = resp.body ?: error("模型响应为空")
                    // If a Range request is ignored, restart this file cleanly.
                    if (offset > 0 && resp.code != 206) { tmp.delete(); offset = 0 }
                    body.byteStream().use { input ->
                        java.io.FileOutputStream(tmp, offset > 0).use { out ->
                            val buf = ByteArray(64 * 1024)
                            while (true) {
                                val n = input.read(buf)
                                if (n < 0) break
                                out.write(buf, 0, n); done += n
                                val pct = ((done * 95) / expected).toInt().coerceIn(0, 95)
                                if (pct != lastPct) { lastPct = pct; onProgress(pct, done, expected) }
                            }
                        }
                    }
                    val expectedFile = if (dst == p) spec.paramBytes else spec.binBytes
                    if (tmp.length() < 1024 || (expectedFile > 0 && tmp.length() != expectedFile)) {
                        error("模型文件不完整：${tmp.length()}/$expectedFile")
                    }
                    if (!tmp.renameTo(dst)) error("模型文件保存失败")
                }
            }
            if (spec.binBytes > 0 && b.length() != spec.binBytes) error("模型文件不完整，请重试")
            onProgress(100, done, expected)
            1
        }

    /** Real-CUGAN pack: download ZIP, verify, then extract models-se entries. */
    suspend fun download(context: Context, onProgress: (Int, Long, Long) -> Unit): Int =
        withContext(Dispatchers.IO) {
            val root = modelRoot(context); root.mkdirs()
            val client = OkHttpClient.Builder()
                .connectTimeout(30, TimeUnit.SECONDS).readTimeout(180, TimeUnit.SECONDS).build()
            val req = Request.Builder().url(PACK_URL)
                .header("User-Agent", "ChengXiang-Android").build()
            val zipFile = File(context.cacheDir, "realcugan-models.zip")
            if (zipFile.exists()) zipFile.delete()
            onProgress(0, 0L, 0L)
            var downloaded = 0L
            var totalSize = 0L
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) error("模型下载失败 HTTP ${resp.code}")
                val body = resp.body ?: error("模型包响应为空")
                val total = body.contentLength(); totalSize = total
                val expected = if (total > 0) total else 48L * MB
                var read = 0L; var lastPct = -1
                body.byteStream().use { input ->
                    zipFile.outputStream().use { out ->
                        val buf = ByteArray(64 * 1024)
                        while (true) {
                            val n = input.read(buf); if (n < 0) break
                            out.write(buf, 0, n); read += n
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
                    if ((name.endsWith(".param") || name.endsWith(".bin")) && name.contains("models-se/")) {
                        val dst = File(root, File(name).name)
                        dst.outputStream().use { out -> zip.copyTo(out, 64 * 1024) }
                        if (dst.extension == "param") params++
                    }
                }
            }
            zipFile.delete(); onProgress(100, downloaded, totalSize); params
        }
}
