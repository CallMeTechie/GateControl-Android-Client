package com.gatecontrol.android.drive

import android.content.Context
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.Data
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
import kotlinx.coroutines.withTimeoutOrNull
import timber.log.Timber
import java.util.concurrent.TimeUnit

/**
 * Brings the app back for the uploads it keeps ([DriveWritten]) after Android ended it. It sends nothing itself: there is one
 * queue, [DriveTransfers], with its order, pauses and questions. This only starts it (by making it) and stays as long as it
 * works, so there is never a second run beside it. Android often does not end an app but freezes it, its timers too: then
 * [DriveTransfers.work] does what they would have done.
 */
class DriveUploadWorker(appContext: Context, params: WorkerParameters) : CoroutineWorker(appContext, params) {
    @EntryPoint
    @InstallIn(SingletonComponent::class)
    interface Deps {
        fun driveTransfers(): DriveTransfers
    }

    override suspend fun doWork(): Result {
        val transfers = DriveUploadWork.transfers(applicationContext)
        // not through by then: Android would stop this soon anyway, a large file goes on where it is ([DriveApi.uploadKept])
        val through = withTimeoutOrNull(LONGEST_MS) { transfers.work(daily = DriveUploadWork.isDaily(inputData)) } != null
        if (DriveUploadWork.isDaily(inputData)) {
            if (transfers.daysLeft()) DriveUploadWork.daily(applicationContext, again = true)
            return Result.success()
        }
        return if (through) Result.success() else Result.retry()
    }

    private companion object {
        const val LONGEST_MS = 9 * 60_000L
    }
}

object DriveUploadWork {
    internal const val NEXT = "drive-upload-next"
    private const val DAY = "drive-upload-day"

    /** The one queue of the app; another in a test. */
    internal var transfers: (Context) -> DriveTransfers = { EntryPointAccessors.fromApplication(it, DriveUploadWorker.Deps::class.java).driveTransfers() }

    /** In [delayMs], once there is a network the uploads may use; takes the place of the time planned before. */
    fun plan(context: Context, delayMs: Long) = enqueue(context, NEXT, delayMs, ExistingWorkPolicy.REPLACE)

    /** Some time, unless one is planned already. */
    fun ensure(context: Context) = enqueue(context, NEXT, TimeUnit.MINUTES.toMillis(15), ExistingWorkPolicy.KEEP)

    /** Nothing waits any more. */
    fun cancel(context: Context) {
        runCatching { WorkManager.getInstance(context).cancelUniqueWork(NEXT) }
    }

    /** What Drive refused, once a day: one planned already stays; [again]: from the running one itself, the next. */
    fun daily(context: Context, again: Boolean = false) =
        enqueue(context, DAY, TimeUnit.DAYS.toMillis(1), if (again) ExistingWorkPolicy.REPLACE else ExistingWorkPolicy.KEEP)

    fun isDaily(data: Data): Boolean = data.getBoolean(DAY, false)

    private fun enqueue(context: Context, name: String, delayMs: Long, policy: ExistingWorkPolicy) {
        runCatching {
            val request = OneTimeWorkRequestBuilder<DriveUploadWorker>()
                .setConstraints(Constraints.Builder().setRequiredNetworkType(if (DriveSettings.wifiOnly(context)) NetworkType.UNMETERED else NetworkType.CONNECTED).build())
                .setInputData(workDataOf(DAY to (name == DAY)))
                .setInitialDelay(delayMs, TimeUnit.MILLISECONDS)
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 15, TimeUnit.MINUTES)
                .build()
            WorkManager.getInstance(context).enqueueUniqueWork(name, policy, request)
        }.onFailure { Timber.w("Drive: upload not planned (%s)", it.javaClass.simpleName) }
    }
}
