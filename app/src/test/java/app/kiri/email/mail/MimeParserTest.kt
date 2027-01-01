package app.kiri.email.mail

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Base64

class MimeParserTest {
    @Test
    fun unusualSendersAreStillNamed() {
        fun from(value: String) = MimeParser.parseHeaders("From: $value\r\n\r\n".toByteArray(Charsets.UTF_8)).let { it.fromName to it.fromAddress }
        assertEquals("Cron" to "root@server", from("Cron <root@server>"))
        assertEquals("J\u00f6rg" to "j\u00f6rg@ex\u00e4mple.de", from("J\u00f6rg <j\u00f6rg@ex\u00e4mple.de>"))
        assertEquals("Build robot" to "", from("Build robot"))
        assertEquals("Kiri must not try to send to them", null, Addresses.parseUserList("root@server"))
    }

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
        assertEquals("Hello there\n\nSecond line", parsed.content.text)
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

    private fun mixed(vararg parts: List<String>): ByteArray =
        raw("From: a@example.com", "Content-Type: multipart/mixed; boundary=mix", "", *parts.flatMap { listOf("--mix") + it }.toTypedArray(), "--mix--")

    private val photo = listOf("Content-Type: image/jpeg; name=a.jpg", "Content-Disposition: inline; filename=a.jpg", "Content-Transfer-Encoding: base64", "", "AAAA")

    @Test
    fun textAfterAPictureIsKept() {
        val plain = MimeParser.parse(mixed(listOf("Content-Type: text/plain", "", "Before"), photo, listOf("Content-Type: text/plain", "", "After"))).content
        assertEquals("Before\nAfter", plain.text)
        assertEquals("", plain.html)
        assertEquals(1, plain.attachments.size)

        val html = MimeParser.parse(mixed(listOf("Content-Type: text/html", "", "<html><body><p>Before</p></body></html>"), photo, listOf("Content-Type: text/html", "", "<html><body><p>After</p></body></html>"))).content
        assertTrue(html.html.indexOf("Before") in 0 until html.html.indexOf("After"))
        assertTrue(html.text.contains("Before") && html.text.contains("After"))
    }

    @Test
    fun aPlainFooterIsAddedToHtmlMailAsText() {
        val both = listOf(
            "Content-Type: multipart/alternative; boundary=alt", "",
            "--alt", "Content-Type: text/plain", "", "Hello all",
            "--alt", "Content-Type: text/html", "", "<p>Hello <b>all</b></p>",
            "--alt--",
        )
        val content = MimeParser.parse(mixed(both, listOf("Content-Type: text/plain", "", "List <info> & rules"))).content
        assertEquals("Hello all\nList <info> & rules", content.text)
        assertTrue(content.html.contains("<b>all</b>"))
        assertTrue(content.html.contains("List &lt;info&gt; &amp; rules"))
    }

    @Test
    fun twoFormsOfOneTextDoNotShowTwice() {
        val content = MimeParser.parse(mixed(listOf("Content-Type: text/plain", "", "Your order is on its way."), listOf("Content-Type: text/html", "", "<p>Your order is <i>on its way</i>.</p>"))).content
        assertEquals("Your order is on its way.", content.text)
        assertEquals(1, Regex("Your order is").findAll(content.html).count())
    }

