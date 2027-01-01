package app.kiri.email.mail

import app.kiri.email.data.TlsMode
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * Tests [ImapClient] against [FakeImapServer] over real TLS sockets. These catch protocol
 * mistakes (literal handling, tags, chunking, STARTTLS ordering, login quoting) before a run
 * on a phone or a real mail server.
 */
class ImapClientTest {
    private val user = FakeImapServer.USER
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
    fun implicitTlsFullSessionFetchesReadsMarksAndAppends() {
        FakeImapServer(TlsMode.Implicit).use { server ->
            server.sentMailbox = "Sent Items"
            val rawOne = "From: Alice <alice@example.com>\r\nTo: me@example.com\r\nSubject: Hello there\r\nDate: Tue, 17 Jun 2025 10:30:00 +0000\r\nMessage-ID: <one@example.com>\r\n\r\nFirst body ✓\r\n"
            val rawTwo = "From: Bob <bob@example.com>\r\nTo: me@example.com\r\nSubject: Second =?UTF-8?B?8J+YgA==?=\r\nMessage-ID: <two@example.com>\r\n\r\nSecond body\r\n"
            val rawThree = "From: Carol <carol@example.com>\r\nTo: me@example.com\r\nSubject: Third\r\n\r\nThird body\r\n"
            server.addMessage(5, rawOne, setOf("\\Seen", "\\Flagged"), "17-Jun-2025 10:30:00 +0000")
            server.addMessage(9, rawTwo, emptySet(), "18-Jun-2025 11:00:00 +0000")
            server.addMessage(12, rawThree, emptySet(), "19-Jun-2025 12:00:00 +0000")

            val account = TestTls.account("localhost", server.port, TlsMode.Implicit)
            val sentCopy = "Subject: Re: Hello there\r\n\r\nMy reply\r\n.Leading dot line\r\n".toByteArray(Charsets.ISO_8859_1)
            ImapClient(account, password, TestTls.sockets()).use { imap ->
                imap.connect()
                assertTrue(imap.listMailboxes().any { it.name == "Sent Items" })

                val info = imap.select("INBOX")
                assertEquals(3, info.exists)
                assertEquals(42L, info.uidValidity)

                val uids = imap.newestUids(10, 200)
                assertEquals(listOf(5L, 9L, 12L), uids)

                val headers = imap.fetchHeaders(uids)
                assertEquals(listOf(5L, 9L, 12L), headers.map { it.uid })
                val first = headers.first { it.uid == 5L }
                assertEquals(setOf("\\SEEN", "\\FLAGGED"), first.flags)
                assertEquals(rawOne.toByteArray(Charsets.ISO_8859_1).size.toLong(), first.sizeBytes)
                assertEquals("17-Jun-2025 10:30:00 +0000", first.internalDate)
                val parsed = MimeParser.parseHeaders(first.headerBytes)
                assertEquals("Alice", parsed.fromName)
                assertEquals("alice@example.com", parsed.fromAddress)
                assertEquals("Hello there", parsed.subject)
                assertEquals("<one@example.com>", parsed.messageId)

                val second = headers.first { it.uid == 9L }
                val parsedTwo = MimeParser.parseHeaders(second.headerBytes)
                assertEquals("Second \uD83D\uDE00", parsedTwo.subject)

                // PEEK fetch returns the exact stored bytes.
                val bodies = imap.fetchBodies(listOf(9L))
                assertEquals(1, bodies.size)
                assertEquals(9L, bodies.first().uid)
                assertArrayEquals(rawTwo.toByteArray(Charsets.ISO_8859_1), bodies.first().bytes)

                // The client never sent STORE with \Seen before setFlag.
                assertFalse(server.commands.any { it.contains("STORE") })
                imap.setFlag(listOf(9L), MailFlag.Read, on = true)
                assertTrue(server.messages.first { it.uid == 9L }.flags.contains("\\Seen"))
                assertTrue(server.messages.first { it.uid == 5L }.flags.contains("\\Seen"))
                assertFalse(server.messages.first { it.uid == 12L }.flags.contains("\\Seen"))

                imap.append("Sent Items", sentCopy)
                assertEquals(1, server.appended.size)
                assertArrayEquals(sentCopy, server.appended.first())
            }
            assertTrue("LOGOUT must be sent on close", server.awaitCommand("LOGOUT"))
            assertTrue("login must happen over TLS", server.loginOverTls == true)
            assertEquals(listOf(password), server.loginPasswords.toList())
            assertTrue(server.commands.first { it.contains("UID FETCH") && it.contains("HEADER.FIELDS") }.contains("BODY.PEEK[HEADER.FIELDS"))
            assertTrue(server.commands.any { it.contains("UID FETCH") && it.contains("BODY.PEEK[]") })
            server.assertOk()
        }
    }

