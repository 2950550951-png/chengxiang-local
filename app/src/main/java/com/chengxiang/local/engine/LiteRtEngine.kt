package com.chengxiang.local.engine

import android.content.Context
import android.graphics.Bitmap
import org.tensorflow.lite.Interpreter
import org.tensorflow.lite.gpu.GpuDelegate
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Fast built-in Real-CUGAN 2x LiteRT path (no Vulkan/NCNN). */
class LiteRtEngine(private val context: Context) : AutoCloseable {
    private var interpreter: Interpreter? = null
    private var gpu: GpuDelegate? = null

    fun open(useGpu: Boolean = true): Boolean {
        close()
        val bytes = context.assets.open("models/realcugan_x2.tflite").readBytes()
        val options = Interpreter.Options().setNumThreads(4)
        if (useGpu) {
            try {
                val delegate = GpuDelegate()
                options.addDelegate(delegate)
                gpu = delegate
            } catch (_: Throwable) {
                gpu = null
            }
        }
        interpreter = try { Interpreter(ByteBuffer.wrap(bytes), options) } catch (_: Throwable) {
            gpu?.close(); gpu = null
            try { Interpreter(ByteBuffer.wrap(bytes), Interpreter.Options().setNumThreads(4)) } catch (_: Throwable) { null }
        }
        return interpreter != null
    }

    fun upscale(src: Bitmap, targetScale: Int): Bitmap? {
        val it = interpreter ?: return null
        return try {
            val inputTensor = it.getInputTensor(0)
            val inShape = inputTensor.shape()
            val nhwc = inShape.size == 4 && inShape[3] == 3
            val shape = if (nhwc) intArrayOf(1, src.height, src.width, 3)
                else intArrayOf(1, 3, src.height, src.width)
            it.resizeInput(0, shape)
            it.allocateTensors()
            val inBuf = ByteBuffer.allocateDirect(src.width * src.height * 3 * 4).order(ByteOrder.nativeOrder())
            val px = IntArray(src.width * src.height)
            src.getPixels(px, 0, src.width, 0, 0, src.width, src.height)
            if (nhwc) {
                for (y in 0 until src.height) for (x in 0 until src.width) {
                    val p = px[y * src.width + x]
                    inBuf.putFloat(((p shr 16) and 255) / 255f)
                    inBuf.putFloat(((p shr 8) and 255) / 255f)
                    inBuf.putFloat((p and 255) / 255f)
                }
            } else {
                for (c in 0 until 3) for (i in px.indices) {
                    val p = px[i]
                    val v = when (c) { 0 -> (p shr 16) and 255; 1 -> (p shr 8) and 255; else -> p and 255 }
                    inBuf.putFloat(v / 255f)
                }
            }
            inBuf.rewind()
            it.allocateTensors()
            val outTensor = it.getOutputTensor(0)
            val outShape = outTensor.shape()
            var elems = 1; for (d in outShape) elems *= d
            val outBuf = ByteBuffer.allocateDirect(elems * 4).order(ByteOrder.nativeOrder())
            it.run(inBuf, outBuf)
            outBuf.rewind()
            val outNhwc = outShape.size == 4 && outShape[3] == 3
            val oh = if (outNhwc) outShape[1] else outShape[2]
            val ow = if (outNhwc) outShape[2] else outShape[3]
            val out = IntArray(ow * oh)
            for (y in 0 until oh) for (x in 0 until ow) {
                val r: Int; val g: Int; val b: Int
                if (outNhwc) {
                    val base = (y * ow + x) * 3
                    r = (outBuf.getFloat(base * 4) * 255f).toInt().coerceIn(0, 255)
                    g = (outBuf.getFloat((base + 1) * 4) * 255f).toInt().coerceIn(0, 255)
                    b = (outBuf.getFloat((base + 2) * 4) * 255f).toInt().coerceIn(0, 255)
                } else {
                    val base = y * ow + x
                    r = (outBuf.getFloat(base * 4) * 255f).toInt().coerceIn(0, 255)
                    g = (outBuf.getFloat((oh * ow + base) * 4) * 255f).toInt().coerceIn(0, 255)
                    b = (outBuf.getFloat((2 * oh * ow + base) * 4) * 255f).toInt().coerceIn(0, 255)
                }
                out[y * ow + x] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
            }
            val bmp = Bitmap.createBitmap(out, ow, oh, Bitmap.Config.ARGB_8888)
            if (targetScale in 1..4 && (ow != src.width * targetScale || oh != src.height * targetScale)) {
                val scaled = Bitmap.createScaledBitmap(bmp, src.width * targetScale, src.height * targetScale, true)
                bmp.recycle(); scaled
            } else bmp
        } catch (_: Throwable) { null }
    }

    override fun close() {
        try { interpreter?.close() } catch (_: Throwable) {}
        try { gpu?.close() } catch (_: Throwable) {}
        interpreter = null; gpu = null
    }
}
