package app.kiri.email.mail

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

private val systemTls: SSLContext by lazy {
    SSLContext.getInstance("TLS").apply { init(null, null, null) }
}

/** The app's sockets: the phone's system certificate store, TLS 1.2 and 1.3 only. */
object SecureSocket : TlsSockets({ systemTls }) {
    const val CONNECT_TIMEOUT_MS = 20_000
    const val READ_TIMEOUT_MS = 30_000
}
