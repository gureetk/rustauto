package ca.gureet.rustauto

import android.content.Context
import android.content.Intent
import android.util.Log
import androidx.core.content.FileProvider
import java.io.File
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter

/**
 * Saves and shares rustauto's own log lines, so a car test can be debugged
 * without adb.
 *
 * Android lets an app read its own log lines with `logcat -d`, but the log
 * buffer is shared and small, so lines from a failed car session are gone
 * within minutes. [DriveLog] keeps every rustauto line in a file as it's
 * logged, so a whole drive survives. [saveSessionLog] also copies the buffer
 * (with the system's own lines) each time a session ends, keeping the last
 * [MAX_SAVED] copies, and [buildExport] puts the drive log, those copies and
 * the current buffer into one text file for the share sheet, without the
 * names of the phone's apps ([LogNames]).
 */
object LogExport {
    private const val TAG = "rustauto"
    private const val SAVED_DIR = "session-logs"
    private const val EXPORT_DIR = "logs"
    private const val MAX_SAVED = 3
    private const val MAX_LINES = "20000"
    private val stamp = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss")

    /** Copies the current log buffer to a file. Blocks; call off the main thread. */
    fun saveSessionLog(context: Context, reason: String) {
        try {
            val dir = File(context.filesDir, SAVED_DIR).apply { mkdirs() }
            val file = File(dir, "session-${LocalDateTime.now().format(stamp)}.txt")
            file.bufferedWriter().use { out ->
                out.write("=== Session ended: $reason\n")
                out.write(readLogcat())
            }
            dir.listFiles()
                ?.sortedByDescending { it.name }
                ?.drop(MAX_SAVED)
                ?.forEach { it.delete() }
        } catch (err: Throwable) {
            Log.w(TAG, "Could not save the session log", err)
        }
    }

    /**
     * Builds one text file from the saved session logs and the current
     * buffer. Blocks; call off the main thread. Returns null on failure.
     */
    fun buildExport(context: Context): File? = try {
        val dir = File(context.cacheDir, EXPORT_DIR).apply { mkdirs() }
        dir.listFiles()?.forEach { it.delete() }
        val file = File(dir, "rustauto-logs-${LocalDateTime.now().format(stamp)}.txt")
        file.bufferedWriter().use { out ->
            val version = runCatching {
                context.packageManager.getPackageInfo(context.packageName, 0).versionName
            }.getOrNull()
            out.write("rustauto $version, Android ${android.os.Build.VERSION.RELEASE}\n")
            // Lines from Android itself, and errors, can name the apps rustauto connects to.
            val names = privatePackages(context)
            fun writeHidden(lines: Sequence<String>) = lines.forEach { out.write(LogNames.hide(it, names) + "\n") }
            writeHidden(sequenceOf("Last error: ${SessionStatusStore.snapshot().lastError ?: "none"}", ""))
            DriveLog.flush()
            for (log in DriveLog.files(context)) {
                out.write("\n##### ${log.name} (rustauto's own lines, oldest first)\n")
                log.useLines { writeHidden(it) }
            }
            val saved = File(context.filesDir, SAVED_DIR).listFiles()?.sortedBy { it.name }.orEmpty()
            for (log in saved) {
                out.write("\n##### ${log.name}\n")
                log.useLines { writeHidden(it) }
            }
            out.write("\n##### Current log\n")
            writeHidden(readLogcat().lineSequence())
        }
        file
    } catch (err: Throwable) {
        Log.e(TAG, "Could not build the log export", err)
        null
    }

    /** A share sheet intent for a file from [buildExport]. */
    fun shareIntent(context: Context, file: File): Intent {
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.logs", file)
        val send = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_STREAM, uri)
            putExtra(Intent.EXTRA_SUBJECT, file.name)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        return Intent.createChooser(send, null)
    }

    /** The installed apps rustauto can see, which are the ones a line could name. */
    private fun privatePackages(context: Context): Set<String> =
        context.packageManager.getInstalledApplications(0)
            .map { it.packageName }
            .filterTo(HashSet()) { LogNames.isPrivate(it, context.packageName) }

    private fun readLogcat(): String {
        val process = ProcessBuilder("logcat", "-d", "-v", "threadtime", "-t", MAX_LINES)
            .redirectErrorStream(true)
            .start()
        return process.inputStream.bufferedReader().use { it.readText() }.also { process.waitFor() }
    }
}
