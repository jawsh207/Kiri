package app.mail.letter.mail

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class HtmlSanitizerTest {
    @Test
    fun keepsFormattingAndSafeLinks() {
        val clean = HtmlSanitizer.sanitize(
            """<p>Hello <b>bold</b> <a href="https://example.com/page">ok</a> <a href="mailto:me@example.com">mail</a></p>""",
        )
        assertFalse(clean.remoteBlocked)
        assertTrue(clean.html.contains("<b>bold</b>"))
        assertTrue(clean.html.contains("https://example.com/page"))
        assertTrue(clean.html.contains("mailto:me@example.com"))
        assertTrue(clean.html.contains("noopener"))
    }

    @Test
    fun stripsDangerousContentAndRemoteResources() {
        val raw = """
            <html><head><style>body{background:url(https://track.example/x.png)}</style></head>
            <body onload="evil()"><script>steal()</script><img src="https://track.example/p.gif">
            <iframe src="https://evil.example"></iframe><form action="https://evil.example"><input></form>
            <p onclick="x()">Safe text</p><a href="javascript:alert(1)">bad link</a>
            <a href="//evil.example/rel">relative</a><a href="data:text/html,hi">data</a></body></html>
        """.trimIndent()
        val clean = HtmlSanitizer.sanitize(raw)
        assertTrue(clean.remoteBlocked)
        val out = clean.html.lowercase()
        assertFalse(out.contains("<script"))
        assertFalse(out.contains("<style"))
        assertFalse(out.contains("<img"))
        assertFalse(out.contains("<iframe"))
        assertFalse(out.contains("<form"))
        assertFalse(out.contains("onclick"))
        assertFalse(out.contains("onload"))
        assertFalse(out.contains("javascript:"))
        assertFalse(out.contains("evil.example"))
        assertFalse(out.contains("track.example"))
        assertFalse(out.contains("data:text"))
        assertTrue(out.contains("safe text"))
        assertTrue(out.contains("bad link"))
        assertTrue(out.contains("relative"))
    }

    @Test
    fun flagsRemoteOnlyWhenSomethingWasBlocked() {
        assertFalse(HtmlSanitizer.sanitize("<p>Plain <b>text</b></p>").remoteBlocked)
        assertTrue(HtmlSanitizer.sanitize("<p style=\"background:url(https://x.example/a.png)\">Hi</p>").remoteBlocked)
        assertTrue(HtmlSanitizer.sanitize("<p>Hi</p><img src=\"cid:inline\">").remoteBlocked)
    }

    @Test
    fun safeLinkCheckAllowsOnlyHttpHttpsAndMailto() {
        assertTrue(HtmlSanitizer.isSafeLink("https://example.com"))
        assertTrue(HtmlSanitizer.isSafeLink("http://example.com/path?q=1"))
        assertTrue(HtmlSanitizer.isSafeLink("mailto:user@example.com?subject=Hi"))
        assertFalse(HtmlSanitizer.isSafeLink("javascript:alert(1)"))
        assertFalse(HtmlSanitizer.isSafeLink("data:text/html,<b>x</b>"))
        assertFalse(HtmlSanitizer.isSafeLink("file:///etc/passwd"))
        assertFalse(HtmlSanitizer.isSafeLink("content://provider/x"))
        assertFalse(HtmlSanitizer.isSafeLink("https://"))
        assertFalse(HtmlSanitizer.isSafeLink("https://exa mple.com"))
        assertFalse(HtmlSanitizer.isSafeLink("mailto:not-an-address"))
        assertFalse(HtmlSanitizer.isSafeLink(" //example.com"))
    }

    @Test
    fun convertsCleanHtmlToPlainText() {
        assertEquals("Hello world Second line", HtmlSanitizer.toPlainText("<p>Hello <b>world</b></p><p>Second line</p>"))
    }
}

class AddressesTest {
    @Test
    fun checksValidAddresses() {
        assertTrue(Addresses.isValid("user@example.com"))
        assertTrue(Addresses.isValid("first.last+tag@sub.example.co.uk"))
        assertFalse(Addresses.isValid("user@example"))
        assertFalse(Addresses.isValid("user@@example.com"))
        assertFalse(Addresses.isValid("user@example.com\r\nBcc: evil@example.com"))
        assertFalse(Addresses.isValid(".user@example.com"))
        assertFalse(Addresses.isValid("us..er@example.com"))
        assertFalse(Addresses.isValid(""))
    }

    @Test
    fun parsesDisplayNamesQuotesCommentsGroupsAndEncodedWords() {
        val list = Addresses.parseList(
            "\"Doe, Jane\" <jane@example.com>, Team: a@example.com, b@example.com;, (comment) c@example.com, Bob <bob@example.com>",
        )
        assertEquals(listOf("Doe, Jane", "", "", "", "Bob"), list.map { it.name })
        assertEquals(listOf("jane@example.com", "a@example.com", "b@example.com", "c@example.com", "bob@example.com"), list.map { it.address })
        assertEquals("Doe, Jane <jane@example.com>", list.first().format())
        assertEquals("c@example.com", list[3].format())
        assertTrue(Addresses.parseList("not an address, also bad").isEmpty())
        assertTrue(Addresses.parseList("").isEmpty())
    }

