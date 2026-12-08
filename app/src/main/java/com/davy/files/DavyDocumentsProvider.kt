package com.davy.files

import android.content.Context
import android.content.res.AssetFileDescriptor
import android.database.Cursor
import android.database.SQLException
import android.database.MatrixCursor
import android.os.Bundle
import android.graphics.Point
import android.os.CancellationSignal
import android.os.Handler
import android.os.HandlerThread
import android.os.OperationCanceledException
import android.os.ParcelFileDescriptor
import android.os.storage.StorageManager
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import android.provider.DocumentsContract.Root
import android.provider.DocumentsProvider
import android.webkit.MimeTypeMap
import com.davy.R
import com.davy.data.local.entity.FileEntryEntity
import com.davy.data.remote.webdav.DavPaths
import com.davy.data.repository.FileRepository
import com.davy.data.repository.FilesAccountSource
import com.davy.data.repository.NameClashException
import com.davy.ui.util.NotificationHelper
import com.davy.util.NetworkUtils
import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.android.EntryPointAccessors
import dagger.hilt.components.SingletonComponent
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import timber.log.Timber
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import kotlin.coroutines.cancellation.CancellationException

/**
 * WebDAV files of every account with files enabled, one root per account (spec R6 to R14).
 * The provider only maps ids and cursors; WebDAV and cache logic live in [FileRepository].
 * Calls arrive on binder threads, so blocking network calls here do not touch the main thread.
 */
class DavyDocumentsProvider : DocumentsProvider() {

    @EntryPoint
    @InstallIn(SingletonComponent::class)
    interface ProviderEntryPoint {
        fun fileRepository(): FileRepository
        fun filesAccountSource(): FilesAccountSource
        fun networkUtils(): NetworkUtils
    }

    // Hilt's component exists only after Application.onCreate, which runs after this provider's onCreate.
    private val deps by lazy {
        EntryPointAccessors.fromApplication(ctx.applicationContext, ProviderEntryPoint::class.java)
    }
    private val repository get() = deps.fileRepository()
    // ContentProvider.requireContext() needs API 30; minSdk is 26.
    private val ctx get() = context ?: error("Provider not attached")
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val ioHandler by lazy { Handler(HandlerThread("davy-files-io").apply { start() }.looper) }
    private val searchChecks = ConcurrentHashMap.newKeySet<Long>()

    override fun onCreate(): Boolean = true

    override fun queryRoots(projection: Array<out String>?): Cursor {
        val cursor = MatrixCursor(projection ?: DEFAULT_ROOT_PROJECTION)
        val accounts = runBlocking { deps.filesAccountSource().all() }
        Timber.d("queryRoots: %d roots", accounts.size)
        for (account in accounts) {
            var flags = Root.FLAG_SUPPORTS_CREATE or Root.FLAG_SUPPORTS_IS_CHILD
            when (runBlocking { repository.knownSearchSupport(account.id) }) {
                true -> flags = flags or Root.FLAG_SUPPORTS_SEARCH
                null -> checkSearchLater(account.id)
                false -> Unit
            }
            cursor.newRow().apply {
                add(Root.COLUMN_ROOT_ID, account.id.toString())
                add(Root.COLUMN_DOCUMENT_ID, DocumentIds.of(account.id, ""))
                add(Root.COLUMN_TITLE, account.name)
                add(Root.COLUMN_SUMMARY, account.filesUrl.host)
                add(Root.COLUMN_FLAGS, flags)
                add(Root.COLUMN_ICON, R.mipmap.ic_launcher)
            }
        }
        cursor.setNotificationUri(ctx.contentResolver, DocumentIds.rootsUri(ctx))
        return cursor
    }

    /** R20: OPTIONS off the binder thread; the roots are re-queried only when search turns out to work. */
    private fun checkSearchLater(accountId: Long) {
        if (!searchChecks.add(accountId)) return
        scope.launch {
            try {
                if (repository.checkSearchSupport(accountId)) {
                    ctx.contentResolver.notifyChange(DocumentIds.rootsUri(ctx), null, 0)
                }
            } catch (e: IOException) {
                Timber.w(e, "Search check of account %d failed", accountId)
            } finally {
                searchChecks.remove(accountId)
            }
        }
    }

    override fun querySearchDocuments(rootId: String, query: String, projection: Array<out String>?): Cursor {
        val accountId = rootId.toLongOrNull() ?: throw FileNotFoundException("Unknown root $rootId")
        val extras = Bundle()
        val cursor = object : MatrixCursor(projection ?: DEFAULT_DOCUMENT_PROJECTION) {
            override fun getExtras(): Bundle = extras
        }
        val hits = try {
            runBlocking { repository.search(accountId, query) }
        } catch (e: IOException) {
            Timber.w(e, "Search in account %d failed", accountId)
            extras.putString(DocumentsContract.EXTRA_ERROR, e.message ?: e.javaClass.simpleName)
            return cursor
        }
        val thumbnails = runBlocking { repository.thumbnailPaths(accountId, hits) }
        hits.forEach { addEntry(cursor, it, it.path in thumbnails) }
        return cursor
    }

