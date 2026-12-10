package com.davy.data.repository

import com.davy.data.local.dao.FileDao
import com.davy.data.local.entity.FileEntryEntity
import com.davy.data.local.entity.FileLocalEntity
import com.davy.data.local.entity.FilePinEntity
import com.davy.data.remote.webdav.DavAuth
import com.davy.data.remote.webdav.WebDavFileClient
import com.davy.files.FileUploadWorker
import com.davy.files.queueSave
import com.google.common.truth.Truth.assertThat
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkObject
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runTest
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.mockwebserver.SocketPolicy
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.io.IOException
import java.time.Clock
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class FileRepositoryTest {

    private lateinit var server: MockWebServer
    private lateinit var dao: FakeFileDao
    private lateinit var clock: MutableClock
    @TempDir lateinit var tmp: File

    @BeforeEach
    fun setUp() {
        server = MockWebServer().apply { start() }
        dao = FakeFileDao()
        // 2026-12-07 23:05 UTC
        clock = MutableClock(Instant.parse("2026-12-07T23:05:00Z"))
    }

    @AfterEach
    fun tearDown() = server.shutdown()

    private fun repo(
        basePath: String = "/dav/",
        chunkThreshold: Long = 10L * 1024 * 1024,
        uploadWaiting: suspend (Long, String) -> Boolean = { _, _ -> true },
        client: WebDavFileClient = WebDavFileClient(OkHttpClient()),
        setModified: (File, Long) -> Boolean = File::setLastModified
    ): FileRepository {
        val account = FilesAccount(1, "Test", server.url(basePath), DavAuth("alice", "secret"))
        val source = object : FilesAccountSource {
            override suspend fun get(accountId: Long) = account.takeIf { accountId == 1L }
            override suspend fun all() = listOf(account)
        }
        val dirs = FileCacheDirs(File(tmp, "cache"), File(tmp, "pins"), File(tmp, "uploads"))
        return FileRepository(dao, source, client, dirs, clock, chunkThreshold, chunkSize = 10, uploadWaiting = uploadWaiting, setModified = setModified)
    }

    private fun multistatus(vararg items: String) = MockResponse().setResponseCode(207)
        .setHeader("Content-Type", "application/xml; charset=utf-8")
        .setBody("""<?xml version="1.0"?><d:multistatus xmlns:d="DAV:">${items.joinToString("")}</d:multistatus>""")

    private fun dir(href: String, etag: String = "\"d\"") =
        """<d:response><d:href>$href</d:href><d:propstat><d:prop><d:resourcetype><d:collection/></d:resourcetype><d:getetag>$etag</d:getetag></d:prop><d:status>HTTP/1.1 200 OK</d:status></d:propstat></d:response>"""

    private fun file(href: String, etag: String, size: Long = 4) =
        """<d:response><d:href>$href</d:href><d:propstat><d:prop><d:resourcetype/><d:getcontentlength>$size</d:getcontentlength><d:getetag>$etag</d:getetag></d:prop><d:status>HTTP/1.1 200 OK</d:status></d:propstat></d:response>"""

    @Test
    fun `refresh stores children, finds the folder by path not by order, and makes the listing fresh`() = runTest {
        val repo = repo()
        assertThat(repo.listChildren(1, "docs").needsRefresh).isTrue()
        // Self entry deliberately not first, and percent-encoded differently.
        server.enqueue(multistatus(file("/dav/docs/b%20file.txt", "\"b1\""), dir("/dav/docs/"), dir("/dav/docs/Zeta/")))

        val children = repo.refreshChildren(1, "docs")

        assertThat(children.map { it.path }).containsExactly("docs/Zeta", "docs/b file.txt").inOrder()
        val listing = repo.listChildren(1, "docs")
        assertThat(listing.needsRefresh).isFalse()
        assertThat(listing.children).hasSize(2)
        val request = server.takeRequest()
        assertThat(request.method).isEqualTo("PROPFIND")
        assertThat(request.getHeader("Depth")).isEqualTo("1")
        assertThat(request.path).isEqualTo("/dav/docs/")

        clock.advance(61_000)
        assertThat(repo.listChildren(1, "docs").needsRefresh).isTrue()
    }

    @Test
    fun `a failed refresh is not retried within 60 s and reports its error`() = runTest {
        val repo = repo()
        server.enqueue(MockResponse().setResponseCode(503))

        assertThrows<Exception> { repo.refreshChildren(1, "docs") }

        val listing = repo.listChildren(1, "docs")
        assertThat(listing.needsRefresh).isFalse()
        assertThat(listing.lastError).contains("503")
        clock.advance(61_000)
        assertThat(repo.listChildren(1, "docs").needsRefresh).isTrue()
    }

    @Test
    fun `create file picks a numbered name when the name exists`() = runTest {
        val repo = repo()
        server.enqueue(multistatus(file("/dav/docs/a.txt", "\"x\"")))
        server.enqueue(MockResponse().setResponseCode(404))
        server.enqueue(MockResponse().setResponseCode(201))

        val path = repo.createFile(1, "docs", "a.txt")

        assertThat(path).isEqualTo("docs/a (2).txt")
        server.takeRequest()
        server.takeRequest()
        val put = server.takeRequest()
        assertThat(put.method).isEqualTo("PUT")
        assertThat(put.path).isEqualTo("/dav/docs/a%20(2).txt")
        assertThat(put.getHeader("If-None-Match")).isEqualTo("*")
    }

    @Test
    fun `create folder retries with a number on 405`() = runTest {
        val repo = repo()
        server.enqueue(MockResponse().setResponseCode(404))
        server.enqueue(MockResponse().setResponseCode(405))
        server.enqueue(MockResponse().setResponseCode(404))
        server.enqueue(MockResponse().setResponseCode(201))

        assertThat(repo.createFolder(1, "", "New")).isEqualTo("New (2)")
    }

    @Test
    fun `upload with a stale etag writes a conflict copy next to the file`() = runTest {
        val repo = repo()
        val source = File(tmp, "src.pdf").apply { writeText("data") }
        server.enqueue(MockResponse().setResponseCode(412))
        server.enqueue(MockResponse().setResponseCode(200).setHeader("ETag", "\"theirs\"").setBody("diff"))
        server.enqueue(MockResponse().setResponseCode(201).setHeader("ETag", "\"c1\""))

        val result = repo.upload(1, "docs/Bericht.final.pdf", source, expectedEtag = "\"old\"")

        assertThat(result.conflict).isTrue()
        assertThat(result.path).isEqualTo("docs/Bericht.final (conflict 2026-12-07 2305).pdf")
        assertThat(result.etag).isEqualTo("\"c1\"")
        assertThat(server.takeRequest().getHeader("If-Match")).isEqualTo("\"old\"")
        assertThat(server.takeRequest().method).isEqualTo("GET")
        // The GET showed another file at the path: nothing is sent there, only the copy.
        val copy = server.takeRequest()
        assertThat(copy.path).contains("conflict")
        assertThat(copy.getHeader("If-None-Match")).isEqualTo("*")
        assertThat(copy.body.readUtf8()).isEqualTo("data")
        assertThat(server.requestCount).isEqualTo(3)
    }

    @Test
    fun `a second save from the same base etag follows our own first upload instead of conflicting`() = runTest {
        val repo = repo()
        val source = File(tmp, "s.txt").apply { writeText("v1") }
        server.enqueue(MockResponse().setResponseCode(204).setHeader("ETag", "\"n1\""))
        server.enqueue(MockResponse().setResponseCode(204).setHeader("ETag", "\"n2\""))
        server.enqueue(MockResponse().setResponseCode(204).setHeader("ETag", "\"n3\""))

        repo.upload(1, "s.txt", source, expectedEtag = "\"base\"")
        val second = repo.upload(1, "s.txt", source, expectedEtag = "\"base\"")
        repo.upload(1, "s.txt", source, expectedEtag = "\"n1\"")

        assertThat(second.conflict).isFalse()
        assertThat(List(3) { server.takeRequest().getHeader("If-Match") })
            .containsExactly("\"base\"", "\"n1\"", "\"n2\"").inOrder()
    }

    @Test
    fun `LOW-2 a save from the replaced etag follows our own upload after a restart`() = runTest {
        val source = File(tmp, "s.txt").apply { writeText("v1") }
        server.enqueue(MockResponse().setResponseCode(204).setHeader("ETag", "\"n1\""))
        server.enqueue(MockResponse().setResponseCode(204).setHeader("ETag", "\"n2\""))
        repo().upload(1, "s.txt", source, expectedEtag = "\"base\"")

        // A new repository is what the next process sees.
        val second = repo().upload(1, "s.txt", source, expectedEtag = "\"base\"")

        assertThat(second.conflict).isFalse()
        assertThat(List(2) { server.takeRequest().getHeader("If-Match") }).containsExactly("\"base\"", "\"n1\"").inOrder()
    }

    @Test
    fun `RV-M5 a resent upload the server already holds is no conflict`() = runTest {
        val repo = repo()
        val source = File(tmp, "s.txt").apply { writeText("same") }
        // The first send succeeded, but the process died before it noted the new ETag.
        server.enqueue(MockResponse().setResponseCode(412))
        server.enqueue(MockResponse().setResponseCode(200).setHeader("ETag", "\"n1\"").setBody("same"))

        val result = repo.upload(1, "s.txt", source, expectedEtag = "\"base\"")

        assertThat(result.conflict).isFalse()
        assertThat(result.path).isEqualTo("s.txt")
        assertThat(result.etag).isEqualTo("\"n1\"")
        assertThat(server.requestCount).isEqualTo(2)

        // A second save queued from the same base follows the upload the server held.
        server.enqueue(MockResponse().setResponseCode(204).setHeader("ETag", "\"n2\""))
        assertThat(repo.upload(1, "s.txt", source, expectedEtag = "\"base\"").conflict).isFalse()
        server.takeRequest(); server.takeRequest()
        assertThat(server.takeRequest().getHeader("If-Match")).isEqualTo("\"n1\"")
    }

    @Test
    fun `RV-C3 a closed save the process never recorded is recovered at the next start`() = runTest {
        val first = repo()
        // Never closed: the writer may not be done, so it is not a save.
        first.newSaveFile(1, "docs/h.txt", null).writeText("half")
        val closed = first.newSaveFile(1, "docs/a.txt", "\"e0\"").apply { writeText("edit") }
        first.armSave(closed)
        // Still this process's: not an orphan.
        assertThat(first.recoverSaves(setOf(1))).isEmpty()

        // The process died before the close callback recorded the save.
        val recovered = repo().recoverSaves(setOf(1))

        assertThat(recovered.map { it.path to it.baseEtag }).containsExactly("docs/a.txt" to "\"e0\"")
        val local = dao.getLocal(1, "docs/a.txt")!!
        assertThat(local.dirty).isTrue()
        assertThat(File(local.localPath).readText()).isEqualTo("edit")
        assertThat(recovered.single().file.path).isEqualTo(local.localPath)

        // Recorded, but the process died before the upload was queued: handed back for the queue.
        val third = repo()
        val saved = third.newSaveFile(1, "b.txt", null).apply { writeText("x") }
        third.armSave(saved)
        third.recordPendingUpload(1, "b.txt", null, saved)
        assertThat(repo().recoverSaves(setOf(1)).map { it.path }).containsExactly("b.txt")

        val fourth = repo()
        val queued = fourth.newSaveFile(1, "c.txt", null).apply { writeText("y") }
        fourth.armSave(queued)
        fourth.recordPendingUpload(1, "c.txt", null, queued)
        fourth.saveQueued(queued)
        assertThat(repo().recoverSaves(setOf(1))).isEmpty()
    }

    @Test
    fun `RV8-M1 a closed save this process could not queue is recovered without a restart`() = runTest {
        val repo = repo()
        val saved = repo.newSaveFile(1, "docs/a.txt", "\"e0\"").apply { writeText("edit") }
        repo.armSave(saved)
        mockkObject(FileUploadWorker)
        try {
            every { FileUploadWorker.enqueue(any(), any(), any(), any(), any(), any()) } throws IllegalStateException("no WorkManager")
            repo.queueSave(mockk(), 1, "docs/a.txt", "\"e0\"", saved)
        } finally {
            unmockkObject(FileUploadWorker)
        }

        val recovered = repo.recoverSaves(setOf(1))

        assertThat(recovered.map { it.path to it.file.path }).containsExactly("docs/a.txt" to saved.path)
        assertThat(File(dao.getLocal(1, "docs/a.txt")!!.localPath).readText()).isEqualTo("edit")
    }

    @Test
    fun `RV9-L2 an unrecorded save stays as a conflict copy when a newer save holds the path`() = runTest {
        val repo = repo()
        // The first save closed, but recording it failed: released without a row.
        val first = repo.newSaveFile(1, "docs/a.txt", "\"e0\"").apply { writeText("first edit") }
        repo.armSave(first)
        repo.releaseSave(first)
        // The reopened file did not show the first edit; the second save is recorded on top of the old content.
        val second = repo.newSaveFile(1, "docs/a.txt", "\"e0\"").apply { writeText("second edit") }
        second.setLastModified(first.lastModified() + 1000)
        repo.armSave(second)
        repo.recordPendingUpload(1, "docs/a.txt", "\"e0\"", second)
        repo.saveQueued(second)

        val recovered = repo.recoverSaves(setOf(1))

        val copy = recovered.single()
        assertThat(copy.path).isNotEqualTo("docs/a.txt")
        assertThat(copy.path).startsWith("docs/")
        assertThat(File(dao.getLocal(1, copy.path)!!.localPath).readText()).isEqualTo("first edit")
        assertThat(File(dao.getLocal(1, "docs/a.txt")!!.localPath).readText()).isEqualTo("second edit")
    }

    @Test
    fun `RV9-L2 an unrecorded save equal to the newer save is dropped`() = runTest {
        val repo = repo()
        val first = repo.newSaveFile(1, "docs/a.txt", "\"e0\"").apply { writeText("same") }
        repo.armSave(first)
        repo.releaseSave(first)
        val second = repo.newSaveFile(1, "docs/a.txt", "\"e0\"").apply { writeText("same") }
        second.setLastModified(first.lastModified() + 1000)
        repo.armSave(second)
        repo.recordPendingUpload(1, "docs/a.txt", "\"e0\"", second)
        repo.saveQueued(second)

        assertThat(repo.recoverSaves(setOf(1))).isEmpty()
        assertThat(first.exists()).isFalse()
    }

    @Test
    fun `RV5-L2 an unfinished save whose future time cannot be reset waits the quiet period, not for the clock`() = runTest {
        val unfinished = repo().newSaveFile(1, "docs/a.txt", "\"e0\"").apply { writeText("edit") }
        unfinished.setLastModified(clock.millis() + 3L * 24 * 3600_000)
        val repo = repo(setModified = { _, _ -> false })
        // First sight starts the quiet period: the writer may still hold the file.
        assertThat(repo.recoverSaves(setOf(1))).isEmpty()

        clock.advance(10 * 60_000L + 1)

        assertThat(repo.recoverSaves(setOf(1)).map { it.file.path }).containsExactly(unfinished.path)
    }

    /** A save recorded from the old server's ETag, kept dirty across a files URL change. */
    private suspend fun FileRepository.editKeptAcrossUrlChange(): File {
        val saved = newSaveFile(1, "docs/a.txt", "\"old\"").apply { writeText("edit") }
        armSave(saved)
        recordPendingUpload(1, "docs/a.txt", "\"old\"", saved)
        saveQueued(saved)
        forgetServer(1)
        return saved
    }

    @Test
    fun `RV10-03 a new URL of the same server takes the edit at its path with the old ETag`() = runTest {
        val repo = repo()
        val saved = repo.editKeptAcrossUrlChange()
        server.enqueue(MockResponse().setResponseCode(204).setHeader("ETag", "\"n1\""))

        val result = repo.upload(1, "docs/a.txt", saved, expectedEtag = "\"old\"")

        assertThat(server.takeRequest().getHeader("If-Match")).isEqualTo("\"old\"")
        assertThat(result.conflict).isFalse()
        assertThat(result.path).isEqualTo("docs/a.txt")
    }

    @Test
    fun `RV6-L1 a new server without the file gets the edit at its path, created only`() = runTest {
        val repo = repo()
        val saved = repo.editKeptAcrossUrlChange()
        server.enqueue(MockResponse().setResponseCode(412))
        server.enqueue(MockResponse().setResponseCode(404))
        server.enqueue(MockResponse().setResponseCode(201).setHeader("ETag", "\"n1\""))

        val result = repo.upload(1, "docs/a.txt", saved, expectedEtag = "\"old\"")

        assertThat(server.takeRequest().getHeader("If-Match")).isEqualTo("\"old\"")
        assertThat(server.takeRequest().method).isEqualTo("GET")
        val create = server.takeRequest()
        assertThat(create.path).endsWith("/docs/a.txt")
        assertThat(create.getHeader("If-None-Match")).isEqualTo("*")
        assertThat(result.conflict).isFalse()
        assertThat(result.path).isEqualTo("docs/a.txt")
    }

    @Test
    fun `RV6-L1 a different file at the path on the new server stays, the edit goes to a conflict copy`() = runTest {
        val repo = repo()
        val saved = repo.editKeptAcrossUrlChange()
        server.enqueue(MockResponse().setResponseCode(412))
        server.enqueue(MockResponse().setResponseCode(200).setHeader("ETag", "\"s1\"").setBody("other"))
        server.enqueue(MockResponse().setResponseCode(201).setHeader("ETag", "\"c1\""))

        val result = repo.upload(1, "docs/a.txt", saved, expectedEtag = "\"old\"")

        repeat(2) { server.takeRequest() }
        val copy = server.takeRequest()
        assertThat(copy.path).doesNotContain("/docs/a.txt")
        assertThat(copy.getHeader("If-None-Match")).isEqualTo("*")
        assertThat(server.requestCount).isEqualTo(3)
        assertThat(result.conflict).isTrue()
        assertThat(result.path).isNotEqualTo("docs/a.txt")
    }

    @Test
    fun `RV2-C3 a save the writer never closed comes back as a conflict copy, never over the file`() = runTest {
        val dead = repo()
        val quiet = clock.millis() - 11 * 60_000
        dead.newSaveFile(1, "docs/a.txt", "\"e0\"").apply { writeText("unfinished"); setLastModified(quiet) }
        // Written moments ago: the writer may still be at it, so it waits for a later start.
        dead.newSaveFile(1, "docs/b.txt", null).apply { writeText("busy"); setLastModified(clock.millis()) }
        // Opened, nothing written: nothing to keep.
        val empty = dead.newSaveFile(1, "docs/c.txt", null).apply { createNewFile(); setLastModified(quiet) }
        // Opened moments ago, nothing written yet: the writer may still fill it.
        val opened = dead.newSaveFile(1, "docs/d.txt", null).apply { createNewFile(); setLastModified(clock.millis()) }

        val recovered = repo().recoverSaves(setOf(1))

        assertThat(recovered.map { it.path to it.baseEtag }).containsExactly("docs/a (conflict 2026-12-07 2305).txt" to null)
        assertThat(dao.getLocal(1, "docs/a.txt")).isNull()
        val copy = dao.getLocal(1, "docs/a (conflict 2026-12-07 2305).txt")!!
        assertThat(copy.dirty).isTrue()
        assertThat(File(copy.localPath).readText()).isEqualTo("unfinished")
        assertThat(empty.exists()).isFalse()
        assertThat(opened.exists()).isTrue()
        assertThat(dao.getLocal(1, "docs/b.txt")).isNull()
    }

    @Test
    fun `RV2-C3 a recorded save comes back where its row is, never as a second row on the same file`() = runTest {
        val dead = repo()
        val quiet = clock.millis() - 11 * 60_000
        // Recorded, but its open note was never armed.
        val unarmed = dead.newSaveFile(1, "docs/a.txt", "\"e0\"").apply { writeText("edit"); setLastModified(quiet) }
        dead.recordPendingUpload(1, "docs/a.txt", "\"e0\"", unarmed)
        // Truncated to nothing is an edit too.
        val emptied = dead.newSaveFile(1, "e.txt", "\"e1\"").apply { createNewFile(); setLastModified(quiet) }
        dead.recordPendingUpload(1, "e.txt", "\"e1\"", emptied)
        // Recorded, then moved before its note went.
        val moved = dead.newSaveFile(1, "b.txt", null).apply { writeText("m") }
        dead.armSave(moved)
        dead.recordPendingUpload(1, "b.txt", null, moved)
        dao.moveLocalSubtree(1, "b.txt", "c.txt")
        // Queued with its open note never armed: nothing left to recover.
        val queued = dead.newSaveFile(1, "q.txt", null).apply { writeText("q"); setLastModified(quiet) }
        dead.recordPendingUpload(1, "q.txt", null, queued)
        dead.saveQueued(queued)

        val recovered = repo().recoverSaves(setOf(1))

        assertThat(recovered.map { it.path to it.baseEtag }).containsExactly("docs/a.txt" to "\"e0\"", "e.txt" to "\"e1\"", "c.txt" to null)
        assertThat(dao.getLocals(1).map { it.path }).containsExactly("docs/a.txt", "e.txt", "c.txt", "q.txt")
        assertThat(emptied.exists()).isTrue()
        assertThat(repo().recoverSaves(setOf(1))).isEmpty()
    }

    @Test
    fun `RV3-L1 an unfinished save that equals the local copy is dropped, a shortened one stays a conflict copy`() = runTest {
        val quiet = clock.millis() - 11 * 60_000
        fun cached(name: String, text: String) = File(tmp, "cache/1/$name").apply { parentFile!!.mkdirs(); writeText(text) }
        dao.upsertLocal(FileLocalEntity(accountId = 1, path = "docs/a.txt", etag = "\"e0\"", localPath = cached("a", "server text").path, size = 11))
        dao.upsertLocal(FileLocalEntity(accountId = 1, path = "docs/c.txt", etag = "\"e1\"", localPath = cached("c", "abcdef").path, size = 6))
        val dead = repo()
        // Opened "rw" and copied, then the process died before the editor changed anything.
        val same = dead.newSaveFile(1, "docs/a.txt", "\"e0\"").apply { writeText("server text"); setLastModified(quiet) }
        // A shorter text may be an edit that removed the end: kept.
        dead.newSaveFile(1, "docs/c.txt", "\"e1\"").apply { writeText("abc"); setLastModified(quiet) }

        val recovered = repo().recoverSaves(setOf(1))

        assertThat(recovered.map { it.path }).containsExactly("docs/c (conflict 2026-12-07 2305).txt")
        assertThat(same.exists()).isFalse()
        assertThat(File(tmp, "uploads/1").list()!!.filter { it.startsWith(same.name) }).isEmpty()
        assertThat(dao.getLocal(1, "docs/a.txt")!!.dirty).isFalse()
    }

    @Test
    fun `RV3-L2 a save dated in the future after the clock went back waits one quiet period from now`() = runTest {
        val dead = repo()
        dead.newSaveFile(1, "docs/f.txt", null).apply { writeText("f"); setLastModified(clock.millis() + 3_600_000) }

        assertThat(repo().recoverSaves(setOf(1))).isEmpty()
        clock.advance(11 * 60_000)

        assertThat(repo().recoverSaves(setOf(1)).map { it.path }).containsExactly("docs/f (conflict 2026-12-07 2316).txt")
    }

    @Test
    fun `RV-C3 recovery never replaces a newer save that lands while it runs`() = runTest {
        val dead = repo()
        val orphan = dead.newSaveFile(1, "a.txt", null).apply { writeText("old"); setLastModified(1_000_000) }
        dead.armSave(orphan)
        val live = repo()
        val fresh = live.newSaveFile(1, "a.txt", null).apply { writeText("new"); setLastModified(2_000_000) }
        val scope = this
        var save: kotlinx.coroutines.Deferred<*>? = null
        dao.afterGetLocal = {
            dao.afterGetLocal = null
            save = scope.async { live.armSave(fresh); live.recordPendingUpload(1, "a.txt", null, fresh) }
            kotlinx.coroutines.yield()
        }

        live.recoverSaves(setOf(1))
        save!!.await()

        assertThat(dao.getLocal(1, "a.txt")!!.localPath).isEqualTo(fresh.path)
        assertThat(fresh.readText()).isEqualTo("new")
    }

    @Test
    fun `RV-C1 a save from before someone else's change conflicts instead of overwriting it`() = runTest {
        val repo = repo()
        val source = File(tmp, "s.txt").apply { writeText("v") }
        server.enqueue(MockResponse().setResponseCode(204).setHeader("ETag", "\"n1\""))
        server.enqueue(MockResponse().setResponseCode(204).setHeader("ETag", "\"n3\""))
        server.enqueue(MockResponse().setResponseCode(412))
        server.enqueue(MockResponse().setResponseCode(200).setHeader("ETag", "\"n3\"").setBody("w"))
        server.enqueue(MockResponse().setResponseCode(201).setHeader("ETag", "\"c\""))
        repo.upload(1, "s.txt", source, expectedEtag = "\"base\"")
        // Someone else saved n2 on the server; the user opened that and saved it.
        repo.upload(1, "s.txt", source, expectedEtag = "\"n2\"")

        val stale = repo.upload(1, "s.txt", source, expectedEtag = "\"base\"")

        assertThat(stale.conflict).isTrue()
        assertThat(List(3) { server.takeRequest().getHeader("If-Match") }).containsExactly("\"base\"", "\"n2\"", "\"base\"").inOrder()
    }

    @Test
    fun `range read returns bytes on 206 and keeps the whole file when the server ignores Range`() = runTest {
        val repo = repo()
        server.enqueue(MockResponse().setResponseCode(206).setHeader("Content-Range", "bytes 2-3/10").setBody("cd"))
        server.enqueue(MockResponse().setResponseCode(200).setBody("abcdefghij"))

        val partial = repo.readRange(1, "f.bin", 2L..3L, "\"e\"")
        val full = repo.readRange(1, "f.bin", 4L..5L, "\"e\"")

        assertThat((partial as RangeRead.Bytes).bytes.decodeToString()).isEqualTo("cd")
        val file = (full as RangeRead.Full).file
        assertThat(file.readText()).isEqualTo("abcdefghij")
        assertThat(dao.getLocal(1, "f.bin")!!.etag).isEqualTo("\"e\"")
        val first = server.takeRequest()
        assertThat(first.getHeader("Range")).isEqualTo("bytes=2-3")
        assertThat(first.getHeader("If-Match")).isEqualTo("\"e\"")
    }

    @Test
    fun `adopting an upload makes it the cached copy, or drops a stale copy when the etag is unknown`() = runTest {
        val repo = repo()
        val uploaded = File(tmp, "u1").apply { writeText("new") }
        val copy = repo.adoptUpload(1, "a.txt", "\"n\"", uploaded)
        assertThat(copy!!.readText()).isEqualTo("new")
        assertThat(uploaded.exists()).isFalse()
        assertThat(repo.cachedFile(1, "a.txt", "\"n\"")).isEqualTo(copy)

        val again = File(tmp, "u2").apply { writeText("newer") }
        assertThat(repo.adoptUpload(1, "a.txt", null, again)).isNull()
        assertThat(dao.getLocal(1, "a.txt")).isNull()
        assertThat(copy.exists()).isFalse()
        assertThat(again.exists()).isFalse()
    }

    @Test
    fun `an older upload finishing late does not replace a newer pending save`() = runTest {
        val repo = repo()
        val first = File(tmp, "first").apply { writeText("v1") }
        val second = File(tmp, "second").apply { writeText("v2") }
        repo.recordPendingUpload(1, "a.txt", "\"base\"", first)
        repo.recordPendingUpload(1, "a.txt", "\"base\"", second)
        assertThat(first.exists()).isFalse()

        // The first upload's file is gone; a late adopt of any other file must keep the newer save.
        val late = File(tmp, "late").apply { writeText("v1") }
        assertThat(repo.adoptUpload(1, "a.txt", "\"n1\"", late)).isNull()

        val local = dao.getLocal(1, "a.txt")!!
        assertThat(local.dirty).isTrue()
        assertThat(local.localPath).isEqualTo(second.path)
        assertThat(repo.cachedFile(1, "a.txt", "\"whatever\"")!!.readText()).isEqualTo("v2")
        assertThat(late.exists()).isFalse()
    }

    @Test
    fun `R2 a save while a download records its copy keeps the unsent edit`() = runTest {
        val repo = repo()
        repo.recordLocal(1, "a.txt", "\"o\"", File(tmp, "old").apply { writeText("old") })
        val paused = CompletableDeferred<Unit>()
        val gate = CompletableDeferred<Unit>()
        // The download reads the clean row, then the save runs before it writes.
        dao.afterGetLocal = { paused.complete(Unit); gate.await() }
        val downloaded = File(tmp, "downloaded").apply { writeText("server") }
        val download = async { repo.recordLocal(1, "a.txt", "\"s\"", downloaded, download = true) }
        paused.await()
        dao.afterGetLocal = null

        val edit = File(tmp, "edit").apply { writeText("mine") }
        val save = async { repo.recordPendingUpload(1, "a.txt", "\"s\"", edit) }
        gate.complete(Unit)
        download.await()
        save.await()

        val local = dao.getLocal(1, "a.txt")!!
        assertThat(local.dirty).isTrue()
        assertThat(File(local.localPath).readText()).isEqualTo("mine")
    }

    @Test
    fun `a conflict upload clears the pending record of the original path`() = runTest {
        val repo = repo()
        val pending = File(tmp, "pending").apply { writeText("mine") }
        repo.recordPendingUpload(1, "a.txt", "\"base\"", pending)

        val copy = repo.adoptUpload(1, "a (conflict).txt", "\"c\"", pending, originalPath = "a.txt")

        assertThat(dao.getLocal(1, "a.txt")).isNull()
        assertThat(copy!!.readText()).isEqualTo("mine")
        assertThat(dao.getLocal(1, "a (conflict).txt")!!.dirty).isFalse()
    }

    @Test
    fun `upload above the threshold on Nextcloud uses chunks below the uploads folder`() = runTest {
        val repo = repo(basePath = "/remote.php/dav/files/alice/", chunkThreshold = 10)
        val source = File(tmp, "big.bin").apply { writeBytes(ByteArray(25) { it.toByte() }) }
        server.enqueue(MockResponse().setResponseCode(404)) // precondition: new file
        server.enqueue(MockResponse().setResponseCode(201)) // MKCOL
        repeat(3) { server.enqueue(MockResponse().setResponseCode(201)) }
        server.enqueue(MockResponse().setResponseCode(404)) // precondition again
        server.enqueue(MockResponse().setResponseCode(201).setHeader("ETag", "\"big\""))

        val result = repo.upload(1, "big.bin", source, expectedEtag = null)

        assertThat(result.etag).isEqualTo("\"big\"")
        val requests = List(7) { server.takeRequest() }
        assertThat(requests.map { it.method }).containsExactly("PROPFIND", "MKCOL", "PUT", "PUT", "PUT", "PROPFIND", "MOVE").inOrder()
        assertThat(requests[1].path).startsWith("/remote.php/dav/uploads/alice/davy-")
        assertThat(requests[6].getHeader("Destination")).endsWith("/remote.php/dav/files/alice/big.bin")
        // A file created there after the check stays: the server refuses the assembly.
        assertThat(requests[6].getHeader("Overwrite")).isEqualTo("F")
    }

    @Test
    fun `RV12-C1 an update up to ten times the chunk threshold goes as one PUT the server checks`() = runTest {
        val repo = repo(basePath = "/remote.php/dav/files/alice/", chunkThreshold = 10)
        val source = File(tmp, "mid.bin").apply { writeBytes(ByteArray(100) { it.toByte() }) }
        server.enqueue(MockResponse().setResponseCode(204).setHeader("ETag", "\"n1\""))

        val result = repo.upload(1, "mid.bin", source, expectedEtag = "\"e1\"")

        assertThat(result.etag).isEqualTo("\"n1\"")
        val put = server.takeRequest()
        assertThat(put.method).isEqualTo("PUT")
        assertThat(put.path).isEqualTo("/remote.php/dav/files/alice/mid.bin")
        assertThat(put.getHeader("If-Match")).isEqualTo("\"e1\"")
        assertThat(server.requestCount).isEqualTo(1)
    }

    @Test
    fun `RV12-C1 a larger update still goes in chunks and replaces the checked file`() = runTest {
        val repo = repo(basePath = "/remote.php/dav/files/alice/", chunkThreshold = 10)
        val source = File(tmp, "huge.bin").apply { writeBytes(ByteArray(101) { it.toByte() }) }
        val current = multistatus(file("/remote.php/dav/files/alice/huge.bin", "\"e1\"", size = 101))
        server.enqueue(current) // precondition
        server.enqueue(MockResponse().setResponseCode(201)) // MKCOL
        repeat(11) { server.enqueue(MockResponse().setResponseCode(201)) }
        server.enqueue(multistatus(file("/remote.php/dav/files/alice/huge.bin", "\"e1\"", size = 101)))
        server.enqueue(MockResponse().setResponseCode(204).setHeader("ETag", "\"n1\""))

        repo.upload(1, "huge.bin", source, expectedEtag = "\"e1\"")

        val requests = List(15) { server.takeRequest() }
        assertThat(requests.count { it.method == "PUT" }).isEqualTo(11)
        assertThat(requests.last().method).isEqualTo("MOVE")
        assertThat(requests.last().getHeader("Overwrite")).isEqualTo("T")
    }

    @Test
    fun `rename moves local copies and pins with the folder`() = runTest {
        val repo = repo()
        dao.upsertEntries(listOf(FileEntryEntity(accountId = 1, path = "docs", parentPath = "", name = "docs", isDir = true)))
        dao.upsertLocal(FileLocalEntity(accountId = 1, path = "docs/a.txt", etag = "\"a\"", localPath = "x", size = 1))
        dao.upsertLocal(FileLocalEntity(accountId = 1, path = "docs2/keep.txt", localPath = "y", size = 1))
        dao.upsertPin(FilePinEntity(accountId = 1, path = "docs", isDir = true))
        server.enqueue(MockResponse().setResponseCode(201))

        val newPath = repo.rename(1, "docs", "papers")

        assertThat(newPath).isEqualTo("papers")
        val move = server.takeRequest()
        assertThat(move.method).isEqualTo("MOVE")
        assertThat(move.path).isEqualTo("/dav/docs/")
        assertThat(move.getHeader("Destination")).isEqualTo(server.url("/dav/papers/").toString())
        assertThat(move.getHeader("Overwrite")).isEqualTo("F")
        assertThat(dao.getLocal(1, "papers/a.txt")!!.etag).isEqualTo("\"a\"")
        assertThat(dao.getLocal(1, "docs2/keep.txt")).isNotNull()
        assertThat(dao.getPins(1).map { it.path }).containsExactly("papers")
        assertThat(dao.getEntry(1, "docs")).isNull()
    }

    @Test
    fun `rename and move wait for unsent edits below the source or at the destination`() = runTest {
        val repo = repo()
        val edit = File(tmp, "edit").apply { writeText("e") }
        dao.upsertLocal(FileLocalEntity(accountId = 1, path = "docs/sub/a.txt", etag = "\"a\"", localPath = edit.path, size = 1, dirty = true))
        dao.upsertLocal(FileLocalEntity(accountId = 1, path = "new.txt", localPath = edit.path + "2", size = 1, dirty = true))
        route(emptyMap())

        assertThrows<UploadPendingException> { repo.rename(1, "docs", "papers") }
        assertThrows<UploadPendingException> { repo.move(1, "docs/sub/a.txt", "") }
        assertThrows<UploadPendingException> { repo.copy(1, "other/new.txt", "") }

        assertThat(server.requestCount).isEqualTo(0)
        assertThat(dao.getLocal(1, "docs/sub/a.txt")!!.dirty).isTrue()
        assertThat(dao.getLocal(1, "new.txt")!!.dirty).isTrue()
        assertThat(edit.exists()).isTrue()
    }

    @Test
    fun `W1 a save while the server is unreachable starts from the cache and never throws`() = runTest {
        val repo = repo()
        dao.upsertEntries(listOf(FileEntryEntity(accountId = 1, path = "a.txt", parentPath = "", name = "a.txt", isDir = false, etag = "\"a\"")))
        repeat(4) { server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AT_START)) }

        assertThat(repo.entryForWrite(1, "a.txt")?.etag).isEqualTo("\"a\"")
        // Not cached: no second request, the save starts as a new file.
        assertThat(repo.entryForWrite(1, "new.txt")).isNull()
    }

    @Test
    fun `R1 an unsent edit with no upload waiting moves with its folder`() = runTest {
        val repo = repo(uploadWaiting = { _, _ -> false })
        val edit = File(tmp, "edit").apply { writeText("e") }
        dao.upsertEntries(listOf(FileEntryEntity(accountId = 1, path = "docs", parentPath = "", name = "docs", isDir = true)))
        dao.upsertLocal(FileLocalEntity(accountId = 1, path = "docs/sub/a.txt", etag = "\"a\"", localPath = edit.path, size = 1, dirty = true))
        server.enqueue(MockResponse().setResponseCode(201))

        assertThat(repo.rename(1, "docs", "papers")).isEqualTo("papers")

        val moved = dao.getLocal(1, "papers/sub/a.txt")!!
        assertThat(moved.dirty).isTrue()
        assertThat(moved.localPath).isEqualTo(edit.path)
        assertThat(edit.exists()).isTrue()
        // A job queued for the old path just after the move finds no edit of its own there.
        assertThat(repo.isPendingUpload(1, "docs/sub/a.txt", edit)).isFalse()
        assertThat(repo.isPendingUpload(1, "papers/sub/a.txt", edit)).isTrue()
    }

    @Test
    fun `LOW-9 a save that lands at the destination while the move runs is kept`() = runTest {
        val repo = repo()
        val moveStarted = CompletableDeferred<Unit>()
        val release = CountDownLatch(1)
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                if (request.method == "MOVE") {
                    moveStarted.complete(Unit)
                    release.await(5, TimeUnit.SECONDS)
                }
                return MockResponse().setResponseCode(201)
            }
        }
        val move = async { repo.move(1, "a.txt", "docs") }
        moveStarted.await()

        val edit = File(tmp, "edit").apply { writeText("mine") }
        val save = async { repo.recordPendingUpload(1, "docs/a.txt", null, edit) }
        // Room for the save to run while the MOVE is still open.
        withContext(Dispatchers.IO) { Thread.sleep(300) }
        release.countDown()
        move.await()
        save.await()

        val local = dao.getLocal(1, "docs/a.txt")
        assertThat(local?.dirty).isTrue()
        assertThat(local?.localPath).isEqualTo(edit.path)
        assertThat(edit.readText()).isEqualTo("mine")
    }

    @Test
    fun `RV-U1 a move whose answer timed out counts when the server shows it done`() = runTest {
        val repo = repo(client = WebDavFileClient(OkHttpClient(), transferTimeoutSeconds = 1))
        repo.recordLocal(1, "a.txt", "\"e\"", File(tmp, "cached").apply { writeText("old") })
        server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))
        server.enqueue(MockResponse().setResponseCode(404))
        server.enqueue(multistatus(file("/dav/docs/a.txt", "\"e\"")))

        assertThat(repo.move(1, "a.txt", "docs")).isEqualTo("docs/a.txt")
        assertThat(dao.getLocal(1, "docs/a.txt")).isNotNull()

        // The source is still there: the timeout stays an error.
        server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))
        server.enqueue(multistatus(file("/dav/b.txt", "\"b\"")))
        assertThrows<java.io.IOException> { repo.move(1, "b.txt", "docs") }

        // A copy's destination may be an older file or half a folder: a lost answer stays an error.
        server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))
        server.enqueue(multistatus(file("/dav/docs/b.txt", "\"other\"")))
        assertThrows<java.io.IOException> { repo.copy(1, "b.txt", "docs") }
    }

    @Test
    fun `RV-M1 a download that lands at the destination during the local move does not break the move`() = runTest {
        val repo = repo()
        server.enqueue(MockResponse().setResponseCode(201))
        repo.recordLocal(1, "a.txt", "\"e\"", File(tmp, "cached").apply { writeText("old") })
        val scope = this
        var download: kotlinx.coroutines.Deferred<*>? = null
        dao.beforeMoveLocal = {
            dao.beforeMoveLocal = null
            download = scope.async { repo.recordLocal(1, "docs/a.txt", "\"e\"", File(tmp, "fetched").apply { writeText("server") }, download = true) }
            kotlinx.coroutines.yield()
        }

        assertThat(repo.move(1, "a.txt", "docs")).isEqualTo("docs/a.txt")
        download!!.await()

        assertThat(dao.getLocal(1, "a.txt")).isNull()
        assertThat(File(dao.getLocal(1, "docs/a.txt")!!.localPath).readText()).isEqualTo("server")
    }

    @Test
    fun `RV-C2 a save outside the move destination does not wait for the move`() = runTest {
        val repo = repo()
        val moveStarted = CompletableDeferred<Unit>()
        val release = CountDownLatch(1)
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                if (request.method == "MOVE") {
                    moveStarted.complete(Unit)
                    release.await(5, TimeUnit.SECONDS)
                }
                return MockResponse().setResponseCode(201)
            }
        }
        val move = async { repo.move(1, "a.txt", "docs") }
        moveStarted.await()

        val edit = File(tmp, "edit").apply { writeText("mine") }
        val recorded = withContext(Dispatchers.IO) {
            withTimeoutOrNull(2_000) { repo.recordPendingUpload(1, "notes/b.txt", null, edit) }
        }
        release.countDown()
        move.await()

        assertThat(recorded?.dirty).isTrue()
    }

    @Test
    fun `move onto an existing name fails with a name clash`() = runTest {
        val repo = repo()
        server.enqueue(MockResponse().setResponseCode(412))

        val e = assertThrows<NameClashException> { repo.move(1, "a.txt", "docs") }
        assertThat(e.name).isEqualTo("a.txt")
    }

    @Test
    fun `delete removes entries, local files and pins, and treats 404 as done`() = runTest {
        val repo = repo()
        val local = File(tmp, "copy").apply { writeText("x") }
        dao.upsertEntries(listOf(FileEntryEntity(accountId = 1, path = "docs/a.txt", parentPath = "docs", name = "a.txt", isDir = false)))
        dao.upsertLocal(FileLocalEntity(accountId = 1, path = "docs/a.txt", localPath = local.path, size = 1))
        dao.upsertPin(FilePinEntity(accountId = 1, path = "docs/a.txt", isDir = false))
        server.enqueue(MockResponse().setResponseCode(404))

        repo.delete(1, "docs/a.txt")

        assertThat(dao.getEntry(1, "docs/a.txt")).isNull()
        assertThat(dao.getLocal(1, "docs/a.txt")).isNull()
        assertThat(dao.getPins(1)).isEmpty()
        assertThat(local.exists()).isFalse()
    }

    @Test
    fun `eviction deletes the least recently used unpinned copies down to the limit`() = runTest {
        val repo = repo()
        val files = (1..3).map { i ->
            File(tmp, "c$i").apply { writeText("x") }.also {
                dao.upsertLocal(FileLocalEntity(accountId = 1, path = "f$i", localPath = it.path, size = 400, lastAccess = i.toLong()))
            }
        }
        val pinned = File(tmp, "p").apply { writeText("x") }
        dao.upsertLocal(FileLocalEntity(accountId = 1, path = "pinned", localPath = pinned.path, size = 5000, pinned = true, lastAccess = 0))

        val evicted = repo.evict(limitBytes = 1000)

        assertThat(evicted).isEqualTo(1)
        assertThat(files.map { it.exists() }).containsExactly(false, true, true).inOrder()
        assertThat(pinned.exists()).isTrue()
        assertThat(dao.getLocal(1, "f1")).isNull()
    }

    @Test
    fun `download stores the copy under the PROPFIND etag and revalidates at most once per minute`() = runTest {
        val repo = repo()
        server.enqueue(multistatus(file("/dav/a.txt", "\"e1\"")))
        server.enqueue(MockResponse().setBody("abcd").setHeader("ETag", "\"e1-gzip\""))

        val copy = repo.download(1, "a.txt")

        assertThat(copy.readText()).isEqualTo("abcd")
        assertThat(dao.getLocal(1, "a.txt")!!.etag).isEqualTo("\"e1\"")
        assertThat(repo.cachedFile(1, "a.txt", "\"e1\"")).isEqualTo(copy)
        assertThat(repo.cachedFile(1, "a.txt", "\"e2\"")).isNull()
        server.takeRequest()
        assertThat(server.takeRequest().getHeader("If-Match")).isEqualTo("\"e1\"")

        // Within 60 s no second PROPFIND.
        assertThat(repo.revalidate(1, "a.txt")!!.etag).isEqualTo("\"e1\"")
        assertThat(server.requestCount).isEqualTo(2)
    }

    @Test
    fun `a download that finishes after a save keeps the unsent edit`() = runTest {
        val repo = repo()
        val edit = File(tmp, "uploads/1/edit").apply { parentFile!!.mkdirs(); writeText("mine") }
        repo.recordPendingUpload(1, "a.txt", "\"e1\"", edit)
        route(mapOf(
            "PROPFIND /dav/a.txt" to multistatus(file("/dav/a.txt", "\"e1\"")),
            "GET /dav/a.txt" to MockResponse().setBody("server")
        ))

        val copy = repo.download(1, "a.txt")
        val range = repo.readRange(1, "a.txt", 0L..3L, "\"e1\"")

        val local = dao.getLocal(1, "a.txt")!!
        assertThat(local.dirty).isTrue()
        assertThat(local.localPath).isEqualTo(edit.path)
        assertThat(edit.readText()).isEqualTo("mine")
        assertThat(copy).isEqualTo(edit)
        assertThat((range as RangeRead.Full).file).isEqualTo(edit)
        // The downloaded bytes left no orphan behind.
        assertThat(File(tmp, "cache/1").listFiles().orEmpty().toList()).isEmpty()
    }

    private fun route(routes: Map<String, MockResponse>) {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest) =
                routes["${request.method} ${request.path}"] ?: MockResponse().setResponseCode(404)
        }
    }

    @Test
    fun `pinned folder sync downloads new files, keeps matching copies and drops files removed on the server`() = runTest {
        val repo = repo()
        val pins = File(tmp, "pins/1").apply { mkdirs() }
        dao.upsertPin(FilePinEntity(accountId = 1, path = "docs", isDir = true))
        val keep = File(pins, "keep").apply { writeText("k") }
        dao.upsertLocal(FileLocalEntity(accountId = 1, path = "docs/keep.txt", etag = "\"k\"", localPath = keep.path, size = 1, pinned = true))
        val gone = File(pins, "gone").apply { writeText("g") }
        dao.upsertLocal(FileLocalEntity(accountId = 1, path = "docs/gone.txt", etag = "\"g\"", localPath = gone.path, size = 1, pinned = true))
        val edit = File(tmp, "uploads-edit").apply { writeText("e") }
        dao.upsertLocal(FileLocalEntity(accountId = 1, path = "docs/edit.txt", etag = "\"old\"", localPath = edit.path, size = 1, pinned = true, dirty = true))
        route(mapOf(
            "PROPFIND /dav/docs/" to multistatus(dir("/dav/docs/"), file("/dav/docs/keep.txt", "\"k\""), file("/dav/docs/new.txt", "\"n\""), dir("/dav/docs/sub/")),
            "GET /dav/docs/new.txt" to MockResponse().setBody("new!"),
            "PROPFIND /dav/docs/sub/" to multistatus(dir("/dav/docs/sub/"), file("/dav/docs/sub/deep.txt", "\"d\"", 5)),
            "GET /dav/docs/sub/deep.txt" to MockResponse().setBody("deep!")
        ))

        val result = repo.syncPins(1)

        assertThat(result.downloaded).isEqualTo(2)
        assertThat(result.removed).isEqualTo(1)
        assertThat(result.dirty.map { it.path }).containsExactly("docs/edit.txt")
        val new = dao.getLocal(1, "docs/new.txt")!!
        assertThat(new.pinned).isTrue()
        assertThat(new.etag).isEqualTo("\"n\"")
        assertThat(new.localPath).startsWith(File(tmp, "pins").path)
        assertThat(File(new.localPath).readText()).isEqualTo("new!")
        assertThat(File(dao.getLocal(1, "docs/sub/deep.txt")!!.localPath).readText()).isEqualTo("deep!")
        assertThat(dao.getLocal(1, "docs/gone.txt")).isNull()
        assertThat(gone.exists()).isFalse()
        assertThat(keep.exists()).isTrue()
        assertThat(edit.exists()).isTrue()
        // The listing is cached too, so the folder opens offline.
        assertThat(dao.getChildren(1, "docs").map { it.name }).containsExactly("sub", "keep.txt", "new.txt").inOrder()
        val requests = List(server.requestCount) { server.takeRequest() }.map { "${it.method} ${it.path}" }
        assertThat(requests).doesNotContain("GET /dav/docs/keep.txt")
    }

    @Test
    fun `LOW-5 an unsent edit whose file is gone is dropped instead of queued again`() = runTest {
        val repo = repo()
        dao.upsertLocal(FileLocalEntity(accountId = 1, path = "Docs/c1-big.bin", etag = "\"o\"", localPath = File(tmp, "uploads-lost").path, size = 1, dirty = true))
        val edit = File(tmp, "uploads-edit").apply { writeText("e") }
        dao.upsertLocal(FileLocalEntity(accountId = 1, path = "docs/edit.txt", etag = "\"o\"", localPath = edit.path, size = 1, dirty = true))

        val result = repo.syncPins(1)

        assertThat(result.dirty.map { it.path }).containsExactly("docs/edit.txt")
        assertThat(dao.getLocal(1, "Docs/c1-big.bin")).isNull()
        assertThat(dao.getLocal(1, "docs/edit.txt")!!.dirty).isTrue()
    }

    @Test
    fun `RV-M2 an upload that ends after the files url changed leaves no chain of the old server`() = runTest {
        val repo = repo()
        val source = File(tmp, "s.txt").apply { writeText("v1") }
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                kotlinx.coroutines.runBlocking { repo.forgetServer(1) }
                return MockResponse().setResponseCode(204).setHeader("ETag", "\"n1\"")
            }
        }
        repo.upload(1, "s.txt", source, expectedEtag = "\"base\"")

        assertThat(File(tmp, "uploads/1/own-uploads").exists()).isFalse()
        // On the new server "base" is just an ETag: no old chain may turn it into n1.
        server.dispatcher = okhttp3.mockwebserver.QueueDispatcher()
        server.enqueue(MockResponse().setResponseCode(204).setHeader("ETag", "\"m1\""))
        repo.upload(1, "s.txt", source, expectedEtag = "\"base\"")
        server.takeRequest()
        assertThat(server.takeRequest().getHeader("If-Match")).isEqualTo("\"base\"")
    }

    @Test
    fun `RV5-M1 an upload that ends after the files url changed is sent again to the new url`() =
        runTest {
            var account = FilesAccount(1, "Test", server.url("/dav/"), DavAuth("alice", "secret"))
            val source =
                object : FilesAccountSource {
                    override suspend fun get(accountId: Long) = account.takeIf { accountId == 1L }

                    override suspend fun all() = listOf(account)
                }
            val dirs = FileCacheDirs(File(tmp, "cache"), File(tmp, "pins"), File(tmp, "uploads"))
            val repo = FileRepository(dao, source, WebDavFileClient(OkHttpClient()), dirs, clock, 10L * 1024 * 1024, chunkSize = 10, uploadWaiting = { _, _ -> true })
            val edit = File(tmp, "uploads-edit").apply { writeText("v1") }
            server.dispatcher =
                object : Dispatcher() {
                    override fun dispatch(request: RecordedRequest): MockResponse {
                        // The user saves a new files URL while the PUT to the old one runs.
                        account = account.copy(filesUrl = server.url("/new/"))
                        kotlinx.coroutines.runBlocking { repo.forgetServer(1) }
                        return MockResponse().setResponseCode(204).setHeader("ETag", "\"old1\"")
                    }
                }

            assertThrows<IOException> { repo.upload(1, "s.txt", edit, expectedEtag = null) }

            assertThat(dao.getEntry(1, "s.txt")).isNull()
            server.dispatcher = okhttp3.mockwebserver.QueueDispatcher()
            server.enqueue(MockResponse().setResponseCode(201).setHeader("ETag", "\"new1\""))
            assertThat(repo.upload(1, "s.txt", edit, expectedEtag = null).etag).isEqualTo("\"new1\"")
            server.takeRequest()
            assertThat(server.takeRequest().path).isEqualTo("/new/s.txt")
        }

    @Test
    fun `a pinned file removed on the server loses its pin and copy`() = runTest {
        val repo = repo()
        val copy = File(tmp, "pinned-file").apply { writeText("x") }
        dao.upsertPin(FilePinEntity(accountId = 1, path = "a.txt", isDir = false))
        dao.upsertLocal(FileLocalEntity(accountId = 1, path = "a.txt", etag = "\"a\"", localPath = copy.path, size = 1, pinned = true))
        route(emptyMap())

        val result = repo.syncPins(1)

        assertThat(result.removed).isEqualTo(1)
        assertThat(dao.getPins(1)).isEmpty()
        assertThat(copy.exists()).isFalse()
    }

    @Test
    fun `pinning keeps existing copies out of eviction and unpinning returns them to the cache`() = runTest {
        val repo = repo()
        val cached = File(tmp, "cache/1/a").apply { parentFile!!.mkdirs(); writeText("x") }
        dao.upsertLocal(FileLocalEntity(accountId = 1, path = "docs/a.txt", etag = "\"a\"", localPath = cached.path, size = 1))

        repo.pin(1, "docs", isDir = true)

        val pinned = dao.getLocal(1, "docs/a.txt")!!
        assertThat(pinned.pinned).isTrue()
        assertThat(pinned.localPath).startsWith(File(tmp, "pins").path)
        assertThat(File(pinned.localPath).readText()).isEqualTo("x")
        assertThat(cached.exists()).isFalse()
        assertThat(repo.evict(limitBytes = 0)).isEqualTo(0)
        assertThat(repo.isPinned(1, "docs/a.txt")).isTrue()

        // A nested pin keeps the file pinned when the folder pin goes.
        repo.pin(1, "docs/a.txt", isDir = false)
        repo.unpin(1, "docs")
        assertThat(dao.getLocal(1, "docs/a.txt")!!.pinned).isTrue()

        repo.unpin(1, "docs/a.txt")
        assertThat(dao.getLocal(1, "docs/a.txt")!!.pinned).isFalse()
        assertThat(repo.evict(limitBytes = 0)).isEqualTo(1)
        assertThat(server.requestCount).isEqualTo(0)
    }

    @Test
    fun `clear cache deletes unpinned copies of one account and keeps unsent edits`() = runTest {
        val repo = repo()
        suspend fun local(account: Long, path: String, pinned: Boolean = false, dirty: Boolean = false) =
            File(tmp, "l-$account-$path").apply { writeText("x") }.also {
                dao.upsertLocal(FileLocalEntity(accountId = account, path = path, localPath = it.path, size = 1, pinned = pinned, dirty = dirty))
            }
        val plain = local(1, "plain")
        val dirty = local(1, "dirty", dirty = true)
        val pinned = local(1, "pinned", pinned = true)
        val other = local(2, "plain")

        assertThat(repo.clearCache(1)).isEqualTo(1)

        assertThat(listOf(plain, dirty, pinned, other).map { it.exists() }).containsExactly(false, true, true, true).inOrder()
    }

    @Test
    fun `a new files url drops the listing, pins and copies of the old one and keeps unsent edits`() = runTest {
        val repo = repo()
        suspend fun local(account: Long, path: String, pinned: Boolean = false, dirty: Boolean = false) =
            File(tmp, "l-$account-$path").apply { writeText("x") }.also {
                dao.upsertLocal(FileLocalEntity(accountId = account, path = path, localPath = it.path, size = 1, pinned = pinned, dirty = dirty))
            }
        val plain = local(1, "plain")
        val pinned = local(1, "pinned", pinned = true)
        val dirty = local(1, "dirty", dirty = true)
        val other = local(2, "plain")
        dao.upsertEntries(listOf(
            FileEntryEntity(accountId = 1, path = "", parentPath = "", name = "", isDir = true),
            FileEntryEntity(accountId = 1, path = "docs", parentPath = "", name = "docs", isDir = true),
            FileEntryEntity(accountId = 2, path = "docs", parentPath = "", name = "docs", isDir = true)
        ))
        dao.upsertPin(FilePinEntity(accountId = 1, path = "pinned", isDir = false))
        dao.upsertPin(FilePinEntity(accountId = 2, path = "docs", isDir = true))
        val thumbs = File(tmp, "cache/1/thumbs/18_x_256").apply { parentFile!!.mkdirs(); writeText("t") }

        repo.forgetServer(1)

        assertThat(listOf(plain, pinned, dirty, other).map { it.exists() }).containsExactly(false, false, true, true).inOrder()
        assertThat(dao.getLocal(1, "dirty")!!.dirty).isTrue()
        assertThat(dao.getLocal(1, "plain")).isNull()
        assertThat(dao.getLocal(1, "pinned")).isNull()
        assertThat(dao.getEntry(1, "")).isNull()
        assertThat(dao.getEntry(1, "docs")).isNull()
        assertThat(dao.getEntry(2, "docs")).isNotNull()
        assertThat(dao.getPins(1)).isEmpty()
        assertThat(dao.getPins(2)).hasSize(1)
        assertThat(thumbs.exists()).isFalse()
    }

    @Test
    fun `file cleanup deletes the cache, pin and upload folders of removed accounts only`() = runTest {
        val repo = repo()
        val mine = listOf("cache", "pins", "uploads").map { File(tmp, "$it/1/f").apply { parentFile!!.mkdirs(); writeText("x") } }
        val others = File(tmp, "cache/2/f").apply { parentFile!!.mkdirs(); writeText("x") }

        assertThat(repo.deleteFilesExcept(setOf(2))).containsExactly(1L)

        assertThat(mine.map { it.parentFile!!.exists() }).containsExactly(false, false, false)
        assertThat(others.exists()).isTrue()
    }

    @Test
    fun `folder size uses the server's folder size and walks the folder otherwise`() = runTest {
        val repo = repo()
        val sized = """<d:response><d:href>/dav/big/</d:href><d:propstat><d:prop><d:resourcetype><d:collection/></d:resourcetype><oc:size xmlns:oc="http://owncloud.org/ns">123</oc:size></d:prop><d:status>HTTP/1.1 200 OK</d:status></d:propstat></d:response>"""
        route(mapOf(
            "PROPFIND /dav/big/" to multistatus(sized),
            "PROPFIND /dav/docs/" to multistatus(dir("/dav/docs/"), file("/dav/docs/a.txt", "\"a\"", 4), dir("/dav/docs/sub/")),
            "PROPFIND /dav/docs/sub/" to multistatus(dir("/dav/docs/sub/"), file("/dav/docs/sub/b.txt", "\"b\"", 6))
        ))
        dao.upsertEntries(listOf(
            FileEntryEntity(accountId = 1, path = "big", parentPath = "", name = "big", isDir = true),
            FileEntryEntity(accountId = 1, path = "docs", parentPath = "", name = "docs", isDir = true)
        ))

        assertThat(repo.folderSize(1, "big")).isEqualTo(123)
        assertThat(repo.folderSize(1, "docs")).isEqualTo(10)
    }

    private val ncFiles = "/nc/remote.php/dav/files/alice/Work/"

    private fun ocs(data: String) = MockResponse().setResponseCode(200).setHeader("Content-Type", "application/json")
        .setBody("""{"ocs":{"meta":{"status":"ok","statuscode":200,"message":"OK"},"data":$data}}""")

    private val link = """{"id":"1","share_type":3,"permissions":17,"url":"https:\/\/cloud.example\/s\/abc","password":null}"""

    @Test
    fun `an existing public link is reused and a new one is created with the home path`() = runTest {
        val repo = repo(ncFiles)
        server.enqueue(ocs("[$link]"))
        server.enqueue(ocs("[]"))
        server.enqueue(ocs(link.replace("abc", "new")))

        assertThat(repo.existingPublicLink(1, "Docs/a b.pdf")).isEqualTo("https://cloud.example/s/abc")
        assertThat(repo.existingPublicLink(1, "Docs/c.pdf")).isNull()
        assertThat(repo.createPublicLink(1, "Docs/c.pdf", password = null, expireDate = null)).isEqualTo("https://cloud.example/s/new")

        val get = server.takeRequest()
        assertThat(get.requestUrl!!.encodedPath).isEqualTo("/nc/ocs/v2.php/apps/files_sharing/api/v1/shares")
        assertThat(get.requestUrl!!.queryParameter("path")).isEqualTo("/Work/Docs/a b.pdf")
        server.takeRequest()
        assertThat(server.takeRequest().body.readUtf8()).contains("path=%2FWork%2FDocs%2Fc.pdf")
    }

    @Test
    fun `share links need nextcloud`() = runTest {
        val repo = repo()

        assertThat(repo.isNextcloud(1)).isFalse()
        assertThrows<java.io.IOException> { repo.existingPublicLink(1, "a.txt") }
        assertThat(repo(ncFiles).isNextcloud(1)).isTrue()
    }

    @Test
    fun `search support is checked on the nextcloud dav root once and cached`() = runTest {
        val repo = repo(ncFiles)
        server.enqueue(MockResponse().setResponseCode(200).setHeader("DASL", "<DAV:basicsearch>"))

        assertThat(repo.knownSearchSupport(1)).isNull()
        assertThat(repo.checkSearchSupport(1)).isTrue()
        assertThat(repo.checkSearchSupport(1)).isTrue()

        assertThat(repo.knownSearchSupport(1)).isTrue()
        assertThat(server.requestCount).isEqualTo(1)
        val options = server.takeRequest()
        assertThat(options.method).isEqualTo("OPTIONS")
        assertThat(options.path).isEqualTo("/nc/remote.php/dav/")
    }

    @Test
    fun `other servers are checked on the files url, a missing DASL header is cached, a failure is not`() = runTest {
        val repo = repo()
        server.enqueue(MockResponse().setResponseCode(503))
        server.enqueue(MockResponse().setResponseCode(200))

        assertThrows<java.io.IOException> { repo.checkSearchSupport(1) }
        assertThat(repo.knownSearchSupport(1)).isNull()
        assertThat(repo.checkSearchSupport(1)).isFalse()
        assertThat(repo.checkSearchSupport(1)).isFalse()

        assertThat(server.requestCount).isEqualTo(2)
        assertThat(server.takeRequest().path).isEqualTo("/dav/")
    }

    @Test
    fun `search runs below the files url and maps hits to paths without the scope root`() = runTest {
        val repo = repo(ncFiles)
        server.enqueue(multistatus(
            dir("/nc/remote.php/dav/files/alice/Work/"),
            dir("/nc/remote.php/dav/files/alice/Work/Bilder/"),
            file("/nc/remote.php/dav/files/alice/Work/Docs/Bild%201.jpg", "\"b\""),
            file("/nc/remote.php/dav/files/alice/Other/Bild.jpg", "\"o\"")
        ))

        val hits = repo.search(1, "bild")

        assertThat(hits.map { it.path }).containsExactly("Bilder", "Docs/Bild 1.jpg")
        assertThat(hits.first { it.path == "Docs/Bild 1.jpg" }.parentPath).isEqualTo("Docs")
        val request = server.takeRequest()
        assertThat(request.method).isEqualTo("SEARCH")
        assertThat(request.path).isEqualTo("/nc/remote.php/dav/")
        assertThat(request.body.readUtf8()).contains("<d:href>/files/alice/Work</d:href>")
    }

    @Test
    fun `nextcloud thumbnails come from the preview endpoint, are kept on disk and a 404 is remembered`() = runTest {
        val repo = repo(ncFiles)
        dao.upsertEntries(listOf(
            FileEntryEntity(accountId = 1, path = "a.jpg", parentPath = "", name = "a.jpg", isDir = false, mimeType = "image/jpeg", etag = "\"1\"", fileId = "18"),
            FileEntryEntity(accountId = 1, path = "b.pdf", parentPath = "", name = "b.pdf", isDir = false, mimeType = "application/pdf", etag = "\"2\"", fileId = "11")
        ))
        server.enqueue(MockResponse().setResponseCode(200).setBody("JPEG"))
        server.enqueue(MockResponse().setResponseCode(404))

        val thumb = repo.thumbnail(1, "a.jpg", 256)!!
        assertThat(thumb.readText()).isEqualTo("JPEG")
        assertThat(repo.thumbnail(1, "a.jpg", 256)).isEqualTo(thumb)
        assertThat(repo.thumbnail(1, "b.pdf", 256)).isNull()
        assertThat(repo.thumbnail(1, "b.pdf", 256)).isNull()

        assertThat(server.requestCount).isEqualTo(2)
        assertThat(server.takeRequest().requestUrl!!.queryParameter("fileId")).isEqualTo("18")
        // Thumbnails go with the cache.
        repo.clearCache(1)
        assertThat(thumb.exists()).isFalse()
    }

    @Test
    fun `a file id that is no plain token gets no thumbnail and writes nothing`() = runTest {
        val repo = repo(ncFiles)
        val entries = listOf("../../../pwn", "a/b", "..").mapIndexed { i, id ->
            FileEntryEntity(accountId = 1, path = "f$i.jpg", parentPath = "", name = "f$i.jpg", isDir = false, mimeType = "image/jpeg", etag = "\"$i\"", fileId = id)
        }
        dao.upsertEntries(entries)
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest) = MockResponse().setResponseCode(200).setBody("JPEG")
        }

        entries.forEach { assertThat(repo.thumbnail(1, it.path, 256)).isNull() }

        assertThat(repo.thumbnailPaths(1, entries)).isEmpty()
        assertThat(server.requestCount).isEqualTo(0)
        assertThat(tmp.walkTopDown().filter { it.isFile }.toList()).isEmpty()
    }

    @Test
    fun `other servers only get thumbnails of local image copies, without a request`() = runTest {
        val repo = repo()
        val photo = File(tmp, "photo").apply { writeText("img") }
        dao.upsertEntries(listOf(
            FileEntryEntity(accountId = 1, path = "a.jpg", parentPath = "", name = "a.jpg", isDir = false, mimeType = "image/jpeg", etag = "\"1\""),
            FileEntryEntity(accountId = 1, path = "b.jpg", parentPath = "", name = "b.jpg", isDir = false, mimeType = "image/jpeg", etag = "\"2\"")
        ))
        dao.upsertLocal(FileLocalEntity(accountId = 1, path = "a.jpg", etag = "\"1\"", localPath = photo.path, size = 3))

        assertThat(repo.thumbnail(1, "a.jpg", 256)).isEqualTo(photo)
        assertThat(repo.thumbnail(1, "b.jpg", 256)).isNull()
        assertThat(repo.thumbnailPaths(1, dao.getChildren(1, ""))).containsExactly("a.jpg")
        assertThat(server.requestCount).isEqualTo(0)
    }

    @Test
    fun `nextcloud offers thumbnails for previewable types with a file id`() = runTest {
        val repo = repo(ncFiles)
        fun entry(name: String, mime: String?, fileId: String? = "1", isDir: Boolean = false) =
            FileEntryEntity(accountId = 1, path = name, parentPath = "", name = name, isDir = isDir, mimeType = mime, fileId = fileId)
        val entries = listOf(
            entry("a.jpg", "image/jpeg"), entry("v.mp4", "video/mp4"), entry("r.md", "text/markdown"),
            entry("d.pdf", "application/pdf"), entry("z.zip", "application/zip"),
            entry("n.png", "image/png", fileId = null), entry("Photos", null, isDir = true)
        )

        assertThat(repo.thumbnailPaths(1, entries)).containsExactly("a.jpg", "v.mp4", "r.md", "d.pdf")
    }
}

