package com.davy.files

import android.content.Context
import androidx.work.Data
import androidx.work.ListenableWorker
import androidx.work.WorkInfo
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import com.davy.data.remote.webdav.DavHttpException
import com.davy.data.repository.FileRepository
import com.davy.ui.util.NotificationHelper
import com.google.common.truth.Truth.assertThat
import io.mockk.Runs
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkObject
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.io.FileNotFoundException
import java.util.UUID

class FileUploadWorkerTest {

    @TempDir lateinit var tmp: File

    private fun worker(repository: FileRepository, file: File): FileUploadWorker {
        val params = mockk<WorkerParameters>(relaxed = true)
        every { params.inputData } returns workDataOf("account_id" to 1L, "path" to "docs/a.txt", "file" to file.path, "etag" to "\"e1\"")
        return FileUploadWorker(mockk<Context>(relaxed = true), params, repository)
    }

    /** A repository whose row at the job's path still holds the job's file. */
    private fun pending() = mockk<FileRepository>().also {
        coEvery { it.isPendingUpload(1, "docs/a.txt", any()) } returns true
    }

    @Test
    fun `an edit that moved before its upload was queued is not sent to the old path`() = runTest {
        // A rename between recordPendingUpload and enqueue: PinSyncWorker sends it at the new path.
        val file = File(tmp, "upload").apply { writeText("edit") }
        val repository = mockk<FileRepository>()
        coEvery { repository.isPendingUpload(1, "docs/a.txt", file) } returns false

        val result = worker(repository, file).doWork()

        assertThat(result).isEqualTo(ListenableWorker.Result.success())
        coVerify(exactly = 0) { repository.upload(any(), any(), any(), any()) }
        assertThat(file.readText()).isEqualTo("edit")
    }

    @Test
    fun `an unavailable files account keeps the saved edit`() = runTest {
        // Files switched off, no files URL or no password: the account still exists (D11).
        val file = File(tmp, "upload").apply { writeText("edit") }
        val repository = pending()
        coEvery { repository.upload(1, "docs/a.txt", file, "\"e1\"") } throws FileNotFoundException("No file account 1")

        val result = worker(repository, file).doWork()

        assertThat(result).isEqualTo(ListenableWorker.Result.failure())
        assertThat(file.readText()).isEqualTo("edit")
    }

    @Test
    fun `a server refusal is marked so the pin worker does not re-send it`() = runTest {
        val file = File(tmp, "upload").apply { writeText("edit") }
        val repository = pending()
        coEvery { repository.upload(1, "docs/a.txt", file, "\"e1\"") } throws DavHttpException(403, "Forbidden")
        mockkObject(NotificationHelper)
        try {
            every { NotificationHelper.showFileNotification(any(), any(), any(), any()) } just Runs

            val result = worker(repository, file).doWork()

            assertThat(result).isInstanceOf(ListenableWorker.Result.Failure::class.java)
            assertThat(FileUploadWorker.isRefusal(result.outputData)).isTrue()
            assertThat(file.readText()).isEqualTo("edit")
        } finally {
            unmockkObject(NotificationHelper)
        }
    }

    @Test
    fun `only a refusal with no other failed upload behind it stops the re-send`() {
        fun info(state: WorkInfo.State, refused: Boolean = false) =
            WorkInfo(UUID.randomUUID(), state, emptySet(), if (refused) workDataOf("refused" to true) else Data.EMPTY)
        val refused = info(WorkInfo.State.FAILED, refused = true)

        assertThat(FileUploadWorker.refusedIn(listOf(refused))).isTrue()
        // A newer save appended behind the refused upload failed without running: send it once.
        assertThat(FileUploadWorker.refusedIn(listOf(refused, info(WorkInfo.State.FAILED)))).isFalse()
        assertThat(FileUploadWorker.refusedIn(listOf(refused, info(WorkInfo.State.ENQUEUED)))).isFalse()
        assertThat(FileUploadWorker.refusedIn(listOf(info(WorkInfo.State.FAILED)))).isFalse()
        assertThat(FileUploadWorker.refusedIn(emptyList())).isFalse()
    }

    @Test
    fun `LOW-11 a refusal that does not depend on the path holds the moved edit, a folder refusal does not`() = runTest {
        val file = File(tmp, "upload").apply { writeText("edit") }
        mockkObject(NotificationHelper)
        try {
            every { NotificationHelper.showFileNotification(any(), any(), any(), any()) } just Runs

            suspend fun refusedWith(code: Int): WorkInfo {
                val repository = pending()
                coEvery { repository.upload(1, "docs/a.txt", file, "\"e1\"") } throws DavHttpException(code, "refused")
                val output = worker(repository, file).doWork().outputData
                return WorkInfo(UUID.randomUUID(), WorkInfo.State.FAILED, emptySet(), output)
            }

            // The edit moved: its upload file is the same, its path is new.
            assertThat(FileUploadWorker.refusedWherever(listOf(refusedWith(413)), file.path)).isTrue()
            assertThat(FileUploadWorker.refusedWherever(listOf(refusedWith(401)), file.path)).isTrue()
            assertThat(FileUploadWorker.refusedWherever(listOf(refusedWith(403)), file.path)).isFalse()
            assertThat(FileUploadWorker.refusedWherever(listOf(refusedWith(413)), File(tmp, "newer save").path)).isFalse()
        } finally {
            unmockkObject(NotificationHelper)
        }
    }

    @Test
    fun `an unavailable account is no refusal`() = runTest {
        val file = File(tmp, "upload").apply { writeText("edit") }
        val repository = pending()
        coEvery { repository.upload(1, "docs/a.txt", file, "\"e1\"") } throws FileNotFoundException("No file account 1")

        assertThat(FileUploadWorker.isRefusal(worker(repository, file).doWork().outputData)).isFalse()
    }
}
