package app.kiri.email

import android.content.Intent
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
        // Stop other apps from drawing a fake screen over Kiri (available on minSdk 31).
        window.setHideOverlayWindows(true)
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        // Only a fresh launch from the notification opens the Inbox. A rotation must not
        // replay the old intent and throw away the screen the user is on.
        if (savedInstanceState == null && intent?.action == ACTION_OPEN_INBOX) InboxRequest.trigger()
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
