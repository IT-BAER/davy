package com.davy.data.repository

import com.davy.data.local.CredentialStore
import com.davy.data.local.dao.FileDao
import com.davy.data.local.entity.FileEntryEntity
import com.davy.data.local.entity.FileLocalEntity
import com.davy.data.local.entity.FilePinEntity
import com.davy.data.remote.tls.PinScope
import com.davy.data.remote.webdav.ChunkedUploader
import com.davy.data.remote.webdav.DavAuth
import com.davy.data.remote.webdav.DavHttpException
import com.davy.data.remote.webdav.DavPaths
import com.davy.data.remote.webdav.DavResource
import com.davy.data.remote.webdav.PreconditionFailedException
import com.davy.data.remote.webdav.WebDavFileClient
import com.davy.domain.model.Account
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.asRequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.net.URLConnection
import java.time.Clock
import java.time.LocalDate
import java.time.LocalDateTime
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject

/** An account with file access turned on, with what the WebDAV calls need. */
data class FilesAccount(val id: Long, val name: String, val filesUrl: HttpUrl, val auth: DavAuth) {
    /** Nextcloud DAV root and user id, or null for other servers. */
    val nextcloud: Pair<HttpUrl, String>? get() = DavPaths.nextcloudDavRoot(filesUrl)
}

interface FilesAccountSource {
    suspend fun get(accountId: Long): FilesAccount?
    suspend fun all(): List<FilesAccount>
}

class AccountFilesSource @Inject constructor(
    private val accountRepository: AccountRepository,
    private val credentialStore: CredentialStore
) : FilesAccountSource {
    override suspend fun get(accountId: Long) = accountRepository.getById(accountId)?.toFilesAccount()
    override suspend fun all() = accountRepository.getAll().mapNotNull { it.toFilesAccount() }

    private fun Account.toFilesAccount(): FilesAccount? {
        if (!filesEnabled) return null
        val url = filesUrl?.toHttpUrlOrNull() ?: return null
        val password = credentialStore.getPassword(id) ?: return null
        return FilesAccount(id, getDisplayNameOrUsername(), url, DavAuth(username, password, PinScope.Account(id)))
    }
}

/** [cache] may be cleared by the system; [pins] and [uploads] hold data that must survive. */
class FileCacheDirs(val cache: File, val pins: File, val uploads: File)

/** One range read: the bytes on 206, or the whole file kept in the cache when the server sent 200. */
sealed interface RangeRead {
    class Bytes(val bytes: ByteArray) : RangeRead
    class Full(val file: File) : RangeRead
}

/** Cached children of a folder. [needsRefresh] is false while a failed refresh is younger than 60 s. */
data class FileListing(val children: List<FileEntryEntity>, val needsRefresh: Boolean, val lastError: String?)

/** Where an upload landed. [conflict] is true when the server copy had changed and [path] is the conflict copy. */
data class UploadResult(val path: String, val etag: String?, val conflict: Boolean)

class NameClashException(val name: String) : IOException("\"$name\" already exists")

/** A queued upload still targets the path; moving it now would send the edit to the old place. */
class UploadPendingException(val name: String) : IOException("\"$name\" has changes that are not uploaded yet")

/** One pin refresh: files fetched, local copies dropped because the server removed them, and unsent edits. */
data class PinSyncResult(val downloaded: Int, val removed: Int, val dirty: List<FileLocalEntity>)

/**
 * WebDAV files of one or more accounts, with a Room listing cache and local copies.
 * Paths are decoded, relative to the account's files URL, without leading or trailing slash;
 * the root is "". No Room transaction spans a network call.
 */
