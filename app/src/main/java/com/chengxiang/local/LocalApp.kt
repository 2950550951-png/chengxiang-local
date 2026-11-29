package com.chengxiang.local

import android.app.Application
import java.io.File
import java.io.PrintWriter
import java.io.StringWriter

class LocalApp : Application() {
    override fun onCreate() {
        super.onCreate()
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, error ->
            runCatching {
                val sw = StringWriter()
                error.printStackTrace(PrintWriter(sw))
                File(filesDir, "last_crash.txt").writeText(
                    "thread=${thread.name}\n${sw}\n"
                )
            }
            previous?.uncaughtException(thread, error)
        }
    }
}
