package app.kiri.email.mail

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class HtmlSanitizerTest {
    @Test
    fun plainTextKeepsLineBreaks() {
        val html = "<div>Hi Bob,</div><p>See you\nat 5.<br>Bring keys.</p><ul><li>One</li><li>Two</li></ul><table><tr><td>A</td><td>B</td></tr></table>"
        assertEquals("Hi Bob,\nSee you at 5.\nBring keys.\n\n- One\n- Two\nA B", HtmlSanitizer.toPlainText(html))
        val indented = "<div>\n  <div>One</div>\n  <div>Two</div>\n  <table>\n <tr>\n <td><div>A</div></td>\n <td>B</td>\n </tr>\n <tr><td>C</td></tr>\n</table>\n</div>"
        assertEquals("One\nTwo\nA\nB\nC", HtmlSanitizer.toPlainText(indented))
        assertEquals("Hello big world", HtmlSanitizer.toPlainText("<p>Hello <b>big</b> <i>world</i></p>"))
    }

    @Test
    fun textInsideAFormIsKept() {
        val html = HtmlSanitizer.sanitize("<form action='https://x.example/'><p>Your code is 123</p><input name='a'><button>Go</button></form>").html
        assertTrue(html.contains("Your code is 123"))
        assertFalse(html.contains("<form") || html.contains("<input") || html.contains("<button"))
    }

    @Test
    fun keepsFormattingStylesAndSafeLinks() {
        val clean = HtmlSanitizer.sanitize(
            """<div class="footer" style="font-size:11px;color:#666666"><p>Hello <b>bold</b> <a href="https://example.com/page">ok</a> <a href="mailto:me@example.com">mail</a></p><table><tr><td>One</td><td>Two</td></tr></table></div>""",
        )
        assertTrue(clean.images.isEmpty())
        val out = clean.html
        assertTrue(out.contains("<b>bold</b>"))
        assertTrue(out.contains("font-size:11px"))
        assertTrue(out.contains("color:#666666"))
        assertTrue(out.contains("class=\"footer\""))
        assertTrue(out.contains("<table>"))
        assertTrue(out.contains("<td>One</td>"))
        assertTrue(out.contains("https://example.com/page"))
        assertTrue(out.contains("mailto:me@example.com"))
        assertTrue(out.contains("noopener"))
        assertTrue(out.contains("name=\"viewport\""))
    }

    @Test
    fun stripsScriptsFormsHandlersAndUnsafeLinks() {
        val raw = """
            <html><head><style>body{background:url(https://www.google-analytics.com/x.png)}</style></head>
            <body onload="evil()"><script>steal()</script><img src="https://www.google-analytics.com/collect">
            <iframe src="https://evil.example"></iframe><form action="https://evil.example"><input></form>
            <p onclick="x()" style="behavior:url(x); color: red">Safe text</p>
            <a href="javascript:alert(1)">bad link</a><a href="//evil.example/rel">relative</a>
            <a href="data:text/html,hi">data</a></body></html>
        """.trimIndent()
        val clean = HtmlSanitizer.sanitize(raw)
        assertTrue(clean.images.isEmpty())
        val out = clean.html.lowercase()
        assertFalse(out.contains("<script"))
        assertFalse(out.contains("<iframe"))
        assertFalse(out.contains("<form"))
        assertFalse(out.contains("onclick"))
        assertFalse(out.contains("onload"))
        assertFalse(out.contains("javascript:"))
        assertFalse(out.contains("evil.example"))
        assertFalse(out.contains("google-analytics.com"))
        assertFalse(out.contains("behavior"))
        assertFalse(out.contains("data:text"))
        assertTrue(out.contains("safe text"))
        assertTrue(out.contains("color: red"))
        assertTrue(out.contains("bad link"))
        assertTrue(out.contains("relative"))
    }

    @Test
    fun keepsRemoteImagesForShowButtonAndBlocksOthers() {
        val raw = """<p>Logo <img src="https://cdn.example/a.png" alt="Logo"> """ +
            """<img src="http://plain.example/b.png"><img src="data:image/png;base64,AAAA">""" +
            """<img src="https://user:pass@cdn.example/c.png"></p>"""
        val clean = HtmlSanitizer.sanitize(raw)
        assertEquals(listOf(RemoteImage("https://cdn.example/a.png", "Logo")), clean.images)
        assertTrue(clean.html.contains("src=\"https://cdn.example/a.png\""))
        assertTrue(clean.html.contains("alt=\"Logo\""))
        assertFalse(clean.html.contains("plain.example"))
        assertFalse(clean.html.contains("data:image"))
        assertFalse(clean.html.contains("user:pass"))
    }

    @Test
    fun removesTrackingPixelsAndTrackerUrls() {
        val raw = """<img src="https://cdn.example/pixel.gif" width="1" height="1">""" +
            """<img src="https://cdn.example/hidden.png" style="display: none">""" +
            """<img src="https://cdn.example/hidden-attr.png" hidden>""" +
            """<img src="https://cdn.example/important.png" style="width: 1px !important; height: 1px !important">""" +
            """<img src="https://www.google-analytics.com/collect?v=1">""" +
            """<img src="https://www.google-analytics.com./collect?v=1">""" +
            """<img src="https://cdn.example/a.png" width="200" height="80">"""
        val clean = HtmlSanitizer.sanitize(raw)
        assertEquals(listOf(RemoteImage("https://cdn.example/a.png", "")), clean.images)
        assertTrue(clean.html.contains("https://cdn.example/a.png"))
        assertFalse(clean.html.contains("pixel.gif"))
        assertFalse(clean.html.contains("hidden.png"))
        assertFalse(clean.html.contains("hidden-attr.png"))
        assertFalse(clean.html.contains("important.png"))
        assertFalse(clean.html.contains("google-analytics"))
        assertTrue(HtmlSanitizer.isTrackerUrl("https://www.google-analytics.com/collect"))
        assertTrue(HtmlSanitizer.isTrackerUrl("https://www.google-analytics.com./collect"))
        assertFalse(HtmlSanitizer.isTrackerUrl("https://cdn.example/a.png"))
        assertFalse(HtmlSanitizer.isTrackerUrl("https://notfacebook.com/tr/x"))
        assertFalse(HtmlSanitizer.isTrackerUrl("https://mysendgrid.net/wf/open"))
    }

    @Test
    fun keepsQuotedCssImageUrlWithParenthesis() {
        val raw = """<div style='background-image:url("https://cdn.example/a)b.png")'>Hi</div>"""
        val clean = HtmlSanitizer.sanitize(raw)
        assertEquals(listOf(RemoteImage("https://cdn.example/a)b.png", "")), clean.images)
        assertTrue(clean.html.contains("a)b.png"))
    }

    @Test
    fun canonicalizesImageUrlsAndChecksRequests() {
        val raw = """<img src="https://CDN.Example:443/a/../b.png#part" alt="Pic">"""
        val clean = HtmlSanitizer.sanitize(raw)
        val url = "https://cdn.example/b.png"
        assertEquals(listOf(RemoteImage(url, "Pic")), clean.images)
        assertTrue(clean.html.contains("src=\"$url\""))
        assertEquals("https://cdn.example/a.png", HtmlSanitizer.canonicalImageUrl("https://CDN.Example:443/a.png"))
        assertTrue(HtmlSanitizer.isAllowedImageRequest("GET", "https://CDN.Example:443/a/../b.png#x", true, setOf(url)))
        assertFalse(HtmlSanitizer.isAllowedImageRequest("GET", url, false, setOf(url)))
        assertFalse(HtmlSanitizer.isAllowedImageRequest("POST", url, true, setOf(url)))
        assertFalse(HtmlSanitizer.isAllowedImageRequest("GET", "https://cdn.example/other.png", true, setOf(url)))
        assertFalse(
            HtmlSanitizer.isAllowedImageRequest(
                "GET",
                "https://www.google-analytics.com/collect",
                true,
                setOf("https://www.google-analytics.com/collect"),
            ),
        )
        assertEquals(listOf(RemoteImage("https://cdn.example/c.png", "")), RemoteImages.decode("https://CDN.Example:443/c.png\t"))
        assertEquals(emptyList<RemoteImage>(), RemoteImages.decode("https://www.google-analytics.com/collect\t"))
    }

    @Test
    fun dropsTrackerPixelFromFullMessageHtml() {
        val raw = "<html><head><style>.footer { font-size: 11px; color: #667788; }</style></head><body>\n" +
            "<p>Hello WebView body.</p>\n" +
            "<img src=\"https://www.google-analytics.com/collect?x=1\" width=\"1\" height=\"1\">\n" +
            "<p>Picture below:</p>\n" +
            "<img src=\"https://10.0.2.2:8443/sample.png\" width=\"240\" height=\"80\" alt=\"Sample chart\">\n" +
            "<p class=\"footer\">Small styled footer line.</p>\n" +
            "</body></html>"
        val clean = HtmlSanitizer.sanitize(raw)
        assertEquals(listOf(RemoteImage("https://10.0.2.2:8443/sample.png", "Sample chart")), clean.images)
        assertFalse(clean.html.contains("google-analytics"))
        assertTrue(clean.html.contains("https://10.0.2.2:8443/sample.png"))
    }

    @Test
    fun keepsCssImagesButDropsCssTrackersAndImports() {
        val raw = """<style>.hero { background-image: url("https://cdn.example/bg.png"); } """ +
            """@import url(https://evil.example/x.css); .t { background:url(https://doubleclick.net/x.gif) }</style>""" +
            """<div style="background:url(https://cdn.example/c.png); color: red">Hi</div>""" +
            """<div style="background:url(https://www.google-analytics.com/x.gif)">Ad</div>"""
        val clean = HtmlSanitizer.sanitize(raw)
        assertEquals(setOf("https://cdn.example/bg.png", "https://cdn.example/c.png"), clean.images.map { it.url }.toSet())
        assertTrue(clean.html.contains("https://cdn.example/bg.png"))
        assertTrue(clean.html.contains("https://cdn.example/c.png"))
        assertFalse(clean.html.contains("evil.example"))
        assertFalse(clean.html.contains("doubleclick"))
        assertFalse(clean.html.contains("google-analytics"))
        assertTrue(clean.html.contains("color: red"))
        assertTrue(clean.html.contains("<style>"))
    }

    @Test
    fun capsRemoteImages() {
        val raw = (1..150).joinToString("") { "<img src=\"https://cdn.example/$it.png\">" }
        val clean = HtmlSanitizer.sanitize(raw)
        assertEquals(HtmlSanitizer.MAX_IMAGES, clean.images.size)
        assertEquals(HtmlSanitizer.MAX_IMAGES, Regex("<img").findAll(clean.html).count())
    }

    @Test
    fun styleOnlyMessageIsNotMarkedAsRemote() {
        val clean = HtmlSanitizer.sanitize("<style>.footer { font-size: 12px }</style><p class=\"footer\">Hi</p>")
        assertTrue(clean.images.isEmpty())
        assertTrue(clean.html.contains("font-size: 12px"))
        assertTrue(clean.html.contains("class=\"footer\""))
    }

    @Test
    fun remoteImageCodecRoundTripsSafeHttpsOnly() {
        val list = listOf(RemoteImage("https://cdn.example/a.png", "Logo\tone"), RemoteImage("https://cdn.example/b.png", ""))
        val encoded = RemoteImages.encode(list)
        assertEquals(listOf(list[0].copy(alt = "Logo one"), list[1]), RemoteImages.decode(encoded))
        assertEquals(emptyList<RemoteImage>(), RemoteImages.decode("http://plain.example/a.png\tNo\nhttps://cdn.example/c.png"))
        assertNotNull(HtmlSanitizer.canonicalImageUrl("https://cdn.example/a.png"))
        assertNull(HtmlSanitizer.canonicalImageUrl("http://cdn.example/a.png"))
        assertNull(HtmlSanitizer.canonicalImageUrl("https://u:p@cdn.example/a.png"))
        assertNull(HtmlSanitizer.canonicalImageUrl("https://"))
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
        assertFalse(HtmlSanitizer.isSafeLink(" https://exa mple.com"))
        assertFalse(HtmlSanitizer.isSafeLink("https://example.com\\@evil.example"))
        assertFalse(HtmlSanitizer.isSafeLink("mailto:not-an-address"))
        assertFalse(HtmlSanitizer.isSafeLink(" //example.com"))
    }

    @Test
    fun convertsCleanHtmlToPlainText() {
        assertEquals("Hello world\n\nSecond line", HtmlSanitizer.toPlainText("<p>Hello <b>world</b></p><p>Second line</p>"))
    }

    @Test
    fun removedCssCannotRebuildAClosingStyleTag() {
        for (gap in listOf("expression(", "javascript:", "@import x;", "behavior:", "")) {
            val html = HtmlSanitizer.sanitize(
                "<style>a{}</st${gap}yle><meta http-equiv=refresh content='0;url=https://evil.example/'><script>x</script></style><p>Hi</p>",
            ).html
            val again = org.jsoup.Jsoup.parse(html)
            assertTrue(gap, again.select("script, meta[http-equiv], form").isEmpty())
            assertEquals("Hi", again.body().text())
        }
        val nested = HtmlSanitizer.sanitize("<style><expression(/style><script>x</script></style>").html
        assertTrue(org.jsoup.Jsoup.parse(nested).select("script").isEmpty())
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
        assertEquals("\"Doe, Jane\" <jane@example.com>", list.first().format())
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
        val boxes = ImapWire.parseMailboxes(lines)
        assertEquals("Sent Items", ImapWire.specialFolders(boxes)[app.kiri.email.data.Folder.Sent])
        assertNull(
            ImapWire.specialFolders(ImapWire.parseMailboxes(listOf("* LIST (\\HasNoChildren) \"/\" \"INBOX\"")))[app.kiri.email.data.Folder.Sent],
        )
        assertEquals(listOf("INBOX", "Sent Items", "Drafts"), boxes.map { it.name })
        assertTrue(boxes[1].flags.contains("\\SENT"))
        assertTrue(boxes[2].flags.contains("\\DRAFTS"))
    }

    @Test
    fun mapsSpecialFoldersAndKeepsUserMadeFolders() {
        val lines = listOf(
            "* LIST (\\HasNoChildren) \"/\" \"INBOX\"",
            "* LIST (\\HasNoChildren \\Sent) \"/\" \"Sent Items\"",
            "* LIST (\\HasNoChildren \\Archive) \"/\" \"Archives\"",
            "* LIST (\\HasNoChildren \\Drafts) \"/\" \"Drafts\"",
            "* LIST (\\HasNoChildren \\Junk) \"/\" \"Junk\"",
            "* LIST (\\HasNoChildren \\Trash) \"/\" \"Deleted Items\"",
            "* LIST (\\HasNoChildren) \"/\" \"Projects\"",
            "* LIST (\\HasNoChildren) \"/\" \"Team/Notes\"",
            "* LIST (\\HasNoChildren) \"/\" \"Work/Archive\"",
        )
        val boxes = ImapWire.parseMailboxes(lines)
        val roles = ImapWire.specialFolders(boxes)
        assertEquals("Sent Items", roles[app.kiri.email.data.Folder.Sent])
        assertEquals("Archives", roles[app.kiri.email.data.Folder.Archive])
        assertEquals("Drafts", roles[app.kiri.email.data.Folder.Drafts])
        assertEquals("Junk", roles[app.kiri.email.data.Folder.Spam])
        assertEquals("Deleted Items", roles[app.kiri.email.data.Folder.Trash])
        val mapped = roles.values.toSet()
        val custom = boxes.map { it.name }.filter { it !in mapped && it != "INBOX" }
        assertEquals(listOf("Projects", "Team/Notes", "Work/Archive"), custom)
        val folder = app.kiri.email.data.Folder.custom("Team/Notes")
        assertTrue(folder.isCustom)
        assertTrue(folder.isOther)
        assertEquals(folder, app.kiri.email.data.Folder.fromKey("mailbox:Team/Notes"))
        assertEquals("Team/Notes", folder.title)
        val onlyNested = ImapWire.parseMailboxes(
            listOf(
                "* LIST (\\HasNoChildren) \"/\" \"INBOX\"",
                "* LIST (\\HasNoChildren) \"/\" \"Work/Archive\"",
                "* LIST (\\HasNoChildren) \"/\" \"INBOX.Sent\"",
            ),
        )
        val nestedRoles = ImapWire.specialFolders(onlyNested)
        assertNull(nestedRoles[app.kiri.email.data.Folder.Archive])
        assertEquals("INBOX.Sent", nestedRoles[app.kiri.email.data.Folder.Sent])
    }

    @Test
    fun readsMailboxNamesInOtherLanguages() {
        assertEquals("Entwürfe", ImapWire.decodeMailboxName("Entw&APw-rfe"))
        assertEquals("台北 & co", ImapWire.decodeMailboxName("&U,BTFw- &- co"))
        assertEquals("R&D", ImapWire.decodeMailboxName("R&D"))
        assertEquals("&b!d-", ImapWire.decodeMailboxName("&b!d-"))
        val folder = app.kiri.email.data.Folder.custom("Entw&APw-rfe")
        assertEquals("Entwürfe", folder.title)
        assertEquals("Entw&APw-rfe", folder.path)
        val boxes = ImapWire.parseMailboxes(listOf("INBOX", "Gesendet", "Gel&APY-scht").map { "* LIST () \"/\" \"$it\"" })
        assertEquals("Gel&APY-scht", ImapWire.specialFolders(boxes)[app.kiri.email.data.Folder.Trash])
        assertEquals("a\\\"b", ImapWire.parseMailboxes(listOf("* LIST () \"/\" \"a\\\\\\\"b\"")).single().name)
    }
}

