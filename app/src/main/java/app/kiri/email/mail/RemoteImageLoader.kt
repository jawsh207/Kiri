package app.kiri.email.mail

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.URL
import javax.net.ssl.HttpsURLConnection

/**
 * Downloads one remote mail image over HTTPS after the user asks for it. Only safe https links
 * are accepted, redirects must stay on https, and the size and decoded dimensions are capped.
 * Call [load] from an IO thread.
 */
object RemoteImageLoader {
    private const val CONNECT_TIMEOUT_MS = 15_000
    private const val READ_TIMEOUT_MS = 20_000
    private const val MAX_BYTES = 4 * 1024 * 1024
    private const val MAX_DIMENSION = 1024
    private const val MAX_REDIRECTS = 3

    fun load(url: String): Bitmap {
        if (!HtmlSanitizer.isSafeImageUrl(url)) throw IOException("Blocked image URL")
        var current = url
        var redirects = 0
        while (true) {
            val connection = URL(current).openConnection() as HttpsURLConnection
            connection.instanceFollowRedirects = false
            connection.connectTimeout = CONNECT_TIMEOUT_MS
            connection.readTimeout = READ_TIMEOUT_MS
            connection.setRequestProperty("Accept", "image/*")
            connection.setRequestProperty("User-Agent", "Kiri/1.0")
            try {
                val code = connection.responseCode
                if (code in 300..399) {
                    val location = connection.getHeaderField("Location") ?: throw IOException("Bad redirect")
                    val next = URL(URL(current), location).toString()
                    if (!HtmlSanitizer.isSafeImageUrl(next) || redirects >= MAX_REDIRECTS) {
                        throw IOException("Blocked redirect")
                    }
                    redirects++
                    current = next
                    continue
                }
                if (code != HttpsURLConnection.HTTP_OK) throw IOException("HTTP $code")
                if (connection.contentLengthLong > MAX_BYTES) throw IOException("Image too large")
                return decode(readLimited(connection.inputStream))
            } finally {
                connection.disconnect()
            }
        }
    }

    private fun readLimited(input: InputStream): ByteArray {
        val out = ByteArrayOutputStream()
        val buffer = ByteArray(16 * 1024)
        input.use { stream ->
            while (true) {
                val read = stream.read(buffer)
                if (read < 0) break
                if (out.size() + read > MAX_BYTES) throw IOException("Image too large")
                out.write(buffer, 0, read)
            }
        }
        return out.toByteArray()
    }

    private fun decode(bytes: ByteArray): Bitmap {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) throw IOException("Not an image")
        var sample = 1
        while (bounds.outWidth / sample > MAX_DIMENSION || bounds.outHeight / sample > MAX_DIMENSION) sample *= 2
        val options = BitmapFactory.Options().apply { inSampleSize = sample }
        return BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options) ?: throw IOException("Could not decode image")
    }
}
