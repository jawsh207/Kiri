package app.kiri.email.mail

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Base64

class MimeParserTest {
    private fun raw(vararg lines: String): ByteArray = lines.joinToString("\r\n").toByteArray(Charsets.UTF_8)

    @Test
    fun readsPlainTextAndEncodedHeaders() {
        val message = raw(
            "From: =?UTF-8?B?SmFuZSBEb2U=?= <jane@example.com>",
            "To: Bob <bob@example.com>",
            "Subject: =?UTF-8?Q?Hello_=E2=9C=93?= =?UTF-8?Q?_World?=",
            "Date: Tue, 17 Jun 2025 10:30:00 +0000",
            "Message-ID: <abc@example.com>",
            "In-Reply-To: <parent@example.com>",
            "References: <root@example.com> <parent@example.com>",
            "",
            "Hi Bob,",
            "This is a test.",
        )
        val parsed = MimeParser.parse(message)
        assertEquals("Jane Doe", parsed.headers.fromName)
        assertEquals("jane@example.com", parsed.headers.fromAddress)
        assertEquals("Hello ✓ World", parsed.headers.subject)
        assertEquals("Bob <bob@example.com>", parsed.headers.to)
        assertEquals("<abc@example.com>", parsed.headers.messageId)
        assertEquals("<parent@example.com>", parsed.headers.inReplyTo)
        assertEquals("<root@example.com> <parent@example.com>", parsed.headers.references)
        assertEquals("Hi Bob,\nThis is a test.", parsed.content.text)
        assertEquals("", parsed.content.html)
        assertEquals(1_750_156_200_000L, parsed.headers.dateMillis)
        assertEquals("Hi Bob, This is a test.", parsed.content.preview)
    }

    @Test
    fun decodesBase64AndQuotedPrintable() {
        val base64 = Base64.getMimeEncoder().encodeToString("Hello base64 ✓".toByteArray(Charsets.UTF_8))
        val b64 = raw(
            "From: a@example.com",
            "Subject: b64",
            "Content-Type: text/plain; charset=UTF-8",
            "Content-Transfer-Encoding: base64",
            "",
            base64,
        )
        assertEquals("Hello base64 ✓", MimeParser.parse(b64).content.text)

        val qp = raw(
            "From: a@example.com",
            "Subject: qp",
            "Content-Type: text/plain; charset=UTF-8",
            "Content-Transfer-Encoding: quoted-printable",
            "",
            "Hello =E2=9C=93=0Aline two=",
            "joined",
        )
        assertEquals("Hello ✓\nline twojoined", MimeParser.parse(qp).content.text)
    }

    @Test
    fun readsMultipartAlternativeAndCleansHtml() {
        val message = raw(
            "From: a@example.com",
            "To: b@example.com",
            "Subject: HTML",
            "MIME-Version: 1.0",
            "Content-Type: multipart/alternative; boundary=\"b1\"",
            "",
            "--b1",
            "Content-Type: text/plain; charset=UTF-8",
            "",
            "Plain version",
            "--b1",
            "Content-Type: text/html; charset=UTF-8",
            "Content-Transfer-Encoding: quoted-printable",
            "",
            "<html><body><p>Hello <b>bold</b> <a href=3D\"https://example.com\">link</a></p><img src=3D\"https://tracker.example/p.gif\"><script>alert(1)</script><a href=3D\"javascript:alert(1)\">bad</a></body></html>",
            "--b1--",
        )
        val parsed = MimeParser.parse(message)
        assertEquals("Plain version", parsed.content.text)
        val html = parsed.content.html
        assertTrue(html.contains("https://example.com"))
        assertTrue(html.contains("<b>bold</b>"))
        assertTrue(html.contains("tracker.example"))
        assertEquals(listOf("https://tracker.example/p.gif"), parsed.content.images.map { it.url })
        assertFalse(html.contains("<script"))
        assertFalse(html.contains("alert(1)"))
        assertFalse(html.contains("javascript:"))
        assertTrue(html.contains("bad"))
    }

    @Test
    fun htmlOnlyMessageGetsPlainTextForPreviewAndQuotes() {
        val message = raw(
            "From: a@example.com",
            "Subject: only html",
            "Content-Type: text/html; charset=UTF-8",
            "",
            "<p>Hello <b>there</b></p><p>Second line</p>",
        )
        val parsed = MimeParser.parse(message)
        assertEquals("Hello there Second line", parsed.content.text)
        assertTrue(parsed.content.html.isNotBlank())
    }

    @Test
    fun skipsAttachments() {
        val message = raw(
            "From: a@example.com",
            "Subject: mixed",
            "Content-Type: multipart/mixed; boundary=mix",
            "",
            "--mix",
            "Content-Type: text/plain; charset=UTF-8",
            "",
            "Main body",
            "--mix",
            "Content-Type: text/plain; charset=UTF-8",
            "Content-Disposition: attachment; filename=secret.txt",
            "",
            "Attached text should not show",
            "--mix--",
        )
        val parsed = MimeParser.parse(message)
        assertEquals("Main body", parsed.content.text)
    }

    @Test
    fun encryptedMessageIsMarkedUnsupported() {
        val message = raw(
            "From: a@example.com",
            "Subject: secret",
            "Content-Type: multipart/encrypted; boundary=enc; protocol=\"application/pgp-encrypted\"",
            "",
            "--enc",
            "Content-Type: application/pgp-encrypted",
            "",
            "Version: 1",
            "--enc",
            "Content-Type: application/octet-stream",
            "",
            "ciphertext",
            "--enc--",
        )
        val parsed = MimeParser.parse(message)
        assertEquals(MimeParser.ENCRYPTED_NOTICE, parsed.content.text)
    }

    @Test
    fun handlesMissingSeparatorAndBadEncodingWithoutCrashing() {
        val headerOnly = MimeParser.parse("From: a@example.com\r\nSubject: no body".toByteArray())
        assertEquals("", headerOnly.content.text)
        assertEquals("no body", headerOnly.headers.subject)

        val badBase64 = raw(
            "From: a@example.com",
            "Content-Type: text/plain; charset=UTF-8",
            "Content-Transfer-Encoding: base64",
            "",
            "!!!not-base64!!!",
        )
        assertEquals("", MimeParser.parse(badBase64).content.text)
    }

    @Test
    fun parsesAddressListsAndHeaderDates() {
        val addresses = Addresses.parseList("\"Doe, Jane\" <jane@example.com>, Team: a@example.com, b@example.com; (comment) c@example.com")
        assertEquals(listOf("Doe, Jane", "", "", ""), addresses.map { it.name })
        assertEquals(listOf("jane@example.com", "a@example.com", "b@example.com", "c@example.com"), addresses.map { it.address })
        assertNotNull(MimeParser.parseHeaderDate("Tue, 17 Jun 2025 10:30:00 +0000 (UTC)"))
        assertEquals(1_750_156_200_000L, MimeParser.parseInternalDate("17-Jun-2025 10:30:00 +0000"))
        assertEquals(1_750_156_200_000L, MimeParser.parseInternalDate("17-JUN-2025 10:30:00 +0000"))
        assertEquals("Hi there", MimeParser.cleanHeaderText("Hi\u007f\u0085 there"))
        assertEquals(null, MimeParser.parseHeaderDate("not a date"))
    }
}
