package app.kiri.email

import android.app.Activity
import android.content.Intent
import android.os.Bundle

/**
 * Takes email links and shared files from other apps and hands them to [MainActivity]. Android opens this
 * inside the other app's task. Without it, a second Kiri would run there beside the first one.
 */
class ShareActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val received = intent
        if (received != null && savedInstanceState == null) {
            val forward = Intent(received).apply {
                selector = null
                setPackage(null)
                setClass(this@ShareActivity, MainActivity::class.java)
                // The right to read the shared files goes along.
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP or
                    Intent.FLAG_GRANT_READ_URI_PERMISSION
            }
            try {
                startActivity(forward)
            } catch (_: SecurityException) {
                // The other app shared a file that it may not pass on. The rest still opens.
                forward.removeExtra(Intent.EXTRA_STREAM)
                forward.clipData = null
                startActivity(forward)
            }
        }
        finish()
    }
}
