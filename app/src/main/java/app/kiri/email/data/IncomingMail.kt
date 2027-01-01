package app.kiri.email.data

import android.content.Intent
import android.net.Uri
import app.kiri.email.mail.Addresses
import app.kiri.email.mail.Attachments
import app.kiri.email.mail.Mailto
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** A message that another app wants to write with Kiri: an email link, or shared text and files. */
class IncomingMail(val seed: ComposeSeed, val uris: List<Uri>) {
    companion object {
        private const val MAX_TEXT_CHARS = 100_000
        private const val MAX_SUBJECT_CHARS = 900

        /**
         * Reads what another app sent, or null when it is nothing to write about. Any app can send this,
         * so it only fills in the compose screen: the user still has to tap Send. The sender account is
         * never taken from it, and files only as content addresses, as a path could be one of Kiri's own.
         */
        fun from(intent: Intent): IncomingMail? = try {
            when (intent.action) {
                Intent.ACTION_VIEW, Intent.ACTION_SENDTO -> {
                    val link = intent.dataString.orEmpty()
                    if (link.startsWith("mailto:", ignoreCase = true)) read(intent, Mailto.parse(link) ?: ComposeSeed(), emptyList()) else null
                }
                Intent.ACTION_SEND -> read(intent, ComposeSeed(), listOfNotNull(intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)))
                Intent.ACTION_SEND_MULTIPLE -> read(intent, ComposeSeed(), intent.getParcelableArrayListExtra(Intent.EXTRA_STREAM, Uri::class.java).orEmpty())
                else -> null
            }
        } catch (_: RuntimeException) {
            // Another app can send data that cannot be read at all.
            null
        }

        private fun read(intent: Intent, link: ComposeSeed, uris: List<Uri>): IncomingMail {
            fun addresses(key: String): String =
                intent.getStringArrayExtra(key).orEmpty().map { it.orEmpty().trim() }.filter { Addresses.isValid(it) }.distinct().joinToString(", ")
            val subject = intent.getCharSequenceExtra(Intent.EXTRA_SUBJECT)?.toString().orEmpty()
                .filter { it == ' ' || it.code >= 0x20 }.trim().take(MAX_SUBJECT_CHARS)
            val text = intent.getCharSequenceExtra(Intent.EXTRA_TEXT)?.toString().orEmpty()
                .replace("\r\n", "\n").replace('\r', '\n').take(MAX_TEXT_CHARS)
            return IncomingMail(
                seed = ComposeSeed(
                    to = link.to.ifEmpty { addresses(Intent.EXTRA_EMAIL) },
                    cc = link.cc.ifEmpty { addresses(Intent.EXTRA_CC) },
                    bcc = link.bcc.ifEmpty { addresses(Intent.EXTRA_BCC) },
                    subject = link.subject.ifEmpty { subject },
                    body = link.body.ifEmpty { text },
                ),
                uris = uris.filter { it.scheme == "content" }.distinct().take(Attachments.MAX_FILES + 1),
            )
        }
    }
}

/** Holds [IncomingMail] until Kiri can show it, for example until it is unlocked or has an account. */
object IncomingMails {
    private val _next = MutableStateFlow<IncomingMail?>(null)
    val next: StateFlow<IncomingMail?> = _next.asStateFlow()

    fun add(mail: IncomingMail) {
        _next.value = mail
    }

    /** Clears [mail] after it is handled, so it runs once. */
    fun consume(mail: IncomingMail) {
        _next.compareAndSet(mail, null)
    }
}
