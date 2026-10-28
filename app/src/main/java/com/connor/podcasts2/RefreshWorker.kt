package com.connor.podcasts2

import android.content.Context
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.ListenableWorker
import androidx.work.WorkerParameters
import java.util.concurrent.TimeUnit

/**
 * Periodic (6h) feed refresh + auto-download, plus a one-shot pull of sync
 * state when connectivity returns is handled in-app; this worker only
 * refreshes feeds.
 */
class RefreshWorker(
    context: Context,
    params: WorkerParameters
) : CoroutineWorker(context, params) {

    override suspend fun doWork(): Result {
        val app = applicationContext as App
        val only = app.settings.refreshUnmeteredOnly.value
        if (only && !app.network.unmetered()) return ListenableWorker.Result.retry()
        app.refreshAll()
        app.sync.pull()
        return ListenableWorker.Result.success()
    }

    companion object {
        private const val WORK = "refresh"

        fun schedule(context: Context) {
            val constraints = Constraints.Builder()
                .setRequiredNetworkType(NetworkType.CONNECTED)
                .build()
            val request = PeriodicWorkRequestBuilder<RefreshWorker>(6, TimeUnit.HOURS)
                .setConstraints(constraints)
                .build()
            WorkManager.getInstance(context).enqueueUniquePeriodicWork(
                WORK,
                ExistingPeriodicWorkPolicy.KEEP,
                request
            )
        }
    }
}
