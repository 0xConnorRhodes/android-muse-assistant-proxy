package com.connor.musevoice.remote

import android.content.Context
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.concurrent.TimeUnit

/**
 * The expiry clock for pending confirmation sends: one one-shot worker
 * per pending command, scheduled ~1 minute after its TTL, sweeping all
 * due pendings (result `expired`, notification withdrawn). Sweeps also
 * run opportunistically on every command, on app open, and on review
 * screen open, so an expired send can never be approved from a screen
 * that is already open. WorkManager instead of AlarmManager: the app
 * already runs WorkManager for uploads, and exact-alarm permission is
 * not worth asking for a one-hour grace period.
 */
class ExpiryWorker(context: Context, params: WorkerParameters) :
    androidx.work.CoroutineWorker(context, params) {

    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        runCatching { SmsCommands.sweepExpired(applicationContext) }
        Result.success()
    }

    companion object {
        /** Schedules the sweep for one pending send's TTL (+ grace). */
        fun schedule(context: Context, commandId: String, delayMs: Long) {
            val request = OneTimeWorkRequestBuilder<ExpiryWorker>()
                .setInitialDelay(delayMs + GRACE_MS, TimeUnit.MILLISECONDS)
                .build()
            WorkManager.getInstance(context)
                .enqueueUniqueWork("sms-expiry-$commandId", ExistingWorkPolicy.KEEP, request)
        }

        private const val GRACE_MS = 60 * 1000L
    }
}
