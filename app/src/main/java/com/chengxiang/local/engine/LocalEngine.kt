package com.chengxiang.local.engine

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.Paint
import android.net.Uri
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

/**
 * 本地图像引擎（当前为确定性保守基线，NCNN 会话在后续阶段接入同一接口）。
 * 所有处理只作用于亮度/边缘，不做自动调色、磨皮或生成式细节。
 */
class LocalEngine(private val context: Context) {
    suspend fun enhance(uri: Uri, scale: Int, sharpen: Float, denoise: Float, detail: Float,
                        format: String, quality: Int, mode: String = "A",
                        ncnnModel: NcnnModel? = null,
                        onProgress: (Int, String) -> Unit): File =
        withContext(Dispatchers.Default) {
            onProgress(5, "解码原片")
            val src = context.contentResolver.openInputStream(uri)?.use(BitmapFactory::decodeStream)
                ?: error("无法读取图片")
            var working = src
            if (mode == "C" && ncnnModel != null) {
                onProgress(18, "NCNN Vulkan 分块推理")
                val engine = NcnnEngine()
                val ok = engine.open(ncnnModel, gpu = true, threads = 4)
                if (ok) {
                    val up = engine.upscale(src, scale, tile = 256)
                    if (up != null) { working = up; if (up !== src) src.recycle() }
                }
                engine.close()
                if (working === src) onProgress(30, "NCNN 不可用，回退本地基线")
            } else {
                onProgress(25, "本地基线缩放")
                working = Bitmap.createScaledBitmap(src, src.width * scale, src.height * scale, true)
                src.recycle()
            }
            onProgress(55, "边缘感知降噪")
            val denoised = denoiseBitmap(working, denoise)
            onProgress(65, "保守亮度与光晕护栏")
            val sharpened = conservativeSharpen(denoised, sharpen / 100f, denoise / 100f, detail / 100f)
            onProgress(80, "编码输出")
            val ext = if (format == "png") "png" else if (format == "webp") "webp" else "jpg"
            val out = File(context.cacheDir, "cx_${System.currentTimeMillis()}.$ext")
            out.outputStream().use { stream ->
                val fmt = when (ext) { "png" -> Bitmap.CompressFormat.PNG
                    "webp" -> Bitmap.CompressFormat.WEBP else -> Bitmap.CompressFormat.JPEG }
                sharpened.compress(fmt, quality.coerceIn(60, 100), stream)
            }
            onProgress(100, "完成")
            out
        }

    /** Small 3x3 luminance-preserving box blend; never turns the image into a blur. */
    private fun denoiseBitmap(src: Bitmap, strength: Float): Bitmap {
        if (strength <= 0f) return src
        val w = src.width; val h = src.height
        val pixels = IntArray(w * h); src.getPixels(pixels, 0, w, 0, 0, w, h)
        val out = IntArray(w * h)
        val mix = (strength.coerceIn(0f, 100f) / 100f) * 0.55f
        for (y in 0 until h) for (x in 0 until w) {
            var r = 0; var g = 0; var b = 0; var n = 0
            for (dy in -1..1) for (dx in -1..1) {
                val xx = (x + dx).coerceIn(0, w - 1); val yy = (y + dy).coerceIn(0, h - 1)
                val c = pixels[yy * w + xx]
                r += (c shr 16) and 255; g += (c shr 8) and 255; b += c and 255; n++
            }
            val c = pixels[y * w + x]
            val nr = (((c shr 16) and 255) * (1 - mix) + (r / n) * mix).toInt()
            val ng = (((c shr 8) and 255) * (1 - mix) + (g / n) * mix).toInt()
            val nb = ((c and 255) * (1 - mix) + (b / n) * mix).toInt()
            out[y * w + x] = (0xFF shl 24) or (nr shl 16) or (ng shl 8) or nb
        }
        src.recycle()
        return Bitmap.createBitmap(out, w, h, Bitmap.Config.ARGB_8888)
    }

    /** Luma-only unsharp with a local clamp to suppress halos. */
    private fun conservativeSharpen(src: Bitmap, sharpen: Float, denoise: Float, detail: Float): Bitmap {
        val out = Bitmap.createBitmap(src.width, src.height, Bitmap.Config.ARGB_8888)
        val pixels = IntArray(src.width * src.height)
        src.getPixels(pixels, 0, src.width, 0, 0, src.width, src.height)
        val result = IntArray(pixels.size)
        val w = src.width
        val h = src.height
        val amount = sharpen.coerceIn(0f, 1f) * 0.75f
        for (y in 0 until h) {
            for (x in 0 until w) {
                val i = y * w + x
                val c: Int = pixels[i]
                val r = (c shr 16) and 255
                val g = (c shr 8) and 255
                val b = c and 255
                val y0 = (0.299f * r + 0.587f * g + 0.114f * b) / 255f
                var localMin = 1f
                var localMax = 0f
                var blur = 0f
                var count = 0
                for (dy in -1..1) for (dx in -1..1) {
                    val yy = (y + dy).coerceIn(0, h - 1)
                    val xx = (x + dx).coerceIn(0, w - 1)
                    val p = pixels[yy * w + xx]
                    val yyLuma = (0.299f * ((p shr 16) and 255) + 0.587f * ((p shr 8) and 255) +
                        0.114f * (p and 255)) / 255f
                    localMin = minOf(localMin, yyLuma)
                    localMax = maxOf(localMax, yyLuma)
                    blur += yyLuma
                    count++
                }
                blur /= count
                val edge = (localMax - localMin)
                val detailGain = detail.coerceIn(0f, 1f) * edge * 0.35f
                var newY = y0 + (y0 - blur) * amount * (0.35f + edge) + detailGain
                // clamp prevents white/black halos
                newY = newY.coerceIn(localMin - 0.012f, localMax + 0.012f).coerceIn(0f, 1f)
                val ratio = if (y0 > 0.0001f) newY / y0 else 1f
                val nr = (r * ratio).toInt().coerceIn(0, 255)
                val ng = (g * ratio).toInt().coerceIn(0, 255)
                val nb = (b * ratio).toInt().coerceIn(0, 255)
                result[i] = (c and 0xFF000000.toInt()) or (nr shl 16) or (ng shl 8) or nb
            }
        }
        out.setPixels(result, 0, w, 0, 0, w, h)
        src.recycle()
        return out
    }
}
