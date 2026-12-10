package com.davy.files

import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.pm.ServiceInfo
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.hilt.work.HiltWorker
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.Data
import androidx.work.ExistingWorkPolicy
import androidx.work.ForegroundInfo
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import com.davy.R
import com.davy.data.remote.webdav.DavHttpException
import com.davy.data.remote.webdav.DavPaths
import com.davy.data.repository.FileRepository
import com.davy.ui.util.NotificationHelper
import dagger.assisted.Assisted
import dagger.assisted.AssistedInject
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import timber.log.Timber
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.util.concurrent.TimeUnit

/**
 * Uploads one saved file (R14, R15). Network errors retry with backoff; a permanent server
 * refusal keeps the edit as a dirty local copy and tells the user. Work for the same file runs
 * in order (APPEND_OR_REPLACE), so two quick saves upload one after the other.
 */
@HiltWorker
class FileUploadWorker @AssistedInject constructor(
    @Assisted context: Context,
    @Assisted params: WorkerParameters,
    private val repository: FileRepository
) : CoroutineWorker(context, params) {

    override suspend fun doWork(): Result {
        val accountId = inputData.getLong(KEY_ACCOUNT, -1)
        val path = inputData.getString(KEY_PATH) ?: return Result.failure()
        val file = File(inputData.getString(KEY_FILE) ?: return Result.failure())
        val baseEtag = inputData.getString(KEY_ETAG)
        // A newer save of the same file replaced this one; nothing to send.
        if (!file.exists()) return Result.success()
        // A rename moved the edit before this job was queued; PinSyncWorker sends it at its new path.
        if (!repository.isPendingUpload(accountId, path, file)) return Result.success()
        val name = path.substringAfterLast('/')
        if (file.length() > FileRepository.CHUNK_THRESHOLD) tryForeground(name)
        return try {
            val result = repository.upload(accountId, path, file, baseEtag)
            repository.adoptUpload(accountId, result.path, result.etag, file, originalPath = path)
            DocumentIds.notifyChildren(applicationContext, accountId, DavPaths.parentPath(result.path))
            if (result.conflict) {
                NotificationHelper.showFileNotification(
                    applicationContext, "file:$accountId/$path",
                    applicationContext.getString(R.string.file_conflict_title),
                    applicationContext.getString(R.string.file_conflict_text, name, result.path.substringAfterLast('/'))
                )
            }
            Result.success()
        } catch (e: DavHttpException) {
            if (e.code >= 500 || e.code == 408 || e.code == 423 || e.code == 429) {
                Result.retry()
            } else {
                Timber.w(e, "Upload of %s refused", path)
                NotificationHelper.showFileNotification(
                    applicationContext, "file:$accountId/$path",
                    applicationContext.getString(R.string.file_upload_failed_title),
                    applicationContext.getString(R.string.file_upload_failed_text, name, "HTTP ${e.code}")
                )
                Result.failure(workDataOf(KEY_REFUSED to true, KEY_FILE to file.path, KEY_CODE to e.code))
            }
        } catch (e: FileNotFoundException) {
            // Files are off or the account lacks a URL or password: the edit stays dirty and
            // PinSyncWorker re-sends it. Files of a removed account go with FilesAccountWatcher.
            Result.failure()
        } catch (e: IOException) {
            Timber.w(e, "Upload of %s failed, retrying", path)
            Result.retry()
        }
    }

    /**
     * Large uploads may take longer than the 10 minutes a normal job gets. Android refuses a
     * foreground service from the background in some states; the job then runs as a normal one.
     */
    private suspend fun tryForeground(name: String) {
        try {
            setForeground(foregroundInfo(name))
        } catch (e: Exception) {
            Timber.i(e, "Upload runs without foreground service")
        }
    }

    private fun foregroundInfo(name: String): ForegroundInfo {
        val context = applicationContext
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val manager = context.getSystemService(NotificationManager::class.java)
            manager.createNotificationChannel(
                NotificationChannel(CHANNEL_ID, context.getString(R.string.file_transfer_channel), NotificationManager.IMPORTANCE_LOW)
            )
        }
        val notification = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_upload)
            .setContentTitle(context.getString(R.string.file_uploading, name))
            .setProgress(0, 0, true)
            .setOngoing(true)
            .build()
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ForegroundInfo(id.hashCode(), notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            ForegroundInfo(id.hashCode(), notification)
        }
    }

    companion object {
        private const val KEY_ACCOUNT = "account_id"
        private const val KEY_PATH = "path"
        private const val KEY_FILE = "file"
        private const val KEY_ETAG = "etag"
        private const val KEY_REFUSED = "refused"
        private const val KEY_CODE = "code"

        // A folder permission, a missing or a conflicting parent may differ at another path.
        private val PATH_DEPENDENT = setOf(403, 404, 409)
        private const val CHANNEL_ID = "file_transfers"
        const val TAG = "file_upload"

        private fun uniqueName(accountId: Long, path: String) = "file-upload:$accountId/$path"

        /** True for the output of an upload the server refused permanently (4xx). */
        fun isRefusal(output: Data) = output.getBoolean(KEY_REFUSED, false)

        /**
         * True when the last upload of [path] was refused by the server and no newer one waits.
         * Once WorkManager prunes the finished work (older than a day), the edit is sent once more.
         */
        suspend fun lastUploadRefused(context: Context, accountId: Long, path: String, file: File): Boolean =
            withContext(Dispatchers.IO) {
                val manager = WorkManager.getInstance(context)
                refusedIn(manager.getWorkInfosForUniqueWork(uniqueName(accountId, path)).get()) ||
                    refusedWherever(manager.getWorkInfosByTag(TAG).get(), file.path)
            }

        /** True when [file] was refused for a reason a move keeps: a moved edit keeps its upload file. */
        fun refusedWherever(infos: List<WorkInfo>, file: String): Boolean =
            infos.any {
                it.state == WorkInfo.State.FAILED &&
                    isRefusal(it.outputData) &&
                    it.outputData.getString(KEY_FILE) == file &&
                    it.outputData.getInt(KEY_CODE, 0) !in PATH_DEPENDENT
            }

        /** True while an upload of [path] is queued or running. */
        suspend fun uploadWaiting(context: Context, accountId: Long, path: String): Boolean =
            withContext(Dispatchers.IO) {
                WorkManager.getInstance(context).getWorkInfosForUniqueWork(uniqueName(accountId, path)).get()
            }.any { !it.state.isFinished }

        /** Work appended behind a refused upload fails unrun and unflagged; its newer edit still goes out. */
        fun refusedIn(infos: List<WorkInfo>): Boolean =
            infos.any { isRefusal(it.outputData) } &&
                infos.all { it.state == WorkInfo.State.CANCELLED || (it.state == WorkInfo.State.FAILED && isRefusal(it.outputData)) }

        /** [retry]: a re-send of an older edit, which must not replace an upload already waiting. */
        fun enqueue(context: Context, accountId: Long, path: String, file: File, baseEtag: String?, retry: Boolean = false) {
            val request = OneTimeWorkRequestBuilder<FileUploadWorker>()
                .setInputData(workDataOf(KEY_ACCOUNT to accountId, KEY_PATH to path, KEY_FILE to file.path, KEY_ETAG to baseEtag))
                .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS)
                .addTag(TAG)
                .build()
            WorkManager.getInstance(context)
                .enqueueUniqueWork(
                    uniqueName(accountId, path),
                    if (retry) ExistingWorkPolicy.KEEP else ExistingWorkPolicy.APPEND_OR_REPLACE,
                    request
                )
        }
    }
}