private class MutableClock(private var now: Instant) : Clock() {
    fun advance(ms: Long) { now = now.plusMillis(ms) }
    override fun getZone(): ZoneId = ZoneOffset.UTC
    override fun withZone(zone: ZoneId?): Clock = this
    override fun instant(): Instant = now
}

/** In-memory FileDao. Upserts behave like Room's but fail loudly where Room would silently write nothing. */
private class FakeFileDao : FileDao {
    private val entries = mutableListOf<FileEntryEntity>()
    private val locals = mutableListOf<FileLocalEntity>()
    private val pins = mutableListOf<FilePinEntity>()
    private var nextId = 1L

    private fun <T> upsert(list: MutableList<T>, row: T, id: (T) -> Long, key: (T) -> Pair<Long, String>, withId: (T, Long) -> T): Long {
        val clash = list.indexOfFirst { key(it) == key(row) }
        if (id(row) == 0L) {
            check(clash < 0) { "upsert with id 0 for existing ${key(row)}: Room would write nothing" }
            val newId = nextId++
            list += withId(row, newId)
            return newId
        }
        val index = list.indexOfFirst { id(it) == id(row) }
        check(clash < 0 || clash == index) { "unique clash on ${key(row)}" }
        if (index >= 0) list[index] = row else list += row
        return -1
    }

