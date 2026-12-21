package app.kiri.email.data

import app.kiri.email.mail.MailAddress
import app.kiri.email.mail.RemoteImage

/** How a connection is protected. Kiri never uses an unencrypted connection. */
enum class TlsMode(val label: String) {
    Implicit("TLS"),
    StartTls("STARTTLS"),
}

/** One mailbox account. The password is not part of this model; it lives in [SecureStore]. */
data class Account(
    val id: String,
    val email: String,
    val displayName: String,
    val imapHost: String,
    val imapPort: Int,
    val imapTls: TlsMode,
    val smtpHost: String,
    val smtpPort: Int,
    val smtpTls: TlsMode,
    val sentFolder: String,
    val createdAt: Long,
)

/** What the add-account form sends. Password is used once, then encrypted and stored. */
data class AccountForm(
    val displayName: String,
    val email: String,
    val password: String,
    val imapHost: String,
    val imapPort: Int,
    val imapTls: TlsMode,
    val smtpHost: String,
    val smtpPort: Int,
    val smtpTls: TlsMode,
)

/**
 * Message folders. Inbox, Archive, Drafts, Spam and Trash sync with the server. Sent keeps
 * local copies of what was sent, and Outbox is local (Kiri sends mail right away).
 */
enum class Folder {
    Inbox,
    Sent,
    Outbox,
    Archive,
    Drafts,
    Spam,
    Trash,
    ;

    val isLocalOnly: Boolean get() = this == Sent || this == Outbox
    val isOther: Boolean get() = this != Inbox && this != Sent
}

/** Everything a list row needs. The message body is loaded separately. */
data class MessageSummary(
    val id: String,
    val accountId: String,
    val folder: Folder,
    val uid: Long?,
    val fromName: String,
    val fromAddress: String,
    val to: String,
    val cc: String,
    val subject: String,
    val preview: String,
    val dateMillis: Long,
    val read: Boolean,
    val starred: Boolean,
    val hasBody: Boolean,
    val hasHtml: Boolean,
    val remoteBlocked: Boolean,
    val messageId: String,
    val inReplyTo: String,
    val references: String,
    val sizeBytes: Long,
)

/** A message with its text. HTML is already cleaned; raw HTML is never stored or shown. */
data class FullMessage(
    val summary: MessageSummary,
    val bodyText: String,
    val bodyHtml: String,
    val remoteImages: List<RemoteImage> = emptyList(),
)

/** What the compose screen starts with. */
data class ComposeSeed(
    val to: String = "",
    val cc: String = "",
    val bcc: String = "",
    val subject: String = "",
    val body: String = "",
    val inReplyTo: String = "",
    val references: String = "",
)

/** A message the user has asked to send. */
data class OutgoingDraft(
    val to: List<MailAddress>,
    val cc: List<MailAddress> = emptyList(),
    val bcc: List<MailAddress> = emptyList(),
    val subject: String,
    val body: String,
    val inReplyTo: String? = null,
    val references: String? = null,
    val dateMillis: Long = System.currentTimeMillis(),
)

/** A sent message is now in the Sent folder. */
data class SentMessage(val id: String)

/** Result of one inbox sync. [newCount] leaves out the first sync, which only sets a baseline. */
data class SyncOutcome(val newCount: Int)
