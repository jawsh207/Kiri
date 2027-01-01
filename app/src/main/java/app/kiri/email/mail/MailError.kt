package app.kiri.email.mail

import androidx.annotation.StringRes
import app.kiri.email.R
import java.io.IOException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.security.cert.CertPathValidatorException
import java.security.cert.CertificateException
import javax.net.ssl.SSLException
import javax.net.ssl.SSLPeerUnverifiedException

/** What went wrong, in terms the UI can explain without showing server text or secrets. */
enum class MailErrorKind {
    Auth,
    Network,
    Certificate,
    Protocol,
    TooLarge,

    /** The message is bigger than the mail server takes, nearly always because of its files. */
    TooLargeToSend,
    NotConfigured,

    /** The server refused for now and may accept later, for example when it is busy. */
    TryLater,

    /** The server does not accept one of the recipients. */
    RecipientRefused,

    /** The server does not accept the message itself. */
    MessageRefused,

    /**
     * The whole message was handed over, but the server's answer never came. It may have arrived, so
     * sending it again is the user's choice.
     */
    Unconfirmed,

    /** The message is on its way to the server, so it can no longer be changed. */
    Sending,

    /** The server replaced the folder, so saved message numbers no longer fit. */
    FolderChanged,

    /** The mailbox is already one of the accounts in Kiri. */
    AlreadyAdded,

    /** The mail server did not take a copy for one of its folders, for example because the mailbox is full. */
    NotStored,

    /** A file could not be written on this phone. */
    PhoneStorage,

    /** Files that the compose screen shows are not on this phone any more. */
    FilesMissing,

    /** The forwarded message is in none of the folders on the server. */
    MessageGone,
}

open class MailException(val kind: MailErrorKind) : Exception(kind.name)

/** The server answered, and the answer was no. The connection is still good for the next command. */
class RefusedException(kind: MailErrorKind) : MailException(kind)

/** Turns a failure into a short, plain message. Raw server replies and addresses are left out. */
@StringRes
fun mailErrorRes(error: Throwable): Int = when (error) {
    is MailException -> when (error.kind) {
        MailErrorKind.Auth -> R.string.error_credentials
        MailErrorKind.Network -> R.string.error_network
        MailErrorKind.Certificate -> R.string.error_certificate
        MailErrorKind.Protocol -> R.string.error_protocol
        MailErrorKind.TooLarge -> R.string.message_too_large
        MailErrorKind.TooLargeToSend -> R.string.error_too_large_to_send
        MailErrorKind.NotConfigured -> R.string.error_server
        MailErrorKind.TryLater -> R.string.error_try_later
        MailErrorKind.RecipientRefused -> R.string.error_recipient_refused
        MailErrorKind.MessageRefused -> R.string.error_message_refused
        MailErrorKind.Unconfirmed -> R.string.error_unconfirmed
        MailErrorKind.Sending -> R.string.error_sending
        MailErrorKind.FolderChanged -> R.string.error_folder_changed
        MailErrorKind.AlreadyAdded -> R.string.error_already_added
        MailErrorKind.NotStored -> R.string.error_not_stored
        MailErrorKind.PhoneStorage -> R.string.error_phone_storage
        MailErrorKind.FilesMissing -> R.string.error_files_missing
        MailErrorKind.MessageGone -> R.string.error_message_gone
    }
    else -> R.string.error_generic
}

/**
 * True when the server's certificate or name was refused. Android also reports a dropped
 * connection as an [SSLException], and that is a network problem.
 */
fun isCertificateFailure(error: SSLException): Boolean =
    generateSequence<Throwable>(error) { it.cause }.take(10).any {
        it is CertificateException || it is CertPathValidatorException || it is SSLPeerUnverifiedException
    }

/** Runs a network step and turns low-level failures into [MailException]. */
inline fun <T> networkCall(block: () -> T): T {
    try {
        return block()
    } catch (error: MailException) {
        throw error
    } catch (error: SSLException) {
        throw MailException(if (isCertificateFailure(error)) MailErrorKind.Certificate else MailErrorKind.Network)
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