    private fun under(path: String, root: String) = path == root || path.startsWith("$root/")
    private fun moved(path: String, old: String, new: String) = if (under(path, old)) new + path.substring(old.length) else path

    override suspend fun getEntry(accountId: Long, path: String) = entries.firstOrNull { it.accountId == accountId && it.path == path }
    override suspend fun getChildren(accountId: Long, parentPath: String) = entries
        .filter { it.accountId == accountId && it.parentPath == parentPath && it.path != "" }
        .sortedWith(compareBy<FileEntryEntity> { !it.isDir }.thenBy { it.name.lowercase() })
    override suspend fun upsertEntries(entries: List<FileEntryEntity>) {
        entries.forEach { upsert(this.entries, it, { e -> e.id }, { e -> e.accountId to e.path }, { e, id -> e.copy(id = id) }) }
    }
    override suspend fun setChildrenFetchedAt(accountId: Long, path: String, fetchedAt: Long?) {
        entries.replaceAll { if (it.accountId == accountId && it.path == path) it.copy(childrenFetchedAt = fetchedAt) else it }
    }
    override suspend fun deleteEntrySubtree(accountId: Long, path: String) { entries.removeAll { it.accountId == accountId && under(it.path, path) } }
    override suspend fun deleteEntries(accountId: Long) { entries.removeAll { it.accountId == accountId } }
    override suspend fun getLocals(accountId: Long) = locals.filter { it.accountId == accountId }
    override suspend fun deletePins(accountId: Long) { pins.removeAll { it.accountId == accountId } }

