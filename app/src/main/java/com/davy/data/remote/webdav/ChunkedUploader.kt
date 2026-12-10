package com.davy.data.remote.webdav

import okhttp3.HttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import java.io.File
import java.util.UUID

/**
 * Nextcloud chunked upload v2: MKCOL an upload folder below dav/uploads/<user>/, PUT numbered
 * chunks, then MOVE the assembled ".file" to the destination. Every request carries the
 * Destination header, chunks also OC-Total-Length so the server checks the quota early.
 */
class ChunkedUploader(private val client: WebDavFileClient) {

    fun upload(
        destination: HttpUrl,
        uploadsBase: HttpUrl,
        source: File,
        auth: DavAuth,
        chunkSize: Long = DEFAULT_CHUNK_SIZE,
        ifMatch: String? = null,
        createOnly: Boolean = false
    ): String? {
        val folder = DavPaths.urlFor(uploadsBase, "davy-${UUID.randomUUID()}", dir = true)
        val total = source.length()
        val common = mapOf("Destination" to destination.toString())
        checkPrecondition(destination, auth, ifMatch, createOnly)
        client.mkcol(folder, auth, common)
        try {
            source.inputStream().use { input ->
                var index = 1
                var sent = 0L
                val buffer = ByteArray(chunkSize.toInt())
                while (sent < total) {
                    val read = input.readNBytesCompat(buffer)
                    if (read <= 0) break
                    val chunk = DavPaths.urlFor(folder, "%05d".format(index))
                    val builder = client.request(chunk, auth)
                        .put(buffer.toRequestBody(OCTET, 0, read))
                        .header("Destination", destination.toString())
                        .header("OC-Total-Length", total.toString())
                    client.execute(builder, "PUT chunk").close()
                    sent += read
                    index++
                }
            }
            checkPrecondition(destination, auth, ifMatch, createOnly)
            val assemble = client.request(DavPaths.urlFor(folder, ".file"), auth)
                .method("MOVE", null)
                .header("Destination", destination.toString())
                .header("OC-Total-Length", total.toString())
                // Create-only: a file made there after the check stays, the server answers 412.
                .header("Overwrite", if (createOnly) "F" else "T")
            // If-Match would apply to the source ".file"; a tagged If makes the server check the destination.
            ifMatch?.let { assemble.header("If", "<${destination.encodedPath}> ([$it])") }
            move(assemble, destination, auth, ifMatch).use { response ->
                return response.header("ETag") ?: response.header("OC-ETag")
            }
        } catch (e: Exception) {
            runCatching { client.delete(folder, auth) }
            throw e
        }
    }

    /** The If check answers 404 when the checked destination was deleted since: that counts as changed. */
    private fun move(assemble: Request.Builder, destination: HttpUrl, auth: DavAuth, ifMatch: String?): Response =
        try {
            client.execute(assemble, "MOVE .file")
        } catch (e: DavHttpException) {
            val deleted = e.code == HTTP_NOT_FOUND && ifMatch != null && client.stat(destination, auth) == null
            if (deleted) throw PreconditionFailedException("Destination ${destination.encodedPath} deleted")
            throw e
        }

    /** Fails before any chunk is sent when the destination already changed; the MOVE checks again. */
    private fun checkPrecondition(destination: HttpUrl, auth: DavAuth, ifMatch: String?, createOnly: Boolean) {
        if (ifMatch == null && !createOnly) return
        val current = client.stat(destination, auth)
        val ok = if (createOnly) current == null else current?.etag == ifMatch
        if (!ok) throw PreconditionFailedException("Chunked upload to ${destination.encodedPath}: destination changed")
    }

    private fun java.io.InputStream.readNBytesCompat(buffer: ByteArray): Int {
        var off = 0
        while (off < buffer.size) {
            val n = read(buffer, off, buffer.size - off)
            if (n < 0) break
            off += n
        }
        return off
    }

    companion object {
        const val DEFAULT_CHUNK_SIZE = 10L * 1024 * 1024
        private const val HTTP_NOT_FOUND = 404
        private val OCTET = "application/octet-stream".toMediaType()
    }
}
