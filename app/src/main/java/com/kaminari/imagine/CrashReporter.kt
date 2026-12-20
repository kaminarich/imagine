package com.kaminari.imagine

import android.app.ActivityManager
import android.app.ApplicationExitInfo
import android.content.ContentValues
import android.content.Context
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.util.Log
import java.io.File
import java.io.PrintWriter
import java.io.StringWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Global crash logger: writes every uncaught exception to the app's private
 * crash.log, exports a copy to public Downloads so it is reachable without
 * root, then rethrows to the default handler so the system crash dialog works.
 *
 * On Android 11+ it also exports the previous process exit info (including
 * native crash tombstones) from ActivityManager on the next launch.
 */
object CrashReporter {

    private const val TAG = "ImagineCrash"
    private const val FILE_NAME = "crash.log"
    private const val MAX_LOG_BYTES = 2L * 1024 * 1024 // keep the file bounded

    fun install(context: Context): CrashReporter {
        val appContext = context.applicationContext
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread { exportPreviousExitInfo(appContext) }.start()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            try {
                writeCrashLog(appContext, thread, throwable)
            } catch (ignored: Throwable) {
                // never let the crash handler itself crash
            }
            // chain to the previous handler (system default shows the dialog / restarts)
            previous?.uncaughtException(thread, throwable)
        }
        return this
    }

    /** Append a non-fatal record (useful for captured engine errors). */
    fun log(context: Context, tag: String, message: String, throwable: Throwable? = null) {
        try {
            val file = crashFile(context)
            file.parentFile?.mkdirs()
            val trace = throwable?.let {
                val sw = StringWriter()
                it.printStackTrace(PrintWriter(sw))
                "\n${sw}"
            } ?: ""
            file.appendText("\n[${now()}] [$tag] $message$trace\n")
            trimIfNeeded(file)
        } catch (ignored: Throwable) {
        }
    }

    private fun writeCrashLog(context: Context, thread: Thread, throwable: Throwable) {
        val sw = StringWriter()
        throwable.printStackTrace(PrintWriter(sw))
        val header = buildString {
            append("\n════════ CRASH ════════\n")
            append("time:     ${now()}\n")
            append("thread:   ${thread.name}\n")
            append("device:   ${Build.MANUFACTURER} ${Build.MODEL} (Android ${Build.VERSION.RELEASE}, API ${Build.VERSION.SDK_INT})\n")
            append("app:      ${context.packageName}\n")
            append("message:  ${throwable.message}\n")
            append("stacktrace:\n")
            append(sw)
            append("════════════════════════\n")
        }
        val file = crashFile(context)
        file.parentFile?.mkdirs()
        file.appendText(header)
        trimIfNeeded(file)
        exportText(context, "imagine-crash-${System.currentTimeMillis()}.txt", header)
        Log.e(TAG, "Crash written to ${file.absolutePath}\n$header")
    }


    // ── Public log export (no root required) ─────────────────────────────

    /**
     * Copy [text] to Downloads via MediaStore (API 29+), or to the public
     * Downloads directory on older releases. Returns false quietly on failure.
     */
    private fun exportText(context: Context, name: String, text: String): Boolean {
        return try {
            if (Build.VERSION.SDK_INT >= 29) {
                val resolver = context.contentResolver
                val values = ContentValues().apply {
                    put(MediaStore.MediaColumns.DISPLAY_NAME, name)
                    put(MediaStore.MediaColumns.MIME_TYPE, "text/plain")
                    put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
                    put(MediaStore.MediaColumns.IS_PENDING, 1)
                }
                val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                    ?: return false
                resolver.openOutputStream(uri)?.use { it.write(text.toByteArray()) }
                values.clear()
                values.put(MediaStore.MediaColumns.IS_PENDING, 0)
                resolver.update(uri, values, null, null)
                true
            } else {
                val dir = Environment.getExternalStoragePublicDirectory(
                    Environment.DIRECTORY_DOWNLOADS
                )
                if (!dir.exists()) dir.mkdirs()
                File(dir, name).writeText(text)
                true
            }
        } catch (ignored: Throwable) {
            false
        }
    }

    /**
     * Android keeps the last process exits for every app. Export the newest
     * crash/ANR (with tombstone trace where available) on the next launch so a
     * native SIGSEGV is not silently lost.
     */
    private fun exportPreviousExitInfo(context: Context) {
        if (Build.VERSION.SDK_INT < 30) return
        try {
            val am = context.getSystemService(ActivityManager::class.java)
            val infos = am.getHistoricalProcessExitReasons(context.packageName, 0, 20) ?: return
            val pkg = context.packageName
            val prefs = context.getSharedPreferences("crash_export", Context.MODE_PRIVATE)
            var newest = prefs.getLong("last_exit_ts", 0L)

            for (exit in infos) {
                val process = exit.processName ?: continue
                if (process != pkg && !process.startsWith("$pkg:")) continue
                val ts = exit.timestamp
                if (ts <= newest) continue
                val reason = exit.reason
                if (reason != ApplicationExitInfo.REASON_CRASH &&
                    reason != ApplicationExitInfo.REASON_CRASH_NATIVE &&
                    reason != ApplicationExitInfo.REASON_ANR &&
                    reason != ApplicationExitInfo.REASON_INITIALIZATION_FAILURE
                ) continue

                val report = StringBuilder()
                report.append("time:        ").append(Date(ts)).append('\n')
                report.append("process:     ").append(process).append('\n')
                report.append("reason:      ").append(reasonName(reason)).append('\n')
                report.append("description: ").append(exit.description ?: "").append('\n')
                if (Build.VERSION.SDK_INT >= 31) {
                    try {
                        exit.traceInputStream?.use { input ->
                            report.append("\ntrace:\n")
                            report.append(input.bufferedReader().readText())
                        }
                    } catch (ignored: Throwable) {
                    }
                }
                if (exportText(context, "imagine-exit-$ts.txt", report.toString())) {
                    newest = ts
                }
            }
            prefs.edit().putLong("last_exit_ts", newest).apply()
        } catch (ignored: Throwable) {
        }
    }

    private fun reasonName(reason: Int): String = when (reason) {
        ApplicationExitInfo.REASON_CRASH -> "CRASH"
        ApplicationExitInfo.REASON_CRASH_NATIVE -> "CRASH_NATIVE"
        ApplicationExitInfo.REASON_ANR -> "ANR"
        ApplicationExitInfo.REASON_INITIALIZATION_FAILURE -> "INITIALIZATION_FAILURE"
        else -> reason.toString()
    }

    private fun crashFile(context: Context): File =
        File(context.filesDir, FILE_NAME)

    private fun now(): String =
        SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US).format(Date())

    private fun trimIfNeeded(file: File) {
        if (file.length() > MAX_LOG_BYTES) {
            // keep only the tail (latest records)
            val keep = file.readText().takeLast((MAX_LOG_BYTES / 2).toInt())
            file.writeText(keep)
        }
    }
}