    /** Runs after getLocal has read its row, so a test can pause a repository call there. */
    var afterGetLocal: (suspend () -> Unit)? = null
    override suspend fun getLocal(accountId: Long, path: String): FileLocalEntity? {
        val local = locals.firstOrNull { it.accountId == accountId && it.path == path }
        afterGetLocal?.invoke()
        return local
    }
    override suspend fun upsertLocal(local: FileLocalEntity) = upsert(locals, local, { it.id }, { it.accountId to it.path }, { e, id -> e.copy(id = id) })
    override suspend fun deleteLocal(id: Long) { locals.removeAll { it.id == id } }
    override suspend fun getLocalSubtree(accountId: Long, path: String) = locals.filter { it.accountId == accountId && under(it.path, path) }
    override suspend fun getUnpinnedByAge() = locals.filter { !it.pinned }.sortedBy { it.lastAccess }
    override suspend fun unpinnedSize() = locals.filter { !it.pinned }.sumOf { it.size }
    override fun unpinnedSizeFlow(accountId: Long): Flow<Long> = flowOf(locals.filter { !it.pinned && it.accountId == accountId }.sumOf { it.size })
    override fun pinnedSizeFlow(accountId: Long): Flow<Long> = flowOf(locals.filter { it.pinned && it.accountId == accountId }.sumOf { it.size })
    override suspend fun getDirty(accountId: Long) = locals.filter { it.dirty && it.accountId == accountId }
    override suspend fun touchLocal(id: Long, time: Long) { locals.replaceAll { if (it.id == id) it.copy(lastAccess = time) else it } }
    var beforeMoveLocal: (suspend () -> Unit)? = null
    override suspend fun moveLocalSubtree(accountId: Long, oldPath: String, newPath: String) {
        beforeMoveLocal?.invoke()
        val after = locals.map { if (it.accountId == accountId) it.copy(path = moved(it.path, oldPath, newPath)) else it }
        // Room's unique index (account_id, path) fails the whole UPDATE.
        check(after.groupBy { it.accountId to it.path }.all { it.value.size == 1 }) { "UNIQUE constraint failed: file_local.account_id, file_local.path" }
        locals.clear()
        locals += after
    }

    override suspend fun getPins(accountId: Long) = pins.filter { it.accountId == accountId }.sortedBy { it.path }
    override suspend fun getPin(accountId: Long, path: String) = pins.firstOrNull { it.accountId == accountId && it.path == path }
    override fun getPinsFlow(accountId: Long): Flow<List<FilePinEntity>> = flowOf(pins.filter { it.accountId == accountId })
    override suspend fun upsertPin(pin: FilePinEntity) = upsert(pins, pin, { it.id }, { it.accountId to it.path }, { e, id -> e.copy(id = id) })
    override suspend fun deletePin(accountId: Long, path: String) { pins.removeAll { it.accountId == accountId && it.path == path } }
    override suspend fun deletePinSubtree(accountId: Long, path: String) { pins.removeAll { it.accountId == accountId && under(it.path, path) } }
    override suspend fun movePinSubtree(accountId: Long, oldPath: String, newPath: String) {
        pins.replaceAll { if (it.accountId == accountId) it.copy(path = moved(it.path, oldPath, newPath)) else it }
    }
}
