package ca.gureet.rustauto

import android.content.Context
import android.content.Intent
import android.util.Log
import androidx.core.content.FileProvider
import java.io.File
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter

/**
 * Shares the log, so a car test can be debugged without adb.
 *
 * rustauto's own lines are in the [DriveLog], which covers a whole drive and
 * holds each line once. It leaves out what Android and its libraries log
 * below a warning in rustauto's process, such as how a codec was set up.
 * [saveSessionLog] keeps those for each of the last [MAX_SAVED] sessions, as
 * far back as the phone's small log buffer goes. [buildExport] puts both into
 * one text file for the share sheet, without the names of the phone's apps
 * ([LogNames]). The log filter page knows the "#####" headings, so keep them.
 */
object LogExport {
    private const val TAG = "rustauto"
    private const val SAVED_DIR = "session-logs"
    private const val EXPORT_DIR = "logs"
    private const val MAX_SAVED = 3
    private const val MAX_LINES = "20000"
    private val stamp = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss")

    /** This build's version, with CI's run number and the commit. */
    fun version(context: Context): String? = runCatching {
        context.packageManager.getPackageInfo(context.packageName, 0).versionName
    }.getOrNull()

    /** Saves the lines the [DriveLog] leaves out, when a session ends. Blocks; call off the main thread. */
    fun saveSessionLog(context: Context, reason: String) {
        try {
            val dir = File(context.filesDir, SAVED_DIR).apply { mkdirs() }
            val file = File(dir, "session-${LocalDateTime.now().format(stamp)}.txt")
            file.bufferedWriter().use { out ->
                out.write("=== Session ended: $reason\n")
                out.write(readLogcat(DriveLog.OWN_TAGS.map { "$it:S" } + "*:V"))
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
     * Builds one text file from the drive log and the saved session logs.
     * Blocks; call off the main thread. Returns null on failure.
     */
    fun buildExport(context: Context): File? = try {
        val dir = File(context.cacheDir, EXPORT_DIR).apply { mkdirs() }
        dir.listFiles()?.forEach { it.delete() }
        val file = File(dir, "rustauto-logs-${LocalDateTime.now().format(stamp)}.txt")
        file.bufferedWriter().use { out ->
            out.write("rustauto ${version(context)}, Android ${android.os.Build.VERSION.RELEASE}\n")
            // Lines from Android itself, and errors, can name the apps rustauto connects to.
            val names = privatePackages(context)
            fun writeHidden(lines: Sequence<String>) = lines.forEach { out.write(LogNames.hide(it, names) + "\n") }
            writeHidden(sequenceOf("Last error: ${SessionStatusStore.snapshot().lastError ?: "none"}", ""))
            DriveLog.flush()
            val driveLog = DriveLog.files(context)
            for (log in driveLog) {
                out.write("\n##### ${log.name} (rustauto's own lines, oldest first)\n")
                log.useLines { writeHidden(it) }
            }
            val saved = File(context.filesDir, SAVED_DIR).listFiles()?.sortedBy { it.name }.orEmpty()
            for (log in saved) {
                out.write("\n##### ${log.name}\n")
                log.useLines { writeHidden(it) }
            }
            if (driveLog.isEmpty()) {
                // It couldn't be written, so this is all there is.
                out.write("\n##### Current log\n")
                writeHidden(readLogcat(emptyList()).lineSequence())
            }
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

    /** What's in the phone's log buffer from rustauto, by logcat's [filters]. */
    private fun readLogcat(filters: List<String>): String {
        val process = ProcessBuilder(listOf("logcat", "-d", "-v", "threadtime", "-t", MAX_LINES) + filters)
            .redirectErrorStream(true)
            .start()
        return process.inputStream.bufferedReader().use { it.readText() }.also { process.waitFor() }
    }
}