class OutgoingMailTest {
    private val account = app.kiri.email.data.Account(
        id = "id", email = "me@example.com", displayName = "Jöhn Doe",
        imapHost = "imap.example.com", imapPort = 993, imapTls = app.kiri.email.data.TlsMode.Implicit,
        smtpHost = "smtp.example.com", smtpPort = 465, smtpTls = app.kiri.email.data.TlsMode.Implicit,
        sentFolder = "Sent", createdAt = 0L,
    )

    @Test
    fun buildsMessageWithoutLeakingBccOrHeaderInjection() {
        val draft = app.kiri.email.data.OutgoingDraft(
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
        assertTrue(headerPart.contains("Cc: carol@example.com"))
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
        val draft = app.kiri.email.data.OutgoingDraft(to = emptyList(), subject = "x", body = "y")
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
        val output = String(stuffed(input))
        assertEquals("a\r\n..b\r\n...c\r\n..end", output)
        assertEquals("..leading dot", String(stuffed(".leading dot".toByteArray())))
    }

    @Test
    fun longHeadersAreFoldedAndKeepTheParentReference() {
        val ids = (1..40).map { "<%064d@mail.example.com>".format(it) }
        val people = (1..60).map { MailAddress(if (it % 7 == 0) "Jörg Müller $it" else "Person $it", "person$it@example.com") }
        val draft = app.kiri.email.data.OutgoingDraft(
            to = people, subject = "s", body = "b", inReplyTo = ids.last(), references = ids.joinToString(" "),
        )
        val bytes = OutgoingMail.build(account, draft).bytes
        val lines = String(bytes).split("\r\n")
        assertTrue(lines.all { it.length <= 998 })
        val parsed = MimeParser.parseHeaders(bytes)
        assertTrue(parsed.references.startsWith(ids.first()))
        assertTrue(parsed.references.endsWith(ids.last()))
        assertEquals(people, Addresses.parseList(parsed.to))
    }

    @Test
    fun draftKeepsNamesAndHalfWrittenAddresses() {
        fun to(typed: String) = MimeParser.parseHeaders(
            OutgoingMail.buildDraft(account, app.kiri.email.data.ComposeSeed(to = typed), "<d@kiri.local>", 0L).bytes,
        ).to
        assertEquals("Jörg <j@example.com>", to("Jörg <j@example.com>"))
        val half = String(OutgoingMail.buildDraft(account, app.kiri.email.data.ComposeSeed(to = "someone@"), "<d@kiri.local>", 0L).bytes)
        assertTrue(half.contains("\r\nTo: someone@\r\n"))
    }
}

class ReplyAndPresetsTest {
    private val account = app.kiri.email.data.Account(
        id = "id", email = "me@example.com", displayName = "Me",
        imapHost = "imap.example.com", imapPort = 993, imapTls = app.kiri.email.data.TlsMode.Implicit,
        smtpHost = "smtp.example.com", smtpPort = 465, smtpTls = app.kiri.email.data.TlsMode.Implicit,
        sentFolder = "Sent", createdAt = 0L,
    )

