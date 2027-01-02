package ca.gureet.rustauto

import android.content.Context
import android.os.Process
import android.util.Log
import java.io.File
import java.io.FileOutputStream
import java.io.OutputStream

/**
 * Keeps rustauto's own log lines in a file for as long as the app runs, so
 * an exported log covers a whole drive.
 *
 * The system log buffer is shared by every app on the phone and holds only
 * minutes of lines, so by the end of a long drive the start of the session
 * (the car's video settings, touch setup, every warning) was gone. Instead,
 * a thread follows `logcat` for this process from app start: every line of
 * rustauto's own tags, and other tags (codecs, the system) from warnings up.
 * Lines go to [CURRENT], which rolls over to [PREVIOUS] at [MAX_BYTES], so
 * at most twice that is kept. The lines are the same ones logcat holds, which
 * never include people's names, numbers or message text; [LogExport] takes
 * out the app names Android's own lines can hold.
 */
object DriveLog {
    private const val TAG = "rustauto"

    /** The tags of rustauto's own lines, and of its crashes. */
    val OWN_TAGS = listOf(TAG, "rustauto-carhost", "AndroidRuntime")
    private const val DIR = "drive-log"
    private const val CURRENT = "rustauto.log"
    private const val PREVIOUS = "rustauto.1.log"

    /** About four hours of a drive with touch debugging on. */
    private const val MAX_BYTES = 4L * 1024 * 1024
    private const val RESTART_DELAY_MS = 5_000L

    @Volatile
    private var started = false
    private val lock = Any()
    private var out: OutputStream? = null
    private var written = 0L

    /** Starts following the log, once per process. Call from [RustAutoApp.onCreate]. */
    fun start(context: Context) {
        synchronized(lock) {
            if (started) return
            started = true
        }
        val dir = File(context.filesDir, DIR).apply { mkdirs() }
        Thread({ follow(dir) }, "rustauto-drive-log").apply {
            isDaemon = true
            priority = Thread.MIN_PRIORITY
            start()
        }
    }

    /** The saved files, oldest first. */
    fun files(context: Context): List<File> {
        val dir = File(context.filesDir, DIR)
        return listOf(File(dir, PREVIOUS), File(dir, CURRENT)).filter { it.isFile && it.length() > 0 }
    }

    /** Writes everything buffered so far, so an export sees the latest lines. */
    fun flush() {
        synchronized(lock) {
            runCatching { out?.flush() }
        }
    }

    private fun follow(dir: File) {
        var first = true
        while (true) {
            try {
                // The first run takes what this process already logged; a
                // restart (logcat was killed) takes only new lines.
                val since = if (first) emptyList() else listOf("-T", "1")
                first = false
                val command = listOf("logcat", "-v", "threadtime", "--pid", Process.myPid().toString()) +
                    since + OWN_TAGS.map { "$it:V" } + "*:W"
                val process = ProcessBuilder(command).redirectErrorStream(true).start()
                process.inputStream.bufferedReader().useLines { lines ->
                    lines.forEach { append(dir, it) }
                }
                process.waitFor()
            } catch (err: Throwable) {
                Log.w(TAG, "drive log: logcat stopped (${err.javaClass.simpleName}); restarting")
            }
            try {
                Thread.sleep(RESTART_DELAY_MS)
            } catch (_: InterruptedException) {
                return
            }
        }
    }

    private fun append(dir: File, line: String) {
        if (line.isBlank()) return
        val bytes = (line + "\n").toByteArray()
        synchronized(lock) {
            try {
                val stream = out ?: open(dir)
                stream.write(bytes)
                // Flush each line: the process can be killed at any time,
                // and a few lines a second cost nothing.
                stream.flush()
                written += bytes.size
                if (written >= MAX_BYTES) roll(dir)
            } catch (err: Throwable) {
                runCatching { out?.close() }
                out = null
            }
        }
    }

    private fun open(dir: File): OutputStream {
        val file = File(dir, CURRENT)
        written = file.length()
        if (written >= MAX_BYTES) {
            roll(dir)
        }
        return out ?: FileOutputStream(file, true).also { out = it }
    }

    private fun roll(dir: File) {
        runCatching { out?.close() }
        out = null
        val current = File(dir, CURRENT)
        val previous = File(dir, PREVIOUS)
        previous.delete()
        current.renameTo(previous)
        written = 0
        out = FileOutputStream(current, true)
    }
}
