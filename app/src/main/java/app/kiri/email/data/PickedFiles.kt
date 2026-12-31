package app.kiri.email.data

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import app.kiri.email.mail.Attachment
import app.kiri.email.mail.Attachments
import app.kiri.email.mail.MailErrorKind
import app.kiri.email.mail.MailException
import java.io.ByteArrayOutputStream
import java.io.IOException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** What the user chose in Android's file picker for one draft. Empty when they went back. */
class FilePick(val accountId: String, val draftId: String, val uris: List<Uri>)

/**
 * Holds picked files until the draft they are for is open. With app lock on, Kiri locks while the
 * picker is in front, so that is only after the next unlock.
 */
object PickedFiles {
    private val _next = MutableStateFlow<FilePick?>(null)
    val next: StateFlow<FilePick?> = _next.asStateFlow()

    fun add(pick: FilePick) {
        _next.value = pick
    }

    /** Clears [pick] after it is handled, so it runs once. */
    fun consume(pick: FilePick) {
        _next.compareAndSet(pick, null)
    }

    /**
     * Reads a picked file whole. Fails with [MailErrorKind.TooLargeToSend] once it has more than
     * [room] bytes, whatever size the other app gave for it.
     */
    fun read(context: Context, uri: Uri, room: Long): Pair<Attachment, ByteArray> {
        // The picker gives nothing else. A path could point at Kiri's own files.
        if (uri.scheme != "content") throw IOException("Not a picked file")
        val resolver = context.contentResolver
        var name = ""
        var size = 0L
        resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)?.use { cursor ->
            if (cursor.moveToFirst()) {
                name = cursor.getString(0).orEmpty()
                if (!cursor.isNull(1)) size = cursor.getLong(1)
            }
        }
        if (size > room) throw MailException(MailErrorKind.TooLargeToSend)
        val out = ByteArrayOutputStream(size.coerceIn(0, room).toInt())
        val input = resolver.openInputStream(uri) ?: throw IOException("No data")
        input.use {
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val count = it.read(buffer)
                if (count < 0) break
                if (out.size() + count > room) throw MailException(MailErrorKind.TooLargeToSend)
                out.write(buffer, 0, count)
            }
        }
        val bytes = out.toByteArray()
        return Attachments.create(name, resolver.getType(uri).orEmpty().lowercase(), bytes.size.toLong()) to bytes
    }
}