    private fun message(folder: app.kiri.email.data.Folder, fromName: String, from: String, to: String, cc: String) =
        app.kiri.email.data.FullMessage(
            summary = app.kiri.email.data.MessageSummary(
                id = "m", accountId = "id", folder = folder, uid = 1L,
                fromName = fromName, fromAddress = from, to = to, cc = cc,
                subject = "Plan", preview = "", dateMillis = 1_750_156_200_000L, read = true, starred = false,
                hasBody = true,
                messageId = "<m@example.com>", references = "<root@example.com>",
                sizeBytes = 10,
            ),
            bodyText = "Hello\nWorld",
            bodyHtml = "",
        )

    @Test
    fun replyAllLeavesOutAddressesItCannotSendTo() {
        val seed = Reply.seed(message(app.kiri.email.data.Folder.Inbox, "Alice", "alice@example.com", "Me <me@example.com>, Cron <root@server>", "carol@example.com"), account, all = true)
        assertEquals("carol@example.com", seed.cc)
    }

    @Test
    fun replyTargetsSenderAndQuotesPlainText() {
        val seed = Reply.seed(message(app.kiri.email.data.Folder.Inbox, "Alice", "alice@example.com", "Me <me@example.com>", "carol@example.com"), account, all = false)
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
        val seed = Reply.seed(message(app.kiri.email.data.Folder.Inbox, "Alice", "alice@example.com", "Me <me@example.com>, Bob <bob@example.com>", "carol@example.com"), account, all = true)
        assertEquals("Alice <alice@example.com>", seed.to)
        assertEquals("Bob <bob@example.com>, carol@example.com", seed.cc)
    }

