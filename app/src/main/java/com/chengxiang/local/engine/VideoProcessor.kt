package com.chengxiang.local.engine

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ImageFormat
import android.graphics.Rect
import android.media.*
import android.net.Uri
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.nio.ByteBuffer
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * Local video A/C pipeline. A: hardware decode/encode + conservative translation
 * stabilisation. C: same pipeline with NCNN per-frame upscaling.
 * No server, no network. Tested through CI compile; device performance must be
 * validated per SoC.
 */
class VideoProcessor(private val context: Context) {

    suspend fun process(
        uri: Uri,
        outFile: File,
        mode: String,
        ncnnModel: NcnnModel?,
        scale: Int,
        stabilize: Boolean,
        temporal: Boolean = true,
        grain: Int = 0,
        focusFix: Boolean = false,
        quality: Int = 90,
        rifeModel: RifeModel? = null, cpuOnly: Boolean = false, gpuSafe: Boolean = false,
        denoise: Int = 16,
        artifact: Int = 20,
        detail: Int = 26,
        sharpen: Int = 20,
        onProgress: (Int, String) -> Unit,
    ): File = withContext(Dispatchers.Default) {
        val extractor = MediaExtractor()
        extractor.setDataSource(context, uri, null)
        var videoTrack = -1
        var audioTrack = -1
        var audioFormat: MediaFormat? = null
        for (i in 0 until extractor.trackCount) {
            val f = extractor.getTrackFormat(i)
            val mime = f.getString(MediaFormat.KEY_MIME) ?: continue
            if (mime.startsWith("video/") && videoTrack < 0) videoTrack = i
            if (mime.startsWith("audio/") && audioTrack < 0) { audioTrack = i; audioFormat = f }
        }
        require(videoTrack >= 0) { "视频没有视频轨道" }
        val vf = extractor.getTrackFormat(videoTrack)
        val mime = vf.getString(MediaFormat.KEY_MIME)!!
        val rawW = vf.getInteger(MediaFormat.KEY_WIDTH)
        val rawH = vf.getInteger(MediaFormat.KEY_HEIGHT)
        val durationUs = if (vf.containsKey(MediaFormat.KEY_DURATION)) vf.getLong(MediaFormat.KEY_DURATION) else 0L
        var fps = if (vf.containsKey(MediaFormat.KEY_FRAME_RATE)) vf.getInteger(MediaFormat.KEY_FRAME_RATE) else 30
        if (fps <= 0) fps = 30
        val sourceFps = fps
        val targetFps = if (rifeModel != null) (fps * 2).coerceAtMost(60) else fps.coerceAtMost(60)

        val retriever = MediaMetadataRetriever()
        var rotation = 0
        try {
            retriever.setDataSource(context, uri)
            rotation = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)?.toIntOrNull() ?: 0
        } catch (_: Exception) { }
        retriever.release()
        val dispW = if (rotation == 90 || rotation == 270) rawH else rawW
        val dispH = if (rotation == 90 || rotation == 270) rawW else rawH
        val outW = even(dispW * scale)
        val outH = even(dispH * scale)
        require(outW.toLong() * outH <= 2560L * 1440L) {
            "本地视频输出上限 2K（2560×1440）；请降低倍率或分辨率"
        }

