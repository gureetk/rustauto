package ca.gureet.rustauto

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import android.util.Log
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.time.Instant

/**
 * Stores the user-imported certificate and private key PEM files in app-private
 * `filesDir` and imports them into Rust via [RustAuto.nativeImportIdentity].
 *
 * Private key contents are NEVER logged.
 */
object IdentityStorage {
    private const val TAG = "rustauto"
    private const val DIR_NAME = "identities"
    private const val CERT_FILE = "phone_cert.pem"
    private const val KEY_FILE = "phone_key.pem"
    private const val LABEL_FILE = "phone_label.txt"
    private const val NATIVE_LABEL = "phone"
    private const val MAX_PEM_BYTES = 1024 * 1024 // 1 MiB safety cap

    sealed class ImportResult {
        /** [notAfter] is when the certificate expires, or null if it couldn't be read. */
        data class Success(val displayName: String, val notAfter: Instant?) : ImportResult()
        data class Failure(val message: String) : ImportResult()
    }

    sealed class LoadResult {
        /** [notAfter] is when the certificate expires, or null if it couldn't be read. */
        data class Loaded(val displayName: String, val notAfter: Instant?) : LoadResult()
        data object Missing : LoadResult()
        data class Failure(val message: String) : LoadResult()
    }

    fun readUriBytes(context: Context, uri: Uri): Result<ByteArray> = runCatching {
        val stream = context.contentResolver.openInputStream(uri)
            ?: throw IOException("Unable to open selected file")
        stream.use { input ->
            val out = ByteArrayOutputStream()
            val buf = ByteArray(8192)
            var total = 0
            while (true) {
                val n = input.read(buf)
                if (n <= 0) break
                total += n
                if (total > MAX_PEM_BYTES) {
                    throw IOException("Selected file exceeds 1 MiB PEM limit")
                }
                out.write(buf, 0, n)
            }
            out.toByteArray()
        }
    }

    fun resolveDisplayName(context: Context, uri: Uri): String {
        try {
            context.contentResolver.query(
                uri,
                arrayOf(OpenableColumns.DISPLAY_NAME),
                null,
                null,
                null,
            )?.use { cursor ->
                val idx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                if (idx >= 0 && cursor.moveToFirst()) {
                    val name = cursor.getString(idx)
                    if (!name.isNullOrBlank()) {
                        return name
                    }
                }
            }
        } catch (_: Throwable) {
            // Fall back to URI path segment below.
        }
        return uri.lastPathSegment?.substringAfterLast('/')?.ifBlank { null } ?: "certificate.pem"
    }

    /**
     * Validates `(certBytes, keyBytes)` in Rust first; only persists to
     * app-private storage if Rust accepts the pair.
     */
    fun importAndSave(
        context: Context,
        certBytes: ByteArray,
        keyBytes: ByteArray,
        displayName: String,
    ): ImportResult {
        val error = try {
            RustAuto.nativeImportIdentity(certBytes, keyBytes, NATIVE_LABEL)
        } catch (err: Throwable) {
            Log.e(TAG, "nativeImportIdentity threw", err)
            return ImportResult.Failure("Native import failed: ${err.message}")
        }
        if (error != null) {
            Log.w(TAG, "Certificate import rejected: $error")
            return ImportResult.Failure(error)
        }

        return try {
            val dir = File(context.filesDir, DIR_NAME)
            if (!dir.exists() && !dir.mkdirs()) {
                return ImportResult.Failure("Could not create private identity directory")
            }
            writePrivateAtomically(dir, CERT_FILE, certBytes)
            writePrivateAtomically(dir, KEY_FILE, keyBytes)
            writePrivateAtomically(dir, LABEL_FILE, displayName.toByteArray(Charsets.UTF_8))
            val notAfter = expiryOf(certBytes)
            Log.i(TAG, "Imported and saved identity '$displayName', expires ${notAfter ?: "(unknown)"}")
            ImportResult.Success(displayName, notAfter)
        } catch (err: IOException) {
            Log.e(TAG, "Failed to persist imported certificate files", err)
            ImportResult.Failure("Failed to save certificate files: ${err.message}")
        }
    }

    /**
     * Reloads previously saved PEM bytes from `filesDir` into Rust. Safe to call
     * on every Activity and Service start.
     */
    fun loadSavedIntoNative(context: Context): LoadResult {
        val dir = File(context.filesDir, DIR_NAME)
        val certFile = File(dir, CERT_FILE)
        val keyFile = File(dir, KEY_FILE)
        if (!certFile.isFile || !keyFile.isFile) {
            return LoadResult.Missing
        }

        val certBytes: ByteArray
        val keyBytes: ByteArray
        val displayName: String
        try {
            certBytes = certFile.readBytes()
            keyBytes = keyFile.readBytes()
            val labelFile = File(dir, LABEL_FILE)
            displayName = if (labelFile.isFile) {
                labelFile.readText(Charsets.UTF_8).trim().ifEmpty { CERT_FILE }
            } else {
                CERT_FILE
            }
        } catch (err: IOException) {
            Log.e(TAG, "Failed to read saved identity files", err)
            return LoadResult.Failure("Failed to read saved certificate: ${err.message}")
        }

        val error = try {
            RustAuto.nativeImportIdentity(certBytes, keyBytes, NATIVE_LABEL)
        } catch (err: Throwable) {
            Log.e(TAG, "nativeImportIdentity threw while reloading saved identity", err)
            return LoadResult.Failure("Native import failed: ${err.message}")
        }
        if (error != null) {
            Log.w(TAG, "Saved identity failed validation: $error")
            return LoadResult.Failure(error)
        }
        return LoadResult.Loaded(displayName, expiryOf(certBytes))
    }

    private fun expiryOf(certBytes: ByteArray): Instant? =
        CertificateExpiry.notAfter(certBytes).also {
            if (it == null) Log.w(TAG, "Couldn't read the certificate's expiry date")
        }

    private fun writePrivateAtomically(dir: File, filename: String, bytes: ByteArray) {
        val tmp = File(dir, "$filename.tmp")
        val target = File(dir, filename)
        tmp.writeBytes(bytes)
        tmp.setReadable(false, false)
        tmp.setReadable(true, true)
        tmp.setWritable(false, false)
        tmp.setWritable(true, true)
        if (!tmp.renameTo(target)) {
            target.writeBytes(bytes)
            target.setReadable(false, false)
            target.setReadable(true, true)
            tmp.delete()
        }
    }
}
