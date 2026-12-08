package com.davy.files

import android.content.Context
import android.database.sqlite.SQLiteFullException
import com.davy.data.repository.FileRepository
import io.mockk.Runs
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.coVerifyOrder
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkObject
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import java.io.File

class SaveQueueTest {
    private val temp = File("save.tmp")

    @Test
    fun `a closed save is recorded, queued, then its note goes`() =
        runTest {
            val repository = mockk<FileRepository>(relaxed = true)
            val context = mockk<Context>()
            mockkObject(FileUploadWorker)
            try {
                every { FileUploadWorker.enqueue(any(), any(), any(), any(), any(), any()) } just Runs

                repository.queueSave(context, 1, "docs/a.txt", "\"e1\"", temp)

                coVerifyOrder {
                    repository.recordPendingUpload(1, "docs/a.txt", "\"e1\"", temp)
                    FileUploadWorker.enqueue(context, 1, "docs/a.txt", temp, "\"e1\"", false)
                    repository.saveQueued(temp)
                }
            } finally {
                unmockkObject(FileUploadWorker)
            }
        }

    @Test
    fun `RV5-S1 a full database while queuing a save keeps its note armed instead of crashing`() =
        runTest {
            val repository = mockk<FileRepository>(relaxed = true)
            coEvery { repository.recordPendingUpload(1, "docs/a.txt", "\"e1\"", temp) } throws SQLiteFullException("disk full")

            repository.queueSave(mockk<Context>(), 1, "docs/a.txt", "\"e1\"", temp)

            coVerify(exactly = 0) { repository.saveQueued(any()) }
        }

    @Test
    fun `RV5-S1 a failed enqueue keeps the note armed instead of crashing`() =
        runTest {
            val repository = mockk<FileRepository>(relaxed = true)
            mockkObject(FileUploadWorker)
            try {
                every { FileUploadWorker.enqueue(any(), any(), any(), any(), any(), any()) } throws IllegalStateException("no WorkManager")

                repository.queueSave(mockk<Context>(), 1, "docs/a.txt", null, temp)

                coVerify(exactly = 0) { repository.saveQueued(any()) }
            } finally {
                unmockkObject(FileUploadWorker)
            }
        }
}