    /** R18: Nextcloud previews and local image copies; a missing thumbnail leaves the type icon. */
    override fun openDocumentThumbnail(documentId: String, sizeHint: Point, signal: CancellationSignal?): AssetFileDescriptor {
        val (accountId, path) = DocumentIds.parse(documentId)
        // Two sizes only, so list and grid views share few cached files.
        val px = if (maxOf(sizeHint.x, sizeHint.y) <= 256) 256 else 512
        val file = try {
            runBlocking {
                val job = async(Dispatchers.IO) { repository.thumbnail(accountId, path, px) }
                signal?.setOnCancelListener { job.cancel() }
                job.await()
            }
        } catch (e: CancellationException) {
            throw OperationCanceledException()
        } catch (e: IOException) {
            throw FileNotFoundException(e.message ?: documentId)
        } ?: throw FileNotFoundException("No thumbnail for $documentId")
        return AssetFileDescriptor(ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY), 0, AssetFileDescriptor.UNKNOWN_LENGTH)
    }

    override fun queryDocument(documentId: String, projection: Array<out String>?): Cursor {
        val (accountId, path) = DocumentIds.parse(documentId)
        val cursor = MatrixCursor(projection ?: DEFAULT_DOCUMENT_PROJECTION)
        if (path.isEmpty()) {
            val account = runBlocking { deps.filesAccountSource().get(accountId) } ?: throw FileNotFoundException(documentId)
            cursor.newRow().apply {
                add(Document.COLUMN_DOCUMENT_ID, documentId)
                add(Document.COLUMN_DISPLAY_NAME, account.name)
                add(Document.COLUMN_MIME_TYPE, Document.MIME_TYPE_DIR)
                add(Document.COLUMN_FLAGS, Document.FLAG_DIR_SUPPORTS_CREATE)
            }
        } else {
            val entry = io { repository.entry(accountId, path) } ?: throw FileNotFoundException(documentId)
            addEntry(cursor, entry, runBlocking { path in repository.thumbnailPaths(accountId, listOf(entry)) })
        }
        return cursor
    }

    /** Cached listing at once; a stale one also starts a refresh and reports EXTRA_LOADING (R9). */
    override fun queryChildDocuments(parentDocumentId: String, projection: Array<out String>?, sortOrder: String?): Cursor {
        val (accountId, path) = DocumentIds.parse(parentDocumentId)
        val context = ctx
        val listing = runBlocking { repository.listChildren(accountId, path) }
        val uri = DocumentIds.childrenUri(context, accountId, path)
        val extras = Bundle()
        if (listing.needsRefresh) {
            extras.putBoolean(DocumentsContract.EXTRA_LOADING, true)
            scope.launch {
                try {
                    repository.refreshChildren(accountId, path)
                } catch (e: Exception) {
                    Timber.w(e, "Listing %s failed", path)
                } finally {
                    context.contentResolver.notifyChange(uri, null, 0)
                }
            }
        } else {
            listing.lastError?.let { extras.putString(DocumentsContract.EXTRA_ERROR, it) }
        }
        val cursor = object : MatrixCursor(projection ?: DEFAULT_DOCUMENT_PROJECTION) {
            override fun getExtras(): Bundle = extras
        }
        val thumbnails = runBlocking { repository.thumbnailPaths(accountId, listing.children) }
        listing.children.forEach { addEntry(cursor, it, it.path in thumbnails) }
        cursor.setNotificationUri(context.contentResolver, uri)
        return cursor
    }

    override fun isChildDocument(parentDocumentId: String, documentId: String): Boolean = try {
        val (parentAccount, parentPath) = DocumentIds.parse(parentDocumentId)
        val (account, path) = DocumentIds.parse(documentId)
        parentAccount == account && path.isNotEmpty() && (parentPath.isEmpty() || path.startsWith("$parentPath/"))
    } catch (e: FileNotFoundException) {
        false
    }

    override fun createDocument(parentDocumentId: String, mimeType: String, displayName: String): String {
        val (accountId, parent) = DocumentIds.parse(parentDocumentId)
        DocumentIds.checkName(displayName)
        val path = io {
            if (mimeType == Document.MIME_TYPE_DIR) repository.createFolder(accountId, parent, displayName)
            else repository.createFile(accountId, parent, withExtension(displayName, mimeType))
        }
        DocumentIds.notifyChildren(ctx, accountId, parent)
        return DocumentIds.of(accountId, path)
    }

    override fun deleteDocument(documentId: String) {
        val (accountId, path) = DocumentIds.parse(documentId)
        requireOnline(path)
        io { repository.delete(accountId, path) }
        revokeDocumentPermission(documentId)
        DocumentIds.notifyChildren(ctx, accountId, DavPaths.parentPath(path))
    }

    override fun renameDocument(documentId: String, displayName: String): String {
        val (accountId, path) = DocumentIds.parse(documentId)
        DocumentIds.checkName(displayName)
        requireOnline(path)
        val newPath = io { repository.rename(accountId, path, displayName) }
        revokeDocumentPermission(documentId)
        DocumentIds.notifyChildren(ctx, accountId, DavPaths.parentPath(path))
        return DocumentIds.of(accountId, newPath)
    }

    override fun moveDocument(sourceDocumentId: String, sourceParentDocumentId: String, targetParentDocumentId: String): String {
        val (accountId, path) = DocumentIds.parse(sourceDocumentId)
        val (targetAccount, targetParent) = DocumentIds.parse(targetParentDocumentId)
        // Between accounts the Files app falls back to copying the bytes and deleting the source.
        if (targetAccount != accountId) throw UnsupportedOperationException("Move between accounts")
        requireOnline(path)
        val newPath = io { repository.move(accountId, path, targetParent) }
        revokeDocumentPermission(sourceDocumentId)
        DocumentIds.notifyChildren(ctx, accountId, DavPaths.parentPath(path))
        DocumentIds.notifyChildren(ctx, accountId, targetParent)
        return DocumentIds.of(accountId, newPath)
    }

    override fun copyDocument(sourceDocumentId: String, targetParentDocumentId: String): String {
        val (accountId, path) = DocumentIds.parse(sourceDocumentId)
        val (targetAccount, targetParent) = DocumentIds.parse(targetParentDocumentId)
        if (targetAccount != accountId) throw UnsupportedOperationException("Copy between accounts")
        requireOnline(path)
        val newPath = io { repository.copy(accountId, path, targetParent) }
        DocumentIds.notifyChildren(ctx, accountId, targetParent)
        return DocumentIds.of(accountId, newPath)
    }

    override fun openDocument(documentId: String, mode: String, signal: CancellationSignal?): ParcelFileDescriptor {
        val (accountId, path) = DocumentIds.parse(documentId)
        return if (mode == "r") openForRead(accountId, path) else openForWrite(accountId, path, mode)
    }

    /** R13: cached copy when its ETag still matches, else a seekable proxy over Range requests. */
    private fun openForRead(accountId: Long, path: String): ParcelFileDescriptor {
        val entry = try {
            runBlocking { repository.revalidate(accountId, path) } ?: throw FileNotFoundException(path)
        } catch (e: IOException) {
            if (e is FileNotFoundException) throw e
            // Offline: any local copy beats no file.
            runBlocking { repository.localCopy(accountId, path) }
                ?.let { return ParcelFileDescriptor.open(it, ParcelFileDescriptor.MODE_READ_ONLY) }
            throw FileNotFoundException(e.message ?: path)
        }
        runBlocking { repository.cachedFile(accountId, path, entry.etag) }
            ?.let { return ParcelFileDescriptor.open(it, ParcelFileDescriptor.MODE_READ_ONLY) }
        if (entry.size <= 0) {
            // Size unknown or empty: a plain download is cheap and always right.
            val file = io { repository.download(accountId, path) }
            return ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
        }
        val thread = HandlerThread("davy-read").apply { start() }
        val callback = ProxyReadCallback(repository, accountId, path, entry.size, entry.etag) {
            thread.quitSafely()
            scope.launch { runCatching { repository.evict() } }
        }
        val storage = ctx.getSystemService(StorageManager::class.java)
        return storage.openProxyFileDescriptor(ParcelFileDescriptor.MODE_READ_ONLY, callback, Handler(thread.looper))
    }

    /**
     * R14: writes go to a local file that uploads when the app closes it. "w" starts empty like
     * "wt", as MediaProvider does, so a short write never leaves the old file's tail behind.
     */
    private fun openForWrite(accountId: Long, path: String, mode: String): ParcelFileDescriptor {
        val entry = runBlocking { repository.entryForWrite(accountId, path) }
        val baseEtag = entry?.etag
        val temp = io { repository.newSaveFile(accountId, path, baseEtag) }
        val keepContent = ('r' in mode || 'a' in mode) && 't' !in mode
        val context = ctx.applicationContext
        val pfdMode = ParcelFileDescriptor.parseMode(mode) or ParcelFileDescriptor.MODE_CREATE
        val pfd = try {
            if (keepContent && entry != null) {
                val source = io { repository.cachedFile(accountId, path, entry.etag) ?: repository.download(accountId, path) }
                source.copyTo(temp, overwrite = true)
            } else {
                temp.createNewFile()
            }
            ParcelFileDescriptor.open(temp, pfdMode, ioHandler) { error ->
                if (error != null) {
                    Timber.w(error, "Write of %s failed, nothing uploaded", path)
                    repository.discardSave(temp)
                    return@open
                }
                // Closed cleanly: a complete save, recovered at the next start if this process dies before it is queued.
                repository.armSave(temp)
                scope.launch { repository.queueSave(context, accountId, path, baseEtag, temp) }
            }
        } catch (e: Throwable) {
            // No descriptor was handed out, so nothing was saved.
            repository.discardSave(temp)
            throw e
        }
        return pfd
    }

    private fun addEntry(cursor: MatrixCursor, entry: FileEntryEntity, thumbnail: Boolean) {
        cursor.newRow().apply {
            add(Document.COLUMN_DOCUMENT_ID, DocumentIds.of(entry.accountId, entry.path))
            add(Document.COLUMN_DISPLAY_NAME, entry.name)
            add(Document.COLUMN_MIME_TYPE, if (entry.isDir) Document.MIME_TYPE_DIR else entry.mimeType ?: mimeFor(entry.name))
            add(Document.COLUMN_SIZE, if (entry.isDir) null else entry.size)
            add(Document.COLUMN_LAST_MODIFIED, entry.lastModified)
            val flags = DocumentFlags.of(entry.isDir, entry.permissions)
            add(Document.COLUMN_FLAGS, if (thumbnail) flags or Document.FLAG_SUPPORTS_THUMBNAIL else flags)
        }
    }

    /**
     * R12: changes that need the server fail at once without a network. The Files app shows its
     * own generic failure text, so a notification names the reason.
     */
    private fun requireOnline(path: String) {
        if (!deps.networkUtils().isConnected()) {
            val reason = ctx.getString(R.string.files_needs_connection)
            NotificationHelper.showFileNotification(
                ctx, "files-offline", reason, ctx.getString(R.string.files_offline_text, path.substringAfterLast('/'))
            )
            throw IllegalStateException(reason)
        }
    }

    /** Runs a repository call; failures become exceptions the Files app can show. */
    private fun <T> io(block: suspend () -> T): T = try {
        runBlocking { block() }
    } catch (e: FileNotFoundException) {
        throw e
    } catch (e: NameClashException) {
        throw IllegalStateException(e.message, e)
    } catch (e: IOException) {
        throw IllegalStateException(e.message ?: e.javaClass.simpleName, e)
    }

    companion object {
        private val DEFAULT_ROOT_PROJECTION = arrayOf(
            Root.COLUMN_ROOT_ID, Root.COLUMN_DOCUMENT_ID, Root.COLUMN_TITLE,
            Root.COLUMN_SUMMARY, Root.COLUMN_FLAGS, Root.COLUMN_ICON
        )
        private val DEFAULT_DOCUMENT_PROJECTION = arrayOf(
            Document.COLUMN_DOCUMENT_ID, Document.COLUMN_DISPLAY_NAME, Document.COLUMN_MIME_TYPE,
            Document.COLUMN_SIZE, Document.COLUMN_LAST_MODIFIED, Document.COLUMN_FLAGS
        )

        fun mimeFor(name: String): String =
            MimeTypeMap.getSingleton().getMimeTypeFromExtension(name.substringAfterLast('.', "").lowercase())
                ?: "application/octet-stream"

        /** "Notes" with text/plain becomes "Notes.txt"; a name that has an extension stays as it is. */
        fun withExtension(name: String, mimeType: String): String {
            if ('.' in name) return name
            val ext = MimeTypeMap.getSingleton().getExtensionFromMimeType(mimeType) ?: return name
            return "$name.$ext"
        }
    }
}

/**
 * Queues the upload of a closed save; its armed note goes only once the job is queued. A failure (full
 * storage, WorkManager) keeps the note and hands the save to recovery, which the next pin sync or start runs.
 */
internal suspend fun FileRepository.queueSave(
    context: Context,
    accountId: Long,
    path: String,
    baseEtag: String?,
    temp: File,
) {
    try {
        recordPendingUpload(accountId, path, baseEtag, temp)
        FileUploadWorker.enqueue(context, accountId, path, temp, baseEtag)
        saveQueued(temp)
    } catch (e: CancellationException) {
        throw e
    } catch (e: SQLException) {
        queueFailed(e, path, temp)
    } catch (e: IOException) {
        queueFailed(e, path, temp)
    } catch (e: IllegalStateException) {
        queueFailed(e, path, temp)
    }
}

private fun FileRepository.queueFailed(
    e: Exception,
    path: String,
    temp: File,
) {
    Timber.w(e, "Queuing the save of %s failed, recovery queues it later", path)
    releaseSave(temp)
}
