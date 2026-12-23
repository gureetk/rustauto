package ca.gureet.rustauto

import java.io.File
import java.io.IOException
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class IdentityFileTest {
    @get:Rule
    val temp = TemporaryFolder()

    private val dir by lazy { File(temp.root, "identities") }
    private val identities by lazy { IdentityFile(dir) }

    private fun identity(n: Int) = SavedIdentity("caf\u00e9 $n.pem", "cert $n".toByteArray(), "key $n".toByteArray())

    private fun assertSaved(n: Int) {
        val saved = identities.load()!!
        assertEquals("caf\u00e9 $n.pem", saved.name)
        assertArrayEquals("cert $n".toByteArray(), saved.cert)
        assertArrayEquals("key $n".toByteArray(), saved.key)
    }

    private fun writeOldFiles() {
        dir.mkdirs()
        File(dir, "phone_cert.pem").writeText("old cert")
        File(dir, "phone_key.pem").writeText("old key")
        File(dir, "phone_label.txt").writeText("old.pem\n")
    }

    @Test
    fun nothingSaved() = assertNull(identities.load())

    @Test
    fun savesAndReplaces() {
        identities.save(identity(1))
        assertSaved(1)
        identities.save(identity(2))
        assertSaved(2)
    }

    @Test
    fun aSaveThatWasCutOffLeavesTheLastOne() {
        identities.save(identity(1))
        File(dir, "phone_identity.tmp").writeText("half of the next")
        assertSaved(1)
        identities.save(identity(2))
        assertSaved(2)
    }

    @Test
    fun readsTheFilesOfEarlierBuildsUntilTheNextImport() {
        writeOldFiles()
        val old = identities.load()!!
        assertEquals("old.pem", old.name)
        assertArrayEquals("old cert".toByteArray(), old.cert)
        assertArrayEquals("old key".toByteArray(), old.key)

        identities.save(identity(1))
        assertSaved(1)
        assertEquals(listOf("phone_identity"), dir.list()!!.toList())
    }

    @Test
    fun aDamagedFileIsAnError() {
        identities.save(identity(1))
        val file = File(dir, "phone_identity")
        val whole = file.readBytes()
        for (size in 0 until whole.size) {
            file.writeBytes(whole.copyOf(size))
            assertThrows(IOException::class.java) { identities.load() }
        }
    }
}
