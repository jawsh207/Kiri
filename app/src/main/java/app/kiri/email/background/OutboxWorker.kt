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
import app.kiri.email.data.Account
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import java.util.concurrent.TimeUnit

/**
 * Sends what is left in the Outbox when Kiri itself could not: the phone was offline, the mail
 * server was busy, or the app was closed. WorkManager runs it once there is a connection.
 */
class OutboxWorker(appContext: Context, params: WorkerParameters) : CoroutineWorker(appContext, params) {
    override suspend fun doWork(): Result {
        val container = (applicationContext as? KiriApplication)?.container ?: return Result.failure()
        // With app lock on, the mail and password cannot be read. Unlocking Kiri sends the Outbox.
        // One that is on its way already only needs Kiri to stay awake, or Android would freeze it halfway.
        if (container.secrets.isLockEnabled() && !container.secrets.isUnlocked()) {
            container.repository.awaitSending()
            return Result.success()
        }
        return try {
            val accounts = container.repository.accounts()
            // Side by side, so an account with a slow server does not hold up the others.
            val waiting = coroutineScope { accounts.map { async { send(container, it, accounts.size > 1) } }.awaitAll() }
            if (waiting.any { it }) Result.retry() else Result.success()
        } catch (error: CancellationException) {
            throw error
        } catch (_: Exception) {
            Result.retry()
        }
    }

    /** Sends the Outbox of one account. True when something is still waiting there. */
    private suspend fun send(container: AppContainer, account: Account, several: Boolean): Boolean = try {
        val result = container.repository.sendOutbox(account.id)
        if (result.failed != null) MailNotifier.notifyNotSent(applicationContext, account, several)
        result.waiting
    } catch (error: CancellationException) {
        throw error
    } catch (_: Exception) {
        true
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

    /** Drops the job when no account has anything waiting. */
    fun cancel(context: Context) {
        WorkManager.getInstance(context.applicationContext).cancelUniqueWork(WORK_NAME)
    }
}
