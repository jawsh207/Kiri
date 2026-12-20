package app.kiri.email

import android.app.Application
import app.kiri.email.background.AppContainer
import app.kiri.email.background.MailNotifier

/** Holds the shared objects and makes the notification channel once at start-up. */
class KiriApplication : Application() {
    val container: AppContainer by lazy { AppContainer(this) }

    override fun onCreate() {
        super.onCreate()
        MailNotifier.createChannel(this)
    }
}
