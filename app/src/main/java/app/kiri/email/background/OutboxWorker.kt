package app.kiri.email.background

import android.content.Context
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.OutOfQuotaPolicy
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import app.kiri.email.KiriApplication
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.concurrent.TimeUnit

/**
 * Sends what is left in the Outbox when Kiri itself could not: the phone was offline, the mail
 * server was busy, or the app was closed. WorkManager runs it once there is a connection.
 */
class OutboxWorker(appContext: Context, params: WorkerParameters) : CoroutineWorker(appContext, params) {
    override suspend fun doWork(): Result {
        val container = (applicationContext as? KiriApplication)?.container ?: return Result.failure()
        // With app lock on, the mail and password cannot be read. Unlocking Kiri sends the Outbox.
        if (container.secrets.isLockEnabled() && !container.secrets.isUnlocked()) return Result.success()
        return try {
            val account = withContext(Dispatchers.IO) { container.repository.accounts().firstOrNull() }
                ?: return Result.success()
            val result = container.repository.sendOutbox(account.id)
            if (result.failed != null) MailNotifier.notifyNotSent(applicationContext)
            if (result.waiting) Result.retry() else Result.success()
        } catch (error: CancellationException) {
            throw error
        } catch (_: Exception) {
            Result.retry()
        }
    }
}

/**
 * Keeps at most one Outbox job. It uses any connection and ignores the background sync settings,
 * because the user asked for these messages to be sent.
 */
object OutboxScheduler {
    private const val WORK_NAME = "kiri-outbox"

    /**
     * Asks for a run as soon as there is a connection. While the app makes its first try
     * ([appIsSending]), the job is only a safety net for when the app is stopped, so it waits.
     */
    fun schedule(context: Context, appIsSending: Boolean) {
        val builder = OneTimeWorkRequestBuilder<OutboxWorker>()
            .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS)
        // Android may hold back an ordinary job for minutes after the phone reconnects.
        if (appIsSending) builder.setInitialDelay(1, TimeUnit.MINUTES)
        else builder.setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST)
        val request = builder.build()
        // Replacing also forgets the long pause that earlier failures built up.
        WorkManager.getInstance(context.applicationContext)
            .enqueueUniqueWork(WORK_NAME, ExistingWorkPolicy.REPLACE, request)
    }

    /** Drops the job when nothing is waiting or the account is gone. */
    fun cancel(context: Context) {
        WorkManager.getInstance(context.applicationContext).cancelUniqueWork(WORK_NAME)
    }
}