        val decoder = MediaCodec.createDecoderByType(mime)
        decoder.configure(vf, null, null, 0)
        decoder.start()
        val encoder = MediaCodec.createEncoderByType("video/avc")
        val colorFormat = run {
            val caps = encoder.codecInfo.getCapabilitiesForType("video/avc")
            when {
                caps.colorFormats.contains(MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420SemiPlanar) ->
                    MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420SemiPlanar
                caps.colorFormats.contains(MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Planar) ->
                    MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Planar
                else -> MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible
            }
        }
        val ef = MediaFormat.createVideoFormat("video/avc", outW, outH).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT, colorFormat)
            val q = quality.coerceIn(60, 100) / 100f
            setInteger(MediaFormat.KEY_BIT_RATE, max(3_000_000, (outW.toLong() * outH * q * 6).toInt()))
            setInteger(MediaFormat.KEY_FRAME_RATE, if (rifeModel != null) targetFps.coerceAtMost(60) else targetFps)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
        }
        encoder.configure(ef, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        encoder.start()
        val muxer = MediaMuxer(outFile.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        val audioMuxTrack = if (audioTrack >= 0 && audioFormat != null) muxer.addTrack(audioFormat!!) else -1
        var videoMuxTrack = -1
        var muxStarted = false
        var muxFinalized = false
        var ncnn = if (mode == "C" && ncnnModel != null) NcnnEngine().also {
            if (!it.open(ncnnModel, gpu = !cpuOnly, threads = 4, safe = gpuSafe)) { it.close(); error("NCNN 模型启动失败") }
        } else null
        var ncnnGpu = ncnn != null
        val rife = if (rifeModel != null) RifeEngine().also {
            if (!it.open(rifeModel, gpu = !cpuOnly, threads = 4)) { it.close(); error("RIFE 模型启动失败") }
        } else null
        var rifePrev: Bitmap? = null
        var rifePrevPts = 0L
        val thermal = (context.getSystemService(Context.POWER_SERVICE) as? android.os.PowerManager)?.currentThermalStatus ?: 0
        val ncnnTile = if (thermal >= 3) 128 else 256
        var prevSmall: IntArray? = null
        var prevProc: Bitmap? = null
        var lastPts = 0L
        var frameIndex = 0
        var decInDone = false
        var decOutDone = false

        fun drainEncoder(end: Boolean) {
            val bi = MediaCodec.BufferInfo()
            var idle = 0
            while (true) {
                val idx = encoder.dequeueOutputBuffer(bi, if (end) 10000 else 0)
                if (idx == MediaCodec.INFO_TRY_AGAIN_LATER) {
                    if (!end) break
                    if (++idle > 3000) error("编码器收尾超时：没有返回 EOS")
                    continue
                }
                idle = 0
                if (idx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    videoMuxTrack = muxer.addTrack(encoder.outputFormat)
                    if (!muxStarted) { muxer.start(); muxStarted = true }
                    continue
                }
                if (idx < 0) continue
                if (bi.size > 0 && muxStarted && videoMuxTrack >= 0) {
                    val b = encoder.getOutputBuffer(idx)!!
                    b.position(bi.offset); b.limit(bi.offset + bi.size)
                    muxer.writeSampleData(videoMuxTrack, b, bi)
                }
                encoder.releaseOutputBuffer(idx, false)
                if ((bi.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) break
                if (!end) break
            }
        }

        fun feedEncoder(bmp: Bitmap, pts: Long) {
            var attempts = 0
            while (attempts++ < 100) {
                val idx = encoder.dequeueInputBuffer(10000)
                if (idx < 0) continue
                if (colorFormat == MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible) {
                    val image = encoder.getInputImage(idx) ?: error("编码器不提供输入 Image")
                    fillYuv(image, bmp)
                    encoder.queueInputBuffer(idx, 0, 0, pts, 0)
                } else {
                    val buf = encoder.getInputBuffer(idx) ?: error("编码器输入 Buffer 为空")
                    fillYuvBuffer(buf, bmp, outW, outH, colorFormat == MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420SemiPlanar)
                    encoder.queueInputBuffer(idx, 0, outW * outH * 3 / 2, pts, 0)
                }
                return
            }
            error("编码器输入超时")
        }

        try {
            extractor.selectTrack(videoTrack)
            val info = MediaCodec.BufferInfo()
            while (!decOutDone) {
                if (!decInDone) {
                    val idx = decoder.dequeueInputBuffer(10000)
                    if (idx >= 0) {
                        val buf = decoder.getInputBuffer(idx)!!
                        val size = extractor.readSampleData(buf, 0)
                        if (size < 0) {
                            decoder.queueInputBuffer(idx, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            decInDone = true
                        } else {
                            decoder.queueInputBuffer(idx, 0, size, extractor.sampleTime, 0)
                            extractor.advance()
                        }
                    }
                }
                val outIdx = decoder.dequeueOutputBuffer(info, 10000)
                if (outIdx >= 0) {
                    val eos = (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0
                    if (info.size > 0) {
                        val thisFrame = frameIndex++
                        if (sourceFps > 60 && thisFrame % 2 == 1 && !eos) {
                            decoder.releaseOutputBuffer(outIdx, false)
                            drainEncoder(false)
                            continue
                        }
                        val image = decoder.getOutputImage(outIdx)
                        if (image != null) {
                            var bmp = imageToBitmap(image)
                            image.close()
                            bmp = rotate(bmp, rotation)
                            bmp = stabilize(bmp, prevSmall, stabilize) { prevSmall = it }
                            if (lastSceneCut) { prevProc?.recycle(); prevProc = null }
                            var processed = if (ncnn != null) {
                                var up = ncnn.upscale(bmp, scale, ncnnTile)
                                if (up == null && ncnnGpu) {
                                    ncnn.close(); ncnnGpu = false
                                    ncnn = NcnnEngine()
                                    if (ncnn.open(ncnnModel!!, gpu = false, threads = 4)) {
                                        up = ncnn.upscale(bmp, scale, ncnnTile)
                                    } else { ncnn.close(); ncnn = null }
                                }
                                if (up != null) {
                                    bmp.recycle()
                                    if (up.width != outW || up.height != outH) {
                                        val resized = Bitmap.createScaledBitmap(up, outW, outH, true)
                                        up.recycle(); resized
                                    } else up
                                } else scaleBitmap(bmp, outW, outH)
                            } else scaleBitmap(bmp, outW, outH)
                            if (focusFix) {
                                val focused = focusFrame(processed)
                                if (focused !== processed) processed.recycle()
                                processed = focused
                            }
                            if (prevProc != null && temporal) {
                                val blended = Bitmap.createBitmap(processed.width, processed.height, Bitmap.Config.ARGB_8888)
                                val c = Canvas(blended)
                                c.drawBitmap(prevProc!!, 0f, 0f, null)
                                val p = android.graphics.Paint().apply { alpha = 18 }
                                c.drawBitmap(processed, 0f, 0f, p)
                                processed.recycle()
                                prevProc?.recycle()
                                prevProc = blended
                                val finalFrame = if (grain > 0) addGrain(blended, grain) else blended
                                if (rife != null && rifePrev != null) {
                                    val mid = rife.interpolate(rifePrev!!, finalFrame)
                                    if (mid != null) {
                                        feedEncoder(mid, (rifePrevPts + info.presentationTimeUs) / 2)
                                        mid.recycle()
                                    }
                                }
                                feedEncoder(finalFrame, info.presentationTimeUs)
                                if (rife != null) {
                                    rifePrev?.recycle()
                                    rifePrev = finalFrame.copy(Bitmap.Config.ARGB_8888, false)
                                    rifePrevPts = info.presentationTimeUs
                                }
                                if (finalFrame !== blended) finalFrame.recycle()
                            } else {
                                prevProc?.recycle(); prevProc = processed
                                val finalFrame = if (grain > 0) addGrain(processed, grain) else processed
                                if (rife != null && rifePrev != null) {
                                    val mid = rife.interpolate(rifePrev!!, finalFrame)
                                    if (mid != null) {
                                        feedEncoder(mid, (rifePrevPts + info.presentationTimeUs) / 2)
                                        mid.recycle()
                                    }
                                }
                                feedEncoder(finalFrame, info.presentationTimeUs)
                                if (rife != null) {
                                    rifePrev?.recycle()
                                    rifePrev = finalFrame.copy(Bitmap.Config.ARGB_8888, false)
                                    rifePrevPts = info.presentationTimeUs
                                }
                                if (finalFrame !== processed) finalFrame.recycle()
                            }
                            lastPts = info.presentationTimeUs
                            if (durationUs > 0) onProgress((info.presentationTimeUs * 100 / durationUs).toInt().coerceIn(0, 99), "视频帧处理中")
                        }
                    }
                    decoder.releaseOutputBuffer(outIdx, false)
                    if (eos) decOutDone = true
                }
                drainEncoder(false)
            }
            onProgress(95, "视频帧完成")
            onProgress(96, "编码器收尾")
            var eosAttempts = 0
            while (true) {
                val inIdx = encoder.dequeueInputBuffer(10000)
                if (inIdx >= 0) {
                    encoder.queueInputBuffer(inIdx, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                    break
                }
                drainEncoder(false)
                if (++eosAttempts > 300) error("编码器无法提交结束帧")
            }
            drainEncoder(true)
            if (audioMuxTrack >= 0 && audioFormat != null) {
                onProgress(97, "写入音轨")
                val audioEx = MediaExtractor()
                try {
                    audioEx.setDataSource(context, uri, null)
                    audioEx.selectTrack(audioTrack)
                    val ab = ByteBuffer.allocateDirect(512 * 1024)
                    var guard = 0
                    var lastPts = Long.MIN_VALUE
                    while (guard++ < 1_000_000) {
                        ab.clear()
                        val n = audioEx.readSampleData(ab, 0)
                        if (n < 0) break
                        val pts = audioEx.sampleTime
                        if (pts == lastPts) {
                            if (!audioEx.advance()) break
                            continue
                        }
                        lastPts = pts
                        val bi = MediaCodec.BufferInfo().apply {
                            set(0, n, pts, audioEx.sampleFlags)
                        }
                        if (muxStarted) muxer.writeSampleData(audioMuxTrack, ab, bi)
                        if (!audioEx.advance()) break
                    }
                } finally {
                    audioEx.release()
                }
            }
            if (!muxStarted) error("视频编码器没有产生视频轨道")
            muxer.stop()
            muxFinalized = true
            if (outFile.length() < 1024) error("视频文件为空")
            val retriever = MediaMetadataRetriever()
            try {
                retriever.setDataSource(outFile.absolutePath)
                val duration = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
                val width = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)?.toIntOrNull() ?: 0
                val height = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)?.toIntOrNull() ?: 0
                if (duration <= 0 || width <= 0 || height <= 0) error("视频封装校验失败，请重试")
            } finally {
                retriever.release()
            }
            onProgress(100, "完成")
            outFile
        } finally {
            try { decoder.stop() } catch (_: Exception) {}
            try { decoder.release() } catch (_: Exception) {}
            try { encoder.stop() } catch (_: Exception) {}
            try { encoder.release() } catch (_: Exception) {}
            try { if (muxStarted && !muxFinalized) muxer.stop() } catch (_: Exception) {}
            try { muxer.release() } catch (_: Exception) {}
            try { extractor.release() } catch (_: Exception) {}
            prevProc?.recycle(); rifePrev?.recycle(); ncnn?.close(); rife?.close()
        }
    }

    private fun even(v: Int) = (v / 2) * 2

    /** Conservative flat-area denoise + halo-clamped luma unsharp for video. */
    private fun adjustFrame(src: Bitmap, denoise: Int, artifact: Int, detail: Int, sharpen: Int): Bitmap {
        val w = src.width; val h = src.height
        val px = IntArray(w * h); src.getPixels(px, 0, w, 0, 0, w, h)
        val out = IntArray(w * h)
        val mix = ((denoise + artifact).coerceIn(0, 200) / 200f) * 0.35f
        val amount = (sharpen.coerceIn(0, 100) / 100f) * 0.45f
        val detailGain = (detail.coerceIn(0, 100) / 100f) * 0.20f
        for (y in 0 until h) for (x in 0 until w) {
            val c = px[y * w + x]
            var r = 0; var g = 0; var b = 0; var mn = 255; var mx = 0
            for (dy in -1..1) for (dx in -1..1) {
                val p = px[(y + dy).coerceIn(0, h - 1) * w + (x + dx).coerceIn(0, w - 1)]
                val rr = (p shr 16) and 255; val gg = (p shr 8) and 255; val bb = p and 255
                r += rr; g += gg; b += bb
                val l = (rr * 299 + gg * 587 + bb * 114) / 1000
                mn = minOf(mn, l); mx = maxOf(mx, l)
            }
            val edge = (mx - mn).coerceAtLeast(0)
            val m = if (edge > 24) 0f else mix
            val cr = (c shr 16) and 255; val cg = (c shr 8) and 255; val cb = c and 255
            val br = cr * (1 - m) + (r / 9) * m
            val bg = cg * (1 - m) + (g / 9) * m
            val bb = cb * (1 - m) + (b / 9) * m
            val boost = 1f + amount + detailGain
            val nr = (br + (cr - br) * boost * 0.20f).toInt().coerceIn(0, 255)
            val ng = (bg + (cg - bg) * boost * 0.20f).toInt().coerceIn(0, 255)
            val nb = (bb + (cb - bb) * boost * 0.20f).toInt().coerceIn(0, 255)
            out[y * w + x] = (c and 0xFF000000.toInt()) or (nr shl 16) or (ng shl 8) or nb
        }
        src.recycle(); return Bitmap.createBitmap(out, w, h, Bitmap.Config.ARGB_8888)
    }

    private fun focusFrame(src: Bitmap): Bitmap {
        val w = src.width; val h = src.height
        val px = IntArray(w * h); src.getPixels(px, 0, w, 0, 0, w, h)
        val out = IntArray(w * h)
        for (y in 0 until h) for (x in 0 until w) {
            val c = px[y * w + x]
            var r = 0; var g = 0; var b = 0
            for (dy in -1..1) for (dx in -1..1) {
                val p = px[(y + dy).coerceIn(0, h - 1) * w + (x + dx).coerceIn(0, w - 1)]
                r += (p shr 16) and 255; g += (p shr 8) and 255; b += p and 255
            }
            val cr = (c shr 16) and 255; val cg = (c shr 8) and 255; val cb = c and 255
            val nr = (cr + (cr - r / 9) * 0.25f).toInt().coerceIn(0, 255)
            val ng = (cg + (cg - g / 9) * 0.25f).toInt().coerceIn(0, 255)
            val nb = (cb + (cb - b / 9) * 0.25f).toInt().coerceIn(0, 255)
            out[y * w + x] = (c and 0xFF000000.toInt()) or (nr shl 16) or (ng shl 8) or nb
        }
        src.recycle()
        return Bitmap.createBitmap(out, w, h, Bitmap.Config.ARGB_8888)
    }

    private fun addGrain(src: Bitmap, amount: Int): Bitmap {
        val w = src.width; val h = src.height
        val px = IntArray(w * h); src.getPixels(px, 0, w, 0, 0, w, h)
        val rnd = java.util.Random(7L)
        val amp = (amount.coerceIn(0, 100) / 100f) * 10f
        for (i in px.indices) {
            val c = px[i]; val n = ((rnd.nextFloat() - .5f) * amp).toInt()
            val r = (((c shr 16) and 255) + n).coerceIn(0, 255)
            val g = (((c shr 8) and 255) + n).coerceIn(0, 255)
            val b = ((c and 255) + n).coerceIn(0, 255)
            px[i] = (c and 0xFF000000.toInt()) or (r shl 16) or (g shl 8) or b
        }
        return Bitmap.createBitmap(px, w, h, Bitmap.Config.ARGB_8888)
    }

    private fun rotate(bmp: Bitmap, deg: Int): Bitmap {
        if (deg == 0) return bmp
        val m = android.graphics.Matrix().apply { postRotate(deg.toFloat()) }
        return Bitmap.createBitmap(bmp, 0, 0, bmp.width, bmp.height, m, true).also { bmp.recycle() }
    }

    private fun scaleBitmap(bmp: Bitmap, w: Int, h: Int): Bitmap =
        if (bmp.width == w && bmp.height == h) bmp else Bitmap.createScaledBitmap(bmp, w, h, true).also { bmp.recycle() }

    private var lastSceneCut = false

    /** Small translation-only auto-crop stabiliser with scene-cut reset. */
    private fun stabilize(src: Bitmap, prev: IntArray?, enabled: Boolean,
                          save: (IntArray) -> Unit): Bitmap {
        lastSceneCut = false
        val smallW = 96
        val smallH = max(1, (src.height.toFloat() / src.width * smallW).roundToInt())
        val small = Bitmap.createScaledBitmap(src, smallW, smallH, true)
        val gray = IntArray(smallW * smallH) { i -> small.getPixel(i % smallW, i / smallW).let {
            ((Color.red(it) * 299 + Color.green(it) * 587 + Color.blue(it) * 114) / 1000) } }
        small.recycle()
        if (prev != null) {
            var diff = 0L; var n = 0
            for (i in gray.indices) { diff += abs(gray[i] - prev[i]); n++ }
            lastSceneCut = n > 0 && diff / n > 34
            if (lastSceneCut) { save(gray); return src }
        }
        if (!enabled || prev == null) { save(gray); return src }
        var bestX = 0; var bestY = 0; var best = Long.MAX_VALUE
        for (dy in -3..3) for (dx in -3..3) {
            var diff = 0L; var n = 0
            for (y in 4 until smallH - 4 step 2) for (x in 4 until smallW - 4 step 2) {
                diff += abs(gray[y * smallW + x] - prev[(y + dy) * smallW + x + dx]); n++
            }
            if (n > 0 && diff / n < best) { best = diff / n; bestX = dx; bestY = dy }
        }
        save(gray)
        if (best > 10) return src
        val maxShift = (src.width * 0.02f).roundToInt().coerceAtLeast(1)
        val sx = (bestX * src.width / smallW).coerceIn(-maxShift, maxShift)
        val sy = (bestY * src.height / smallH).coerceIn(-maxShift, maxShift)
        if (sx == 0 && sy == 0) return src
        val crop = 0.02f
        val cw = (src.width * (1 - crop * 2)).toInt()
        val ch = (src.height * (1 - crop * 2)).toInt()
        val left = (src.width * crop + sx).toInt().coerceIn(0, src.width - cw)
        val top = (src.height * crop + sy).toInt().coerceIn(0, src.height - ch)
        return Bitmap.createBitmap(src, left, top, cw, ch).also { src.recycle() }
    }

    private fun imageToBitmap(image: Image): Bitmap {
        val w = image.width; val h = image.height
        val yp = image.planes[0]; val up = image.planes[1]; val vp = image.planes[2]
        val yb = yp.buffer; val ub = up.buffer; val vb = vp.buffer
        val out = IntArray(w * h)
        for (y in 0 until h) for (x in 0 until w) {
            val yy = (yb.get(y * yp.rowStride + x * yp.pixelStride).toInt() and 255)
            val u = (ub.get((y / 2) * up.rowStride + (x / 2) * up.pixelStride).toInt() and 255) - 128
            val v = (vb.get((y / 2) * vp.rowStride + (x / 2) * vp.pixelStride).toInt() and 255) - 128
            val r = (yy + 1.402 * v).toInt().coerceIn(0, 255)
            val g = (yy - 0.344 * u - 0.714 * v).toInt().coerceIn(0, 255)
            val b = (yy + 1.772 * u).toInt().coerceIn(0, 255)
            out[y * w + x] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
        }
        return Bitmap.createBitmap(out, w, h, Bitmap.Config.ARGB_8888)
    }

    private fun fillYuvBuffer(buffer: ByteBuffer, bmp: Bitmap, w: Int, h: Int, semiPlanar: Boolean) {
        val scaled = if (bmp.width != w || bmp.height != h) Bitmap.createScaledBitmap(bmp, w, h, true) else bmp
        val pixels = IntArray(w * h); scaled.getPixels(pixels, 0, w, 0, 0, w, h)
        val y = ByteArray(w * h)
        val u = ByteArray(w * h / 4)
        val v = ByteArray(w * h / 4)
        var ui = 0
        for (yy in 0 until h) for (xx in 0 until w) {
            val c = pixels[yy * w + xx]
            val r = Color.red(c); val g = Color.green(c); val b = Color.blue(c)
            val yv = (0.299 * r + 0.587 * g + 0.114 * b).toInt().coerceIn(0, 255)
            y[yy * w + xx] = yv.toByte()
            if (xx % 2 == 0 && yy % 2 == 0) {
                u[ui] = (-0.169 * r - 0.331 * g + 0.5 * b + 128).toInt().coerceIn(0, 255).toByte()
                v[ui] = (0.5 * r - 0.419 * g - 0.081 * b + 128).toInt().coerceIn(0, 255).toByte()
                ui++
            }
        }
        buffer.clear()
        buffer.put(y)
        if (semiPlanar) {
            for (i in u.indices) { buffer.put(u[i]); buffer.put(v[i]) }
        } else {
            buffer.put(u); buffer.put(v)
        }
        if (scaled !== bmp) scaled.recycle()
    }

    private fun fillYuv(image: Image, bmp: Bitmap) {
        val w = image.width; val h = image.height
        val yp = image.planes[0]; val up = image.planes[1]; val vp = image.planes[2]
        val yb = yp.buffer; val ub = up.buffer; val vb = vp.buffer
        val scaled = if (bmp.width != w || bmp.height != h) Bitmap.createScaledBitmap(bmp, w, h, true) else bmp
        val pixels = IntArray(w * h); scaled.getPixels(pixels, 0, w, 0, 0, w, h)
        for (y in 0 until h) for (x in 0 until w) {
            val c = pixels[y * w + x]
            val r = Color.red(c); val g = Color.green(c); val b = Color.blue(c)
            val yy = (0.299 * r + 0.587 * g + 0.114 * b).toInt().coerceIn(0, 255)
            yb.put(y * yp.rowStride + x * yp.pixelStride, yy.toByte())
            if (x % 2 == 0 && y % 2 == 0) {
                val u = (-0.169 * r - 0.331 * g + 0.5 * b + 128).toInt().coerceIn(0, 255)
                val v = (0.5 * r - 0.419 * g - 0.081 * b + 128).toInt().coerceIn(0, 255)
                ub.put((y / 2) * up.rowStride + (x / 2) * up.pixelStride, u.toByte())
                vb.put((y / 2) * vp.rowStride + (x / 2) * vp.pixelStride, v.toByte())
            }
        }
        if (scaled !== bmp) scaled.recycle()
    }
}
