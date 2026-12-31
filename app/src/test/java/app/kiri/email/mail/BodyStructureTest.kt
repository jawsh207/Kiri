package app.kiri.email.mail

import app.kiri.email.data.TlsMode
import java.io.ByteArrayOutputStream
import java.util.Base64
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Tests the list of files that servers give for a big message, and loading one file from it. */
class BodyStructureTest {
    private fun files(structure: String) = BodyStructure.files("* 1 FETCH (UID 7 BODYSTRUCTURE $structure)")!!

    private val text = """("TEXT" "PLAIN" ("CHARSET" "utf-8") NIL NIL "7BIT" 12 1 NIL NIL NIL NIL)"""
    private val html = """("text" "html" ("charset" "utf-8") NIL NIL "quoted-printable" 90 2 NIL NIL NIL)"""

    @Test
    fun filesOfNestedMailHaveTheirSection() {
        val found = files(
            """((($text$html "ALTERNATIVE" ("BOUNDARY" "a") NIL NIL)""" +
                """("IMAGE" "PNG" ("NAME" "logo.png") "<logo@x>" NIL "BASE64" 780 NIL ("INLINE" ("FILENAME" "logo.png")) NIL) "RELATED" ("BOUNDARY" "r") NIL NIL)""" +
                """("APPLICATION" "PDF" ("NAME" "plan (1).pdf") NIL NIL "BASE64" 7800000 NIL ("ATTACHMENT" ("FILENAME" "plan (1).pdf" "SIZE" "5700000")) NIL NIL)""" +
                """("text" "plain" ("charset" "utf-8" "name" "notes.txt") NIL NIL "8bit" 40 3 NIL ("attachment" ("filename" "notes.txt")) NIL) "MIXED" ("BOUNDARY" "m") NIL NIL)""",
        )
        assertEquals(listOf("1.2", "2", "3"), found.map { it.section })
        assertEquals(listOf("logo.png", "plan (1).pdf", "notes.txt"), found.map { it.info.name })
        assertEquals(Attachment("plan (1).pdf", "application/pdf", 5_700_000), found[1].info)
        assertEquals("base64", found[1].encoding)
        assertEquals(40L, found[2].info.sizeBytes)
    }

    @Test
    fun aMessageThatIsOnlyAFileIsPartOne() {
        val found = files("""("APPLICATION" "ZIP" ("NAME" "a.zip") NIL NIL "BASE64" 78 NIL ("ATTACHMENT" NIL) NIL)""")
        assertEquals("1", found.single().section)
        assertEquals("a.zip", found.single().info.name)
    }

    @Test
    fun anAttachedMessageIsOneFile() {
        val inner = """("RFC822" "x")"""
        val found = files(
            """($text("MESSAGE" "RFC822" NIL NIL NIL "7BIT" 900 ("date" "Re: (hi" NIL NIL NIL NIL NIL NIL NIL "<a@b>") ($text$inner "MIXED") 30 NIL ("ATTACHMENT" ("FILENAME" "old.eml")) NIL) "MIXED")""",
        )
        assertEquals(listOf("2"), found.map { it.section })
        assertEquals("old.eml", found.single().info.name)
    }

    @Test
    fun signaturesAndEncryptedPartsAreNoFiles() {
        val pdf = """("application" "pdf" ("name" "a.pdf") NIL NIL "base64" 78)"""
        val signature = """("application" "pgp-signature" ("name" "signature.asc") NIL NIL "7bit" 500)"""
        assertEquals(listOf("1.2"), files("""(($text$pdf "mixed")$signature "signed")""").map { it.section })
        assertEquals(emptyList<MailPart>(), files("""(("application" "pgp-encrypted" NIL NIL NIL "7bit" 11)("application" "octet-stream" ("name" "encrypted.asc") NIL NIL "7bit" 900) "encrypted")"""))
    }

