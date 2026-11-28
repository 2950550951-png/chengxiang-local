package com.chengxiang.local.engine

import android.graphics.Bitmap

data class NcnnModel(val name: String, val param: String, val bin: String, val scale: Int)

class NcnnEngine : AutoCloseable {
    private var handle: Long = 0L

    fun open(model: NcnnModel, gpu: Boolean = true, threads: Int = 4): Boolean {
        close()
        handle = nativeCreate(model.param, model.bin, "in0", "out0", gpu, threads)
        return handle != 0L
    }

    fun upscale(input: Bitmap, scale: Int, tile: Int = 256): Bitmap? {
        if (handle == 0L) return null
        val output = Bitmap.createBitmap(input.width * scale, input.height * scale, Bitmap.Config.ARGB_8888)
        output.eraseColor(android.graphics.Color.BLACK)
        val ok = nativeUpscale(handle, input, output, scale, tile)
        return if (ok) output else { output.recycle(); null }
    }

    override fun close() {
        if (handle != 0L) { nativeRelease(handle); handle = 0L }
    }

    private external fun nativeCreate(param: String, bin: String, input: String, output: String,
                                      gpu: Boolean, threads: Int): Long
    private external fun nativeUpscale(handle: Long, input: Bitmap, output: Bitmap,
                                       scale: Int, tile: Int): Boolean
    private external fun nativeRelease(handle: Long)

    companion object {
        init { System.loadLibrary("chengxiang") }
    }
}
