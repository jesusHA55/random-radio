package com.gtaradio

import android.app.Application
import android.content.Context
import java.io.File
import java.time.LocalDateTime

/** Records the last crash so it can be shown (and copied) in Settings on the next launch. */
object CrashLog {
    private fun file(ctx: Context) = File(ctx.filesDir, "last_crash.txt")

    fun install(ctx: Context) {
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, error ->
            record(ctx, error, "crash on thread ${thread.name}")
            previous?.uncaughtException(thread, error)
        }
    }

    fun record(ctx: Context, error: Throwable, what: String) {
        runCatching {
            file(ctx).writeText(
                "GTA Radio ${BuildConfig.VERSION_NAME} · ${LocalDateTime.now().withNano(0)} · $what\n" +
                    error.stackTraceToString().take(12_000),
            )
        }
    }

    fun read(ctx: Context): String? = file(ctx).takeIf { it.exists() }?.readText()
    fun clear(ctx: Context) { file(ctx).delete() }
}

class GtaRadioApplication : Application() {
    override fun onCreate() {
        super.onCreate()
        CrashLog.install(this)
    }
}
