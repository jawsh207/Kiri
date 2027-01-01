package app.kiri.email.data

import app.kiri.email.mail.FakeImapServer
import app.kiri.email.mail.MailFlag
import app.kiri.email.mail.MimeParser
import java.time.ZoneOffset
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.Random

/**
 * Random changes on the phone, on the server and on another device, in between syncs and broken
 * connections. Each run gives null when all went well, or what went wrong. The same [seed] repeats a run.
 */
class SyncScenarios(private val repository: MailRepository, private val db: KiriDatabase, private val imap: FakeImapServer, private val accountId: String) {
    private val log = ArrayDeque<String>()

    private fun note(text: String) {
        log += text
        if (log.size > 12) log.removeFirst()
    }

    private fun onServer() = synchronized(imap.messages) { imap.messages.filter { "\\Deleted" !in it.flags } }

    /** What is written in a draft is never lost: not on this phone, and not what another device wrote. */
    suspend fun drafts(seed: Long, steps: Int): String? {
        val random = Random(seed)
        imap.storeAppendedFrom = 10
        repository.syncFolder(accountId, Folder.Drafts)
        var count = 0
        var draft = 1
        var phone: String? = null
        // The last text that the other device wrote in each draft, by Message-ID.
        val other = mutableMapOf<String, String>()
        fun texts() = onServer().map { MimeParser.parse(it.raw).content.text }
        for (step in 1..steps) {
            val id = "d$draft"
            when (random.nextInt(9)) {
                0, 1, 2 -> {
                    phone = "phone${++count}"
                    repository.saveDraft(accountId, id, ComposeSeed(subject = "s", body = phone))
                    note(phone)
                }
                3 -> {
                    runCatching { repository.uploadDraft(accountId, id) }
                    note("upload")
                }
                4 -> {
                    imap.dropAfterAppend = true
                    runCatching { repository.uploadDraft(accountId, id) }
                    imap.dropAfterAppend = false
                    note("broken upload")
                }
                5 -> onServer().maxByOrNull { it.uid }?.let { newest ->
                    val text = "other${++count}"
                    val messageId = MimeParser.parseHeaders(newest.raw).messageId
                    val uid = maxOf(imap.messages.maxOf { it.uid }, imap.storeAppendedFrom!!) + 1
                    val date = DateTimeFormatter.RFC_1123_DATE_TIME.format(ZonedDateTime.now(ZoneOffset.UTC).plusSeconds(1_000L + count))
                    imap.messages.removeIf { it.uid == newest.uid }
                    imap.addMessage(uid, "From: me@example.com\r\nSubject: s\r\nDate: $date\r\nMessage-ID: $messageId\r\n\r\n$text\r\n")
                    imap.storeAppendedFrom = uid + 1
                    other[messageId] = text
                    note("$text in $messageId")
                }
                6 -> {
                    repository.syncFolder(accountId, Folder.Drafts)
                    note("sync")
                }
                7 -> {
                    repository.syncFolder(accountId, Folder.Drafts)
                    repository.syncDrafts(accountId)
                    note("sync and upload")
                }
                8 -> if (phone != null && random.nextInt(3) == 0) {
                    repository.deleteDraft(accountId, id)
                    repository.flushDraftDeletes(accountId)
                    phone = null
                    draft++
                    note("deleted $id")
                }
            }
            val server = texts()
            val here = db.localDrafts(accountId).map { it.seed.body }
            val lost = other.values.filter { it !in server }
            if (lost.isNotEmpty()) return "Run $seed step $step: $lost of the other device is gone. Server $server, phone $here, $log"
            val replaced = other["<d$draft@kiri.local>"] != null
            if (phone != null && phone !in here && phone !in server && !replaced) return "Run $seed step $step: $phone is gone. Server $server, phone $here, $log"
        }
        repeat(2) {
            repository.syncFolder(accountId, Folder.Drafts)
            repository.syncDrafts(accountId)
        }
        repository.syncFolder(accountId, Folder.Drafts)
        val shown = repository.messages(accountId, Folder.Drafts, "").map { it.preview }.sorted()
        return if (shown == texts().sorted()) null else "Run $seed: the list shows $shown, the server has ${texts()}, $log"
    }

    /** After a sync the Inbox here is the same as on the server. With [counts] the server counts its changes. */
    suspend fun inbox(seed: Long, steps: Int, counts: Boolean): String? {
        val random = Random(seed)
        var next = 1L
        var change = 1L
        fun changed(uid: Long?) {
            change++
            if (uid != null) imap.changedAt[uid] = change
            if (counts) imap.modSeq = change
        }
        fun arrive() {
            imap.addMessage(next, "From: a$next@example.com\r\nSubject: s$next\r\nMessage-ID: <m$next@x>\r\n\r\nbody\r\n")
            changed(next++)
        }
        repeat(195) { arrive() }
        repository.syncFolder(accountId, Folder.Inbox)
        for (step in 1..steps) {
            val server = synchronized(imap.messages) { imap.messages.toList() }
            val here = repository.messages(accountId, Folder.Inbox, "")
            when (random.nextInt(8)) {
                0, 1 -> repeat(1 + random.nextInt(6)) { arrive() }
                2 -> {
                    val gone = server[random.nextInt(server.size)]
                    imap.messages.remove(gone)
                    changed(null)
                    note("gone ${gone.uid}")
                }
                3, 4 -> {
                    val message = server[random.nextInt(server.size)]
                    val flag = if (random.nextBoolean()) "\\Seen" else "\\Flagged"
                    if (flag in message.flags) message.flags -= flag else message.flags += flag
                    changed(message.uid)
                    note("server $flag ${message.uid}")
                }
                5 -> here.randomOrNull(random)?.let { message ->
                    repository.setFlag(accountId, listOf(message.id), MailFlag.entries[random.nextInt(2)], random.nextBoolean())
                    if (random.nextBoolean()) repository.pushFlags(accountId)
                    note("phone flag ${message.uid}")
                }
                6 -> repository.syncFolder(accountId, Folder.Starred)
                7 -> if (random.nextInt(6) == 0) {
                    repository.keepOlder(accountId, Folder.Inbox)
                    note("older")
                }
            }
            if (random.nextInt(3) > 0) continue
            repeat(2) { repository.syncFolder(accountId, Folder.Inbox) }
            val depth = db.meta("depth_${accountId}_${Folder.Inbox.key}")?.toInt() ?: 200
            val all = synchronized(imap.messages) { imap.messages.toList() }.sortedBy { it.uid }
            val wanted = (all.takeLast(depth) + all.filter { "\\Flagged" in it.flags }).associate { it.uid to Pair("\\Seen" in it.flags, "\\Flagged" in it.flags) }
            val found = repository.messages(accountId, Folder.Inbox, "").associate { it.uid!! to Pair(it.read, it.starred) }
            if (wanted != found) {
                val wrong = (wanted.keys + found.keys).filter { wanted[it] != found[it] }.take(3).map { "$it: server ${wanted[it]}, phone ${found[it]}" }
                return "Run $seed step $step: $wrong, $log"
            }
        }
        return null
    }

    private fun <T> List<T>.randomOrNull(random: Random): T? = if (isEmpty()) null else this[random.nextInt(size)]
}
