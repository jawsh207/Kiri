package app.kiri.email.mail

import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket

/**
 * Makes the sockets for IMAP and SMTP. Only TLS 1.2 and 1.3 are allowed, the trust store
 * checks the server and the hostname is checked too. Cleartext is never used after STARTTLS.
 * [sslContext] is the system trust store in the app; tests pass their own to trust a local
 * test server with a self-made certificate.
 */
open class TlsSockets(private val sslContext: () -> SSLContext) {
    /**
     * Opens a plain TCP connection. Only STARTTLS callers use this, and only before upgrading.
     * [onSocket] gets the socket before it connects, so another thread can close it meanwhile.
     */
    fun openTcp(host: String, port: Int, onSocket: (Socket) -> Unit = {}): Socket {
        val socket = Socket()
        onSocket(socket)
        socket.soTimeout = SecureSocket.READ_TIMEOUT_MS
        socket.connect(InetSocketAddress(host, port), SecureSocket.CONNECT_TIMEOUT_MS)
        return socket
    }

    /** Wraps [plain] in TLS, checks the hostname and completes the handshake. */
    fun upgrade(plain: Socket, host: String, port: Int): SSLSocket {
        val ssl = sslContext().socketFactory.createSocket(plain, host, port, true) as SSLSocket
        val supported = ssl.supportedProtocols.toSet()
        val allowed = listOf("TLSv1.3", "TLSv1.2").filter { it in supported }
        if (allowed.isEmpty()) throw MailException(MailErrorKind.Protocol)
        ssl.enabledProtocols = allowed.toTypedArray()
        ssl.sslParameters = ssl.sslParameters.apply { endpointIdentificationAlgorithm = "HTTPS" }
        ssl.soTimeout = SecureSocket.READ_TIMEOUT_MS
        ssl.startHandshake()
        return ssl
    }

    /** One step: TCP then TLS. Used for implicit-TLS ports such as IMAP 993 and SMTP 465. */
    fun connectTls(host: String, port: Int, onSocket: (Socket) -> Unit = {}): SSLSocket =
        upgrade(openTcp(host, port, onSocket), host, port)
}

/**
 * Runs [write] with a stream to [out] that is watched. A read from a socket can time out, but a write
 * cannot: when the network stalls it would wait for many minutes. So when nothing has moved for
 * [limitMs], [tcp] is closed and the write fails. Time in which Android had stopped Kiri does not count. [tcp] must be the plain socket, because closing a TLS
 * socket can itself wait for the write.
 */
internal fun watchedWrite(tcp: Socket?, out: OutputStream, limitMs: Long = STALL_LIMIT_MS, write: (OutputStream) -> Unit) {
    val lock = Object()
    var done = false
    var moved = false
    val watcher = Thread {
        synchronized(lock) {
            val step = (limitMs / 20).coerceIn(1, 1_000)
            var still = 0L
            while (!done && still < limitMs) {
                val from = System.nanoTime()
                lock.wait(step)
                // One step at most. A longer one means that nothing ran at all, and not that the network stalls.
                still = if (moved) 0 else still + ((System.nanoTime() - from) / 1_000_000).coerceIn(0, step)
                moved = false
            }
            if (!done) runCatching { tcp?.close() }
        }
    }
    watcher.isDaemon = true
    watcher.start()
    try {
        write(object : OutputStream() {
            override fun write(value: Int) = write(byteArrayOf(value.toByte()), 0, 1)

            override fun write(bytes: ByteArray, from: Int, count: Int) {
                var at = from
                val end = from + count
                // In small steps, so that a slow connection still shows that it moves.
                while (at < end) {
                    val step = minOf(STALL_STEP_BYTES, end - at)
                    out.write(bytes, at, step)
                    at += step
                    synchronized(lock) { moved = true }
                }
            }

            override fun flush() = out.flush()
        })
    } finally {
        synchronized(lock) {
            done = true
            lock.notifyAll()
        }
    }
}

private const val STALL_LIMIT_MS = 60_000L
private const val STALL_STEP_BYTES = 16 * 1024

private val systemTls: SSLContext by lazy {
    SSLContext.getInstance("TLS").apply { init(null, null, null) }
}

/** The app's sockets: the phone's system certificate store, TLS 1.2 and 1.3 only. */
object SecureSocket : TlsSockets({ systemTls }) {
    const val CONNECT_TIMEOUT_MS = 20_000
    const val READ_TIMEOUT_MS = 30_000
}