    @Test
    fun starsAndReadMarksCanBeSetAndCleared() {
        FakeImapServer(TlsMode.Implicit).use { server ->
            server.addMessage(1, "From: a@example.com\r\nSubject: One\r\n\r\nBody\r\n", flags = setOf("\\Seen"))
            server.addMessage(2, "From: a@example.com\r\nSubject: Two\r\n\r\nBody\r\n")
            val account = TestTls.account("localhost", server.port, TlsMode.Implicit)
            ImapClient(account, password, TestTls.sockets()).use { imap ->
                imap.connect()
                imap.select("INBOX")
                imap.setFlag(listOf(2L), MailFlag.Starred, on = true)
                assertEquals(listOf(2L), imap.starredUids())
                imap.setFlag(listOf(2L), MailFlag.Starred, on = false)
                assertEquals(emptyList<Long>(), imap.starredUids())
                assertEquals(1, imap.unreadCount("Work/Clients"))
                imap.setFlag(listOf(1L), MailFlag.Read, on = false)
                assertEquals(2, imap.unreadCount("Work/Clients"))
                server.refusedStatus = setOf("Gone")
                assertEquals("A folder that cannot be counted must not stop the others", null, imap.unreadCount("Gone"))
            }
            server.assertOk()
        }
    }

    @Test
    fun literalMailboxNameIsKept() {
        FakeImapServer(TlsMode.Implicit).use { server ->
            server.literalMailbox = "Sent \u2713"
            val account = TestTls.account("localhost", server.port, TlsMode.Implicit)
            ImapClient(account, password, TestTls.sockets()).use { imap ->
                imap.connect()
                val boxes = imap.listMailboxes()
                assertTrue(boxes.any { it.name == "Sent \u2713" })
            }
            server.assertOk()
        }
    }

    @Test
    fun startTlsIsNegotiatedBeforeLoginAndPassword() {
        FakeImapServer(TlsMode.StartTls).use { server ->
            server.addMessage(1, "From: a@example.com\r\nSubject: Hi\r\n\r\nBody\r\n")
            val account = TestTls.account("localhost", server.port, TlsMode.StartTls)
            ImapClient(account, password, TestTls.sockets()).use { imap ->
                imap.connect()
                assertEquals(listOf(1L), imap.newestUids(10, 200))
            }
            assertTrue("TLS must be active before LOGIN", server.loginOverTls == true)
            assertFalse("No plaintext LOGIN may be tried first", server.plaintextLoginRefused)
            assertTrue(server.tlsActive)
            server.assertOk()
        }
    }

    @Test
    fun wrongPasswordIsReportedAsAuthError() {
        FakeImapServer(TlsMode.Implicit).use { server ->
            val account = TestTls.account("localhost", server.port, TlsMode.Implicit)
            expectKind(MailErrorKind.Auth) {
                ImapClient(account, "wrong-password", TestTls.sockets()).use { it.connect() }
            }
        }
    }

