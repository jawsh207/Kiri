package app.kiri.email.data

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.provider.MediaStore
import app.kiri.email.mail.Attachment
import app.kiri.email.mail.MailErrorKind
import app.kiri.email.mail.MailException
import java.io.FilterOutputStream
import java.io.IOException
import java.io.OutputStream

/**
 * Saves attachments to the phone's Downloads folder. Android's shared media store takes new files
 * without a storage permission. It is used instead of the system's save screen, because opening
 * another screen would lock Kiri when app lock is on and lose the message being read.
 */
object Downloads {
    /**
     * Makes a file, lets [write] fill it and returns its address. If that fails or is cancelled, no file
     * is left. When the phone is the reason, such as no free space, the error is
     * [MailErrorKind.PhoneStorage], so that it is not taken for a problem with the network.
     */
    suspend fun save(context: Context, attachment: Attachment, write: suspend (OutputStream) -> Unit): Uri {
        val resolver = context.contentResolver
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, attachment.name)
            put(MediaStore.MediaColumns.MIME_TYPE, attachment.type)
            // Other apps cannot see the file until it is complete.
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values) ?: throw MailException(MailErrorKind.PhoneStorage)
        try {
            PhoneFile(resolver.openOutputStream(uri) ?: throw IOException("Downloads gave no stream")).use { write(it) }
            resolver.update(uri, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null)
        } catch (error: Throwable) {
            runCatching { resolver.delete(uri, null, null) }
            throw if (error is IOException) MailException(MailErrorKind.PhoneStorage) else error
        }
        return uri
    }

    /** Says at once that a failed write is the phone's. The bytes come from the network, which has the same kind of error. */
    private class PhoneFile(file: OutputStream) : FilterOutputStream(file) {
        override fun write(bytes: ByteArray, from: Int, count: Int) = try {
            out.write(bytes, from, count)
        } catch (_: IOException) {
            throw MailException(MailErrorKind.PhoneStorage)
        }
    }
}
