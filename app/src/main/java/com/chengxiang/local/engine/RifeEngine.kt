package com.chengxiang.local.engine

import android.graphics.Bitmap

data class RifeModel(val param: String, val bin: String)

class RifeEngine : AutoCloseable {
    private var handle = 0L

    fun open(model: RifeModel, gpu: Boolean = true, threads: Int = 4): Boolean {
        close()
        handle = nativeCreate(model.param, model.bin, gpu, threads)
        return handle != 0L
    }

    fun interpolate(a: Bitmap, b: Bitmap): Bitmap? {
        if (handle == 0L || a.width != b.width || a.height != b.height) return null
        val out = Bitmap.createBitmap(a.width, a.height, Bitmap.Config.ARGB_8888)
        return if (nativeInterpolate(handle, a, b, out)) out else { out.recycle(); null }
    }

    override fun close() {
        if (handle != 0L) { nativeRelease(handle); handle = 0L }
    }

    private external fun nativeCreate(param: String, bin: String, gpu: Boolean, threads: Int): Long
    private external fun nativeInterpolate(handle: Long, a: Bitmap, b: Bitmap, out: Bitmap): Boolean
    private external fun nativeRelease(handle: Long)

    companion object { init { System.loadLibrary("chengxiang") } }
}
