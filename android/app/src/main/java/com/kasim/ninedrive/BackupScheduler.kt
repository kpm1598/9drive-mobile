package com.kasim.ninedrive

import android.content.Context
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import java.util.concurrent.TimeUnit

object BackupScheduler {
    private const val PERIODIC_NAME = "ninedrive-auto-backup"
    private const val MANUAL_NAME = "ninedrive-manual-backup"

    fun schedule(ctx: Context) {
        val constraints = Constraints.Builder()
            .setRequiredNetworkType(
                if (BackupSettings.wifiOnly(ctx)) NetworkType.UNMETERED else NetworkType.CONNECTED
            )
            .setRequiresCharging(BackupSettings.chargingOnly(ctx))
            .build()
        val request = PeriodicWorkRequestBuilder<BackupWorker>(7, TimeUnit.DAYS)
            .setConstraints(constraints)
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 15, TimeUnit.MINUTES)
            .build()
        WorkManager.getInstance(ctx).enqueueUniquePeriodicWork(
            PERIODIC_NAME, ExistingPeriodicWorkPolicy.UPDATE, request
        )
    }

    fun backupNow(ctx: Context) {
        // Manual run: user pressed the button, so Wi-Fi/charging toggles don't block it.
        val constraints = Constraints.Builder()
            .setRequiredNetworkType(NetworkType.CONNECTED)
            .build()
        val request = OneTimeWorkRequestBuilder<BackupWorker>()
            .setConstraints(constraints)
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 1, TimeUnit.MINUTES)
            .build()
        // KEEP, not REPLACE: pressing the button again (or pressing it while
        // a run is going) must not cancel/restart the run in progress.
        WorkManager.getInstance(ctx).enqueueUniqueWork(
            MANUAL_NAME, ExistingWorkPolicy.KEEP, request
        )
    }
}
