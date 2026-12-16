package de.frozican.n64tas

import android.content.Context
import java.io.File
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Persistent, crash-proof log.
 *
 * Every line is appended, flushed AND fsynced before returning, so even a
 * native SIGSEGV in the core process cannot lose the last lines. The log
 * lives in filesDir/n64tas.log (same file the native side writes to).
 *
 * Crash marker: before a ROM load we write filesDir/load_in_progress
 * (fsynced) and delete it only after the load finished (success or handled
 * failure). If the marker is still there on the next app start, the previous
 * session died during loading -> MainActivity shows the log tail in a
 * dialog with copy/share, no need to reach the menu first.
 */
object AppLog {
    private var logFile: File? = null
    private var markerFile: File? = null
    private val lock = Any()

    fun init(ctx: Context) {
        synchronized(lock) {
            logFile = File(ctx.filesDir, "n64tas.log")
            markerFile = File(ctx.filesDir, "load_in_progress")
        }
    }

    private fun stamp(): String =
        SimpleDateFormat("MM-dd HH:mm:ss.SSS", Locale.US).format(Date())

    fun log(msg: String) {
        val f = logFile ?: return
        synchronized(lock) {
            runCatching {
                FileOutputStream(f, true).use { out ->
                    out.write("[${stamp()} pid=${android.os.Process.myPid()}] $msg\n".toByteArray())
                    out.flush()
                    out.fd.sync()
                }
            }
        }
    }

    /** Rotate: keep the previous session as n64tas-prev.log. */
    fun rotate() {
        val f = logFile ?: return
        synchronized(lock) {
            runCatching {
                val prev = File(f.parentFile, "n64tas-prev.log")
                if (f.exists() && f.length() > 0) {
                    prev.delete(); f.renameTo(prev)
                }
            }
        }
    }

    fun tail(maxChars: Int = 60000): String {
        val f = logFile ?: return ""
        return runCatching {
            if (f.exists()) f.readText().takeLast(maxChars) else ""
        }.getOrDefault("")
    }

    fun tailLines(n: Int): String = tail().lines().takeLast(n).joinToString("\n")

    /** Mark "a ROM load is in progress" durably (survives process death). */
    fun markLoadStart(info: String) {
        val m = markerFile ?: return
        synchronized(lock) {
            runCatching {
                FileOutputStream(m, false).use { out ->
                    out.write("${stamp()} $info\n".toByteArray())
                    out.flush(); out.fd.sync()
                }
            }
        }
        log("LOAD START $info")
    }

    fun markLoadDone(info: String) {
        log("LOAD DONE $info")
        synchronized(lock) { runCatching { markerFile?.delete() } }
    }

    /** Non-null if the previous session died during a ROM load. */
    fun previousLoadCrash(): String? {
        val m = markerFile ?: return null
        return runCatching {
            if (m.exists()) m.readText().trim().ifEmpty { "?" } else null
        }.getOrNull()
    }

    fun clearLoadCrash() {
        synchronized(lock) { runCatching { markerFile?.delete() } }
    }

    /** Log uncaught Kotlin/Java exceptions before the process dies. */
    fun installCrashHandler(tag: String) {
        val prev = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, e ->
            log("UNCAUGHT [$tag] thread=${thread.name}: $e")
            log(e.stackTraceToString().take(4000))
            prev?.uncaughtException(thread, e)
        }
    }
}
