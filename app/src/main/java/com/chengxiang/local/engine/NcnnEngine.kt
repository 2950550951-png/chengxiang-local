package com.chengxiang.local.engine

import android.graphics.Bitmap

data class NcnnModel(
    val name: String,
    val param: String,
    val bin: String,
    val scale: Int,
    val inputName: String = "in0",
    val outputName: String = "out0",
    val nativeScale: Int = scale,
)

class NcnnEngine : AutoCloseable {
    private var handle: Long = 0L
    private var nativeScale = 2
    private var safeGpu = false

    fun open(model: NcnnModel, gpu: Boolean = true, threads: Int = 4, safe: Boolean = false): Boolean {
        close()
        nativeScale = model.nativeScale.coerceAtLeast(1)
        safeGpu = safe
        handle = nativeCreate(model.param, model.bin, model.inputName, model.outputName, gpu, threads, safe)
        return handle != 0L
    }

    fun upscale(input: Bitmap, scale: Int, tile: Int = 256): Bitmap? {
        if (handle == 0L) return null
        val output = Bitmap.createBitmap(input.width * scale, input.height * scale, Bitmap.Config.ARGB_8888)
        output.eraseColor(android.graphics.Color.BLACK)
        val effectiveTile = if (safeGpu) minOf(tile, 64) else tile
        val ok = nativeUpscale(handle, input, output, scale, effectiveTile)
        return if (ok) output else { output.recycle(); null }
    }

    override fun close() {
        if (handle != 0L) { nativeRelease(handle); handle = 0L }
    }

    private external fun nativeCreate(param: String, bin: String, input: String, output: String,
                                      gpu: Boolean, threads: Int, safe: Boolean): Long
    private external fun nativeUpscale(handle: Long, input: Bitmap, output: Bitmap,
                                       scale: Int, tile: Int): Boolean
    private external fun nativeRelease(handle: Long)

    companion object {
        init { System.loadLibrary("chengxiang") }
    }
}
