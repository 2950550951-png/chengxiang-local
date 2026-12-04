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
                        ncnnModel: NcnnModel? = null, chroma: Float = 15f,
                        artifact: Float = 20f, grain: Float = 0f,
                        faceProtect: Boolean = true, preDownscale: Boolean = false,
                        qualityOverride: Int = 94, faceDetail: Boolean = false, cpuOnly: Boolean = false,
                        gpuSafe: Boolean = false, liteRt: Boolean = false,
                        onProgress: (Int, String) -> Unit): File =
        withContext(Dispatchers.Default) {
            onProgress(5, "解码原片")
            val src = decodeSampled(context, uri)
            val maxTargetPixels = 16_000_000L
            var effectiveScale = scale
            while (src.width.toLong() * src.height * effectiveScale * effectiveScale > maxTargetPixels && effectiveScale > 1) {
                effectiveScale--
            }
            if (effectiveScale != scale) onProgress(8, "图片过大，实际输出 ${effectiveScale}x 以避免内存溢出")
            val targetW = src.width * effectiveScale; val targetH = src.height * effectiveScale
            var working = src
            if (preDownscale && scale > 1 && minOf(src.width, src.height) > 1000) {
                working = Bitmap.createScaledBitmap(src, (src.width * 0.85f).toInt(),
                    (src.height * 0.85f).toInt(), true)
                src.recycle()
            }
            var liteDone = false
            if (mode == "C" && liteRt) {
                onProgress(16, "LiteRT 2x 快速推理")
                val lite = LiteRtEngine(context)
                if (lite.open(useGpu = !cpuOnly)) {
                    val up = lite.upscale(working, effectiveScale)
                    if (up != null) { working.recycle(); working = up; liteDone = true }
                }
                lite.close()
                if (!liteDone) onProgress(18, "LiteRT 失败，回退 NCNN")
            }
            if (!liteDone && mode == "C" && ncnnModel != null) {
                onProgress(18, if (cpuOnly) "NCNN CPU 分块推理（很慢）" else "NCNN Vulkan 分块推理")
                fun infer(gpu: Boolean): Bitmap? {
                    val engine = NcnnEngine()
                    return try {
                        if (!engine.open(ncnnModel, gpu = gpu && !cpuOnly, threads = 4, safe = gpuSafe)) null
                        else engine.upscale(working, effectiveScale, tile = 256)
                    } finally { engine.close() }
                }
                var up = infer(true)
                if (up == null) {
                    onProgress(22, "Vulkan 推理失败，CPU 重试")
                    up = infer(false)
                }
                if (up != null) {
                    working.recycle()
                    working = up
                } else {
                    onProgress(30, "NCNN 推理失败，回退本地基线")
                }
            } else if (!liteDone) {
                onProgress(25, "本地基线缩放")
                val scaled = Bitmap.createScaledBitmap(src, targetW, targetH, true)
                if (scaled !== src) src.recycle()
                working = scaled
            }
            val faceFound = faceProtect && containsFace(working)
            if (faceFound) onProgress(42, "检测到人脸：降低平滑与锐化，保留皮肤纹理")
            onProgress(45, "色彩杂色抑制")
            val chromaFixed = chromaDenoise(working, chroma * if (faceFound) 0.5f else 1f)
            onProgress(55, "边缘感知降噪与压缩块抑制")
            val denoised = artifactReduce(chromaFixed, artifact * if (faceFound) 0.5f else 1f)
            onProgress(65, "保守亮度与光晕护栏")
            val safeSharpen = if (faceFound) sharpen * 0.55f else sharpen
            val safeDenoise = if (faceFound) denoise * 0.6f else denoise
            var sharpened = conservativeSharpen(denoised, safeSharpen / 100f, safeDenoise / 100f, detail / 100f)
            if (faceDetail) sharpened = refineFaceDetail(sharpened, ncnnModel, effectiveScale, cpuOnly, gpuSafe)
            if (grain > 0f) sharpened = addGrain(sharpened, grain)
            if (sharpened.width != targetW || sharpened.height != targetH) {
                val resized = Bitmap.createScaledBitmap(sharpened, targetW, targetH, true)
                if (resized !== sharpened) sharpened.recycle()
                sharpened = resized
            }
            onProgress(80, "编码输出")
            val ext = if (format == "png") "png" else if (format == "webp") "webp" else "jpg"
            val out = File(context.cacheDir, "cx_${System.currentTimeMillis()}.$ext")
            out.outputStream().use { stream ->
                val fmt = when (ext) { "png" -> Bitmap.CompressFormat.PNG
                    "webp" -> Bitmap.CompressFormat.WEBP else -> Bitmap.CompressFormat.JPEG }
                sharpened.compress(fmt, qualityOverride.coerceIn(60, 100), stream)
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




    /** Local texture enhancement on detected faces; no generative face replacement. */
    private fun refineFaceDetail(src: Bitmap, model: NcnnModel?, targetScale: Int, cpuOnly: Boolean, gpuSafe: Boolean): Bitmap {
        if (src.width.toLong() * src.height > 16_000_000L) return src
        val rects = findFaceRects(src)
        if (rects.isEmpty()) return src
        val result = src.copy(Bitmap.Config.ARGB_8888, true)
        val faceEngine = if (model != null) NcnnEngine().also {
            if (!it.open(model, gpu = !cpuOnly, threads = 4, safe = gpuSafe)) it.close()
        } else null
        for (rect in rects) {
            val pad = (rect.width() * 0.12f).toInt()
            val left = (rect.left - pad).coerceAtLeast(0)
            val top = (rect.top - pad).coerceAtLeast(0)
            val right = (rect.right + pad).coerceAtMost(src.width)
            val bottom = (rect.bottom + pad).coerceAtMost(src.height)
            val w = right - left; val h = bottom - top
            if (w < 24 || h < 24) continue
            val crop = Bitmap.createBitmap(src, left, top, w, h)
            val refined = run {
                val up = faceEngine?.upscale(crop, targetScale.coerceAtMost(2), 128)
                if (up != null) {
                    val scaled = if (up.width != w || up.height != h) Bitmap.createScaledBitmap(up, w, h, true) else up
                    if (scaled !== up) up.recycle()
                    crop.recycle()
                    scaled
                } else {
                    crop.recycle()
                    Bitmap.createBitmap(src, left, top, w, h).let { fallback ->
                        conservativeSharpen(fallback, 0.42f, 0.02f, 0.35f)
                    }
                }
            }
            val overlay = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
            val oc = Canvas(overlay)
            oc.drawBitmap(refined, 0f, 0f, null)
            val mask = android.graphics.Paint().apply {
                shader = android.graphics.RadialGradient(
                    w / 2f, h / 2f, maxOf(w, h) * 0.55f,
                    intArrayOf(0xFFFFFFFF.toInt(), 0xFFFFFFFF.toInt(), 0x00FFFFFF),
                    floatArrayOf(0f, 0.65f, 1f), android.graphics.Shader.TileMode.CLAMP)
                xfermode = android.graphics.PorterDuffXfermode(android.graphics.PorterDuff.Mode.DST_IN)
            }
            oc.drawRect(0f, 0f, w.toFloat(), h.toFloat(), mask)
            Canvas(result).drawBitmap(overlay, left.toFloat(), top.toFloat(), null)
            refined.recycle(); overlay.recycle()
        }
        faceEngine?.close()
        src.recycle()
        return result
    }

    @Suppress("DEPRECATION")
    private fun findFaceRects(src: Bitmap): List<android.graphics.Rect> {
        return try {
            val small = if (src.width > 512) Bitmap.createScaledBitmap(src,
                (src.width * 512 / src.height).coerceAtLeast(1), 512, true) else src
            val rgb = small.copy(Bitmap.Config.RGB_565, false)
            val detector = android.media.FaceDetector(rgb.width, rgb.height, 8)
            val faces = arrayOfNulls<android.media.FaceDetector.Face>(8)
            val count = detector.findFaces(rgb, faces)
            val sx = src.width.toFloat() / rgb.width
            val sy = src.height.toFloat() / rgb.height
            val out = ArrayList<android.graphics.Rect>()
            for (i in 0 until count) {
                val f = faces[i] ?: continue
                val mid = android.graphics.PointF()
                f.getMidPoint(mid)
                val eye = f.eyesDistance()
                val left = ((mid.x - eye * 1.85f) * sx).toInt().coerceAtLeast(0)
                val top = ((mid.y - eye * 2.0f) * sy).toInt().coerceAtLeast(0)
                val right = ((mid.x + eye * 1.85f) * sx).toInt().coerceAtMost(src.width)
                val bottom = ((mid.y + eye * 2.2f) * sy).toInt().coerceAtMost(src.height)
                if (right - left > 32 && bottom - top > 32) out.add(android.graphics.Rect(left, top, right, bottom))
            }
            if (small !== src) small.recycle()
            rgb.recycle()
            out
        } catch (_: Exception) { emptyList() }
    }


    /** Decode a sampled bitmap; full-resolution 100MP photos otherwise OOM at decode. */
    private fun decodeSampled(context: Context, uri: Uri): Bitmap {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        context.contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) }
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) error("无法读取图片尺寸")
        var sample = 1
        val maxInputPixels = 8_000_000L
        while ((bounds.outWidth / sample).toLong() * (bounds.outHeight / sample) > maxInputPixels) {
            sample *= 2
        }
        val opts = BitmapFactory.Options().apply {
            inSampleSize = sample
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        return try {
            context.contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, opts) }
                ?: error("图片解码失败")
        } catch (e: OutOfMemoryError) {
            error("图片过大，解码内存不足，请先裁剪或降低分辨率")
        }
    }

    @Suppress("DEPRECATION")
    private fun containsFace(src: Bitmap): Boolean {
        return try {
            val small = if (src.width > 512) Bitmap.createScaledBitmap(src,
                (src.width * 512 / src.height).coerceAtLeast(1), 512, true) else src
            val rgb = small.copy(Bitmap.Config.RGB_565, false)
            val detector = android.media.FaceDetector(rgb.width, rgb.height, 4)
            val faces = arrayOfNulls<android.media.FaceDetector.Face>(4)
            val found = detector.findFaces(rgb, faces) > 0
            if (small !== src) small.recycle()
            rgb.recycle()
            found
        } catch (_: Exception) { false }
    }

    private fun addGrain(src: Bitmap, amount: Float): Bitmap {
        if (amount <= 0f) return src
        val w = src.width; val h = src.height
        val px = IntArray(w * h); src.getPixels(px, 0, w, 0, 0, w, h)
        val rnd = java.util.Random(42L)
        val amp = (amount.coerceIn(0f, 100f) / 100f) * 12f
        for (i in px.indices) {
            val c = px[i]; val n = ((rnd.nextFloat() - 0.5f) * amp).toInt()
            val r = (((c shr 16) and 255) + n).coerceIn(0, 255)
            val g = (((c shr 8) and 255) + n).coerceIn(0, 255)
            val b = ((c and 255) + n).coerceIn(0, 255)
            px[i] = (c and 0xFF000000.toInt()) or (r shl 16) or (g shl 8) or b
        }
        src.recycle()
        return Bitmap.createBitmap(px, w, h, Bitmap.Config.ARGB_8888)
    }

    /** Chroma-only 3x3 smoothing; luma and hue are preserved. */
    private fun chromaDenoise(src: Bitmap, strength: Float): Bitmap {
        if (strength <= 0f) return src
        val w = src.width; val h = src.height
        val pixels = IntArray(w * h); src.getPixels(pixels, 0, w, 0, 0, w, h)
        val out = IntArray(w * h)
        val mix = (strength.coerceIn(0f, 100f) / 100f) * 0.6f
        for (y in 0 until h) for (x in 0 until w) {
            var cb = 0f; var cr = 0f; var n = 0
            for (dy in -1..1) for (dx in -1..1) {
                val c = pixels[(y + dy).coerceIn(0, h - 1) * w + (x + dx).coerceIn(0, w - 1)]
                val r = (c shr 16) and 255; val g = (c shr 8) and 255; val b = c and 255
                val yy = 0.299f * r + 0.587f * g + 0.114f * b
                cb += (b - yy) * 0.564f + 0.5f; cr += (r - yy) * 0.713f + 0.5f; n++
            }
            val c = pixels[y * w + x]
            val r = (c shr 16) and 255; val g = (c shr 8) and 255; val b = c and 255
            val yy = 0.299f * r + 0.587f * g + 0.114f * b
            val cbo = ((b - yy) * 0.564f + 0.5f) * (1 - mix) + (cb / n) * mix
            val cro = ((r - yy) * 0.713f + 0.5f) * (1 - mix) + (cr / n) * mix
            val rr = (yy + 1.403f * (cro - 0.5f)).toInt().coerceIn(0, 255)
            val gg = (yy - 0.344f * (cbo - 0.5f) - 0.714f * (cro - 0.5f)).toInt().coerceIn(0, 255)
            val bb = (yy + 1.773f * (cbo - 0.5f)).toInt().coerceIn(0, 255)
            out[y * w + x] = (0xFF shl 24) or (rr shl 16) or (gg shl 8) or bb
        }
        src.recycle(); return Bitmap.createBitmap(out, w, h, Bitmap.Config.ARGB_8888)
    }

    /** Flat-area deblocking only; real edges are never median-smoothed. */
    private fun artifactReduce(src: Bitmap, strength: Float): Bitmap {
        if (strength <= 0f) return src
        val w = src.width; val h = src.height
        val pixels = IntArray(w * h); src.getPixels(pixels, 0, w, 0, 0, w, h)
        val out = IntArray(w * h)
        val mix = (strength.coerceIn(0f, 100f) / 100f) * 0.5f
        for (y in 0 until h) for (x in 0 until w) {
            var r = 0; var g = 0; var b = 0; var mn = 255; var mx = 0
            for (dy in -1..1) for (dx in -1..1) {
                val c = pixels[(y + dy).coerceIn(0, h - 1) * w + (x + dx).coerceIn(0, w - 1)]
                val rr = (c shr 16) and 255; val gg = (c shr 8) and 255; val bb = c and 255
                r += rr; g += gg; b += bb
                val l = (rr * 299 + gg * 587 + bb * 114) / 1000
                mn = minOf(mn, l); mx = maxOf(mx, l)
            }
            val c = pixels[y * w + x]
            val cr = (c shr 16) and 255; val cg = (c shr 8) and 255; val cb = c and 255
            val edge = (mx - mn) > 22
            val m = if (edge) 0f else mix
            out[y * w + x] = (0xFF shl 24) or
                (((cr * (1 - m) + (r / 9) * m).toInt()) shl 16) or
                (((cg * (1 - m) + (g / 9) * m).toInt()) shl 8) or
                ((cb * (1 - m) + (b / 9) * m).toInt())
        }
        src.recycle(); return Bitmap.createBitmap(out, w, h, Bitmap.Config.ARGB_8888)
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
