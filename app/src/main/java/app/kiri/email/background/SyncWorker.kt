package app.kiri.email.background

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import androidx.annotation.StringRes
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import app.kiri.email.KiriApplication
import app.kiri.email.MainActivity
import app.kiri.email.R
import app.kiri.email.data.Account
import app.kiri.email.data.AppSettings
import app.kiri.email.data.KiriDatabase
import app.kiri.email.data.MailRepository
import app.kiri.email.data.PrefsSentJournal
import app.kiri.email.data.SecureStore
import app.kiri.email.data.SettingsStore
import app.kiri.email.data.SyncOutcome
import app.kiri.email.mail.MailErrorKind
import app.kiri.email.mail.MailException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.first
import java.util.concurrent.TimeUnit

/** The objects the app shares. The database opens only when [repository] is first used. */
class AppContainer(context: Context) {
    private val appContext = context.applicationContext
    private val cleanupScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    val secrets: SecureStore by lazy { SecureStore(appContext) }
    val settings: SettingsStore by lazy { SettingsStore(appContext) }
    val repository: MailRepository by lazy {
        MailRepository(KiriDatabase.get(appContext, secrets), secrets, PrefsSentJournal(appContext))
    }

    /** Work the screens still have to do when Kiri leaves the screen, before app lock closes the store. */
    var onLeaveScreen: (() -> Unit)? = null

    /** Closes the encrypted store so its pages and cached mail leave memory. */
    fun closeDatabase() {
        KiriDatabase.get(appContext, secrets).close()
    }

    /** Closes the store off the main thread when app lock turns on. */
    fun closeDatabaseAsync() {
        cleanupScope.launch {
            runCatching { repository.closeConnections() }
            runCatching { closeDatabase() }
        }
    }
}

/**
 * Background sync uses WorkManager only. No push service (UnifiedPush, FCM or anything else)
 * is used, so no third party is told when mail arrives. WorkManager asks Android's JobScheduler
 * to run [SyncWorker] about every 15 minutes when the chosen network is available.
 */
class SyncWorker(appContext: Context, params: WorkerParameters) : CoroutineWorker(appContext, params) {
    override suspend fun doWork(): Result {
        val container = (applicationContext as? KiriApplication)?.container ?: return Result.failure()
        return try {
            if (!maySync(container)) return Result.success()
            val accounts = container.repository.accounts()
            // Side by side, so an account with a slow or broken server does not hold up the others.
            val done = coroutineScope { accounts.map { async { sync(container, it, accounts.size > 1) } }.awaitAll() }
            if (done.all { it }) Result.success() else tryAgain()
        } catch (error: CancellationException) {
            throw error
        } catch (_: Exception) {
            // Kiri locked while the accounts were read, or the store could not be opened.
            if (maySync(container)) tryAgain() else Result.success()
        }
    }

    private fun tryAgain(): Result = if (runAttemptCount < 2) Result.retry() else Result.failure()

    /** With app lock on, the Keystore key cannot be used until the user unlocks Kiri. */
    private suspend fun maySync(container: AppContainer): Boolean =
        container.settings.settings.first().backgroundSync &&
            !(container.secrets.isLockEnabled() && !container.secrets.isUnlocked())

    /** Syncs one account and notifies if its user asked for that. False when it should be tried again soon. */
    private suspend fun sync(container: AppContainer, account: Account, several: Boolean): Boolean {
        val result = try {
            kotlin.Result.success(container.repository.syncInbox(account.id))
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            kotlin.Result.failure(error)
        }
        // The user may have removed the account, locked Kiri or turned sync off meanwhile. Then
        // there is nothing to report and nothing to try again.
        val stillHere = runCatching { container.repository.accounts().any { it.id == account.id } }.getOrDefault(true)
        if (!stillHere || !maySync(container)) return true
        val error = result.exceptionOrNull()
        container.settings.setSyncResult(account.id, error)
        val outcome = result.getOrNull() ?: SyncOutcome(0)
        // Counts all mail since Kiri was last open, as the notification replaces the one before.
        if (outcome.newCount > 0 && container.settings.settings.first().of(account.id).notifyNewMail) {
            MailNotifier.notifyNewMail(applicationContext, account, several, outcome.unseenCount)
        }
        if (error == null) {
            try {
                container.repository.syncDrafts(account.id)
            } catch (stopped: CancellationException) {
                throw stopped
            } catch (_: Exception) {
                // The drafts are safe on the phone, and the next sync tries again.
            }
        }
        // Only a bad connection or a busy server is worth another try soon. Repeating a refused password
        // can get the account blocked, and every try syncs the healthy accounts again as well.
        return (error as? MailException)?.kind !in setOf(MailErrorKind.Network, MailErrorKind.TryLater)
    }
}