    @Test
    fun passwordWithQuotesAndSpacesIsQuotedCorrectly() {
        FakeImapServer(TlsMode.Implicit).use { server ->
            server.password = "p a\"s\\s word"
            server.addMessage(1, "From: a@example.com\r\nSubject: Hi\r\n\r\nBody\r\n")
            val account = TestTls.account("localhost", server.port, TlsMode.Implicit)
            ImapClient(account, server.password, TestTls.sockets()).use { imap ->
                imap.connect()
                assertEquals(listOf(1L), imap.newestUids(10, 200))
            }
            assertEquals(listOf(server.password), server.loginPasswords.toList())
            server.assertOk()
        }
    }

    @Test
    fun hostnameMismatchIsCertificateError() {
        FakeImapServer(TlsMode.Implicit, wrongHostContext = TestTls.serverContext(wrongHost = true)).use { server ->
            val account = TestTls.account("localhost", server.port, TlsMode.Implicit)
            expectKind(MailErrorKind.Certificate) {
                ImapClient(account, password, TestTls.sockets()).use { it.connect() }
            }
        }
    }

    @Test
    fun untrustedCertificateIsCertificateError() {
        FakeImapServer(TlsMode.Implicit).use { server ->
            val account = TestTls.account("localhost", server.port, TlsMode.Implicit)
            // The client does not trust the test certificate when it only has the system store.
            expectKind(MailErrorKind.Certificate) {
                ImapClient(account, password, SecureSocket).use { it.connect() }
            }
        }
    }

    @Test
    fun serverThatClosesImmediatelyIsNetworkError() {
        java.net.ServerSocket(0, 1, java.net.InetAddress.getByName("127.0.0.1")).use { silent ->
            val account = TestTls.account("localhost", silent.localPort, TlsMode.StartTls)
            val thread = Thread {
                runCatching { silent.accept().close() }
            }.apply { isDaemon = true; start() }
            expectKind(MailErrorKind.Network) {
                ImapClient(account, password, TestTls.sockets()).use { it.connect() }
            }
            thread.join(1000)
        }
    }

    @Test
    fun fetchHeadersSplitsLargeUidListsIntoChunks() {
        FakeImapServer(TlsMode.Implicit).use { server ->
            val uids = (1L..45L).toList()
            for (uid in uids) server.addMessage(uid, "From: a@example.com\r\nSubject: Message $uid\r\n\r\nBody $uid\r\n")
            val account = TestTls.account("localhost", server.port, TlsMode.Implicit)
            ImapClient(account, password, TestTls.sockets()).use { imap ->
                imap.connect()
                imap.select("INBOX")
                val headers = imap.fetchHeaders(uids)
                assertEquals(45, headers.size)
                assertEquals(uids, headers.map { it.uid })
                val fetches = server.commands.filter { it.contains("UID FETCH") }
                assertEquals(2, fetches.size)
                assertTrue(fetches[0].contains("1,2,3,"))
                assertTrue(fetches[1], fetches[1].trim().endsWith("UID FETCH 41,42,43,44,45 (UID FLAGS RFC822.SIZE INTERNALDATE BODY.PEEK[HEADER.FIELDS (FROM TO CC REPLY-TO SUBJECT DATE MESSAGE-ID IN-REPLY-TO REFERENCES X-KIRI-COPY)])"))
            }
            server.assertOk()
        }
    }

    @Test
    fun findsSpecialMailboxesAndMovesAndDeletesMessages() {
        FakeImapServer(TlsMode.Implicit).use { server ->
            server.addMessage(1, "From: a@example.com\r\nSubject: One\r\n\r\nBody\r\n")
            server.addMessage(2, "From: b@example.com\r\nSubject: Two\r\n\r\nBody\r\n")
            val account = TestTls.account("localhost", server.port, TlsMode.Implicit)
            ImapClient(account, password, TestTls.sockets()).use { imap ->
                imap.connect()
                val folders = ImapWire.specialFolders(imap.listMailboxes())
                assertEquals("Sent Items", folders[app.kiri.email.data.Folder.Sent])
                assertEquals("Archive", folders[app.kiri.email.data.Folder.Archive])
                assertEquals("Drafts", folders[app.kiri.email.data.Folder.Drafts])
                assertEquals("Spam", folders[app.kiri.email.data.Folder.Spam])
                assertEquals("Trash", folders[app.kiri.email.data.Folder.Trash])
                imap.select("INBOX")
                imap.move(listOf(1L), "Archive")
                assertTrue(server.commands.any { it.contains("UID MOVE 1 \"Archive\"") })
                assertEquals(listOf(1L to "Archive"), server.moved.toList())
                assertEquals(listOf(2L), server.messages.map { it.uid })
                imap.deletePermanently(listOf(2L))
                assertTrue(server.commands.any { it.contains("UID STORE 2 +FLAGS.SILENT (\\Deleted)") })
                assertTrue(server.commands.any { it.contains("UID EXPUNGE 2") })
                assertTrue(server.messages.isEmpty())
            }
            server.assertOk()
        }
    }