    @Test
    fun userTypedRecipientsMustAllBeValid() {
        assertEquals(emptyList<MailAddress>(), Addresses.parseUserList("   "))
        assertEquals(listOf("a@example.com", "b@example.com"), Addresses.parseUserList("Alice <a@example.com>, b@example.com")!!.map { it.address })
        assertNull(Addresses.parseUserList("good@example.com, not-valid"))
        assertNull(Addresses.parseUserList("good@example.com\r\nBcc: evil@example.com"))
        assertNull(Addresses.parseUserList("<a@example.com>, <b@example.com> extra"))
    }
}

class ImapWireTest {
    @Test
    fun quotesStringsAndRefusesNewlines() {
        assertEquals("\"a b\"", ImapWire.quote("a b"))
        assertEquals("\"a\\\"b\\\\c\"", ImapWire.quote("a\"b\\c"))
        var failed = false
        try {
            ImapWire.quote("x\r\nLOGOUT")
        } catch (_: MailException) {
            failed = true
        }
        assertTrue(failed)
    }

    @Test
    fun readsFetchMetadataSearchAndUidValidity() {
        val meta = ImapWire.parseFetchMeta("* 12 FETCH (UID 42 FLAGS (\\Seen \\Flagged) RFC822.SIZE 1234 INTERNALDATE \"17-Jun-2025 10:30:00 +0000\" BODY[HEADER.FIELDS (FROM)] )")
        assertNotNull(meta)
        assertEquals(42L, meta!!.uid)
        assertEquals(setOf("\\SEEN", "\\FLAGGED"), meta.flags)
        assertEquals(1234L, meta.sizeBytes)
        assertEquals("17-Jun-2025 10:30:00 +0000", meta.internalDate)
        assertEquals(listOf(3L, 9L, 12L), ImapWire.parseSearch(listOf("* SEARCH 3 9 12", "A0001 OK done")))
        assertEquals(99L, ImapWire.parseUidValidity(listOf("* OK [UIDVALIDITY 99] UIDs valid")))
        assertEquals(7, ImapWire.parseExists(listOf("* 7 EXISTS")))
    }

    @Test
    fun findsSpecialUseSentMailbox() {
        val lines = listOf(
            "* LIST (\\HasNoChildren) \"/\" \"INBOX\"",
            "* LIST (\\HasNoChildren \\Sent) \"/\" \"Sent Items\"",
            "* LIST (\\HasNoChildren \\Drafts) \"/\" Drafts",
        )
        assertEquals("Sent Items", ImapWire.sentFolderFromList(lines))
        assertNull(ImapWire.sentFolderFromList(listOf("* LIST (\\HasNoChildren) \"/\" \"INBOX\"")))
    }
}

class OutgoingMailTest {
    private val account = app.mail.letter.data.Account(
        id = "id", email = "me@example.com", displayName = "Jöhn Doe",
        imapHost = "imap.example.com", imapPort = 993, imapTls = app.mail.letter.data.TlsMode.Implicit,
        smtpHost = "smtp.example.com", smtpPort = 465, smtpTls = app.mail.letter.data.TlsMode.Implicit,
        sentFolder = "Sent", createdAt = 0L,
    )

    @Test
    fun buildsMessageWithoutLeakingBccOrHeaderInjection() {
        val draft = app.mail.letter.data.OutgoingDraft(
            to = listOf(MailAddress("Alice", "alice@example.com")),
            cc = listOf(MailAddress("", "carol@example.com")),
            bcc = listOf(MailAddress("", "hidden@example.com")),
            subject = "Hello\r\nBcc: evil@example.com",
            body = "Line one.\r\n.Leading dot\r\nLine three ✓",
            inReplyTo = "<orig@example.com>\r\nX-Evil: 1",
            references = "<first@example.com> <orig@example.com>",
        )
        val built = OutgoingMail.build(account, draft)
        val text = String(built.bytes, Charsets.UTF_8)
        val headerPart = text.substringBefore("\r\n\r\n")
        assertFalse(text.contains("hidden@example.com"))
        assertFalse(headerPart.contains("\r\nBcc:"))
        assertFalse(headerPart.contains("X-Evil"))
        assertTrue(headerPart.contains("From: =?UTF-8?B?"))
        assertTrue(headerPart.contains("<me@example.com>"))
        assertTrue(headerPart.contains("To: Alice <alice@example.com>"))
        assertTrue(headerPart.contains("Cc: carol@example.com>") || headerPart.contains("Cc: carol@example.com"))
        assertTrue(headerPart.contains("In-Reply-To: <orig@example.com>"))
        assertTrue(headerPart.contains("References: <first@example.com> <orig@example.com>"))
        assertTrue(headerPart.contains("Message-ID: <${built.messageId.removeSurrounding("<", ">")}>"))
        assertTrue(built.messageId.endsWith("@example.com>"))
        assertTrue(headerPart.contains("Content-Transfer-Encoding: base64"))
        val body = text.substringAfter("\r\n\r\n")
        val decoded = String(java.util.Base64.getMimeDecoder().decode(body), Charsets.UTF_8)
        assertEquals("Line one.\r\n.Leading dot\r\nLine three ✓", decoded)
    }

