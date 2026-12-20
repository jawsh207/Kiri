package app.mail.letter

import android.content.Intent
import android.os.Bundle
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import app.mail.letter.ui.InboxRequest
import app.mail.letter.ui.LetterApp
import app.mail.letter.ui.theme.LetterTheme

/**
 * The app's only activity. It blocks screenshots and the recent-apps preview, then draws
 * Letter with Compose. Every screen lives inside [LetterApp].
 */
class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        if (intent?.action == ACTION_OPEN_INBOX) InboxRequest.trigger()
        setContent {
            LetterTheme {
                LetterApp()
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
        const val ACTION_OPEN_INBOX = "app.mail.letter.OPEN_INBOX"
    }
}
