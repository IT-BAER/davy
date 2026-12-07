package com.davy.files

import android.os.ProxyFileDescriptorCallback
import android.system.ErrnoException
import android.system.OsConstants
import com.davy.data.repository.FileRepository
import com.davy.data.repository.RangeRead
import kotlinx.coroutines.runBlocking
import timber.log.Timber
import java.io.IOException
import java.io.RandomAccessFile

/**
 * Seekable read of a server file without downloading it first (R13). Serves 1 MiB blocks with
 * Range requests guarded by the ETag. When the server ignores Range (200), the whole file is
 * stored in the cache and later reads come from there. Runs on its own HandlerThread.
 */
class ProxyReadCallback(
    private val repository: FileRepository,
    private val accountId: Long,
    private val path: String,
    private val size: Long,
    private val etag: String?,
    private val onReleased: () -> Unit
) : ProxyFileDescriptorCallback() {

    private var blockStart = 0L
    private var block = ByteArray(0)
    private var whole: RandomAccessFile? = null

    override fun onGetSize(): Long = size

    override fun onRead(offset: Long, size: Int, data: ByteArray): Int {
        try {
            var copied = 0
            while (copied < size && offset + copied < this.size) {
                val position = offset + copied
                whole?.let { file ->
                    file.seek(position)
                    val n = file.read(data, copied, size - copied)
                    return if (n < 0) copied else copied + n
                }
                if (position < blockStart || position >= blockStart + block.size) {
                    load(position - position % BLOCK_SIZE)
                    if (whole != null) continue
                    if (block.isEmpty()) break
                }
                val inBlock = (position - blockStart).toInt()
                if (inBlock >= block.size) break
                val n = minOf(size - copied, block.size - inBlock)
                System.arraycopy(block, inBlock, data, copied, n)
                copied += n
            }
            return copied
        } catch (e: IOException) {
            // Includes 412: the file changed on the server while it was open.
            Timber.w(e, "Read of %s failed", path)
            throw ErrnoException("onRead", OsConstants.EIO)
        }
    }

    private fun load(start: Long) {
        val end = minOf(start + BLOCK_SIZE, size) - 1
        when (val read = runBlocking { repository.readRange(accountId, path, start..end, etag) }) {
            is RangeRead.Bytes -> {
                blockStart = start
                block = read.bytes
            }
            is RangeRead.Full -> whole = RandomAccessFile(read.file, "r")
        }
    }

    override fun onRelease() {
        runCatching { whole?.close() }
        onReleased()
    }

    companion object {
        const val BLOCK_SIZE = 1024L * 1024
    }
}
