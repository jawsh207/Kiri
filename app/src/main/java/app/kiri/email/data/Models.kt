package app.kiri.email.data

import app.kiri.email.mail.Attachment
import app.kiri.email.mail.ImapWire
import app.kiri.email.mail.MailAddress
import app.kiri.email.mail.MailErrorKind
import app.kiri.email.mail.OutgoingFile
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
    /** The user's own name for this account, such as Work. Empty until they choose one. */
    val label: String = "",
    /** The name to sign in with when it is not the address. Empty for nearly every provider. */
    val login: String = "",
) {
    /** What both mail servers are given as the user name. */
    val signInName: String get() = login.ifBlank { email }

    /** What the screens call this account. */
    val title: String get() = label.ifBlank { displayName }
}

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
    val login: String = "",
)

/**
 * Message folders. Inbox, Sent, Archive, Drafts, Spam and Trash sync with the server. Starred is
 * a view of starred mail from the other folders, not a folder of its own. Outbox holds mail on this phone until it is sent. Server
 * folders made by the user use [custom] keys, so they sync and list like other folders.
 */
data class Folder(val key: String, val title: String? = null) {
    val isLocalOnly: Boolean get() = this == Starred || this == Outbox
    val isOther: Boolean get() = this != Inbox && this != Starred
    val isCustom: Boolean get() = title != null

    /** The server's own name for a folder made by the user. [title] is the readable form. */
    val path: String get() = key.removePrefix(CUSTOM_PREFIX)

    companion object {
        val Inbox = Folder("Inbox")
        val Starred = Folder("Starred")
        val Sent = Folder("Sent")
        val Outbox = Folder("Outbox")
        val Archive = Folder("Archive")
        val Drafts = Folder("Drafts")
        val Spam = Folder("Spam")
        val Trash = Folder("Trash")

        /** Folders that map to a server mailbox found with LIST. */
        val standardServerFolders = listOf(Sent, Archive, Drafts, Spam, Trash)
        private val standard = listOf(Inbox, Starred, Sent, Outbox, Archive, Drafts, Spam, Trash)
        private const val CUSTOM_PREFIX = "mailbox:"

        fun custom(path: String): Folder = Folder(CUSTOM_PREFIX + path, ImapWire.decodeMailboxName(path))

        fun fromKey(key: String): Folder = when {
            key.startsWith(CUSTOM_PREFIX) -> custom(key.removePrefix(CUSTOM_PREFIX))
            else -> standard.firstOrNull { it.key == key } ?: Folder(key)
        }
    }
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
    val messageId: String,
    val references: String,
    val sizeBytes: Long,
    /** Only read for a single message, not for lists. */
    val replyTo: String = "",
)

/** A message with its text. HTML is already cleaned; raw HTML is never stored or shown. */
data class FullMessage(
    val summary: MessageSummary,
    val bodyText: String,
    val bodyHtml: String,
    val remoteImages: List<RemoteImage> = emptyList(),
    val attachments: List<Attachment> = emptyList(),
)

/** A message that was moved to another server folder. [row] brings it back on screen at once. */
data class MovedMail(val messageId: String, val from: Folder, val to: Folder, val row: SavedRow)

/** A file added to a message that is being written. */
data class DraftFile(val id: String, val info: Attachment)

/**
 * Where the files of a forward come from. The message can be moved before they are loaded, which gives it
 * another [id], so its [messageId] is kept to find it again.
 */
data class ForwardSource(val id: String, val accountId: String, val messageId: String) {
    fun encode(): String = "$id\n$accountId\n$messageId"

    companion object {
        /** Reads [encode] back. Builds before this one kept only the id. */
        fun decode(text: String): ForwardSource {
            val parts = text.split('\n')
            return ForwardSource(parts[0], parts.getOrElse(1) { "" }, parts.getOrElse(2) { "" })
        }
    }
}

/** What the compose screen starts with. */
data class ComposeSeed(
    val to: String = "",
    val cc: String = "",
    val bcc: String = "",
    val subject: String = "",
    val body: String = "",
    /** The text of a long forwarded message. It is sent after [body], but not edited with it. */
    val quote: String = "",
    val inReplyTo: String = "",
    val references: String = "",
    val draftId: String? = null,
    /** The files to send, in order. Their bytes are in the database. */
    val files: List<DraftFile> = emptyList(),
    /** The account it belongs to, or null for the one that is open. */
    val accountId: String? = null,
    /** An encoded [ForwardSource] whose files still have to be added. Until then this cannot be sent. */
    val filesOf: String? = null,
    /** Why the last try to send this message failed, shown when it is opened for editing. */
    val sendError: MailErrorKind? = null,
) {
    /** All of the text, as it is sent. */
    val text: String get() = body + quote
}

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
    val files: List<OutgoingFile> = emptyList(),
)

/**
 * Result of one inbox sync. [newCount] is the unread mail this sync found; the first sync only sets
 * a baseline and finds none. [unseenCount] also has what earlier syncs found since Kiri was last open.
 */
data class SyncOutcome(val newCount: Int, val unseenCount: Int = newCount)

/** What signing out would lose: mail in the Outbox, and drafts and [sent] mail the server has no copy of yet. */
data class UnsentMail(val outbox: Int, val drafts: Int, val sent: Int = 0) {
    val total: Int get() = outbox + drafts + sent
}
