package com.example.data.sync

import android.content.Context
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.example.data.remote.GoogleDriveEdgeClient
import com.example.data.remote.SupabaseConfig
import com.example.data.remote.SupabaseException
import com.example.data.remote.SupabaseHttpClient
import java.util.concurrent.TimeUnit

/** Processes the server-owned queue. Nothing deletes directly from an Android device. */
class DriveDeletionWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        if (!SupabaseConfig.isConfigured) return Result.success()
        val client = SupabaseHttpClient.getInstance(applicationContext)
        if (client.session.value == null) return Result.success()
        val outcome = GoogleDriveEdgeClient(client).retryDriveDeletions()
        val error = outcome.exceptionOrNull()
        if (error is SupabaseException && error.httpStatus in listOf(401, 403)) return Result.success()
        val pending = outcome.getOrDefault(true)
        return if (pending && runAttemptCount < 8) Result.retry() else Result.success()
    }
    companion object {
        fun schedule(context: Context) {
            val request = OneTimeWorkRequestBuilder<DriveDeletionWorker>()
                .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 1, TimeUnit.MINUTES)
                .build()
            WorkManager.getInstance(context.applicationContext)
                .enqueueUniqueWork("matherram_drive_deletion", ExistingWorkPolicy.KEEP, request)
        }
    }
}
