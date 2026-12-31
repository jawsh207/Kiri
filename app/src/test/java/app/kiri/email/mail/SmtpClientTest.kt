package app.kiri.email.mail

import app.kiri.email.data.OutgoingDraft
import app.kiri.email.data.TlsMode
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * Tests [SmtpClient] against [FakeSmtpServer] over real TLS sockets: authentication, STARTTLS
 * ordering, the envelope, dot-stuffing and the end-of-data marker.
 */
class SmtpClientTest {
    private val password = FakeImapServer.PASSWORD

    private fun expectKind(kind: MailErrorKind, block: () -> Unit) {
        try {
            block()
            fail("Expected MailException($kind)")
        } catch (error: MailException) {
            assertEquals(kind, error.kind)
        }
    }

    @Test
    fun implicitTlsSendsMessageWithEnvelopeSeparateFromHeaders() {
        FakeSmtpServer(TlsMode.Implicit).use { server ->
            val account = TestTls.account("localhost", server.port, TlsMode.Implicit, smtp = true)
            val built = OutgoingMail.build(
                account,
                OutgoingDraft(
                    to = listOf(MailAddress("Alice", "alice@example.com")),
                    cc = listOf(MailAddress("", "carol@example.com")),
                    bcc = listOf(MailAddress("", "secret@example.com")),
                    subject = "Hello ✓",
                    body = "Line one\nLine two\n.Leading dot line\n",
                ),
            )
            SmtpClient(account, password, TestTls.sockets()).use { smtp ->
                smtp.connect()
                smtp.sendMessage(built.bytes, account.email, listOf("alice@example.com", "carol@example.com", "secret@example.com"))
            }
            val delivered = server.delivered
            assertNotNull("The server must receive the message", delivered)
            assertArrayEquals(built.bytes, delivered)
            val text = String(delivered!!, Charsets.UTF_8)
            assertFalse("Bcc must not be in the headers", text.contains("secret@example.com"))
            assertEquals("All envelope recipients must be sent, including Bcc", listOf("alice@example.com", "carol@example.com", "secret@example.com"), server.envelopeTo)
            assertEquals(account.email, server.envelopeFrom)
            assertTrue(server.sawDataEndMarker)
            assertTrue("QUIT must be sent", server.sawQuit)
            assertTrue("AUTH must happen over TLS", server.authOverTls == true)
            val main = server.commands.first { it.startsWith("MAIL FROM:") }
            assertEquals("MAIL FROM:<me@example.com>", main)
            assertEquals(3, server.commands.count { it.startsWith("RCPT TO:") })
            val dataIndex = server.commands.indexOf("DATA")
            val firstRcpt = server.commands.indexOfFirst { it.startsWith("RCPT TO:") }
            assertTrue("Envelope must come before DATA", firstRcpt in 0 until dataIndex)
            server.assertOk()
        }
    }

    @Test
    fun dotStuffingIsRemovedByTheServer() {
        FakeSmtpServer(TlsMode.Implicit).use { server ->
            val account = TestTls.account("localhost", server.port, TlsMode.Implicit, smtp = true)
            val message = "Subject: Dots\r\n\r\nnormal\r\n.dot line\r\n..two dots\r\nlast\r\n".toByteArray(Charsets.ISO_8859_1)
            SmtpClient(account, password, TestTls.sockets()).use { smtp ->
                smtp.connect()
                smtp.sendMessage(message, account.email, listOf("alice@example.com"))
            }
            assertTrue("The wire must have doubled leading dots", server.sawStuffedDotLine)
            assertTrue(server.rawData!!.contains("\r\n..dot line\r\n"))
            assertTrue(server.rawData!!.contains("\r\n...two dots\r\n"))
            assertArrayEquals(message, server.delivered)
            server.assertOk()
        }
    }

    @Test
    fun authLoginIsUsedWhenOnlyLoginIsOffered() {
        FakeSmtpServer(TlsMode.Implicit).use { server ->
            server.mechanisms = listOf("LOGIN")
            val account = TestTls.account("localhost", server.port, TlsMode.Implicit, smtp = true)
            SmtpClient(account, password, TestTls.sockets()).use { smtp ->
                smtp.connect()
                smtp.sendMessage("Subject: x\r\n\r\nHi\r\n".toByteArray(), account.email, listOf("alice@example.com"))
            }
            assertTrue(server.commands.any { it == "AUTH LOGIN" })
            assertNotNull(server.delivered)
            server.assertOk()
        }
    }