    @Test
    fun fallsBackToCopyStoreAndExpungeWhenMoveIsMissing() {
        FakeImapServer(TlsMode.Implicit).use { server ->
            server.moveCapable = false
            server.uidPlus = false
            server.addMessage(7, "From: a@example.com\r\nSubject: Move me\r\n\r\nBody\r\n")
            val account = TestTls.account("localhost", server.port, TlsMode.Implicit)
            ImapClient(account, password, TestTls.sockets()).use { imap ->
                imap.connect()
                imap.select("INBOX")
                imap.move(listOf(7L), "Trash")
                assertTrue(server.commands.any { it.contains("UID COPY 7 \"Trash\"") })
                assertTrue(server.commands.any { it.contains("UID STORE 7 +FLAGS.SILENT (\\Deleted)") })
                assertTrue(server.commands.any { it.trim().contains("EXPUNGE") && !it.contains("UID EXPUNGE") })
                assertEquals(listOf(7L to "Trash"), server.copied.toList())
                assertTrue(server.messages.isEmpty())
            }
            server.assertOk()
        }
    }

    @Test
    fun serverNoOnSelectIsProtocolError() {
        FakeImapServer(TlsMode.Implicit).use { server ->
            val account = TestTls.account("localhost", server.port, TlsMode.Implicit)
            ImapClient(account, password, TestTls.sockets()).use { imap ->
                imap.connect()
                server.scriptedReject = true
                expectKind(MailErrorKind.Protocol) { imap.select("INBOX") }
            }
        }
    }

    @Test
    fun oversizedLiteralIsRejectedAsTooLarge() {
        val context = TestTls.serverContext()
        val listener = context.serverSocketFactory.createServerSocket(0, 1, java.net.InetAddress.getByName("127.0.0.1")) as javax.net.ssl.SSLServerSocket
        val thread = Thread {
            runCatching {
                val socket = listener.accept() as javax.net.ssl.SSLSocket
                val wire = Wire(socket)
                wire.write("* OK Fake ready\r\n")
                while (true) {
                    val line = wire.readLine() ?: break
                    val tag = line.substringBefore(' ')
                    when {
                        line.contains("CAPABILITY") -> wire.write("* CAPABILITY IMAP4rev1\r\n$tag OK done\r\n")
                        line.contains("LOGIN") -> wire.write("$tag OK logged in\r\n")
                        line.contains("SELECT") -> wire.write("* 1 EXISTS\r\n$tag OK selected\r\n")
                        line.contains("UID FETCH") -> {
                            wire.write("* 1 FETCH (UID 1 BODY[] {20000000}\r\n")
                            Thread.sleep(200)
                            break
                        }
                        line.contains("LOGOUT") -> { wire.write("$tag OK bye\r\n"); break }
                    }
                }
            }
        }.apply { isDaemon = true; start() }
        try {
            val account = TestTls.account("localhost", listener.localPort, TlsMode.Implicit)
            ImapClient(account, password, TestTls.sockets()).use { imap ->
                imap.connect()
                imap.select("INBOX")
                expectKind(MailErrorKind.TooLarge) { imap.fetchBodies(listOf(1L)) }
            }
        } finally {
            runCatching { listener.close() }
            thread.join(1000)
        }
    }