    @Test
    fun replyToSentCopyGoesToRecipients() {
        val seed = Reply.seed(message(app.kiri.email.data.Folder.Sent, "Me", "me@example.com", "Alice <alice@example.com>, Bob <bob@example.com>", "carol@example.com"), account, all = true)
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
        // Microsoft takes no passwords, so a suggestion would only lead to a failed sign-in.
        assertNull(Presets.forEmail("a@outlook.com"))
        assertTrue(Presets.needsOAuth("a@Hotmail.com"))
        assertFalse(Presets.needsOAuth("a@gmail.com"))
        assertNull(Presets.forEmail("a@unknown.example"))
    }

    @Test
    fun forwardNamesTheSenderAndTheFilesLeftOut() {
        val base = message(app.kiri.email.data.Folder.Inbox, "Ann", "ann@example.com", "me@example.com", "")
        val seed = Reply.forward(base.copy(bodyText = "The text", attachments = listOf(Attachment("plan.pdf", "application/pdf", 9))), withFiles = false)
        assertEquals("", seed.to)
        assertEquals("", seed.inReplyTo)
        assertTrue(seed.subject.startsWith("Fwd: "))
        assertTrue(seed.body.contains("From: Ann <ann@example.com>"))
        assertTrue(seed.body.contains("Files not included: plan.pdf"))
        assertTrue(seed.body.trimEnd().endsWith("The text"))
        val again = Reply.forward(base.copy(summary = base.summary.copy(subject = "FW: Plan")), withFiles = true)
        assertEquals("FW: Plan", again.subject)
        val whole = Reply.forward(base.copy(attachments = listOf(Attachment("plan.pdf", "application/pdf", 9))), withFiles = true)
        assertFalse(whole.body.contains("plan.pdf"))
        assertEquals(app.kiri.email.data.ForwardSource(base.summary.id, base.summary.accountId, base.summary.messageId), app.kiri.email.data.ForwardSource.decode(whole.filesOf!!))
    }