    @Test
    fun authPlainContinuesWhenServerAsksForTheToken() {
        FakeSmtpServer(TlsMode.Implicit).use { server ->
            server.plainNeedsChallenge = true
            server.mechanisms = listOf("PLAIN")
            val account = TestTls.account("localhost", server.port, TlsMode.Implicit, smtp = true)
            SmtpClient(account, password, TestTls.sockets()).use { smtp ->
                smtp.connect()
                smtp.sendMessage("Subject: x\r\n\r\nHi\r\n".toByteArray(), account.email, listOf("alice@example.com"))
            }
            assertEquals(1, server.commands.count { it.startsWith("AUTH PLAIN") })
            assertNotNull(server.delivered)
            server.assertOk()
        }
    }

    @Test
    fun startTlsIsNegotiatedBeforeAuthAndPassword() {
        FakeSmtpServer(TlsMode.StartTls).use { server ->
            val account = TestTls.account("localhost", server.port, TlsMode.StartTls, smtp = true)
            SmtpClient(account, password, TestTls.sockets()).use { smtp ->
                smtp.connect()
                smtp.sendMessage("Subject: x\r\n\r\nHi\r\n".toByteArray(), account.email, listOf("alice@example.com"))
            }
            assertTrue("TLS must be active before AUTH", server.authOverTls == true)
            assertFalse("No AUTH may be tried before STARTTLS", server.plaintextAuthRefused)
            val startTls = server.commands.indexOf("STARTTLS")
            val auth = server.commands.indexOfFirst { it.startsWith("AUTH ") }
            assertTrue(startTls in 0 until auth)
            assertEquals(2, server.commands.count { it.startsWith("EHLO") })
            assertNotNull(server.delivered)
            server.assertOk()
        }
    }

    @Test
    fun wrongPasswordIsAuthError() {
        FakeSmtpServer(TlsMode.Implicit).use { server ->
            val account = TestTls.account("localhost", server.port, TlsMode.Implicit, smtp = true)
            expectKind(MailErrorKind.Auth) {
                SmtpClient(account, "wrong", TestTls.sockets()).use { it.connect() }
            }
        }
    }

    @Test
    fun serverWithoutAuthMechanismIsProtocolError() {
        FakeSmtpServer(TlsMode.Implicit).use { server ->
            server.mechanisms = emptyList()
            val account = TestTls.account("localhost", server.port, TlsMode.Implicit, smtp = true)
            expectKind(MailErrorKind.Protocol) {
                SmtpClient(account, password, TestTls.sockets()).use { it.connect() }
            }
        }
    }

    @Test
    fun rejectedRecipientStopsSendAndResets() {
        FakeSmtpServer(TlsMode.Implicit).use { server ->
            server.rejectedRecipients = setOf("nobody@example.com")
            val account = TestTls.account("localhost", server.port, TlsMode.Implicit, smtp = true)
            SmtpClient(account, password, TestTls.sockets()).use { smtp ->
                smtp.connect()
                expectKind(MailErrorKind.RecipientRefused) {
                    smtp.sendMessage(
                        "Subject: x\r\n\r\nHi\r\n".toByteArray(),
                        account.email,
                        listOf("alice@example.com", "nobody@example.com"),
                    )
                }
            }
            assertNull("Nothing may be delivered when a recipient is refused", server.delivered)
            assertFalse("DATA must not be sent after a refused recipient", server.commands.contains("DATA"))
            assertTrue("RSET must be sent after a failed send", server.sawRset)
            server.assertOk()
        }
    }

    @Test
    fun busyServerIsATemporaryError() {
        FakeSmtpServer(TlsMode.Implicit).use { server ->
            server.busyRecipients = setOf("alice@example.com")
            val account = TestTls.account("localhost", server.port, TlsMode.Implicit, smtp = true)
            SmtpClient(account, password, TestTls.sockets()).use { smtp ->
                smtp.connect()
                expectKind(MailErrorKind.TryLater) {
                    smtp.sendMessage("Subject: x\r\n\r\nHi\r\n".toByteArray(), account.email, listOf("alice@example.com"))
                }
            }
            assertNull(server.delivered)
            server.assertOk()
        }
    }

