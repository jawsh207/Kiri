package app.kiri.email.data

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.provider.MediaStore
import app.kiri.email.mail.Attachment
import java.io.IOException
import java.io.OutputStream

/**
 * Saves attachments to the phone's Downloads folder. Android's shared media store takes new files
 * without a storage permission. It is used instead of the system's save screen, because opening
 * another screen would lock Kiri when app lock is on and lose the message being read.
 */
object Downloads {
    /** Makes a file, lets [write] fill it and returns its address. If that fails or is cancelled, no file is left. */
    suspend fun save(context: Context, attachment: Attachment, write: suspend (OutputStream) -> Unit): Uri {
        val resolver = context.contentResolver
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, attachment.name)
            put(MediaStore.MediaColumns.MIME_TYPE, attachment.type)
            // Other apps cannot see the file until it is complete.
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values) ?: throw IOException("Downloads refused the file")
        try {
            (resolver.openOutputStream(uri) ?: throw IOException("Downloads gave no stream")).use { write(it) }
            resolver.update(uri, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null)
        } catch (error: Throwable) {
            runCatching { resolver.delete(uri, null, null) }
            throw error
        }
        return uri
    }
}