    @Test
    fun rejectsDraftWithoutRecipients() {
        val draft = app.mail.letter.data.OutgoingDraft(to = emptyList(), subject = "x", body = "y")
        var failed = false
        try {
            OutgoingMail.build(account, draft)
        } catch (_: MailException) {
            failed = true
        }
        assertTrue(failed)
    }

    @Test
    fun dotStuffingDoublesLeadingDots() {
        val input = "a\r\n.b\r\n..c\r\n.end".toByteArray()
        val output = String(SmtpClient.stuffDots(input))
        assertEquals("a\r\n..b\r\n...c\r\n..end", output)
        assertEquals("..leading dot", String(SmtpClient.stuffDots(".leading dot".toByteArray())))
    }
}

class ReplyAndPresetsTest {
    private val account = app.mail.letter.data.Account(
        id = "id", email = "me@example.com", displayName = "Me",
        imapHost = "imap.example.com", imapPort = 993, imapTls = app.mail.letter.data.TlsMode.Implicit,
        smtpHost = "smtp.example.com", smtpPort = 465, smtpTls = app.mail.letter.data.TlsMode.Implicit,
        sentFolder = "Sent", createdAt = 0L,
    )

    private fun message(folder: app.mail.letter.data.Folder, fromName: String, from: String, to: String, cc: String) =
        app.mail.letter.data.FullMessage(
            summary = app.mail.letter.data.MessageSummary(
                id = "m", accountId = "id", folder = folder, uid = 1L,
                fromName = fromName, fromAddress = from, to = to, cc = cc,
                subject = "Plan", preview = "", dateMillis = 1_750_156_200_000L, read = true, starred = false,
                hasBody = true, hasHtml = false, remoteBlocked = false,
                messageId = "<m@example.com>", inReplyTo = "", references = "<root@example.com>",
                sizeBytes = 10,
            ),
            bodyText = "Hello\nWorld",
            bodyHtml = "",
        )

    @Test
    fun replyTargetsSenderAndQuotesPlainText() {
        val seed = Reply.seed(message(app.mail.letter.data.Folder.Inbox, "Alice", "alice@example.com", "Me <me@example.com>", "carol@example.com"), account, all = false)
        assertEquals("Alice <alice@example.com>", seed.to)
        assertEquals("", seed.cc)
        assertEquals("Re: Plan", seed.subject)
        assertTrue(seed.body.endsWith("> Hello\n> World\n"))
        assertTrue(seed.body.contains("Alice wrote:"))
        assertEquals("<m@example.com>", seed.inReplyTo)
        assertEquals("<root@example.com> <m@example.com>", seed.references)
    }

    @Test
    fun replyAllKeepsOthersAndDropsMe() {
        val seed = Reply.seed(message(app.mail.letter.data.Folder.Inbox, "Alice", "alice@example.com", "Me <me@example.com>, Bob <bob@example.com>", "carol@example.com"), account, all = true)
        assertEquals("Alice <alice@example.com>", seed.to)
        assertEquals("Bob <bob@example.com>, carol@example.com", seed.cc)
    }

    @Test
    fun replyToSentCopyGoesToRecipients() {
        val seed = Reply.seed(message(app.mail.letter.data.Folder.Sent, "Me", "me@example.com", "Alice <alice@example.com>, Bob <bob@example.com>", "carol@example.com"), account, all = true)
        assertEquals("Alice <alice@example.com>, Bob <bob@example.com>", seed.to)
        assertEquals("carol@example.com", seed.cc)
    }

    @Test
    fun mailtoLinkBecomesComposeFields() {
        val seed = Mailto.parse("mailto:alice@example.com?subject=Hello%20there&body=Line%201%0ALine%202&cc=bob%2Btag@example.com")
        assertNotNull(seed)
        assertEquals("alice@example.com", seed!!.to)
        assertEquals("bob+tag@example.com", seed.cc)
        assertEquals("Hello there", seed.subject)
        assertEquals("Line 1\nLine 2", seed.body)
        assertNull(Mailto.parse("mailto:bad"))
        assertNull(Mailto.parse("https://example.com"))
    }

    @Test
    fun presetsFollowTheEmailDomain() {
        val gmail = Presets.forEmail("Someone@Gmail.com")
        assertNotNull(gmail)
        assertEquals("imap.gmail.com", gmail!!.imapHost)
        assertEquals(465, gmail.smtpPort)
        assertEquals(PasswordHint.Gmail, gmail.hint)
        assertEquals(PasswordHint.Outlook, Presets.forEmail("a@outlook.com")?.hint)
        assertNull(Presets.forEmail("a@unknown.example"))
    }
}
