package app.kiri.email.mail

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Base64

/** Tests which parts count as attachments, their names, and reading one back. */
class AttachmentsTest {
    private val pdf = ByteArray(300) { it.toByte() }

    private fun mixed(vararg parts: String): ByteArray =
        ("Subject: x\r\nContent-Type: multipart/mixed; boundary=b\r\n\r\n" +
            parts.joinToString("") { "--b\r\n$it\r\n" } + "--b--\r\n").toByteArray(Charsets.ISO_8859_1)

    private val text = "Content-Type: text/plain\r\n\r\nHello"

    private fun file(headers: String, bytes: ByteArray = pdf) =
        "$headers\r\nContent-Transfer-Encoding: base64\r\n\r\n" + Base64.getMimeEncoder().encodeToString(bytes)

    private fun list(raw: ByteArray) = MimeParser.parse(raw).content.attachments

    @Test
    fun attachmentIsListedAndReadBack() {
        val raw = mixed(
            text,
            file("Content-Type: application/pdf; name=other.pdf\r\nContent-Disposition: attachment; filename=\"Bill May.pdf\""),
            file("Content-Type: image/png\r\nContent-Disposition: attachment; filename=a.png", byteArrayOf(1, 2, 3)),
        )
        val content = MimeParser.parse(raw).content
        assertEquals("Hello", content.text)
        assertEquals(listOf("Bill May.pdf", "a.png"), content.attachments.map { it.name })
        assertEquals("application/pdf", content.attachments[0].type)
        assertEquals(300L, content.attachments[0].sizeBytes)
        assertArrayEquals(pdf, MimeParser.attachmentBytes(raw, 0))
        assertArrayEquals(byteArrayOf(1, 2, 3), MimeParser.attachmentBytes(raw, 1))
        assertNull(MimeParser.attachmentBytes(raw, 2))
    }

    @Test
    fun picturesShownInTheHtmlAreNotListed() {
        val html = "Content-Type: text/html\r\n\r\n<p>Hi<img src=\"cid:logo@x\"></p>"
        val logo = file("Content-Type: image/png; name=logo.png\r\nContent-ID: <logo@x>\r\nContent-Disposition: inline")
        val photo = file("Content-Type: image/jpeg; name=photo.jpg\r\nContent-ID: <photo@x>\r\nContent-Disposition: inline")
        assertEquals(listOf("photo.jpg"), list(mixed(html, logo, photo)).map { it.name })
    }

    @Test
    fun otherFormsOfTheTextAreNotListed() {
        val amp = "Content-Type: text/x-amp-html\r\n\r\n<html amp4email></html>"
        val invite = "Content-Type: text/calendar; method=REQUEST\r\n\r\nBEGIN:VCALENDAR"
        assertEquals(listOf("invite.ics"), list(mixed(text, amp, invite)).map { it.name })
    }

    @Test
    fun aTextFileAfterTheBodyIsListed() {
        val notes = "Content-Type: text/plain; name=notes.txt\r\nContent-Disposition: inline\r\n\r\nNotes"
        val content = MimeParser.parse(mixed(text, notes)).content
        assertEquals("Hello", content.text)
        assertEquals(listOf("notes.txt"), content.attachments.map { it.name })
    }

    @Test
    fun namesInEveryEncodingAreRead() {
        fun name(disposition: String) = list(mixed(text, file("Content-Type: application/pdf\r\nContent-Disposition: attachment; $disposition"))).single().name
        assertEquals("Müller.pdf", name("filename*=UTF-8''M%C3%BCller.pdf"))
        assertEquals("Müller.pdf", name("filename=\"=?UTF-8?B?TcO8bGxlci5wZGY=?=\""))
        assertEquals("long name.pdf", name("filename*0=\"long \"; filename*1=\"name.pdf\""))
        assertEquals("attachment", name("size=3"))
    }

    @Test
    fun namesCannotPointElsewhereOrHideTheirType() {
        assertEquals("_.._etc_passwd", Attachments.safeName("../../etc/passwd"))
        assertEquals("invoicefdp.exe", Attachments.safeName("invoice\u202Efdp.exe"))
        val long = Attachments.safeName("a".repeat(500) + ".pdf")
        assertTrue(long.length <= 120 && long.endsWith(".pdf"))
    }

    @Test
    fun listSurvivesSaving() {
        val files = listOf(Attachments.create("a b.pdf", "application/pdf", 5), Attachments.create("", "bad type|x", 0))
        assertEquals(files, Attachments.decode(Attachments.encode(files)))
        assertEquals("application/octet-stream", files[1].type)
        assertEquals(emptyList<Attachment>(), Attachments.decode(""))
    }
}
