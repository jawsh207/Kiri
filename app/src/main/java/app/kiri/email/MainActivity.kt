package app.kiri.email

import android.content.Intent
import android.os.Bundle
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import app.kiri.email.data.Folder
import app.kiri.email.data.IncomingMail
import app.kiri.email.data.IncomingMails
import app.kiri.email.ui.KiriApp
import app.kiri.email.ui.NotificationTap
import app.kiri.email.ui.NotificationTaps
import app.kiri.email.ui.theme.KiriTheme

/**
 * The app's only activity. It blocks screenshots and the recent-apps preview, then draws
 * Kiri with Compose. Every screen lives inside [KiriApp].
 */
class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        // Stop other apps from drawing a fake screen over Kiri.
        window.setHideOverlayWindows(true)
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        // Only a fresh launch from a notification opens its account. A rotation must not
        // replay the old intent and throw away the screen the user is on.
        val isOld = (intent?.flags ?: 0) and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY != 0
        if (savedInstanceState == null && !isOld) receive(intent)
        setContent {
            KiriTheme {
                KiriApp()
            }
        }
    }

    /** A tap on a notification while the app is open goes to the account it is about. */
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        receive(intent)
    }

    private fun receive(intent: Intent?) {
        openFromNotification(intent)
        intent?.let { IncomingMail.from(it) }?.let { IncomingMails.add(it) }
    }

    private fun openFromNotification(intent: Intent?) {
        if (intent == null) return
        val folder = when (intent.action) {
            ACTION_OPEN_INBOX -> Folder.Inbox
            ACTION_OPEN_OUTBOX -> Folder.Outbox
            else -> return
        }
        NotificationTaps.add(NotificationTap(intent.getStringExtra(EXTRA_ACCOUNT), folder))
    }

    companion object {
        const val ACTION_OPEN_INBOX = "app.kiri.email.OPEN_INBOX"
        const val ACTION_OPEN_OUTBOX = "app.kiri.email.OPEN_OUTBOX"
        const val EXTRA_ACCOUNT = "account"
    }
}
