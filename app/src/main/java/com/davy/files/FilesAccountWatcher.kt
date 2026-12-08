package com.davy.files

import android.content.Context
import com.davy.data.repository.AccountRepository
import com.davy.data.repository.FileRepository
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import timber.log.Timber
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Follows the account list for files, started from Application.onCreate:
 * tells the Files app when the root list changes (R7), because it caches roots and re-queries
 * only on this notification; and deletes cached, pinned and pending files of accounts that are
 * gone, whichever path removed them (account list, account screen, backup restore); and drops
 * the cached listing, pins and copies of an account whose files URL changed.
 */
@Singleton
class FilesAccountWatcher @Inject constructor(
    @ApplicationContext private val context: Context,
    private val accountRepository: AccountRepository,
    // Lazy: built on the IO thread, not during Application.onCreate.
    private val fileRepository: dagger.Lazy<FileRepository>,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    fun start() {
        scope.launch {
            accountRepository.getAllFlow()
                .map { accounts -> accounts.filter { it.filesEnabled }.map { Triple(it.id, it.filesUrl, it.getDisplayNameOrUsername()) } }
                .distinctUntilChanged()
                .drop(1)
                .collect {
                    Timber.d("Files roots changed, notifying %s", DocumentIds.rootsUri(context))
                    context.contentResolver.notifyChange(DocumentIds.rootsUri(context), null, 0)
                }
        }
        scope.launch {
            var recovered = false
            accountRepository.getAllFlow()
                .map { accounts -> accounts.map { it.id }.toSet() }
                .distinctUntilChanged()
                .collect { ids ->
                    fileRepository.get().deleteFilesExcept(ids).forEach { id -> PinSyncWorker.cancel(context, id) }
                    if (!recovered) {
                        recovered = true
                        recoverSaves(ids)
                    }
                }
        }
        scope.launch {
            var known: Map<Long, String?>? = null
            accountRepository.getAllFlow()
                .map { accounts -> accounts.associate { it.id to it.filesUrl } }
                .distinctUntilChanged()
                .collect { urls ->
                    known?.forEach { (id, old) ->
                        if (old != null && id in urls && urls[id] != old) {
                            Timber.d("Files URL of account %d changed, dropping the old server's files", id)
                            fileRepository.get().forgetServer(id)
                        }
                    }
                    known = urls
                }
        }
    }

    /** Saves a dead process wrote but never recorded go to the upload queue like any other save. */
    private suspend fun recoverSaves(ids: Set<Long>) {
        try {
            fileRepository.get().recoverSaves(ids).forEach { save ->
                Timber.w("Recovered unsent save of %s", save.path)
                // Appended like a new save: a job the dead process queued for it finds the file sent and ends.
                FileUploadWorker.enqueue(context, save.accountId, save.path, save.file, save.baseEtag)
            }
        } catch (e: Exception) {
            if (e is kotlinx.coroutines.CancellationException) throw e
            Timber.e(e, "Recovering unsent saves failed")
        }
    }
}
