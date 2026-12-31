package app.kiri.email.data

import app.kiri.email.mail.ImapClient
import app.kiri.email.mail.SecureSocket
import app.kiri.email.mail.TlsSockets
import app.kiri.email.mail.networkCall
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asContextElement
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Keeps one signed-in IMAP connection per account for a short while, so that opening a message,
 * marking it read and archiving it do not each start with a new TLS handshake and sign-in. A
 * connection is used by one job at a time; a second job meanwhile gets its own. A connection that
 * had any error is closed and never used again.
 */
class ImapSessions(
    private val sockets: TlsSockets = SecureSocket,
    private val idleMs: Long = IDLE_MS,
    private val now: () -> Long = { System.nanoTime() / 1_000_000 },
) {
    private class Idle(val client: ImapClient, val account: Account, val password: String, val since: Long)

    private val idle = HashMap<String, Idle>()

    /** Goes up when connections must go, so one that is in use then is not kept afterwards. */
    private var generation = 0
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /** Runs [block] with a signed-in connection for [account]. */
    fun <T> use(account: Account, password: String, block: (ImapClient) -> T): T {
        val calls = current.get()
        val started = synchronized(idle) { generation }
        val client = take(account, password, calls) ?: ImapClient(account, password, sockets).also { fresh ->
            calls?.add(fresh)
            try {
                fresh.connect()
            } catch (error: Throwable) {
                calls?.remove(fresh)
                fresh.close()
                throw error
            }
        }
        var kept = false
        try {
            val result = block(client)
            kept = calls?.remove(client) != false && keep(client, account, password, started)
            return result
        } finally {
            calls?.remove(client)
            if (!kept) client.close()
        }
    }

    /** The idle connection of [account], if it still fits and still works. */
    private fun take(account: Account, password: String, calls: OpenCalls?): ImapClient? {
        val found = synchronized(idle) { idle.remove(account.id) } ?: return null
        calls?.add(found.client)
        val age = now() - found.since
        val fits = found.password == password && found.account.sameServer(account) && age < idleMs
        // The phone may have changed networks, or the server hung up. Asking costs one short answer.
        val works = fits && (age < TRUSTED_MS || runCatching { networkCall { found.client.check() } }.isSuccess)
        if (works) return found.client
        calls?.remove(found.client)
        found.client.close()
        return null
    }

    private fun keep(client: ImapClient, account: Account, password: String, started: Int): Boolean {
        if (idleMs <= 0) return false
        val mine = Idle(client, account, password, now())
        synchronized(idle) {
            if (generation != started || account.id in idle) return false
            idle[account.id] = mine
        }
        scope.launch {
            delay(idleMs)
            val expired = synchronized(idle) { (idle[account.id] === mine).also { if (it) idle.remove(account.id) } }
            if (expired) client.close()
        }
        return true
    }

    private fun Account.sameServer(other: Account): Boolean =
        signInName == other.signInName && imapHost == other.imapHost && imapPort == other.imapPort && imapTls == other.imapTls

    /** Closes what is idle: when Kiri locks, and when an account is removed or gets a new password. */
    fun closeAll() {
        val all = synchronized(idle) {
            generation++
            idle.values.toList().also { idle.clear() }
        }
        for (each in all) each.client.close()
    }

    /** The connections one job has open. */
    private class OpenCalls {
        private val clients = mutableSetOf<ImapClient>()
        private var aborted = false

        @Synchronized
        fun add(client: ImapClient) {
            clients += client
            if (aborted) client.abort()
        }

        /** False when the job was cancelled, so the connection is closed or about to be. */
        @Synchronized
        fun remove(client: ImapClient): Boolean {
            clients -= client
            return !aborted
        }

        @Synchronized
        fun abort() {
            aborted = true
            clients.forEach { it.abort() }
        }
    }

    companion object {
        const val IDLE_MS = 60_000L
        private const val TRUSTED_MS = 3_000L
        private val current = ThreadLocal<OpenCalls?>()

        /**
         * Runs [block] on the IO threads and closes its connections when it is cancelled. A read that
         * waits for a server cannot be stopped in another way and would hold the account's lock until
         * it times out. Only for work that may stop anywhere: never for sending, moving or deleting.
         */
        suspend fun <T> cancellable(block: suspend () -> T): T {
            val calls = OpenCalls()
            return withContext(Dispatchers.IO + current.asContextElement(calls)) {
                val watcher = launch(start = CoroutineStart.UNDISPATCHED) {
                    try {
                        awaitCancellation()
                    } finally {
                        calls.abort()
                    }
                }
                try {
                    block()
                } catch (error: Throwable) {
                    // A closed connection looks like a network error. It was the cancellation.
                    currentCoroutineContext().ensureActive()
                    throw error
                } finally {
                    watcher.cancel()
                }
            }
        }
    }
}