class FileRepository(
    private val fileDao: FileDao,
    private val accounts: FilesAccountSource,
    private val client: WebDavFileClient,
    private val dirs: FileCacheDirs,
    private val clock: Clock = Clock.systemDefaultZone(),
    private val chunkThreshold: Long = CHUNK_THRESHOLD,
    private val chunkSize: Long = ChunkedUploader.DEFAULT_CHUNK_SIZE,
    private val io: CoroutineDispatcher = Dispatchers.IO,
    private val cacheLimit: () -> Long = { DEFAULT_CACHE_LIMIT },
    /** True while an upload of the path is queued or running; such a file must not move. */
    private val uploadWaiting: suspend (accountId: Long, path: String) -> Boolean = { _, _ -> true },
    private val setModified: (File, Long) -> Boolean = File::setLastModified
) {
    private class Failure(val at: Long, val message: String?)

    private val inFlight = ConcurrentHashMap<String, CompletableDeferred<List<FileEntryEntity>>>()
    private val refreshFailures = ConcurrentHashMap<String, Failure>()
    private val revalidated = ConcurrentHashMap<String, Long>()

    /**
     * ETags our own uploads replaced, per path, and the ETag they led to. Kept in each account's
     * upload folder, so a save queued before a restart is no conflict after it.
     */
    private class OwnUploads(val replaced: LinkedHashSet<String>, var latest: String)
    private val ownUploads = ConcurrentHashMap<String, OwnUploads>()
    private val ownUploadsLoaded = mutableSetOf<Long>()
    /** Raised by [forgetServer] under the ownUploadsLoaded lock: an upload begun before it records no chain. */
    private val serverEpochs = ConcurrentHashMap<Long, Int>()

    /** Search support per account, with the files URL it was measured for. */
    private val searchSupport = ConcurrentHashMap<Long, Pair<HttpUrl, Boolean>>()
    /** Thumbnail keys Nextcloud answered with 404; process lifetime, so new preview providers count after a restart. */
    private val noPreview = ConcurrentHashMap.newKeySet<String>()

    /** Guards every read-then-write of local rows, so a save never interleaves with a download, adoption or cleanup. Not reentrant; no network call under it. */
    private val localLock = Mutex()

    /** Serializes rename, move and copy, network call included. Taken before [transferGate] and [localLock]. */
    private val transferLock = Mutex()

    /** Destinations of the running transfer, keyed like [key]; a save under one waits until the transfer ends. Held briefly, before [localLock]. */
    private val transferGate = Mutex()
    private val transferTargets = mutableMapOf<String, CompletableDeferred<Unit>>()

    /** Upload files of saves still open or not yet recorded in this process; [recoverSaves] leaves them alone. */
    private val openSaves = ConcurrentHashMap.newKeySet<String>()

    /** Unfinished saves dated ahead of the clock that could not be reset, with the time recovery first saw them. */
    private val futureSeen = ConcurrentHashMap<String, Long>()

    /** One recovery at a time: two runs over the same note would record its save twice. */
    private val recoverLock = Mutex()

    suspend fun account(accountId: Long): FilesAccount =
        accounts.get(accountId) ?: throw FileNotFoundException("No file account $accountId")

    suspend fun listChildren(accountId: Long, path: String): FileListing {
        val now = clock.millis()
        val fetched = fileDao.getEntry(accountId, path)?.childrenFetchedAt
        val stale = fetched == null || now - fetched > FRESH_MS
        val failure = refreshFailures[key(accountId, path)]?.takeIf { now - it.at < FRESH_MS }
        return FileListing(fileDao.getChildren(accountId, path), stale && failure == null, failure?.message)
    }

    /** PROPFIND Depth 1 into the cache. Concurrent calls for the same folder share one request. */
    suspend fun refreshChildren(accountId: Long, path: String): List<FileEntryEntity> {
        val key = key(accountId, path)
        val mine = CompletableDeferred<List<FileEntryEntity>>()
        inFlight.putIfAbsent(key, mine)?.let { return it.await() }
        try {
            val result = fetchChildren(accountId, path)
            refreshFailures.remove(key)
            mine.complete(result)
            return result
        } catch (e: Throwable) {
            if (e !is CancellationException) refreshFailures[key] = Failure(clock.millis(), e.message)
            mine.completeExceptionally(e)
            throw e
        } finally {
            inFlight.remove(key, mine)
        }
    }

    private suspend fun fetchChildren(accountId: Long, path: String): List<FileEntryEntity> {
        val account = account(accountId)
        val url = DavPaths.urlFor(account.filesUrl, path, dir = true)
        val entries = withContext(io) { client.list(url, account.auth, depth = 1) }.mapNotNull { it.toEntry(account) }
        val self = entries.firstOrNull { it.path == path }
            ?: FileEntryEntity(accountId = accountId, path = path, parentPath = DavPaths.parentPath(path), name = path.substringAfterLast('/'), isDir = true)
        val children = entries.filter { it.path != path && it.parentPath == path }
        fileDao.replaceChildren(accountId, self, children, clock.millis())
        return fileDao.getChildren(accountId, path)
    }

    /** Cached entry, or a PROPFIND Depth 0 when it is not cached. Null when the server has no such path. */
    suspend fun entry(accountId: Long, path: String): FileEntryEntity? =
        fileDao.getEntry(accountId, path) ?: stat(accountId, path)

    /** Fresh entry from the server, at most one PROPFIND per path and 60 s (R16). */
    suspend fun revalidate(accountId: Long, path: String): FileEntryEntity? {
        val key = key(accountId, path)
        val now = clock.millis()
        val last = revalidated[key]
        if (last != null && now - last < FRESH_MS) fileDao.getEntry(accountId, path)?.let { return it }
        return stat(accountId, path).also { revalidated[key] = now }
    }

    /** The entry a save starts from: fresh when the server answers, else the cached one. */
    suspend fun entryForWrite(accountId: Long, path: String): FileEntryEntity? = try {
        revalidate(accountId, path)
    } catch (e: IOException) {
        // Cache only: a second request would fail the same way. Unknown means a new file (create-only upload).
        fileDao.getEntry(accountId, path)
    }

    private suspend fun stat(accountId: Long, path: String): FileEntryEntity? {
        val account = account(accountId)
        val dir = fileDao.getEntry(accountId, path)?.isDir ?: (path == "")
        val resource = withContext(io) { client.stat(DavPaths.urlFor(account.filesUrl, path, dir), account.auth) }
        if (resource == null) {
            if (path != "") forgetSubtree(accountId, path, deleteFiles = false)
            return null
        }
        val entry = resource.toEntry(account) ?: return null
        val old = fileDao.getEntry(accountId, entry.path)
        fileDao.upsertEntries(listOf(entry.copy(id = old?.id ?: 0, childrenFetchedAt = old?.takeIf { it.etag == entry.etag }?.childrenFetchedAt)))
        return fileDao.getEntry(accountId, entry.path)
    }

    // Operations (R11)

    /** Creates an empty file; a taken name gets " (2)", " (3)" like the system does. Returns the new path. */
    suspend fun createFile(accountId: Long, parentPath: String, name: String): String {
        val account = account(accountId)
        return withFreeName(account, parentPath, name, isDir = false) { url ->
            client.put(url, account.auth, ByteArray(0).toRequestBody(mimeFor(name).toMediaType()), createOnly = true)
        }
    }

    suspend fun createFolder(accountId: Long, parentPath: String, name: String): String {
        val account = account(accountId)
        return withFreeName(account, parentPath, name, isDir = true) { url -> client.mkcol(url, account.auth) }
    }

    /** Tries [name], then numbered names. A PROPFIND guards servers that ignore If-None-Match. */
    private suspend fun withFreeName(account: FilesAccount, parentPath: String, name: String, isDir: Boolean, create: (HttpUrl) -> Unit): String {
        for (n in 1..MAX_NAME_ATTEMPTS) {
            val candidate = DavPaths.numberedName(name, n, isDir)
            val path = join(parentPath, candidate)
            val url = DavPaths.urlFor(account.filesUrl, path, isDir)
            val created = withContext(io) {
                if (client.stat(url, account.auth) != null) return@withContext false
                try {
                    create(url)
                    true
                } catch (e: DavHttpException) {
                    // 412: create-only PUT lost a race; 405: MKCOL on an existing name.
                    if (e.code == 412 || e.code == 405) false else throw e
                }
            }
            if (created) {
                invalidate(account.id, parentPath)
                return path
            }
        }
        throw NameClashException(name)
    }

    suspend fun delete(accountId: Long, path: String) {
        require(path != "") { "The root cannot be deleted" }
        val account = account(accountId)
        withContext(io) {
            try {
                client.delete(urlOf(account, path), account.auth)
            } catch (e: DavHttpException) {
                if (e.code != 404) throw e
            }
        }
        forgetSubtree(accountId, path, deleteFiles = true)
        invalidate(accountId, DavPaths.parentPath(path))
    }

    suspend fun rename(accountId: Long, path: String, newName: String): String =
        transfer(accountId, path, join(DavPaths.parentPath(path), newName), copy = false)

    suspend fun move(accountId: Long, path: String, newParentPath: String): String =
        transfer(accountId, path, join(newParentPath, path.substringAfterLast('/')), copy = false)

    suspend fun copy(accountId: Long, path: String, newParentPath: String): String =
        transfer(accountId, path, join(newParentPath, path.substringAfterLast('/')), copy = true)

    private suspend fun transfer(accountId: Long, from: String, to: String, copy: Boolean): String {
        require(from != "") { "The root cannot be moved" }
        return transferLock.withLock {
            // Registered before the unsent-edit check, so a save at the destination is either seen there or waits.
            val target = key(accountId, to)
            val done = CompletableDeferred<Unit>()
            transferGate.withLock { transferTargets[target] = done }
            try {
                transferLocked(accountId, from, to, copy)
            } finally {
                withContext(NonCancellable) { transferGate.withLock { transferTargets.remove(target) } }
                done.complete(Unit)
            }
        }
    }

    private suspend fun transferLocked(accountId: Long, from: String, to: String, copy: Boolean): String {
        // A queued upload carries its path; an edit with none waiting (refused, Files off) moves along.
        // Local rows at the destination are deleted below, so any unsent edit there blocks.
        val moving = if (copy) emptyList() else fileDao.getLocalSubtree(accountId, from).filter { it.dirty && uploadWaiting(accountId, it.path) }
        val pending = moving + fileDao.getLocalSubtree(accountId, to).filter { it.dirty }
        pending.firstOrNull()?.let { throw UploadPendingException(it.path.substringAfterLast('/')) }
        val account = account(accountId)
        val dir = fileDao.getEntry(accountId, from)?.isDir ?: false
        val fromUrl = DavPaths.urlFor(account.filesUrl, from, dir)
        val toUrl = DavPaths.urlFor(account.filesUrl, to, dir)
        withContext(io) {
            try {
                if (copy) client.copy(fromUrl, toUrl, account.auth) else client.move(fromUrl, toUrl, account.auth)
            } catch (e: DavHttpException) {
                // With Overwrite: F, 412 means the destination name is taken (RFC 4918 9.8.5, 9.9.4).
                if (e.code == 412) throw NameClashException(to.substringAfterLast('/')) else throw e
            } catch (e: IOException) {
                // The answer was lost (timeout, dropped connection); a move may have finished anyway: done when
                // the source is gone and the destination exists. A copy's destination could be an older file or half a folder.
                val done = !copy && runCatching { client.stat(fromUrl, account.auth) == null && client.stat(toUrl, account.auth) != null }.getOrDefault(false)
                if (!done) throw e
            }
        }
        // Whatever the cache knew at the destination is stale now. One lock section, so a download
        // recorded at the destination cannot land between the cleanup and the move.
        localLock.withLock {
            forgetSubtreeLocked(accountId, to, deleteFiles = true)
            if (!copy) {
                fileDao.deleteEntrySubtree(accountId, from)
                fileDao.moveLocalSubtree(accountId, from, to)
                fileDao.movePinSubtree(accountId, from, to)
            }
        }
        if (!copy) invalidate(accountId, DavPaths.parentPath(from))
        invalidate(accountId, DavPaths.parentPath(to))
        return to
    }

    // Content

    /**
     * Uploads [source] to [path]. [expectedEtag] null means a new file. When the server copy
     * changed (412), the content goes to a conflict copy next to it instead (D11); when the server
     * has no file at [path] (deleted there, or a new files URL), it is created there.
     */
    suspend fun upload(accountId: Long, path: String, source: File, expectedEtag: String?): UploadResult {
        val account = account(accountId)
        val key = key(accountId, path)
        // A save that started from an ETag our own earlier upload replaced is not a conflict.
        withContext(io) { loadOwnUploads(accountId) }
        val epoch = serverEpochs[accountId] ?: 0
        val ifMatch = ownUploads[key]?.takeIf { expectedEtag in it.replaced }?.latest ?: expectedEtag
        val etag = try {
            send(account, path, source, ifMatch = ifMatch, createOnly = ifMatch == null).also { newEtag ->
                if (ifMatch != null && newEtag != null) {
                    rememberOwnUpload(accountId, key, ifMatch, expectedEtag, newEtag, epoch)
                } else if (ownUploads.remove(key) != null) {
                    withContext(io) { saveOwnUploads(accountId) }
                }
            }
        } catch (e: PreconditionFailedException) {
            // A resend of an upload that went through before the process died: nothing to keep apart.
            val held = serverHolds(account, path, source)
            held?.takeUnless { it.missing }?.let { held ->
                ensureServer(account)
                if (ifMatch != null && held.etag != null) rememberOwnUpload(accountId, key, ifMatch, expectedEtag, held.etag, epoch)
                afterUpload(accountId, path, held.etag, source.length())
                return UploadResult(path, held.etag, conflict = false)
            }
            // Only where the server has no file: one with other bytes stays untouched.
            if (ifMatch != null && held?.missing == true) {
                createAtPath(account, key, path, source)?.let { return it }
            }
            return conflictCopy(account, path, source)
        }
        afterUpload(accountId, path, etag, source.length())
        return UploadResult(path, etag, conflict = false)
    }

    /** Sends [source] to a free conflict name next to [path] (D11). */
    private suspend fun conflictCopy(account: FilesAccount, path: String, source: File): UploadResult {
        val conflictName = DavPaths.conflictName(path.substringAfterLast('/'), LocalDateTime.now(clock))
        for (n in 1..MAX_NAME_ATTEMPTS) {
            val conflictPath = join(DavPaths.parentPath(path), DavPaths.numberedName(conflictName, n, isDir = false))
            try {
                val conflictEtag = send(account, conflictPath, source, ifMatch = null, createOnly = true)
                afterUpload(account.id, conflictPath, conflictEtag, source.length())
                return UploadResult(conflictPath, conflictEtag, conflict = true)
            } catch (clash: PreconditionFailedException) {
                continue
            }
        }
        throw NameClashException(conflictName)
    }

    /** Sends [source] to [path] only while the server has no file there; null when one exists. */
    private suspend fun createAtPath(account: FilesAccount, key: String, path: String, source: File): UploadResult? {
        val etag =
            try {
                send(account, path, source, ifMatch = null, createOnly = true)
            } catch (expected: PreconditionFailedException) {
                // A file is there.
                return null
            }
        // The file our chain wrote is gone: its ETags say nothing about the new one.
        if (ownUploads.remove(key) != null) withContext(io) { saveOwnUploads(account.id) }
        afterUpload(account.id, path, etag, source.length())
        return UploadResult(path, etag, conflict = false)
    }

    private suspend fun send(account: FilesAccount, path: String, source: File, ifMatch: String?, createOnly: Boolean): String? {
        val url = DavPaths.urlFor(account.filesUrl, path)
        val nextcloud = account.nextcloud
        // Nextcloud checks If-Match on a PUT but not on the chunk MOVE, where a save landing after
        // our ETag check would be replaced: updates go as one PUT up to the larger limit.
        val limit = if (ifMatch != null) chunkThreshold * UPDATE_CHUNK_FACTOR else chunkThreshold
        return withContext(io) {
            if (nextcloud != null && source.length() > limit) {
                val uploads = DavPaths.urlFor(nextcloud.first, "uploads/${nextcloud.second}", dir = true)
                ChunkedUploader(client).upload(url, uploads, source, account.auth, chunkSize, ifMatch, createOnly)
            } else {
                client.put(url, account.auth, source.asRequestBody(mimeFor(path).toMediaType()), ifMatch, createOnly)
            }
        }.also { ensureServer(account) }
    }

    /** The files URL changed during the request: the result belongs to the old server, so the caller sends again. */
    private suspend fun ensureServer(account: FilesAccount) {
        if (account(account.id).filesUrl != account.filesUrl) throw IOException("Files URL changed during the upload")
    }

    /** Our upload replaced [ifMatch] (and [expectedEtag]) with [newEtag]. */
    private suspend fun rememberOwnUpload(accountId: Long, key: String, ifMatch: String, expectedEtag: String?, newEtag: String, epoch: Int) =
        withContext(io) {
            synchronized(ownUploadsLoaded) {
                // The files URL changed while the upload ran: its ETags belong to the old server.
                if ((serverEpochs[accountId] ?: 0) != epoch) return@withContext
                // A save from a version we did not write starts a new chain: older ETags must conflict again.
                val own = ownUploads.compute(key) { _, chain ->
                    chain?.takeIf { expectedEtag in it.replaced || expectedEtag == it.latest } ?: OwnUploads(linkedSetOf(), newEtag)
                }!!
                synchronized(own) {
                    own.replaced += ifMatch
                    expectedEtag?.let { own.replaced += it }
                    while (own.replaced.size > MAX_OWN_ETAGS) own.replaced.remove(own.replaced.first())
                    own.latest = newEtag
                }
                saveOwnUploads(accountId)
            }
        }

    /** [missing]: the server has no file at the path. */
    private class Held(
        val etag: String?,
        val missing: Boolean = false,
    )

    /**
     * The server file when its bytes equal [source], [Held.missing] when there is none;
     * null when they differ or cannot be read.
     */
    private suspend fun serverHolds(account: FilesAccount, path: String, source: File): Held? = withContext(io) {
        try {
            client.get(DavPaths.urlFor(account.filesUrl, path), account.auth).use { download ->
                if (download.totalLength != null && download.totalLength != source.length()) return@withContext null
                val same = source.inputStream().buffered().use { local -> sameBytes(local, download.body.buffered()) }
                if (same) Held(download.etag) else null
            }
        } catch (e: DavHttpException) {
            if (e.code == HTTP_NOT_FOUND) Held(null, missing = true) else null
        } catch (e: IOException) {
            null
        }
    }

    private fun sameBytes(a: java.io.InputStream, b: java.io.InputStream): Boolean {
        while (true) {
            val byte = a.read()
            if (byte != b.read()) return false
            if (byte == -1) return true
        }
    }

    /** Records the new server state; an unknown ETag is stored as null so the next read revalidates. */
    private suspend fun afterUpload(accountId: Long, path: String, etag: String?, size: Long) {
        val old = fileDao.getEntry(accountId, path)
        val entry = (old ?: FileEntryEntity(accountId = accountId, path = path, parentPath = DavPaths.parentPath(path), name = path.substringAfterLast('/'), isDir = false))
            .copy(etag = etag, size = size, lastModified = clock.millis())
        fileDao.upsertEntries(listOf(entry))
        revalidated.remove(key(accountId, path))
        invalidate(accountId, DavPaths.parentPath(path))
    }

    /** The local copy when it matches [etag] or holds unsent edits; null otherwise. */
    suspend fun cachedFile(accountId: Long, path: String, etag: String?): File? {
        val local = fileDao.getLocal(accountId, path) ?: return null
        val file = File(local.localPath)
        if (!file.exists() || !(local.dirty || (etag != null && local.etag == etag))) return null
        fileDao.touchLocal(local.id, clock.millis())
        return file
    }

    /** Any local copy, whatever its ETag; for reading while the server cannot be reached. */
    suspend fun localCopy(accountId: Long, path: String): File? =
        fileDao.getLocal(accountId, path)?.let { File(it.localPath) }?.takeIf { it.exists() }

    /** Downloads the whole file, guarded by the PROPFIND ETag. */
    suspend fun download(accountId: Long, path: String): File {
        val entry = revalidate(accountId, path) ?: throw FileNotFoundException(path)
        return fetch(accountId, path, entry.etag)
    }

    private suspend fun fetch(accountId: Long, path: String, etag: String?, pinned: Boolean? = null): File {
        val account = account(accountId)
        // Straight into the pins folder: a file moved out of the cache folder keeps the cache quota group.
        val target = if (pinned ?: isPinned(accountId, path)) newPinFile(accountId) else newCacheFile(accountId)
        val part = File(target.path + ".part")
        try {
            withContext(io) {
                client.get(urlOf(account, path), account.auth, ifMatch = etag).use { download ->
                    part.outputStream().use { download.body.copyTo(it) }
                }
            }
            if (!part.renameTo(target)) throw IOException("Cannot store $path in the cache")
        } finally {
            part.delete()
        }
        return File(recordLocal(accountId, path, etag, target, pinned = pinned, download = true).localPath)
    }

    /** GET of [range] guarded by [etag]. A 412 (file changed while open) throws PreconditionFailedException. */
    suspend fun readRange(accountId: Long, path: String, range: LongRange, etag: String?): RangeRead {
        val account = account(accountId)
        val url = urlOf(account, path)
        val target = newCacheFile(accountId)
        val part = File(target.path + ".part")
        try {
            val read = withContext(io) {
                client.get(url, account.auth, range = range, ifMatch = etag).use { download ->
                    if (download.partial) return@withContext RangeRead.Bytes(download.body.readBytes())
                    part.outputStream().use { download.body.copyTo(it) }
                    if (!part.renameTo(target)) throw IOException("Cannot store $path in the cache")
                    RangeRead.Full(target)
                }
            }
            return if (read is RangeRead.Full) RangeRead.Full(File(recordLocal(accountId, path, etag, read.file, download = true).localPath)) else read
        } finally {
            part.delete()
        }
    }

    /**
     * After an upload: [file] becomes the cached copy of [path] when the new ETag is known.
     * Otherwise it is deleted together with any older copy, so no stale copy is served.
     */
    suspend fun adoptUpload(accountId: Long, path: String, etag: String?, file: File, originalPath: String = path): File? = localLock.withLock {
        if (originalPath != path) {
            // The content went to a conflict copy; the original keeps no pending record of it.
            fileDao.getLocal(accountId, originalPath)?.takeIf { it.localPath == file.path }?.let { fileDao.deleteLocal(it.id) }
        }
        val old = fileDao.getLocal(accountId, path)
        if (old != null && old.dirty && old.localPath != file.path) {
            // A newer save of this file is waiting for its own upload; it wins.
            file.delete()
            return@withLock null
        }
        if (etag == null) {
            fileDao.getLocal(accountId, path)?.let { old ->
                File(old.localPath).delete()
                fileDao.deleteLocal(old.id)
            }
            file.delete()
            return@withLock null
        }
        val target = if (old?.pinned ?: isPinned(accountId, path)) newPinFile(accountId) else newCacheFile(accountId)
        moveFile(file, target)
        File(recordLocalLocked(accountId, path, etag, target, dirty = false, pinned = null, download = false).localPath)
    }

    private fun moveFile(from: File, to: File): File {
        if (!from.renameTo(to)) {
            from.copyTo(to, overwrite = true)
            from.delete()
        }
        return to
    }

    fun newCacheFile(accountId: Long): File =
        File(dirs.cache, "$accountId/${UUID.randomUUID()}").also { it.parentFile?.mkdirs() }

    fun newPinFile(accountId: Long): File =
        File(dirs.pins, "$accountId/${UUID.randomUUID()}").also { it.parentFile?.mkdirs() }

    /** A saved file waiting for upload becomes the local copy, so reads see the edit before the upload. */
    suspend fun recordPendingUpload(accountId: Long, path: String, baseEtag: String?, file: File): FileLocalEntity =
        recordSave(accountId, path, baseEtag, file) { true }!!

    /**
     * Records [file] as the unsent edit of [path] once no transfer runs into [path]. [accept] sees the
     * current row in the same lock section as the record, so no save can land between them. Null when refused.
     */
    private suspend fun recordSave(accountId: Long, path: String, baseEtag: String?, file: File, accept: (FileLocalEntity?) -> Boolean): FileLocalEntity? {
        val key = key(accountId, path)
        while (true) {
            val busy = transferGate.withLock {
                transferTargets.entries.firstOrNull { (target, _) -> key == target || key.startsWith("$target/") }?.value
                    ?: return localLock.withLock {
                        if (!accept(fileDao.getLocal(accountId, path))) null
                        else recordLocalLocked(accountId, path, baseEtag, file, dirty = true, pinned = null, download = false)
                    }
            }
            busy.await()
        }
    }

    /** True while [file] is still the unsent edit of [path]; false once it moved with a rename or was replaced. */
    suspend fun isPendingUpload(accountId: Long, path: String, file: File): Boolean =
        fileDao.getLocal(accountId, path)?.localPath == file.path

    /** A file for content waiting to be uploaded; outside the cache, so the system does not clear it. */
    fun newUploadFile(accountId: Long): File =
        File(dirs.uploads, "$accountId/${UUID.randomUUID()}").also { it.parentFile?.mkdirs() }

    /**
     * An upload file for a save of [path] opened at [baseEtag]. An open note beside it names the save, so
     * [recoverSaves] keeps the content if the process dies before the writer closes it. Left alone while
     * this process owns it.
     */
    fun newSaveFile(accountId: Long, path: String, baseEtag: String?): File {
        val file = newUploadFile(accountId)
        openSaves += file.path
        try {
            writeNote(note(file, OPEN_NOTE), path, baseEtag)
        } catch (e: IOException) {
            // Refused before the writer starts: a save recovery could not find would be lost with the process.
            openSaves -= file.path
            throw e
        }
        return file
    }

    /**
     * The writer closed [file] without error: from now on it is a complete save. The armed note lets
     * [recoverSaves] finish the save if the process dies before [saveQueued].
     */
    fun armSave(file: File) {
        // Should the rename fail, recovery finds a recorded save by its row; an unrecorded one becomes a conflict copy.
        note(file, OPEN_NOTE).renameTo(note(file, SAVE_NOTE))
    }

    /** The save is recorded and its upload queued: nothing left to recover. */
    fun saveQueued(file: File) {
        note(file, OPEN_NOTE).delete()
        note(file, SAVE_NOTE).delete()
        openSaves -= file.path
    }

    /** A closed save this process could not queue: [recoverSaves] may finish it now, as after a restart. */
    fun releaseSave(file: File) {
        openSaves -= file.path
    }

    /** A save whose write failed: the file and its notes go. */
    fun discardSave(file: File) {
        file.delete()
        note(file, OPEN_NOTE).delete()
        note(file, SAVE_NOTE).delete()
        openSaves -= file.path
    }

    class RecoveredSave(val accountId: Long, val path: String, val file: File, val baseEtag: String?)

    /**
     * Saves of [accountIds] a dead process left behind, recorded and returned for the caller to enqueue.
     * A closed save is finished at its path (a newer unsent edit of the path wins). A save never closed may
     * be incomplete: once untouched for [UNFINISHED_QUIET_MS] it becomes a new conflict copy next to the
     * file, so neither the server file nor the content is lost; an empty one is dropped.
     */
    suspend fun recoverSaves(accountIds: Set<Long>): List<RecoveredSave> = recoverLock.withLock {
        val recovered = mutableListOf<RecoveredSave>()
        for (accountId in accountIds) {
            val notes = File(dirs.uploads, "$accountId").listFiles { f -> f.name.endsWith(SAVE_NOTE) || f.name.endsWith(OPEN_NOTE) || f.name.endsWith("$SAVE_NOTE.part") || f.name.endsWith("$OPEN_NOTE.part") } ?: continue
            for (note in notes) {
                val armed = note.name.endsWith(SAVE_NOTE)
                val file = File(note.path.removeSuffix(".part").removeSuffix(SAVE_NOTE).removeSuffix(OPEN_NOTE))
                if (file.path in openSaves) continue
                val text = if (note.name.endsWith(".part")) null else runCatching { note.readText() }.getOrNull()
                val path = text?.substringAfter('\n', "")
                if (text == null || !file.exists() || path.isNullOrEmpty()) {
                    note.delete()
                    continue
                }
                // A row on the file means the writer closed it: finish it there, never as a second row on one file.
                val recorded = localLock.withLock { fileDao.getLocals(accountId).firstOrNull { it.localPath == file.path } }
                if (recorded != null) {
                    recovered += RecoveredSave(accountId, recorded.path, file, recorded.etag)
                    note.delete()
                    continue
                }
                // A time ahead of the clock (clock set back) starts the quiet period from now, or from the first
                // time recovery saw it when the time cannot be reset.
                val quietSince =
                    if (!armed && file.lastModified() > clock.millis()) {
                        if (setModified(file, clock.millis())) continue
                        futureSeen.getOrPut(file.path) { clock.millis() }
                    } else {
                        file.lastModified()
                    }
                // The writer may still hold the file through a descriptor that outlived the old process.
                if (!armed && clock.millis() - quietSince < UNFINISHED_QUIET_MS) continue
                // Opened, never written, never closed: nothing to keep. Copied for "rw" and left unchanged: the local
                // copy holds it. A shorter text may be an edit that removed the end, so it stays.
                if (!armed && (file.length() == 0L || sameContent(file, localLock.withLock { fileDao.getLocal(accountId, path) }))) {
                    file.delete()
                    note.delete()
                    continue
                }
                val baseEtag = if (armed) text.substringBefore('\n').ifEmpty { null } else null
                val target = if (armed) path else join(DavPaths.parentPath(path), DavPaths.conflictName(path.substringAfterLast('/'), LocalDateTime.now(clock)))
                val local = recordSave(accountId, target, baseEtag, file) { old ->
                    if (!armed) old == null
                    else old == null || old.localPath == file.path || !old.dirty || File(old.localPath).lastModified() < file.lastModified()
                }
                if (local != null) {
                    recovered += RecoveredSave(accountId, target, file, baseEtag)
                } else if (armed) {
                    // A newer unsent edit holds the path, but it was not made on this one (the file never showed it).
                    if (sameContent(file, localLock.withLock { fileDao.getLocal(accountId, path) })) {
                        file.delete()
                    } else {
                        recovered += keepNextTo(accountId, path, file) ?: continue
                    }
                } else {
                    continue
                }
                note.delete()
            }
        }
        recovered
    }

    /** Records [file] as a new conflict copy next to [path]; null when that name is taken. */
    private suspend fun keepNextTo(accountId: Long, path: String, file: File): RecoveredSave? {
        val name = DavPaths.conflictName(path.substringAfterLast('/'), LocalDateTime.now(clock))
        val copy = join(DavPaths.parentPath(path), name)
        return recordSave(accountId, copy, null, file) { it == null }
            ?.let { RecoveredSave(accountId, copy, file, null) }
    }

    private fun sameContent(file: File, local: FileLocalEntity?): Boolean {
        val copy = File(local?.localPath ?: return false)
        return try {
            copy.length() == file.length() && copy.inputStream().buffered().use { a -> file.inputStream().buffered().use { b -> sameBytes(a, b) } }
        } catch (e: IOException) {
            false
        }
    }

    // Line 1 the ETag (never holds a line break), the rest the path; written whole or not at all.
    private fun writeNote(note: File, path: String, baseEtag: String?) {
        val part = File(note.path + ".part")
        try {
            part.writeText("${baseEtag.orEmpty()}\n$path")
            if (!part.renameTo(note)) throw IOException("Cannot store ${note.name}")
        } finally {
            part.delete()
        }
    }

    private fun note(file: File, suffix: String) = File(file.path + suffix)

    /**
     * Registers [file] as the local copy of [path]; a previous copy in another file is deleted.
     * A pinned copy moves out of the cache folder, which the system may clear. A [download] that
     * finishes after a save loses to the unsent edit: the downloaded file goes, the edit stays.
     */
    suspend fun recordLocal(accountId: Long, path: String, etag: String?, file: File, dirty: Boolean = false, pinned: Boolean? = null, download: Boolean = false): FileLocalEntity =
        localLock.withLock { recordLocalLocked(accountId, path, etag, file, dirty, pinned, download) }

    private suspend fun recordLocalLocked(accountId: Long, path: String, etag: String?, file: File, dirty: Boolean, pinned: Boolean?, download: Boolean): FileLocalEntity {
        val old = fileDao.getLocal(accountId, path)
        if (download && old != null && old.dirty && old.localPath != file.path) {
            file.delete()
            return old
        }
        val keep = pinned ?: old?.pinned ?: isPinned(accountId, path)
        val stored = if (keep && !dirty && file.isIn(dirs.cache)) moveFile(file, newPinFile(accountId)) else file
        if (old != null && old.localPath != stored.path) File(old.localPath).delete()
        fileDao.upsertLocal(
            FileLocalEntity(
                id = old?.id ?: 0, accountId = accountId, path = path, etag = etag, localPath = stored.path,
                size = stored.length(), lastAccess = clock.millis(), pinned = keep, dirty = dirty
            )
        )
        return fileDao.getLocal(accountId, path)!!
    }

    /** Deletes least recently used unpinned copies until they fit in [limitBytes]. Returns the count. */
    suspend fun evict(limitBytes: Long = cacheLimit()): Int = localLock.withLock {
        var total = fileDao.unpinnedSize()
        var count = 0
        for (local in fileDao.getUnpinnedByAge()) {
            if (total <= limitBytes) break
            if (local.dirty) continue
            File(local.localPath).delete()
            fileDao.deleteLocal(local.id)
            total -= local.size
            count++
        }
        count
    }

    /** Deletes the unpinned copies and thumbnails of one account, except unsent edits. Returns the copy count. */
    suspend fun clearCache(accountId: Long): Int = localLock.withLock {
        File(dirs.cache, "$accountId/$THUMBS").deleteRecursively()
        var count = 0
        for (local in fileDao.getUnpinnedByAge()) {
            if (local.accountId != accountId || local.dirty) continue
            File(local.localPath).delete()
            fileDao.deleteLocal(local.id)
            count++
        }
        count
    }

    /**
     * After the files URL changed: drops listing, pins, thumbnails and copies of the old server.
     * Unsent edits stay and upload to the same relative path below the new URL.
     */
    suspend fun forgetServer(accountId: Long) {
        fileDao.deleteEntries(accountId)
        fileDao.deletePins(accountId)
        localLock.withLock {
            for (local in fileDao.getLocals(accountId)) {
                if (local.dirty) continue
                File(local.localPath).delete()
                fileDao.deleteLocal(local.id)
            }
        }
        File(dirs.cache, "$accountId/$THUMBS").deleteRecursively()
        val prefix = "$accountId/"
        listOf(refreshFailures, revalidated).forEach { map -> map.keys.removeIf { it.startsWith(prefix) } }
        synchronized(ownUploadsLoaded) {
            serverEpochs.merge(accountId, 1, Int::plus)
            ownUploads.keys.removeIf { it.startsWith(prefix) }
            ownUploadsFile(accountId).delete()
        }
        noPreview.removeIf { it.startsWith(prefix) }
    }

    /**
     * Deletes the files on disk of every account not in [accountIds]; their rows went with the
     * account (foreign key cascade). Returns the ids whose folders were removed.
     */
    fun deleteFilesExcept(accountIds: Set<Long>): Set<Long> {
        val removed = mutableSetOf<Long>()
        for (dir in listOf(dirs.cache, dirs.pins, dirs.uploads)) {
            dir.listFiles()?.forEach { child ->
                val id = child.name.toLongOrNull() ?: return@forEach
                if (id !in accountIds && child.deleteRecursively()) removed += id
            }
        }
        return removed
    }

    fun cacheSize(accountId: Long) = fileDao.unpinnedSizeFlow(accountId)
    fun pinnedSize(accountId: Long) = fileDao.pinnedSizeFlow(accountId)
    fun pins(accountId: Long) = fileDao.getPinsFlow(accountId)

    // Pins (R17)

    /** Keeps [path] (a folder covers everything below it) available offline; the pin worker fetches the content. */
    suspend fun pin(accountId: Long, path: String, isDir: Boolean) {
        require(path != "") { "The root cannot be pinned" }
        val existing = fileDao.getPin(accountId, path)
        fileDao.upsertPin(FilePinEntity(id = existing?.id ?: 0, accountId = accountId, path = path, isDir = isDir, createdAt = existing?.createdAt ?: clock.millis()))
        fileDao.getLocalSubtree(accountId, path).filter { !it.pinned }.forEach { setPinned(it, true) }
    }

    /** Removes the pin of [path]; copies not covered by another pin become normal cache entries. */
    suspend fun unpin(accountId: Long, path: String) {
        fileDao.deletePin(accountId, path)
        val pins = fileDao.getPins(accountId)
        fileDao.getLocalSubtree(accountId, path).filter { it.pinned && !covered(pins, it.path) }.forEach { setPinned(it, false) }
    }

    suspend fun isPinned(accountId: Long, path: String): Boolean = covered(fileDao.getPins(accountId), path)

    private fun covered(pins: List<FilePinEntity>, path: String) = pins.any { path == it.path || path.startsWith(it.path + "/") }

    private suspend fun setPinned(stale: FileLocalEntity, pinned: Boolean) {
        localLock.withLock {
            val local = fileDao.getLocal(stale.accountId, stale.path) ?: return
            val file = File(local.localPath)
            val stored = if (pinned && !local.dirty && file.isIn(dirs.cache)) moveFile(file, newPinFile(local.accountId)) else file
            fileDao.upsertLocal(local.copy(localPath = stored.path, pinned = pinned))
        }
    }

    /**
     * Brings every pin of the account up to date (R17): folders are walked level by level with
     * PROPFIND Depth 1, new or changed files are fetched, copies of files the server removed are
     * dropped. Unsent edits are never overwritten; they come back in [PinSyncResult.dirty].
     */
    suspend fun syncPins(accountId: Long): PinSyncResult {
        account(accountId)
        var downloaded = 0
        var removed = 0
        for (pin in fileDao.getPins(accountId)) {
            if (pin.isDir) {
                val (fetched, dropped) = syncPinnedFolder(accountId, pin.path)
                downloaded += fetched
                removed += dropped
            } else {
                val entry = stat(accountId, pin.path)
                if (entry == null) {
                    removed += dropCopies(accountId, pin.path)
                    fileDao.deletePin(accountId, pin.path)
                } else if (!entry.isDir && ensurePinnedCopy(accountId, entry)) {
                    downloaded++
                }
            }
        }
        // An unsent edit whose file is gone has nothing to send; its row would queue an upload at every sync.
        val dirty = localLock.withLock {
            val (present, lost) = fileDao.getDirty(accountId).partition { File(it.localPath).exists() }
            lost.forEach { fileDao.deleteLocal(it.id) }
            present
        }
        return PinSyncResult(downloaded, removed, dirty)
    }

    private suspend fun syncPinnedFolder(accountId: Long, root: String): Pair<Int, Int> {
        val onServer = mutableSetOf<String>()
        var downloaded = 0
        val queue = ArrayDeque(listOf(root))
        while (queue.isNotEmpty()) {
            val folder = queue.removeFirst()
            val children = try {
                refreshChildren(accountId, folder)
            } catch (e: DavHttpException) {
                if (e.code != 404) throw e
                if (folder == root) {
                    val dropped = dropCopies(accountId, root)
                    fileDao.deletePin(accountId, root)
                    return 0 to dropped
                }
                // A subfolder removed during the walk: its copies count as removed below.
                continue
            }
            for (child in children) {
                onServer += child.path
                if (child.isDir) queue += child.path
                else if (ensurePinnedCopy(accountId, child)) downloaded++
            }
        }
        val removed = localLock.withLock {
            var count = 0
            for (local in fileDao.getLocalSubtree(accountId, root)) {
                if (local.path == root || local.path in onServer || local.dirty) continue
                File(local.localPath).delete()
                fileDao.deleteLocal(local.id)
                count++
            }
            count
        }
        return downloaded to removed
    }

    /** True when the file had to be fetched; a copy at the same ETag or with unsent edits stays. */
    private suspend fun ensurePinnedCopy(accountId: Long, entry: FileEntryEntity): Boolean {
        val local = fileDao.getLocal(accountId, entry.path)
        val current = local != null && File(local.localPath).exists() && entry.etag != null && local.etag == entry.etag
        if (local != null && (local.dirty || current)) {
            if (!local.pinned) setPinned(local, true)
            return false
        }
        fetch(accountId, entry.path, entry.etag, pinned = true)
        return true
    }

    private suspend fun dropCopies(accountId: Long, path: String): Int = localLock.withLock {
        val doomed = fileDao.getLocalSubtree(accountId, path).filter { !it.dirty }
        doomed.forEach { local ->
            File(local.localPath).delete()
            fileDao.deleteLocal(local.id)
        }
        doomed.size
    }

    /** Total size below a folder: the server's folder size when it reports one (Nextcloud), else a walk. */
    suspend fun folderSize(accountId: Long, path: String): Long {
        stat(accountId, path)?.takeIf { it.isDir && it.size > 0 }?.let { return it.size }
        var total = 0L
        val queue = ArrayDeque(listOf(path))
        while (queue.isNotEmpty()) {
            for (child in refreshChildren(accountId, queue.removeFirst())) {
                if (child.isDir) queue += child.path else total += child.size
            }
        }
        return total
    }

    // Nextcloud extras and search (R18, R20, R21)

    suspend fun isNextcloud(accountId: Long): Boolean = account(accountId).nextcloud != null

    /** Result of [checkSearchSupport] for the account's current files URL, or null while unchecked. */
    suspend fun knownSearchSupport(accountId: Long): Boolean? {
        val known = searchSupport[accountId] ?: return null
        return known.second.takeIf { known.first == account(accountId).filesUrl }
    }

    /** OPTIONS for RFC 5323 search (R20). Nextcloud announces DASL on its DAV root, not on the files URL. */
    suspend fun checkSearchSupport(accountId: Long): Boolean {
        knownSearchSupport(accountId)?.let { return it }
        val account = account(accountId)
        val target = account.nextcloud?.first ?: account.filesUrl
        val supported = withContext(io) { client.supportsSearch(target, account.auth) }
        searchSupport[accountId] = account.filesUrl to supported
        return supported
    }

    /** Files and folders below the files URL whose name contains [query]; the files URL itself is no hit. */
    suspend fun search(accountId: Long, query: String): List<FileEntryEntity> {
        val account = account(accountId)
        val nextcloud = account.nextcloud
        val davRoot = nextcloud?.first ?: account.filesUrl
        val scope = nextcloud?.let { "/" + DavPaths.relativePath(it.first, account.filesUrl) } ?: account.filesUrl.toString()
        val hits = withContext(io) { client.search(davRoot, scope, query, account.auth) }
        return hits.mapNotNull { it.toEntry(account) }.filter { it.path.isNotEmpty() }
    }

    /** Paths among [entries] that get a thumbnail (R18): previewable types on Nextcloud, local image copies elsewhere. */
    suspend fun thumbnailPaths(accountId: Long, entries: List<FileEntryEntity>): Set<String> {
        val nextcloud = account(accountId).nextcloud != null
        return entries.filter { entry ->
            if (entry.isDir) return@filter false
            val mime = entry.mimeType ?: mimeFor(entry.name)
            if (nextcloud) entry.plainFileId() != null && PREVIEW_TYPES.any { mime.startsWith(it) }
            else mime.startsWith("image/") && localCopy(accountId, entry.path) != null
        }.mapTo(mutableSetOf()) { it.path }
    }

    /**
     * Thumbnail of [path] at most [px] square, or null. A local copy of an image is its own
     * thumbnail; Nextcloud renders the rest. Nothing is downloaded just for a thumbnail elsewhere.
     */
    suspend fun thumbnail(accountId: Long, path: String, px: Int): File? {
        val entry = fileDao.getEntry(accountId, path) ?: return null
        if ((entry.mimeType ?: mimeFor(entry.name)).startsWith("image/")) localCopy(accountId, path)?.let { return it }
        val account = account(accountId)
        val server = DavPaths.nextcloudServer(account.filesUrl) ?: return null
        val fileId = entry.plainFileId() ?: return null
        val version ="${fileId}_${Integer.toHexString((entry.etag ?: "").hashCode())}_"
        val dir = File(dirs.cache, "$accountId/$THUMBS")
        val file = File(dir, "$version$px")
        if (file.exists()) return file
        val key = "$accountId/${file.name}"
        if (key in noPreview) return null
        val bytes = runInterruptible(io) { client.preview(server, fileId, px, account.auth) }
        if (bytes == null) {
            noPreview += key
            return null
        }
        dir.mkdirs()
        // Thumbnails of older versions of the file are useless now.
        dir.listFiles { f -> f.name.startsWith("${fileId}_") && !f.name.startsWith(version) }?.forEach { it.delete() }
        val part = File(file.path + ".part")
        part.writeBytes(bytes)
        if (!part.renameTo(file)) {
            part.delete()
            return null
        }
        return file
    }

    /** URL of an existing read-only public link of [path] (Nextcloud only, R21), or null. */
    suspend fun existingPublicLink(accountId: Long, path: String): String? {
        val (account, server, homePath) = shareTarget(accountId, path)
        return withContext(io) { client.findPublicLink(server, homePath, account.auth) }
    }

    suspend fun createPublicLink(accountId: Long, path: String, password: String?, expireDate: LocalDate?): String {
        val (account, server, homePath) = shareTarget(accountId, path)
        return withContext(io) { client.createPublicLink(server, homePath, account.auth, password, expireDate) }
    }

    private suspend fun shareTarget(accountId: Long, path: String): Triple<FilesAccount, HttpUrl, String> {
        val account = account(accountId)
        val server = DavPaths.nextcloudServer(account.filesUrl) ?: throw IOException("Share links need Nextcloud")
        val homePath = DavPaths.nextcloudHomePath(account.filesUrl, path) ?: throw IOException("$path is outside the Nextcloud home")
        return Triple(account, server, homePath)
    }

    /** The server's file id, when it is safe as part of a cache file name. */
    private fun FileEntryEntity.plainFileId() = fileId?.takeIf { PLAIN_ID.matches(it) }

    private fun File.isIn(dir: File) =canonicalPath.startsWith(dir.canonicalPath + File.separator)

    private suspend fun forgetSubtree(accountId: Long, path: String, deleteFiles: Boolean) {
        if (deleteFiles) localLock.withLock { forgetSubtreeLocked(accountId, path, deleteFiles = true) }
        else fileDao.deleteEntrySubtree(accountId, path)
    }

    /** [forgetSubtree] for a caller that holds [localLock]. */
    private suspend fun forgetSubtreeLocked(accountId: Long, path: String, deleteFiles: Boolean) {
        fileDao.deleteEntrySubtree(accountId, path)
        if (!deleteFiles) return
        fileDao.getLocalSubtree(accountId, path).forEach { local ->
            File(local.localPath).delete()
            fileDao.deleteLocal(local.id)
        }
        fileDao.deletePinSubtree(accountId, path)
    }

    private suspend fun invalidate(accountId: Long, folderPath: String) =
        fileDao.setChildrenFetchedAt(accountId, folderPath, null)

    private suspend fun urlOf(account: FilesAccount, path: String): HttpUrl =
        DavPaths.urlFor(account.filesUrl, path, fileDao.getEntry(account.id, path)?.isDir ?: false)

    private fun DavResource.toEntry(account: FilesAccount): FileEntryEntity? {
        val path = DavPaths.relativePath(account.filesUrl, url) ?: return null
        return FileEntryEntity(
            accountId = account.id, path = path, parentPath = DavPaths.parentPath(path),
            name = path.substringAfterLast('/'), isDir = isDir, size = size, mimeType = mimeType,
            etag = etag, lastModified = lastModified, fileId = fileId, permissions = permissions
        )
    }

    private fun key(accountId: Long, path: String) = "$accountId/$path"

    private fun ownUploadsFile(accountId: Long) = File(dirs.uploads, "$accountId/$OWN_UPLOADS")

    /** One line per path: latest ETag, replaced ETags (space separated), path. ETags hold no whitespace. */
    private fun loadOwnUploads(accountId: Long) = synchronized(ownUploadsLoaded) {
        if (!ownUploadsLoaded.add(accountId)) return@synchronized
        val file = ownUploadsFile(accountId)
        if (!file.exists()) return@synchronized
        file.forEachLine { line ->
            val parts = line.split('\t', limit = 3)
            if (parts.size == 3) ownUploads.putIfAbsent(key(accountId, parts[2]), OwnUploads(LinkedHashSet(parts[1].split(' ').filter { it.isNotEmpty() }), parts[0]))
        }
    }

    private fun saveOwnUploads(accountId: Long) = synchronized(ownUploadsLoaded) {
        val prefix = "$accountId/"
        val lines = ownUploads.entries.filter { it.key.startsWith(prefix) }.mapNotNull { (k, own) ->
            val path = k.removePrefix(prefix).takeIf { '\n' !in it && '\r' !in it } ?: return@mapNotNull null
            synchronized(own) { "${own.latest}\t${own.replaced.joinToString(" ")}\t$path" }
        }
        val file = ownUploadsFile(accountId).also { it.parentFile?.mkdirs() }
        val part = File(file.path + ".part")
        part.writeText(lines.joinToString("\n"))
        // rename replaces the file on Android; elsewhere the old one goes first.
        if (!part.renameTo(file)) {
            file.delete()
            part.renameTo(file)
        }
    }

    private fun join(parent: String, name: String) = if (parent.isEmpty()) name else "$parent/$name"

    companion object {
        const val FRESH_MS = 60_000L
        const val CHUNK_THRESHOLD = 10L * 1024 * 1024
        private const val UPDATE_CHUNK_FACTOR = 10
        const val DEFAULT_CACHE_LIMIT = 500L * 1024 * 1024
        private const val MAX_NAME_ATTEMPTS = 50
        private const val HTTP_NOT_FOUND = 404
        private const val THUMBS = "thumbs"
        private const val OWN_UPLOADS = "own-uploads"
        private const val MAX_OWN_ETAGS = 16
        private const val SAVE_NOTE = ".save"
        private const val OPEN_NOTE = ".open"
        private const val UNFINISHED_QUIET_MS = 10 * 60_000L
        private val PLAIN_ID = Regex("[0-9A-Za-z]{1,64}")
        /** Types the Nextcloud preview endpoint may render; it answers 404 where no provider is enabled. */
        private val PREVIEW_TYPES = listOf("image/", "video/", "text/", "application/pdf")

        fun mimeFor(name: String): String =
            URLConnection.guessContentTypeFromName(name.substringAfterLast('/')) ?: "application/octet-stream"
    }
}