    @Test
    fun largeMailboxesAreReadWithoutListingEveryUid() {
        FakeImapServer(TlsMode.Implicit).use { server ->
            val count = 20_000
            for (i in 0 until count) server.addMessage(200_000L + i, "Subject: a\r\n\r\nb\r\n")
            val account = TestTls.account("localhost", server.port, TlsMode.Implicit)
            ImapClient(account, password, TestTls.sockets()).use { imap ->
                imap.connect()
                val info = imap.select("INBOX")
                assertEquals(count, info.exists)
                assertEquals((219_800L..219_999L).toList(), imap.newestUids(info.exists, 200))
                assertEquals(setOf(200_000L, 200_005L), imap.existingUids(listOf(5L, 200_000L, 200_005L)))
                assertEquals(emptyList<Long>(), imap.newestUids(0, 200))
                // One SEARCH reply may be far longer than other lines.
                assertEquals(count, imap.searchHeader("Subject", "a").size)
            }
            server.assertOk()
        }
    }

    @Test
    fun flagUpdateDuringFetchDoesNotReplaceHeaders() {
        FakeImapServer(TlsMode.Implicit).use { server ->
            server.addMessage(7, "From: a@example.com\r\nSubject: Kept\r\n\r\nBody\r\n")
            server.flagUpdate = "* 1 FETCH (UID 7 FLAGS (\\Seen))"
            val account = TestTls.account("localhost", server.port, TlsMode.Implicit)
            ImapClient(account, password, TestTls.sockets()).use { imap ->
                imap.connect()
                imap.select("INBOX")
                val headers = imap.fetchHeaders(listOf(7L))
                assertEquals(1, headers.size)
                assertEquals("Kept", MimeParser.parseHeaders(headers[0].headerBytes).subject)
            }
            server.assertOk()
        }
    }

    @Test
    fun asksForSpecialUseFlagsAndFallsBackToPlainList() {
        for (refuse in listOf(false, true)) {
            FakeImapServer(TlsMode.Implicit).use { server ->
                server.extendedList = true
                server.refuseExtendedList = refuse
                val account = TestTls.account("localhost", server.port, TlsMode.Implicit)
                ImapClient(account, password, TestTls.sockets()).use { imap ->
                    imap.connect()
                    assertTrue(imap.listMailboxes().any { it.name == "Trash" })
                }
                assertTrue(server.commands.any { it.contains("RETURN (SPECIAL-USE)") })
                server.assertOk()
            }
        }
    }

    private fun withClient(server: FakeImapServer, block: (ImapClient) -> Unit) =
        ImapClient(TestTls.account("localhost", server.port, TlsMode.Implicit), password, TestTls.sockets()).use {
            it.connect()
            it.select("INBOX")
            block(it)
        }

    private fun part(encodedBytes: Long) = MailPart("2", "base64", encodedBytes, Attachment("a.bin", "application/octet-stream", 1))

    @Test
    fun aFileThatIsCutOffIsAnError() {
        FakeImapServer().use { server ->
            server.addMessage(7, "Subject: x\r\n\r\nhi\r\n")
            server.sections["7/2"] = "AQID".toByteArray()
            withClient(server) { imap ->
                assertEquals(MailErrorKind.Protocol, (runCatching { imap.fetchFile(7, part(9_000_000)) {} }.exceptionOrNull() as MailException).kind)
            }
        }
    }

    @Test
    fun aServerThatSendsTheWholePartIsNotAskedAgain() {
        FakeImapServer().use { server ->
            server.addMessage(7, "Subject: x\r\n\r\nhi\r\n")
            server.sections["7/2"] = "AAAA".repeat(500_000).toByteArray()
            server.ignoreRange = true
            withClient(server) { imap ->
                var size = 0
                imap.fetchFile(7, part(2_000_000)) { size += it.size }
                assertEquals(1_500_000, size)
            }
            assertEquals(1, server.commands.count { "BODY.PEEK[2]" in it })
        }
    }