    @Test
    fun linksInPlainTextAreFoundWithoutThePunctuationAroundThem() {
        fun urls(text: String) = TextLinks.find(text).map { it.url }
        assertEquals(listOf("https://example.com/a?b=1"), urls("See https://example.com/a?b=1."))
        assertEquals(listOf("https://example.com/x"), urls("(https://example.com/x)"))
        assertEquals(listOf("https://en.wikipedia.org/wiki/Kiri_(name)"), urls("https://en.wikipedia.org/wiki/Kiri_(name), then"))
        assertEquals(listOf("https://www.example.com"), urls("Go to www.example.com!"))
        assertEquals(listOf("mailto:ann.b@example.co.uk"), urls("Write to ann.b@example.co.uk."))
        assertEquals(emptyList<String>(), urls("ftp://example.com javascript:alert(1) no links @ all"))
        val text = "a https://example.com b"
        val link = TextLinks.find(text).single()
        assertEquals("https://example.com", text.substring(link.start, link.end))
    }

    @Test
    fun aLinkThatNamesAnotherAddressIsFound() {
        fun shown(text: String, href: String, tapped: String = href) = LinkCheck.otherAddressShown("<p><a href=\"$href\">$text</a></p>", tapped)
        assertEquals("https://bank.example/login", shown("https://bank.example/login", "https://evil.example/x"))
        assertEquals("www.bank.com", shown("<b>www.bank.com</b>", "https://bank.com.evil.example/"))
        assertEquals("paypal.com", shown("paypal.com", "https://evil.example", "https://evil.example/"))
        assertEquals("http://b\u00e4nk.example", shown("http://b\u00e4nk.example", "https://bank.example/"))
        assertEquals(null, shown("www.bank.com", "https://login.bank.com/a?b=c"))
        assertEquals(null, shown("Click here", "https://evil.example/"))
        assertEquals(null, shown("node.js", "https://nodejs.example/"))
        assertEquals(null, shown("me@bank.com", "https://evil.example/"))
        assertEquals(null, LinkCheck.otherAddressShown("<a href=\"mailto:a@b.co\">bank.com</a>", "mailto:a@b.co"))
        // Another link of the message says nothing about the one that was tapped.
        val two = "<a href=\"https://a.example/1\">https://bank.example</a> <a href=\"https://a.example/2\">More</a>"
        assertEquals(null, LinkCheck.otherAddressShown(two, "https://a.example/2"))
        // Marks around the address, and ones that cannot be seen, do not hide it.
        for (text in listOf("paypal.com.", "&lt;paypal.com&gt;", "\u202Apaypal.com\u202C", "pay\u200Bpal.com", "\u2192 paypal.com/login!", "paypal\u3002com", "\uFF50aypal.com")) {
            assertNotNull(text, shown(text, "https://evil.example/x"))
        }
        assertEquals("https://paypal.com/login now", shown("https://paypal.com/login now", "https://evil.example/"))
        assertEquals("paypal.com", shown("paypal.com", "https://evil.example/a b|c", "https://evil.example/a%20b%7Cc"))
        assertEquals("paypal.com", shown("paypal.com", "https://paypal.com@evil.example/"))
        // A name in a sentence is no address, and neither is one with an @.
        assertEquals(null, shown("Booking.com has new offers", "https://click.example/"))
        assertEquals(null, shown("@paypal.com", "https://evil.example/"))
        assertEquals(null, shown("www.bank.com.", "https://bank.com./"))
    }

