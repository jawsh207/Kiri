package app.kiri.email.data

import app.kiri.email.mail.MailErrorKind
import java.util.UUID

/** What the Outbox holds now. A message is waiting unless it is being sent or has [failed]. */
data class OutboxStatus(
    val ids: List<String> = emptyList(),
    val sending: Set<String> = emptySet(),
    val failed: Map<String, MailErrorKind> = emptyMap(),
) {
    val waiting: Int get() = ids.count { it !in failed && it !in sending }

    /** True while a message is waiting or on its way, so the background job is still needed. */
    val unfinished: Boolean get() = ids.any { it !in failed }
}

/** How one pass over the Outbox went. [failed] is the last refusal that needs the user. */
data class OutboxResult(val sent: Int, val failed: MailErrorKind?, val waiting: Boolean)

/** The plain rules of the Outbox, kept apart from the phone and the network so they can be tested. */
object OutboxRules {
    /** How long a server may keep saying "try later" before Kiri asks the user. */
    const val MAX_BUSY_MS = 2L * 24 * 60 * 60 * 1000

    /**
     * True when a message should stay in the queue after [kind]. Being offline can last any time,
     * so it never fails a message. When the server took the whole message but its answer was lost,
     * trying again could deliver it twice, so that is up to the user. Anything else would only fail again until the user acts.
     */
    fun keepsWaiting(kind: MailErrorKind, queuedAt: Long, now: Long): Boolean = when (kind) {
        MailErrorKind.Network -> true
        MailErrorKind.TryLater -> now - queuedAt < MAX_BUSY_MS
        else -> false
    }

    /**
     * The random part of the Message-ID. It is the same for every try of one queued message, so a
     * mail server can spot a repeat when the connection dropped before its answer arrived. A
     * message that was edited and queued again has a new [queuedAt], and so a new ID.
     */
    fun messageToken(id: String, queuedAt: Long): String =
        UUID.nameUUIDFromBytes("$id|$queuedAt".toByteArray(Charsets.UTF_8)).toString()

    /** One line per failed message, for the small key/value table. */
    fun encodeFailures(failed: Map<String, MailErrorKind>): String =
        failed.entries.joinToString("\n") { "${it.key}|${it.value.name}" }

    /** Reads [encodeFailures] back. Lines that cannot be read are left out. */
    fun decodeFailures(text: String): Map<String, MailErrorKind> =
        text.split('\n').mapNotNull { line ->
            val id = line.substringBefore('|')
            val kind = MailErrorKind.entries.firstOrNull { it.name == line.substringAfter('|', "") }
            if (id.isEmpty() || kind == null) null else id to kind
        }.toMap()
}