    @Test
    fun busyGreetingIsATemporaryError() {
        FakeSmtpServer(TlsMode.Implicit).use { server ->
            server.greetingOverride = "421 4.3.2 Too busy\r\n"
            val account = TestTls.account("localhost", server.port, TlsMode.Implicit, smtp = true)
            expectKind(MailErrorKind.TryLater) {
                SmtpClient(account, password, TestTls.sockets()).use { it.connect() }
            }
        }
    }

    private val small = "Subject: x\r\n\r\nHi\r\n".toByteArray()

    private fun send(server: FakeSmtpServer, answerTimeoutMs: Int, onAccepted: () -> Unit = {}) {
        val account = TestTls.account("localhost", server.port, TlsMode.Implicit, smtp = true)
        SmtpClient(account, password, TestTls.sockets(), answerTimeoutMs).use { smtp ->
            smtp.connect()
            smtp.sendMessage(small, account.email, listOf("alice@example.com"), onAccepted)
        }
    }

    @Test
    fun aLostAnswerIsNotTakenForAMessageThatNeverLeft() {
        FakeSmtpServer(TlsMode.Implicit).use { server ->
            server.dropAfterData = true
            expectKind(MailErrorKind.Unconfirmed) { send(server, 5_000) }
        }
        FakeSmtpServer(TlsMode.Implicit).use { server ->
            server.answerDelayMs = 1_500
            expectKind(MailErrorKind.Unconfirmed) { send(server, 200) }
        }
    }

    @Test
    fun acceptedIsReportedBeforeQuit() {
        FakeSmtpServer(TlsMode.Implicit).use { server ->
            server.answerDelayMs = 300
            var quitBefore: Boolean? = null
            send(server, 5_000) { quitBefore = server.sawQuit }
            assertEquals(false, quitBefore)
            assertTrue(server.sawQuit)
        }
    }

    @Test
    fun signInUsesTheLoginNameWhenThereIsOne() {
        FakeSmtpServer(TlsMode.Implicit).use { server ->
            server.user = "me-login"
            val account = TestTls.account("localhost", server.port, TlsMode.Implicit, smtp = true).copy(login = "me-login")
            SmtpClient(account, password, TestTls.sockets()).use { it.connect() }
        }
    }

    @Test
    fun retriedMessageIsBuiltTheSameWay() {
        val account = TestTls.account("localhost", 465, TlsMode.Implicit, smtp = true)
        val draft = OutgoingDraft(to = listOf(MailAddress("", "alice@example.com")), subject = "Hi", body = "Body", dateMillis = 1000L)
        assertArrayEquals(OutgoingMail.build(account, draft, "token").bytes, OutgoingMail.build(account, draft, "token").bytes)
        assertEquals("<token@example.com>", OutgoingMail.build(account, draft, "token").messageId)
    }

    @Test
    fun hostnameMismatchIsCertificateError() {
        FakeSmtpServer(TlsMode.Implicit, wrongHostContext = TestTls.serverContext(wrongHost = true)).use { server ->
            val account = TestTls.account("localhost", server.port, TlsMode.Implicit, smtp = true)
            expectKind(MailErrorKind.Certificate) {
                SmtpClient(account, password, TestTls.sockets()).use { it.connect() }
            }
        }
    }

    @Test
    fun serverThatClosesImmediatelyIsNetworkError() {
        java.net.ServerSocket(0, 1, java.net.InetAddress.getByName("127.0.0.1")).use { silent ->
            val account = TestTls.account("localhost", silent.localPort, TlsMode.StartTls, smtp = true)
            val thread = Thread {
                runCatching { silent.accept().close() }
            }.apply { isDaemon = true; start() }
            expectKind(MailErrorKind.Network) {
                SmtpClient(account, password, TestTls.sockets()).use { it.connect() }
            }
            thread.join(1000)
        }
    }

    @Test
    fun serverRefusingStartTlsIsProtocolError() {
        // A plain server that does not offer STARTTLS must not get the password.
        val listener = java.net.ServerSocket(0, 1, java.net.InetAddress.getByName("127.0.0.1"))
        val commands = java.util.concurrent.CopyOnWriteArrayList<String>()
        val thread = Thread {
            runCatching {
                val socket = listener.accept()
                val wire = Wire(socket)
                wire.write("220 plain ESMTP\r\n")
                while (true) {
                    val line = wire.readLine() ?: break
                    commands += line
                    when {
                        line.startsWith("EHLO") -> wire.write("250-plain\r\n250 AUTH PLAIN LOGIN\r\n")
                        line.startsWith("QUIT") -> { wire.write("221 Bye\r\n"); break }
                        else -> wire.write("502 no\r\n")
                    }
                }
                socket.close()
            }
        }.apply { isDaemon = true; start() }
        try {
            val account = TestTls.account("localhost", listener.localPort, TlsMode.StartTls, smtp = true)
            expectKind(MailErrorKind.Protocol) {
                SmtpClient(account, password, TestTls.sockets()).use { it.connect() }
            }
            assertFalse("AUTH must not be sent to a server without STARTTLS", commands.any { it.startsWith("AUTH") })
        } finally {
            runCatching { listener.close() }
            thread.join(1000)
        }
    }