    @Test
    fun addressesThatBrowsersAcceptKeepWorking() {
        fun link(href: String) = org.jsoup.Jsoup.parse(HtmlSanitizer.sanitize("<a href=\"$href\">t</a>").html).select("a").attr("href")
        assertEquals("https://shop.com/a%20b?x=a%7Cb&y=%7B1%7D", link("https://shop.com/a b?x=a|b&y={1}"))
        assertEquals("https://shop.com/?d=50%25off&e=%20&f[]=%5E", link("https://shop.com/?d=50%off&e=%20&f[]=^"))
        assertEquals("https://a_b.shop.com/caf%C3%A9/%F0%9F%98%80", link("https://a_b.shop.com/caf\u00e9/\uD83D\uDE00"))
        assertEquals("https://xn--bcher-kva.de/#a%23b", link("https://B\u00fccher.de/#a#b"))
        assertEquals("https://shop.com/long", link("https://shop.com/lo\n\tng"))
        assertEquals("http://shop.com:81?q", link("HTTP://Shop.com:81?q"))
        assertEquals("https://shop.com/?t=" + "a".repeat(9_000), link("https://shop.com/?t=" + "a".repeat(9_000)))
        assertEquals("mailto:a@b.co?subject=Order%20%235", link("mailto:a@b.co?subject=Order #5"))
        assertEquals("Order #5", Mailto.parse("mailto:a@b.co?subject=Order #5")?.subject)
        // These hide where they go, or mean something else to the next app.
        for (bad in listOf(
            "https://evil.com\\@bank.com/", "https:evil.com", "https:/evil.com", "https:///evil.com", "https://ev%69l.com", "https://a b.com",
            "https://stra\u00dfe.de", "https://a.com:99999/", "https://a@b@c.com/", "https://a..b/", "https://", "java\nscript:alert(1)",
            "//a.com", "a.com", "https://a.com/\u0001", "https://a.com/?" + "a".repeat(20_000), "mailto:nobody",
            "https://" + "a.".repeat(8_000), "https://" + "a".repeat(8_000) + "@b.com",
        )) assertEquals(bad, "", link(bad))
    }

