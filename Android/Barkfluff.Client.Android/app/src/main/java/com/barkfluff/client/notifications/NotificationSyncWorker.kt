package com.barkfluff.client.notifications

import android.content.Context
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.android.EntryPointAccessors
import dagger.hilt.components.SingletonComponent
import java.util.concurrent.TimeUnit

/** FCM may release the process as soon as onDeletedMessages returns. */
class NotificationSyncWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    @EntryPoint
    @InstallIn(SingletonComponent::class)
    interface Dependencies {
        fun notificationSync(): NotificationSync
    }

    override suspend fun doWork(): Result {
        val expected = inputData.getString(REGISTRATION) ?: return Result.failure()
        val sync = EntryPointAccessors.fromApplication(applicationContext, Dependencies::class.java).notificationSync()
        return if (sync.reconcile(expected)) Result.success() else Result.retry()
    }

    companion object {
        private const val REGISTRATION = "registration"

        internal fun enqueue(context: Context, registration: String): Boolean = try {
            val request = OneTimeWorkRequestBuilder<NotificationSyncWorker>()
                .setInputData(workDataOf(REGISTRATION to registration))
                .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
                .build()
            // Wait only for WorkManager's local transaction on the FCM thread, never for network.
            WorkManager.getInstance(context).enqueueUniqueWork(
                "notification-sync-$registration", ExistingWorkPolicy.REPLACE, request,
            ).result.get(2, TimeUnit.SECONDS)
            true
        } catch (_: Exception) {
            false
        }
    }
}
