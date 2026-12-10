package com.davy.files

import android.content.Context
import android.database.SQLException
import androidx.hilt.work.HiltWorker
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import com.davy.data.repository.FileRepository
import com.davy.data.repository.FilesAccountSource
import dagger.assisted.Assisted
import dagger.assisted.AssistedInject
import timber.log.Timber
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.coroutines.cancellation.CancellationException

/**
 * Refreshes pinned files and folders (R17) and re-sends edits that are still waiting for upload,
 * for all files of the account, not only pinned ones. Runs with the account's periodic sync and
 * on "Sync now"; the pin Wi-Fi switch (D10) constrains this job only.
 */
@HiltWorker
class PinSyncWorker @AssistedInject constructor(
    @Assisted context: Context,
    @Assisted params: WorkerParameters,
    private val repository: FileRepository,
    private val accounts: FilesAccountSource
) : CoroutineWorker(context, params) {

    override suspend fun doWork(): Result {
        val accountId = inputData.getLong(KEY_ACCOUNT, ALL)
        val ids = if (accountId == ALL) accounts.all().map { it.id } else listOf(accountId)
        val manual = inputData.getBoolean(KEY_MANUAL, false)
        var failed = false
        for (id in ids) {
            recoverSaves(id)
            try {
                val result = repository.syncPins(id)
                result.dirty.forEach { local ->
                    // A refused edit (401, 403, ...) waits for the user: a new save or "Sync now", not each interval.
                    if (!manual) {
                        val upload = File(local.localPath)
                        val refused = FileUploadWorker.lastUploadRefused(applicationContext, id, local.path, upload)
                        if (refused) return@forEach
                    }
                    FileUploadWorker.enqueue(applicationContext, id, local.path, File(local.localPath), local.etag, retry = true)
                }
                if (result.downloaded > 0 || result.removed > 0) {
                    Timber.d("Pins of account %d: %d fetched, %d removed", id, result.downloaded, result.removed)
                }
            } catch (e: FileNotFoundException) {
                // Files are off for this account, or it is gone.
            } catch (e: IOException) {
                Timber.w(e, "Pin refresh of account %d failed", id)
                failed = true
            }
        }
        runCatching { repository.evict() }
        return if (failed && runAttemptCount < MAX_ATTEMPTS) Result.retry() else Result.success()
    }

    /** Closed saves that were never queued, from this process or a dead one, go to the upload queue. */
    private suspend fun recoverSaves(accountId: Long) {
        try {
            repository.recoverSaves(setOf(accountId)).forEach { save ->
                FileUploadWorker.enqueue(applicationContext, save.accountId, save.path, save.file, save.baseEtag)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: SQLException) {
            Timber.w(e, "Recovering saves of account %d failed", accountId)
        } catch (e: IOException) {
            Timber.w(e, "Recovering saves of account %d failed", accountId)
        } catch (e: IllegalStateException) {
            Timber.w(e, "Recovering saves of account %d failed", accountId)
        }
    }

    companion object {
        private const val KEY_ACCOUNT = "account_id"
        private const val KEY_MANUAL = "manual"
        private const val ALL = -1L
        private const val MAX_ATTEMPTS = 3

        private fun constraints(wifiOnly: Boolean) = Constraints.Builder()
            .setRequiredNetworkType(if (wifiOnly) NetworkType.UNMETERED else NetworkType.CONNECTED)
            .build()

        private fun periodicName(accountId: Long) = "file-pins account_$accountId"

        fun schedule(context: Context, accountId: Long, intervalMinutes: Int, wifiOnly: Boolean, keepTimer: Boolean) {
            val request = PeriodicWorkRequestBuilder<PinSyncWorker>(intervalMinutes.toLong().coerceAtLeast(15), TimeUnit.MINUTES)
                .setInputData(workDataOf(KEY_ACCOUNT to accountId))
                .setConstraints(constraints(wifiOnly))
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 1, TimeUnit.MINUTES)
                .build()
            WorkManager.getInstance(context).enqueueUniquePeriodicWork(
                periodicName(accountId),
                if (keepTimer) ExistingPeriodicWorkPolicy.KEEP else ExistingPeriodicWorkPolicy.UPDATE,
                request
            )
        }

        fun cancel(context: Context, accountId: Long) {
            WorkManager.getInstance(context).cancelUniqueWork(periodicName(accountId))
        }

        /**
         * One run now; [accountId] null covers every account with files. [resendRefused] ("Sync now") also
         * re-sends refused edits; a run without it (a new pin) queues behind a waiting one instead of replacing it.
         */
        fun runNow(context: Context, accountId: Long?, wifiOnly: Boolean = false, resendRefused: Boolean = true) {
            val request = OneTimeWorkRequestBuilder<PinSyncWorker>()
                .setInputData(workDataOf(KEY_ACCOUNT to (accountId ?: ALL), KEY_MANUAL to resendRefused))
                .setConstraints(constraints(wifiOnly))
                .build()
            WorkManager.getInstance(context).enqueueUniqueWork(
                "file-pins-now ${accountId ?: "all"}",
                if (resendRefused) ExistingWorkPolicy.REPLACE else ExistingWorkPolicy.APPEND_OR_REPLACE,
                request
            )
        }
    }
}