    @Test
    fun theStartOfABigMessageStillHasItsText() {
        val whole = mixed(listOf("Content-Type: text/plain", "", "Hello"), listOf("Content-Type: application/pdf; name=big.pdf", "Content-Transfer-Encoding: base64", "", "A".repeat(5000)))
        val content = MimeParser.parse(whole.copyOf(whole.size - 3000)).content
        assertEquals("Hello", content.text)
        assertEquals("big.pdf", content.attachments.single().name)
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

    @Test
    fun decodesEncodedWordsThatStartWithAnEncodedByte() {
        assertEquals("Éric has replied", MimeParser.cleanHeaderText("=?UTF-8?Q?=C3=89ric_has_replied?="))
        assertEquals("🎉 Sale now", MimeParser.cleanHeaderText("=?UTF-8?Q?=F0=9F=8E=89_Sale?= now"))
        assertEquals("Éric", MimeParser.parseHeaders("From: =?UTF-8?Q?=C3=89ric?= <e@example.com>\r\n\r\n".toByteArray()).fromName)
        // A character split between two words, words with a gap, and text that is not a word.
        assertEquals("✓", MimeParser.cleanHeaderText("=?UTF-8?B?4pw=?= =?UTF-8?B?kw==?="))
        assertEquals("a b c", MimeParser.cleanHeaderText("=?UTF-8?Q?a?= b =?UTF-8?Q?c?="))
        assertEquals("=?broken and =?UTF-8?X?a?= x", MimeParser.cleanHeaderText("=?broken and =?UTF-8?X?a?= x"))
        assertEquals("why=?", MimeParser.cleanHeaderText("why=?"))
        assertEquals("", MimeParser.cleanHeaderText("=?UTF-8?Q??="))
    }

    @Test
    fun readsLessCommonCharsets() {
        assertEquals("日本語", MimeParser.cleanHeaderText("=?ISO-2022-JP?B?GyRCRnxLXDhsGyhC?="))
        assertEquals("Příklad", MimeParser.cleanHeaderText("=?windows-1250?Q?P=F8=EDklad?="))
        assertEquals("Türkçe ş", MimeParser.cleanHeaderText("=?iso-8859-9?Q?T=FCrk=E7e_=FE?="))
        assertEquals("한국", MimeParser.cleanHeaderText("=?ks_c_5601-1987?B?x9GxuQ==?="))
        assertEquals("ok", MimeParser.cleanHeaderText("=?no-such-charset?Q?ok?="))
    }

    @Test
    fun readsPartsWithoutHeadersAndBase64WithAFooter() {
        val bare = raw("Content-Type: multipart/mixed; boundary=b", "", "--b", "", "First paragraph.", "", "Second paragraph.", "--b--")
        assertEquals("First paragraph.\n\nSecond paragraph.", MimeParser.parse(bare).content.text)
        val footer = raw("Content-Type: text/plain", "Content-Transfer-Encoding: base64", "", "SGVsbG8gd29ybGQ=", "", "_____", "My list")
        assertEquals("Hello world\n_____\nMy list", MimeParser.parse(footer).content.text)
    }

    @Test
    fun keepsJoinersAndDropsHiddenCharacters() {
        val text = "می\u200Cخواهم 👩\u200D💻 exam\u00ADple a\u202Eb"
        val message = raw("Subject: a\u202Eb", "Content-Type: text/plain; charset=UTF-8", "", text)
        assertEquals("می\u200Cخواهم 👩\u200D💻 example ab", MimeParser.parse(message).content.text)
        assertEquals("ab", MimeParser.parse(message).headers.subject)
    }

    private fun textOf(type: String, body: ByteArray): String =
        MimeParser.parse("$type\r\n\r\n".toByteArray() + body).content.text

    @Test
    fun wronglyLabelledTextIsReadAsTheSenderMeantIt() {
        val quote = byteArrayOf(0x49, 0x74, 0x92.toByte(), 0x73)
        assertEquals("It\u2019s", textOf("Content-Type: text/plain; charset=iso-8859-1", quote))
        assertEquals("It\u2019s", textOf("Content-Type: text/plain; charset=us-ascii", quote))
        assertEquals("It\u2019s", textOf("Subject: x", quote))
        assertEquals("caf\u00e9", textOf("Content-Type: text/plain; charset=us-ascii", "caf\u00e9".toByteArray()))
        assertEquals("caf\u00e9", textOf("Content-Type: text/plain; charset=made-up", "caf\u00e9".toByteArray()))
        val html = "<html><head><meta charset=\"windows-1251\"></head><body>\u043c\u0438\u0440</body></html>"
        assertEquals("\u043c\u0438\u0440", textOf("Content-Type: text/html", html.toByteArray(java.nio.charset.Charset.forName("windows-1251"))))
    }

    @Test
    fun linesThatTheSendersAppWrappedAreJoined() {
        val flowed = "Content-Type: text/plain; charset=utf-8; format=flowed"
        assertEquals("One long paragraph here.\nNext.", textOf(flowed, "One long \r\nparagraph here.\r\nNext.\r\n".toByteArray()))
        assertEquals("> Quoted and long\nMine", textOf(flowed, "> Quoted \r\n> and long\r\nMine\r\n".toByteArray()))
        assertEquals("Bye \n-- \nAnn".replace(" \n--", "\n--").lines(), textOf(flowed, "Bye\r\n-- \r\nAnn".toByteArray()).lines())
        assertEquals("longword", textOf("$flowed; delsp=yes", "long \r\nword".toByteArray()))
        assertEquals("a \nb", textOf("Content-Type: text/plain", "a \r\nb".toByteArray()))
    }

    @Test
    fun foldersWithoutFlagsAreKnownInOtherLanguages() {
        val boxes = listOf("INBOX", "Gesendet", "Entw&APw-rfe", "Papierkorb", "Archiv").map { MailboxInfo(it, emptySet(), "/") }
        val found = ImapWire.specialFolders(boxes)
        assertEquals(listOf("Archive", "Drafts", "Sent", "Trash"), found.keys.map { it.key }.sorted())
        assertEquals("Entw&APw-rfe", found.entries.first { it.key.key == "Drafts" }.value)
    }

    /** Nothing in a message may take more time than its size allows, or one mail stops every sync. */
    @Test
    fun hostileMailIsReadInTime() {
        val spaces = " ".repeat(200_000)
        val digits = "1".repeat(200_000)
        fun html(body: String) = "Content-Type: text/html\r\n\r\n${body}hi".toByteArray()
        val pieces = listOf("url(", "url('", "src=", "src='", "width:", "width:1", ";", "@import", "expression", "&", "<", "=", "(", "cid:", "style=\"")
        val mails = mutableListOf(
            html("<style>a{b:url($spaces x y}</style>"),
            html("<img src='https://a.example/x.png' style='width:5${spaces}x'>"),
            html("<img src='https://a.example/x.png' style='width:${digits}x'>"),
            html("<img src='https://a.example/x.png' width='${digits}x'>"),
            ("Content-Type: multipart/related; boundary=b\r\n\r\n--b\r\nContent-Type: text/html\r\n\r\n<img src=${spaces}z>\r\n--b\r\n" +
                "Content-Type: image/png\r\nContent-ID: <p>\r\n\r\nabc\r\n--b--").toByteArray(),
        )
        for (piece in pieces) {
            mails += html("<style>" + piece.repeat(60_000) + "</style>")
            mails += html("<style>" + (piece + "  ").repeat(40_000) + "</style>")
            mails += html("<img src='https://a.example/x.png' style=\"" + piece.replace("\"", "").repeat(60_000) + "\">")
            mails += html("<p>" + piece.repeat(60_000) + "</p>")
        }
        val slow = mutableListOf<Int>()
        for ((index, mail) in mails.withIndex()) {
            var done = false
            val reader = Thread(null, { MimeParser.parse(mail); done = true }, "reader", 1_000_000).apply { isDaemon = true; start() }
            reader.join(8_000)
            if (!done) slow += index
        }
        assertEquals("Mails that take too long", emptyList<Int>(), slow)
    }

    @Test
    fun sizesInStylesAreStillRead() {
        fun shown(style: String) = "<img" in MimeParser.parse("Content-Type: text/html\r\n\r\n<p>a</p><img src='https://a.example/x.png' $style>".toByteArray()).content.html
        assertFalse(shown("style='color:red; width : 1px !important; height:20px'"))
        assertFalse(shown("style='height:.5px'"))
        assertFalse(shown("width='1'"))
        assertFalse(shown("height='0.0px'"))
        assertTrue(shown("style='width:100%;height:12.5px'"))
        assertTrue(shown("width='20'"))
        val css = MimeParser.parse("Content-Type: text/html\r\n\r\n<style>a{background:url( 'https://a.example/b.png' )}b{background:url(http://x.example/c.png)}</style>x".toByteArray()).content
        assertEquals(listOf("https://a.example/b.png"), css.images.map { it.url })
        assertFalse("x.example" in css.html)
    }

    @Test
    fun picturesInTheTextAreListedAfterTheFiles() {
        val raw = ("Content-Type: multipart/mixed; boundary=a\r\n\r\n--a\r\nContent-Type: multipart/related; boundary=b\r\n\r\n--b\r\nContent-Type: text/html\r\n\r\n" +
            "<img src=\"cid:p1\">\r\n--b\r\nContent-Type: image/png; name=shot.png\r\nContent-ID: <p1>\r\nContent-Transfer-Encoding: base64\r\n\r\nAQIDBA==\r\n--b--\r\n" +
            "--a\r\nContent-Type: application/pdf; name=a.pdf\r\nContent-Transfer-Encoding: base64\r\n\r\nCQk=\r\n--a--\r\n").toByteArray()
        val files = MimeParser.parse(raw).content.attachments
        assertEquals(listOf("a.pdf" to false, "shot.png" to true), files.map { it.name to it.inText })
        assertArrayEquals(byteArrayOf(9, 9), MimeParser.attachmentBytes(raw, 0))
        assertArrayEquals(byteArrayOf(1, 2, 3, 4), MimeParser.attachmentBytes(raw, 1))
        assertEquals(null, MimeParser.attachmentBytes(raw, 2))
        assertEquals(files, Attachments.decode(Attachments.encode(files)))
    }

    @Test
    fun mailThatWasMovedKeepsTheDateItWasWritten() {
        val day = 24L * 60 * 60 * 1000
        val received = 1_750_000_000_000
        assertEquals(received, MimeParser.messageDate(received, received - 2 * day))
        assertEquals(received - 400 * day, MimeParser.messageDate(received, received - 400 * day))
        // A sender cannot put a message on top of the list, or write a date that makes no sense.
        assertEquals(received, MimeParser.messageDate(received, received + 90 * day))
        assertEquals(received, MimeParser.messageDate(received, 0))
        assertEquals(5L, MimeParser.messageDate(null, 5))
        assertEquals(null, MimeParser.messageDate(null, null))
    }

    /** Damaged mail must never end in an error. The same start gives the same mail, so a failure can be repeated. */
    @Test
    fun damagedMailIsStillRead() {
        val whole = "From: =?utf-8?q?J=C3=B6rg?= <a@b.co>\r\nTo: \"X, Y\" <c@d.co>, g: e@f.co;\r\nSubject: =?iso-8859-1?B?SGk=?=\r\n" +
            "Date: Mon, 16 Jun 2025 10:00:00 +0000\r\nMessage-ID: <x@y>\r\nReferences: <a@b> <c@d>\r\nContent-Type: multipart/mixed; boundary=\"b\"\r\n\r\n" +
            "--b\r\nContent-Type: multipart/alternative; boundary=c\r\n\r\n--c\r\nContent-Type: text/plain; charset=utf-8; format=flowed; delsp=yes\r\n" +
            "Content-Transfer-Encoding: quoted-printable\r\n\r\nHi =C3=A9 \r\n> q =\r\nx\r\n--c\r\nContent-Type: text/html\r\n\r\n" +
            "<style>a{width:1px;b:url('https://a.b/c.png')}</style><p style=\"height:0\">x<img src=cid:p width=1><a href='https://a.b'>l</a></p>\r\n--c--\r\n" +
            "--b\r\nContent-Type: image/png; name*0*=utf-8''a%20; name*1=b.png\r\nContent-ID: <p>\r\nContent-Transfer-Encoding: base64\r\n\r\nAQID\r\n--b--\r\n"
        val pieces = listOf("\r\n", "--b", "--c--", "=?", "?=", "\"", "<", ">", "(", ")", ";", "=", "\u0000", "%", "*", "url(", "<div>", "&#x110000;", "charset=utf-16", "\r\n\r\n", "cid:", "base64", "=C3")
        val random = java.util.Random(7)
        repeat(6_000) { round ->
            val text = StringBuilder(whole)
            repeat(1 + random.nextInt(8)) {
                val at = random.nextInt(text.length)
                when (random.nextInt(4)) {
                    0 -> text.insert(at, pieces[random.nextInt(pieces.size)].repeat(1 + random.nextInt(20)))
                    1 -> text.delete(at, minOf(text.length - 1, at + random.nextInt(30)).coerceAtLeast(at))
                    2 -> text.setCharAt(at, random.nextInt(256).toChar())
                    else -> text.insert(at, text.substring(at, minOf(text.length, at + random.nextInt(200))))
                }
            }
            val raw = text.toString().toByteArray(Charsets.ISO_8859_1)
            val content = MimeParser.parse(raw).content
            for (index in content.attachments.indices) assertTrue("File $index of mail $round is missing", MimeParser.attachmentBytes(raw, index) != null)
            assertEquals("Files of mail $round", content.attachments, Attachments.decode(Attachments.encode(content.attachments)))
            assertFalse("Mail $round", content.html.contains("<script", ignoreCase = true))
        }
    }
}
