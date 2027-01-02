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
 * Stores the user-imported certificate and private key PEM in app-private
 * `filesDir` ([IdentityFile]) and imports them into Rust via
 * [RustAuto.nativeImportIdentity].
 *
 * Private key contents are NEVER logged.
 */
object IdentityStorage {
    private const val TAG = "rustauto"
    private const val DIR_NAME = "identities"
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
        importIntoNative(context, certBytes, keyBytes)?.let { return ImportResult.Failure(it) }
        return try {
            identityFile(context).save(SavedIdentity(displayName, certBytes, keyBytes))
            val notAfter = expiry()
            Log.i(TAG, "Imported and saved identity '$displayName', expires ${notAfter ?: "(unknown)"}")
            ImportResult.Success(displayName, notAfter)
        } catch (err: IOException) {
            Log.e(TAG, "Failed to save the imported certificate", err)
            ImportResult.Failure(context.getString(R.string.cert_save_failed, reason(err)))
        }
    }

    /**
     * Reloads the saved identity from `filesDir` into Rust. Safe to call
     * on every Activity and Service start.
     */
    fun loadSavedIntoNative(context: Context): LoadResult {
        val saved = try {
            identityFile(context).load() ?: return LoadResult.Missing
        } catch (err: IOException) {
            Log.e(TAG, "Failed to read the saved certificate", err)
            return LoadResult.Failure(context.getString(R.string.cert_load_failed, reason(err)))
        }
        importIntoNative(context, saved.cert, saved.key)?.let { return LoadResult.Failure(it) }
        return LoadResult.Loaded(saved.name, expiry())
    }

    /** What went wrong, in a few words, for a message. */
    fun reason(err: Throwable): String = err.message ?: err.javaClass.simpleName

    private fun identityFile(context: Context) = IdentityFile(File(context.filesDir, DIR_NAME))

    /** Returns null once Rust has accepted the pair, or what's wrong with it. */
    private fun importIntoNative(context: Context, certBytes: ByteArray, keyBytes: ByteArray): String? = try {
        RustAuto.nativeImportIdentity(certBytes, keyBytes, NATIVE_LABEL)
            ?.also { Log.w(TAG, "Certificate rejected: $it") }
    } catch (err: Throwable) {
        Log.e(TAG, "nativeImportIdentity threw", err)
        context.getString(R.string.cert_import_failed, reason(err))
    }

    private fun expiry(): Instant? =
        RustAuto.nativeCertificateNotAfter(NATIVE_LABEL).takeIf { it != Long.MIN_VALUE }?.let(Instant::ofEpochSecond)
}
