package app.mail.letter.mail

import androidx.annotation.StringRes
import app.mail.letter.R
import java.io.IOException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import javax.net.ssl.SSLException

/** What went wrong, in terms the UI can explain without showing server text or secrets. */
enum class MailErrorKind {
    Auth,
    Network,
    Certificate,
    Protocol,
    TooLarge,
    NotConfigured,
}

class MailException(val kind: MailErrorKind) : Exception(kind.name)

/** Turns a failure into a short, plain message. Raw server replies and addresses are left out. */
@StringRes
fun mailErrorRes(error: Throwable): Int = when (error) {
    is MailException -> when (error.kind) {
        MailErrorKind.Auth -> R.string.error_credentials
        MailErrorKind.Network -> R.string.error_network
        MailErrorKind.Certificate -> R.string.error_certificate
        MailErrorKind.Protocol -> R.string.error_protocol
        MailErrorKind.TooLarge -> R.string.message_too_large
        MailErrorKind.NotConfigured -> R.string.error_server
    }
    else -> R.string.error_generic
}

/** Runs a network step and turns low-level failures into [MailException]. */
inline fun <T> networkCall(block: () -> T): T {
    try {
        return block()
    } catch (error: MailException) {
        throw error
    } catch (_: SSLException) {
        throw MailException(MailErrorKind.Certificate)
    } catch (_: SocketTimeoutException) {
        throw MailException(MailErrorKind.Network)
    } catch (_: UnknownHostException) {
        throw MailException(MailErrorKind.Network)
    } catch (_: IOException) {
        throw MailException(MailErrorKind.Network)
    } catch (_: IndexOutOfBoundsException) {
        throw MailException(MailErrorKind.Protocol)
    } catch (_: IllegalArgumentException) {
        throw MailException(MailErrorKind.Protocol)
    }
}