    @Test
    fun onlyChangedFlagsAreAskedForWhenTheServerCounts() {
        FakeImapServer().use { server ->
            server.modSeq = 9
            for (uid in 1L..3) server.addMessage(uid, "Subject: x\r\n\r\nhi\r\n")
            server.changedAt[2] = 9
            withClient(server) { imap ->
                assertEquals(9L, imap.select("INBOX").highestModSeq)
                assertEquals(setOf(2L), imap.fetchFlags(listOf(1, 2, 3), changedSince = 8).keys)
            }
        }
    }

    @Test
    fun aRefusedUploadIsNotAProtocolError() {
        FakeImapServer().use { server ->
            server.refuseAppend = true
            withClient(server) { imap ->
                assertEquals(MailErrorKind.NotStored, (runCatching { imap.append("Drafts", "x".toByteArray()) }.exceptionOrNull() as MailException).kind)
            }
        }
    }

    @Test
    fun aWriteThatStallsIsStopped() {
        java.net.ServerSocket(0, 1, java.net.InetAddress.getByName("127.0.0.1")).use { listener ->
            java.net.Socket("127.0.0.1", listener.localPort).use { socket ->
                // Nobody reads, so the write is stuck once the buffers are full.
                val start = System.nanoTime()
                val error = runCatching { watchedWrite(socket, socket.getOutputStream(), 300) { it.write(ByteArray(60_000_000)) } }.exceptionOrNull()
                assertTrue(error is java.io.IOException)
                assertTrue((System.nanoTime() - start) / 1_000_000 < 20_000)
            }
        }
    }

    @Test
    fun timeInWhichTheAppWasStoppedIsNotAStall() {
        // The writer and the watcher are both held up at once, as when Android freezes the app.
        val closed = java.util.concurrent.atomic.AtomicBoolean()
        val socket = object : java.net.Socket() {
            override fun close() = closed.set(true)
        }
        var writes = 0
        val out = object : java.io.OutputStream() {
            override fun write(value: Int) = Unit
            override fun write(bytes: ByteArray, from: Int, count: Int) {
                writes++
                Thread.sleep(100)
            }
        }
        watchedWrite(socket, out, 400) { it.write(ByteArray(160_000)) }
        assertEquals(10, writes)
        assertFalse(closed.get())
    }

    @Test
    fun onlyAnUntouchedUploadIsKirisOwn() {
        val account = TestTls.account("localhost", 1, TlsMode.Implicit)
        val raw = String(OutgoingMail.buildDraft(account, app.kiri.email.data.ComposeSeed(body = "x"), "<d@kiri.local>", 1_750_000_000_123).bytes)
        assertTrue(MimeParser.parseHeaders(raw.toByteArray()).ownCopy)
        val edited = raw.replace(Regex("(?m)^Date: .*$"), "Date: Mon, 16 Jun 2025 10:00:00 +0000")
        assertFalse(MimeParser.parseHeaders(edited.toByteArray()).ownCopy)
        assertFalse(MimeParser.parseHeaders("Subject: x\r\n\r\n".toByteArray()).ownCopy)
    }

    @Test
    fun anUploadCanCarryItsDate() {
        FakeImapServer().use { server ->
            withClient(server) { it.append("Sent Items", "x".toByteArray(), dateMillis = 1_750_000_000_000) }
            assertTrue(server.commands.any { "(\\Seen) \"15-Jun-2025 15:06:40 +0000\" {1}" in it })
        }
    }

    @Test
    fun oneMessageTheServerCannotGiveDoesNotStopTheOthers() {
        FakeImapServer().use { server ->
            for (uid in 1L..7) server.addMessage(uid, "Subject: x\r\n\r\nhi\r\n")
            server.badBody = 3
            withClient(server) { assertEquals(listOf(1L, 2L, 4L, 5L, 6L, 7L), it.fetchBodies((1L..7).toList()).map { body -> body.uid }) }
        }
    }
}