    @Test
    fun picturesWithOddAddressesAreShown() {
        fun picture(src: String) = HtmlSanitizer.sanitize("<img src=\"$src\">").images.singleOrNull()?.url
        assertEquals("https://cdn.com/my%20pic.png", picture("https://cdn.com/my pic.png"))
        // A picture service gets the address of the real picture inside its own.
        assertEquals("https://cdn.com/w=600/https://shop.com/a.png", picture("https://cdn.com/w=600/https://shop.com/a.png"))
        assertEquals("https://cdn.com/b%27c.png", picture("https://cdn.com/x/.././%2e%2E/b'c.png"))
        // The web view writes the same address in its own way.
        assertTrue(HtmlSanitizer.isAllowedImageRequest("GET", "https://cdn.com/caf%C3%A9.png", true, setOf(picture("https://cdn.com/caf\u00e9.png")!!)))
        assertNull(picture("https://x.list-manage.com//track/open"))
        assertNull(picture("https://www.facebook.com//tr?id=1"))
        assertNull(picture("https://a.com/%70ixel.gif"))
    }

    @Test
    fun writingOutAnAddressTwiceChangesNothing() {
        val random = java.util.Random(7)
        val parts = listOf("https://", "http://", "mailto:", "a.com", "b\u00fc.de", "/", "//", "..", ".", "?", "#", "%", "%2", "%2e", "%41", "@", ":", "80", "\\", " ", "|", "'", "\"", "<", "[", "]", "\uD83D", "\uDE00", "\u202e", "_", "-", "x", "\n", "&", "=")
        repeat(40_000) {
            val raw = (if (random.nextInt(4) > 0) "https://a.com" else "") + (0..random.nextInt(9)).joinToString("") { parts[random.nextInt(parts.size)] }
            val link = HtmlSanitizer.safeLink(raw)
            if (link != null) {
                assertEquals(raw, link, HtmlSanitizer.safeLink(link))
                assertTrue(link, link.all { it.code in 0x21..0x7e && it !in "\"<>\\" })
                java.net.URI(link)
            }
            val picture = HtmlSanitizer.canonicalImageUrl(raw)
            if (picture != null) assertEquals(raw, picture, HtmlSanitizer.canonicalImageUrl(picture))
        }
    }