    @Test
    fun namesAreReadInEveryForm() {
        val rfc2231 = """("application" "pdf" NIL NIL NIL "base64" 78 NIL ("attachment" ("filename*0*" "UTF-8''R%C3%A9su" "filename*1*" "m%C3%A9.pdf")))"""
        val word = """("application" "pdf" ("name" "=?UTF-8?Q?R=C3=A9sum=C3=A9.pdf?=") NIL NIL "base64" 78)"""
        val quoted = """("application" "pdf" ("name" "a \"b\" \\ c.pdf") NIL NIL "base64" 78)"""
        val path = """("application" "pdf" ("name" "../../x.pdf") NIL NIL "base64" 78)"""
        assertEquals(listOf("Résumé.pdf", "Résumé.pdf", "a _b_ _ c.pdf", "_.._x.pdf"), files("($rfc2231$word$quoted$path \"mixed\")").map { it.info.name })
    }

    @Test
    fun aNameSentAsALiteralIsPutInItsPlace() {
        val before = """* 1 FETCH (UID 7 BODYSTRUCTURE ("application" "pdf" ("name" """
        val found = BodyStructure.files(before + """) NIL NIL "base64" 78))""", listOf(before.length), listOf("ü.pdf".toByteArray()))
        assertEquals("ü.pdf", found!!.single().info.name)
    }

    @Test
    fun nonsenseIsRefused() {
        for (bad in listOf("", "(", "((", ")", "\"", "(\"a", "(\"a\\", "NIL", "(".repeat(5_000))) {
            assertNull(bad.take(10), BodyStructure.files("* 1 FETCH (UID 7 BODYSTRUCTURE $bad"))
        }
        assertNull(BodyStructure.files("* 1 FETCH (UID 7 FLAGS ())"))
    }

    private fun decode(encoding: String, bytes: ByteArray, step: Int): ByteArray {
        val out = ByteArrayOutputStream()
        val decoder = PartDecoder(encoding) { out.write(it) }
        for (start in bytes.indices step step) decoder.write(bytes.copyOfRange(start, minOf(start + step, bytes.size)))
        decoder.finish()
        return out.toByteArray()
    }

    @Test
    fun partsDecodeTheSameWhereverTheyAreCut() {
        val random = java.util.Random(3)
        for (size in listOf(0, 1, 2, 3, 56, 57, 58, 1000)) {
            val bytes = ByteArray(size).also { random.nextBytes(it) }
            val encoded = Base64.getMimeEncoder().encode(bytes)
            for (step in 1..9) assertArrayEquals("$size/$step", bytes, decode("BASE64", encoded, step))
        }
        val quoted = "a=C3=A9 b=\r\nc =3D d=\ne =zz\r\nend=".toByteArray()
        for (step in 1..9) assertEquals("aé bc = de =zz\r\nend", String(decode("quoted-printable", quoted, step)))
        for (step in 1..9) assertEquals("a=20b", String(decode("7bit", "a=20b".toByteArray(), step)))
    }

    @Test
    fun aFileIsLoadedInPiecesWithoutTheRestOfTheMessage() {
        FakeImapServer().use { server ->
            for (size in listOf(0, 10, 1024 * 1024 * 57 / 78, 3_000_000)) {
                val bytes = ByteArray(size).also { java.util.Random(4).nextBytes(it) }
                val encoded = Base64.getMimeEncoder().encode(bytes)
                server.messages.clear()
                server.addMessage(7, "Subject: x\r\n\r\nHi\r\n")
                server.sections["7/2"] = encoded
                // The size in the structure is wrong on purpose, as with some servers.
                server.structures[7] = """($text("application" "pdf" ("name" "a.pdf") NIL NIL "base64" ${encoded.size * 9 / 10}) "mixed")"""
                ImapClient(TestTls.account("localhost", server.port, TlsMode.Implicit), FakeImapServer.PASSWORD, TestTls.sockets()).use { imap ->
                    imap.connect()
                    imap.select("INBOX")
                    val out = ByteArrayOutputStream()
                    imap.fetchFile(7, imap.fetchFiles(7)!!.single()) { out.write(it) }
                    assertArrayEquals("size $size", bytes, out.toByteArray())
                }
            }
            assertTrue(synchronized(server.commands) { server.commands.none { "BODY.PEEK[]" in it } })
        }
    }
}
