package app.kiri.email

import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import app.kiri.email.ui.InboxRequest
import app.kiri.email.ui.KiriApp
import app.kiri.email.ui.theme.KiriTheme

/**
 * The app's only activity. It blocks screenshots and the recent-apps preview, then draws
 * Kiri with Compose. Every screen lives inside [KiriApp].
 */
class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        // Stop other apps from drawing a fake screen over Kiri.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) window.setHideOverlayWindows(true)
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        if (intent?.action == ACTION_OPEN_INBOX) InboxRequest.trigger()
        setContent {
            KiriTheme {
                KiriApp()
            }
        }
    }

    /** A tap on the new-mail notification while the app is open returns to the Inbox. */
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (intent.action == ACTION_OPEN_INBOX) InboxRequest.trigger()
    }

    companion object {
        const val ACTION_OPEN_INBOX = "app.kiri.email.OPEN_INBOX"
    }
}
