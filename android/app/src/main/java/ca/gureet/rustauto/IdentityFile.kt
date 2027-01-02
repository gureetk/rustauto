package ca.gureet.rustauto

import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/** A phone certificate, its private key, and the name to show for them. */
class SavedIdentity(val name: String, val cert: ByteArray, val key: ByteArray)

/**
 * Keeps the imported [SavedIdentity] in [dir].
 *
 * It's one file, put in place in one step, so whatever happens while saving,
 * the certificate and the key in it belong together. Earlier builds kept
 * three files. Those are still read until the next import, and stay until
 * then, so going back to an earlier build works too.
 *
 * Pure Kotlin, unit tested on the JVM.
 */
class IdentityFile(private val dir: File) {
    private val file = File(dir, FILE)

    @Throws(IOException::class)
    fun save(identity: SavedIdentity) {
        Files.createDirectories(dir.toPath())
        val tmp = File(dir, "$FILE.tmp")
        FileOutputStream(tmp).use { stream ->
            val out = DataOutputStream(stream.buffered())
            out.writeInt(VERSION)
            for (part in listOf(identity.name.toByteArray(), identity.cert, identity.key)) {
                out.writeInt(part.size)
                out.write(part)
            }
            out.flush()
            // On disk before it takes the old one's place.
            stream.fd.sync()
        }
        Files.move(tmp.toPath(), file.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        for (old in listOf(OLD_CERT, OLD_KEY, OLD_NAME)) File(dir, old).delete()
    }

    /** The saved identity, or null if there's none. */
    @Throws(IOException::class)
    fun load(): SavedIdentity? = if (file.isFile) read() else readOld()

    private fun read(): SavedIdentity = DataInputStream(file.inputStream().buffered()).use { input ->
        if (input.readInt() != VERSION) throw IOException("unknown file version")
        val parts = List(3) {
            val size = input.readInt()
            if (size !in 0..file.length()) throw IOException("damaged file")
            ByteArray(size).also(input::readFully)
        }
        SavedIdentity(String(parts[0]), parts[1], parts[2])
    }

    private fun readOld(): SavedIdentity? {
        val cert = File(dir, OLD_CERT)
        val key = File(dir, OLD_KEY)
        if (!cert.isFile || !key.isFile) return null
        val name = File(dir, OLD_NAME).takeIf { it.isFile }?.readText()?.trim().orEmpty()
        return SavedIdentity(name.ifEmpty { OLD_CERT }, cert.readBytes(), key.readBytes())
    }

    private companion object {
        const val FILE = "phone_identity"
        const val VERSION = 1
        const val OLD_CERT = "phone_cert.pem"
        const val OLD_KEY = "phone_key.pem"
        const val OLD_NAME = "phone_label.txt"
    }
}
