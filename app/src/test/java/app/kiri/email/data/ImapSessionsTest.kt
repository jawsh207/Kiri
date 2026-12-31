package app.kiri.email.data

import app.kiri.email.mail.FakeImapServer
import app.kiri.email.mail.MailErrorKind
import app.kiri.email.mail.MailException
import app.kiri.email.mail.TestTls
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Tests that connections are shared, and that they are dropped when they must be. */
class ImapSessionsTest {
    private val password = FakeImapServer.PASSWORD

    private fun account(server: FakeImapServer) = TestTls.account("localhost", server.port, TlsMode.Implicit)

    @Test
    fun jobsAfterEachOtherShareAConnection() {
        FakeImapServer().use { server ->
            var now = 0L
            val sessions = ImapSessions(TestTls.sockets(), now = { now })
            repeat(3) { sessions.use(account(server), password) { it.select("INBOX") } }
            assertEquals(1, server.sessions)
            now += 10_000 // idle for a while: checked, then used again
            sessions.use(account(server), password) { it.select("INBOX") }
            assertEquals(1, server.sessions)
            assertTrue(server.awaitCommand("NOOP"))
            now += ImapSessions.IDLE_MS // too old
            sessions.use(account(server), password) { it.select("INBOX") }
            assertEquals(2, server.sessions)
            sessions.closeAll()
            sessions.use(account(server), password) { it.select("INBOX") }
            assertEquals(3, server.sessions)
        }
    }

    @Test
    fun jobsAtTheSameTimeGetTheirOwnConnection() {
        FakeImapServer().use { server ->
            val sessions = ImapSessions(TestTls.sockets())
            sessions.use(account(server), password) { sessions.use(account(server), password) { it.select("INBOX") } }
            assertEquals(2, server.sessions)
        }
    }

    @Test
    fun aConnectionWithAnErrorOrAnOldPasswordIsNotUsedAgain() {
        FakeImapServer().use { server ->
            val sessions = ImapSessions(TestTls.sockets())
            runCatching { sessions.use(account(server), password) { throw MailException(MailErrorKind.Protocol) } }
            sessions.use(account(server), password) { it.select("INBOX") }
            assertEquals(2, server.sessions)
            val refused = runCatching { sessions.use(account(server), "wrong") { it.select("INBOX") } }.exceptionOrNull()
            assertEquals(MailErrorKind.Auth, (refused as MailException).kind)
        }
    }

    @Test
    fun cancellingEndsAReadThatWaitsForTheServer() {
        FakeImapServer().use { server ->
            server.addMessage(1, "Subject: x\r\n\r\nHi\r\n")
            server.hangOnBodies = true
            val sessions = ImapSessions(TestTls.sockets())
            var ended: Throwable? = null
            runBlocking {
                val job = launch(Dispatchers.Default) {
                    try {
                        ImapSessions.cancellable { sessions.use(account(server), password) { it.select("INBOX"); it.fetchBodies(listOf(1)) } }
                    } catch (error: Throwable) {
                        ended = error
                        throw error
                    }
                }
                while (!server.awaitCommand("BODY.PEEK[]")) Unit
                val start = System.nanoTime()
                job.cancelAndJoin()
                assertTrue("The read must end at once", System.nanoTime() - start < 5_000_000_000)
            }
            assertNotNull(ended)
            assertTrue(ended is kotlinx.coroutines.CancellationException)
        }
    }
}