    @Test
    fun aLongForwardIsKeptBesideTheTextField() {
        val base = message(app.kiri.email.data.Folder.Inbox, "Ann", "ann@example.com", "me@example.com", "")
        val seed = Reply.forward(base.copy(bodyText = "word ".repeat(5_000)), withFiles = true)
        assertEquals("", seed.body)
        assertTrue(seed.quote.startsWith("\n\n---------- Forwarded message"))
        assertEquals("Hi" + seed.quote, seed.copy(body = "Hi").text)
    }

    @Test
    fun oddTextDoesNotHoldUpTheSearchForLinks() {
        val hostile = ("http://" + ")".repeat(1990) + " ").repeat(500)
        val start = System.nanoTime()
        assertEquals(0, TextLinks.find(hostile).size)
        assertTrue((System.nanoTime() - start) / 1_000_000 < 1_500)
        assertEquals("https://a.example/x(1)", TextLinks.find("https://a.example/x(1))).").single().url)
    }

    @Test
    fun replyUsesReplyToWhenItIsNotMe() {
        val base = message(app.kiri.email.data.Folder.Inbox, "Form", "noreply@example.com", "me@example.com, carol@example.com", "")
        fun with(replyTo: String) = base.copy(summary = base.summary.copy(replyTo = replyTo))
        assertEquals("Ann <ann@example.com>", Reply.seed(with("Ann <ann@example.com>"), account, all = false).to)
        val all = Reply.seed(with("carol@example.com"), account, all = true)
        assertEquals("carol@example.com", all.to)
        assertEquals("", all.cc)
        assertEquals("Form <noreply@example.com>", Reply.seed(with("ME@example.com"), account, all = false).to)
        assertEquals("a@example.com", MimeParser.parseHeaders("Reply-To: a@example.com\r\n\r\n".toByteArray()).replyTo)
    }

    @Test
    fun onlyCertificateProblemsAreReportedAsCertificateErrors() {
        fun kind(error: Exception) = try { networkCall { throw error } } catch (e: MailException) { e.kind }
        assertEquals(MailErrorKind.Network, kind(javax.net.ssl.SSLException("Connection reset")))
        val refused = javax.net.ssl.SSLHandshakeException("refused").apply { initCause(java.security.cert.CertificateException()) }
        assertEquals(MailErrorKind.Certificate, kind(refused))
    }
}

private fun stuffed(message: ByteArray): ByteArray = java.io.ByteArrayOutputStream().also { SmtpClient.writeStuffed(it, message) }.toByteArray()