    private fun file(name: String, type: String, bytes: ByteArray) = OutgoingFile(Attachment(name, type, bytes.size.toLong())) { take ->
        for (start in bytes.indices step Attachments.PIECE_BYTES) take(bytes.copyOfRange(start, minOf(start + Attachments.PIECE_BYTES, bytes.size)))
    }

    private fun withFiles(vararg files: OutgoingFile) = OutgoingMail.build(
        TestTls.account("localhost", 1, TlsMode.Implicit, smtp = true),
        OutgoingDraft(to = listOf(MailAddress("", "alice@example.com")), subject = "Files", body = "See files", files = files.toList()),
    )

    @Test
    fun filesArriveAsTheyWere() {
        val random = java.util.Random(1)
        // Sizes around a line of base64 and around a stored piece, where a mistake would show.
        val sizes = listOf(0, 1, 56, 57, 58, 114, Attachments.PIECE_BYTES - 1, Attachments.PIECE_BYTES, Attachments.PIECE_BYTES + 1, 700_001)
        val contents = sizes.map { size -> ByteArray(size).also { random.nextBytes(it) } }
        val built = withFiles(*contents.mapIndexed { index, bytes -> file("f$index.bin", "application/octet-stream", bytes) }.toTypedArray())
        val parsed = MimeParser.parse(built.bytes).content
        assertEquals("See files", parsed.text)
        assertEquals(sizes.indices.map { "f$it.bin" }, parsed.attachments.map { it.name })
        contents.forEachIndexed { index, bytes -> assertArrayEquals("size ${bytes.size}", bytes, MimeParser.attachmentBytes(built.bytes, index)) }
        assertTrue(String(built.bytes, Charsets.US_ASCII).split("\r\n").all { it.length <= 78 })
    }

    @Test
    fun fileNamesKeepTheirLettersAndCannotAddHeaders() {
        val long = "Übersicht ".repeat(11) + ".pdf"
        val names = listOf("plan (1).pdf", "Résumé 日本.pdf", long, "a\r\nBcc: x@example.com.txt", "it's; 100%.txt")
        val built = withFiles(*names.map { file(it, "application/pdf", byteArrayOf(1)) }.toTypedArray())
        val parsed = MimeParser.parse(built.bytes).content.attachments.map { it.name }
        assertEquals(listOf(names[0], names[1], long), parsed.take(3))
        assertEquals("it's; 100%.txt", parsed[4])
        val lines = String(built.bytes, Charsets.US_ASCII).split("\r\n")
        assertFalse(lines.any { it.startsWith("Bcc:") })
        assertTrue(lines.all { it.length < 200 })
        val mail = String(withFiles(file("m.eml", "message/rfc822", byteArrayOf(1))).bytes)
        assertFalse(mail.contains("message/rfc822"))
    }

    @Test
    fun aFileThatIsNotAsLongAsNotedIsNotSent() {
        for (size in listOf(5L, 500L)) {
            expectKind(MailErrorKind.Protocol) { withFiles(OutgoingFile(Attachment("a", "text/plain", size)) { it(ByteArray(100)) }) }
        }
    }

    @Test
    fun aMessageOverTheServersLimitIsNotStarted() {
        FakeSmtpServer(TlsMode.Implicit).use { server ->
            val account = TestTls.account("localhost", server.port, TlsMode.Implicit, smtp = true)
            SmtpClient(account, password, TestTls.sockets()).use { smtp ->
                smtp.connect()
                expectKind(MailErrorKind.TooLargeToSend) { smtp.sendMessage(ByteArray(5_242_881), account.email, listOf("alice@example.com")) }
            }
            assertTrue(server.commands.none { it.startsWith("MAIL") })
        }
    }
}
