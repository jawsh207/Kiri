package app.kiri.email.data

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.provider.MediaStore
import app.kiri.email.mail.Attachment
import java.io.IOException

/**
 * Saves attachments to the phone's Downloads folder. Android's shared media store takes new files
 * without a storage permission. It is used instead of the system's save screen, because opening
 * another screen would lock Kiri when app lock is on and lose the message being read.
 */
object Downloads {
    /** Writes [bytes] and returns the address of the new file. A failed write leaves no file. */
    fun save(context: Context, attachment: Attachment, bytes: ByteArray): Uri {
        val resolver = context.contentResolver
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, attachment.name)
            put(MediaStore.MediaColumns.MIME_TYPE, attachment.type)
            // Other apps cannot see the file until it is complete.
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values) ?: throw IOException("Downloads refused the file")
        try {
            (resolver.openOutputStream(uri) ?: throw IOException("Downloads gave no stream")).use { it.write(bytes) }
            resolver.update(uri, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null)
        } catch (error: Throwable) {
            runCatching { resolver.delete(uri, null, null) }
            throw error
        }
        return uri
    }
}
