package app.mail.letter

import android.app.Application
import app.mail.letter.background.AppContainer
import app.mail.letter.background.MailNotifier

/** Holds the shared objects and makes the notification channel once at start-up. */
class LetterApplication : Application() {
    val container: AppContainer by lazy { AppContainer(this) }

    override fun onCreate() {
        super.onCreate()
        MailNotifier.createChannel(this)
    }
}
