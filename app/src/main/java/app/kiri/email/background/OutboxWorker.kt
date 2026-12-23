package app.kiri.email.background

import android.content.Context
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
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
            if (container.repository.sendOutbox(account.id).waiting) Result.retry() else Result.success()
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

    /** Asks for a run soon. The short delay leaves the first try to the open app. */
    fun schedule(context: Context) {
        val request = OneTimeWorkRequestBuilder<OutboxWorker>()
            .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
            .setInitialDelay(1, TimeUnit.MINUTES)
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 1, TimeUnit.MINUTES)
            .build()
        // Replacing also forgets the long pause that earlier failures built up.
        WorkManager.getInstance(context.applicationContext)
            .enqueueUniqueWork(WORK_NAME, ExistingWorkPolicy.REPLACE, request)
    }

    /** Drops the job when nothing is waiting or the account is gone. */
    fun cancel(context: Context) {
        WorkManager.getInstance(context.applicationContext).cancelUniqueWork(WORK_NAME)
    }
}
