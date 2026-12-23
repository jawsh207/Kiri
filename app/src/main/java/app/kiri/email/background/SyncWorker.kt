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
import app.kiri.email.data.AppSettings
import app.kiri.email.data.KiriDatabase
import app.kiri.email.data.MailRepository
import app.kiri.email.data.PrefsSentJournal
import app.kiri.email.data.SecureStore
import app.kiri.email.data.SettingsStore
import app.kiri.email.mail.mailErrorRes
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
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
        cleanupScope.launch { runCatching { closeDatabase() } }
    }
}

/**
 * Background sync uses WorkManager only. No push service (UnifiedPush, FCM or anything else)
 * is used, so no third party is told when mail arrives. WorkManager asks Android's JobScheduler
 * to run [SyncWorker] about every 15 minutes when the chosen network is available.
 */
class SyncWorker(appContext: Context, params: WorkerParameters) : CoroutineWorker(appContext, params) {
    override suspend fun doWork(): Result {
        val app = applicationContext as? KiriApplication ?: return Result.failure()
        val container = app.container
        var syncedAccountId: String? = null
        return try {
            val settings = container.settings.settings.first()
            if (!settings.backgroundSync) return Result.success()
            // With app lock on, the Keystore key cannot be used until the user unlocks Kiri.
            if (container.secrets.isLockEnabled() && !container.secrets.isUnlocked()) return Result.success()
            val account = withContext(Dispatchers.IO) { container.repository.accounts().firstOrNull() }
                ?: return Result.success()
            syncedAccountId = account.id
            val outcome = withContext(Dispatchers.IO) { container.repository.syncInbox(account.id) }
            // The account may have signed out while this sync was running: do not report or notify then.
            val stillPresent = withContext(Dispatchers.IO) { container.repository.accounts().any { it.id == account.id } }
            if (!stillPresent) return Result.success()
            // Re-read the settings and lock state, since the user may have changed them mid-sync.
            val latest = container.settings.settings.first()
            if (!latest.backgroundSync) return Result.success()
            if (container.secrets.isLockEnabled() && !container.secrets.isUnlocked()) return Result.success()
            container.settings.setSyncResult(ok = true, error = null)
            if (outcome.newCount > 0 && latest.notifyNewMail) {
                MailNotifier.notifyNewMail(applicationContext, outcome.newCount)
            }
            Result.success()
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            // After sign-out or a mid-sync lock there is nothing to report and nothing to retry.
            val accountId = syncedAccountId
            val stop = withContext(Dispatchers.IO) {
                val secrets = container.secrets
                if (secrets.isLockEnabled() && !secrets.isUnlocked()) {
                    true
                } else if (accountId == null) {
                    false
                } else {
                    runCatching { container.repository.accounts().none { it.id == accountId } }.getOrDefault(false)
                }
            }
            if (stop) return Result.success()
            container.settings.setSyncResult(ok = false, error = applicationContext.getString(mailErrorRes(error)))
            if (runAttemptCount < 2) Result.retry() else Result.failure()
        }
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
            description = context.getString(R.string.settings_notify_summary)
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

    fun notifyNewMail(context: Context, count: Int) {
        if (count <= 0) return
        val text = if (count == 1) {
            context.getString(R.string.notification_one)
        } else {
            context.getString(R.string.notification_many, count)
        }
        show(context, NEW_MAIL_CHANNEL, NEW_MAIL_ID, R.string.notification_title, text, MainActivity.ACTION_OPEN_INBOX)
    }

    /** The background job gave up on a message, which otherwise only the dot in Folders would tell. */
    fun notifyNotSent(context: Context) {
        val text = context.getString(R.string.notification_not_sent_body)
        show(context, NOT_SENT_CHANNEL, NOT_SENT_ID, R.string.notification_not_sent_title, text, Intent.ACTION_MAIN)
    }

    /** Kiri is open and shows all of this itself. */
    fun clear(context: Context) {
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        manager.cancel(NEW_MAIL_ID)
        manager.cancel(NOT_SENT_ID)
    }

    private fun show(context: Context, channel: String, id: Int, @StringRes title: Int, text: String, action: String) {
        if (!canNotify(context)) return
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        val intent = Intent(context, MainActivity::class.java).apply {
            this.action = action
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val pending = PendingIntent.getActivity(context, id, intent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val notification = NotificationCompat.Builder(context, channel)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(context.getString(title))
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setContentIntent(pending)
            .setAutoCancel(true)
            .setCategory(NotificationCompat.CATEGORY_EMAIL)
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .setOnlyAlertOnce(true)
            .build()
        manager.notify(id, notification)
    }
}