/** Keeps exactly one periodic WorkManager job up to date. */
object SyncScheduler {
    const val WORK_NAME = "kiri-inbox-sync"

    fun schedule(context: Context, settings: AppSettings) {
        val workManager = WorkManager.getInstance(context.applicationContext)
        if (!settings.backgroundSync) {
            workManager.cancelUniqueWork(WORK_NAME)
            return
        }
        val constraints = Constraints.Builder()
            .setRequiredNetworkType(if (settings.wifiOnly) NetworkType.UNMETERED else NetworkType.CONNECTED)
            .build()
        val request = PeriodicWorkRequestBuilder<SyncWorker>(15, TimeUnit.MINUTES)
            .setConstraints(constraints)
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS)
            .build()
        workManager.enqueueUniquePeriodicWork(WORK_NAME, ExistingPeriodicWorkPolicy.UPDATE, request)
    }

    fun cancel(context: Context) {
        WorkManager.getInstance(context.applicationContext).cancelUniqueWork(WORK_NAME)
    }
}

/** Posts private notifications that never show a sender, recipient, subject or body. */
object MailNotifier {
    private const val NEW_MAIL_CHANNEL = "new_mail"
    private const val NOT_SENT_CHANNEL = "not_sent"
    private const val NEW_MAIL_ID = 1001
    private const val NOT_SENT_ID = 1002

    fun createChannels(context: Context) {
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        val channel = NotificationChannel(
            NEW_MAIL_CHANNEL,
            context.getString(R.string.notification_channel_name),
            NotificationManager.IMPORTANCE_DEFAULT,
        ).apply {
            description = context.getString(R.string.notification_channel_summary)
            setShowBadge(true)
        }
        manager.createNotificationChannel(channel)
        manager.createNotificationChannel(
            NotificationChannel(
                NOT_SENT_CHANNEL,
                context.getString(R.string.notification_not_sent_channel),
                NotificationManager.IMPORTANCE_DEFAULT,
            ),
        )
    }

    fun canNotify(context: Context): Boolean =
        ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED

    /**
     * Tells about new mail. With [several] accounts it names the account, but only by the name the
     * user chose for it: an address would show on the lock screen.
     */
    fun notifyNewMail(context: Context, account: Account, several: Boolean, count: Int) {
        if (count <= 0) return
        val text = if (count == 1) {
            context.getString(R.string.notification_one)
        } else {
            context.getString(R.string.notification_many, count)
        }
        val title = title(context, account, several, R.string.notification_title, R.string.notification_title_named)
        show(context, NEW_MAIL_CHANNEL, NEW_MAIL_ID, account, title, text, MainActivity.ACTION_OPEN_INBOX)
    }

    /** The background job gave up on a message, which otherwise only the dot in Folders would tell. */
    fun notifyNotSent(context: Context, account: Account, several: Boolean) {
        val title = title(context, account, several, R.string.notification_not_sent_title, R.string.notification_not_sent_title_named)
        val text = context.getString(R.string.notification_not_sent_body)
        show(context, NOT_SENT_CHANNEL, NOT_SENT_ID, account, title, text, MainActivity.ACTION_OPEN_OUTBOX)
    }

    private fun title(context: Context, account: Account, several: Boolean, @StringRes plain: Int, @StringRes named: Int): String =
        if (several && account.label.isNotBlank()) context.getString(named, account.label) else context.getString(plain)

    /** Kiri is open and shows all of this itself, for every account. */
    fun clear(context: Context) {
        context.getSystemService(NotificationManager::class.java)?.cancelAll()
    }

    private fun show(context: Context, channel: String, id: Int, account: Account, title: String, text: String, action: String) {
        if (!canNotify(context)) return
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        val intent = Intent(context, MainActivity::class.java).apply {
            this.action = action
            // Extras alone do not tell two intents apart, so without this every notification
            // would open the account of the newest one.
            identifier = account.id
            putExtra(MainActivity.EXTRA_ACCOUNT, account.id)
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val pending = PendingIntent.getActivity(context, id, intent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val notification = NotificationCompat.Builder(context, channel)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(title)
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setContentIntent(pending)
            .setAutoCancel(true)
            .setCategory(NotificationCompat.CATEGORY_EMAIL)
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .build()
        // The account is the tag, so each account has its own notification.
        manager.notify(account.id, id, notification)
    }
}
