package com.davy.data.remote.webdav

import com.google.common.truth.Truth.assertThat
import okhttp3.HttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

import java.nio.file.Files

class WebDavFileClientTest {

    private lateinit var server: MockWebServer
    private lateinit var client: WebDavFileClient
    private lateinit var root: HttpUrl
    private val auth = DavAuth("alice", "secret")

    @BeforeEach
    fun setUp() {
        server = MockWebServer()
        server.start()
        client = WebDavFileClient(OkHttpClient())
        root = server.url("/remote.php/dav/files/alice/")
    }

    @AfterEach
    fun tearDown() {
        server.shutdown()
    }

    @Test
    fun `list parses prefixed multistatus with decoded names and properties`() {
        server.enqueue(MockResponse().setResponseCode(207).setBody(nextcloudListing()))

        val items = client.list(root.resolve("Docs/")!!, auth)

        val request = server.takeRequest()
        assertThat(request.method).isEqualTo("PROPFIND")
        assertThat(request.getHeader("Depth")).isEqualTo("1")
        assertThat(request.getHeader("Authorization")).startsWith("Basic ")
        assertThat(items).hasSize(3)
        val folder = items[0]
        assertThat(folder.isDir).isTrue()
        assertThat(DavPaths.relativePath(root, folder.url)).isEqualTo("Docs")
        val file = items.single { it.name == "Bericht März 2026.pdf" }
        assertThat(file.isDir).isFalse()
        assertThat(file.size).isEqualTo(48213)
        assertThat(file.mimeType).isEqualTo("application/pdf")
        assertThat(file.etag).isEqualTo("\"abc123\"")
        assertThat(file.lastModified).isEqualTo(1764686400000L) // Tue, 02 Dec 2025 14:40:00 GMT
        assertThat(file.fileId).isEqualTo("4711")
        assertThat(file.permissions).isEqualTo("RGDNVW")
        assertThat(DavPaths.relativePath(root, file.url)).isEqualTo("Docs/Bericht März 2026.pdf")
        assertThat(items.single { it.name == "Sub" }.isDir).isTrue()
    }

    @Test
    fun `list parses default-namespace multistatus without prefixes`() {
        server.enqueue(MockResponse().setResponseCode(207).setBody(unprefixedListing()))

        val items = client.list(root, auth)

        assertThat(items.map { it.name }).containsExactly("alice", "a b.txt")
        assertThat(items[1].size).isEqualTo(5)
        assertThat(items[1].etag).isEqualTo("\"e1\"")
    }

    @Test
    fun `stat returns null on 404`() {
        server.enqueue(MockResponse().setResponseCode(404))

        assertThat(client.stat(root.resolve("missing.txt")!!, auth)).isNull()
        assertThat(server.takeRequest().getHeader("Depth")).isEqualTo("0")
    }

    @Test
    fun `range get reports partial content`() {
        server.enqueue(
            MockResponse().setResponseCode(206).setBody("3456")
                .setHeader("Content-Range", "bytes 3-6/10").setHeader("ETag", "\"v1\"")
        )

        client.get(root.resolve("f.bin")!!, auth, range = 3L..6L, ifMatch = "\"v1\"").use { dl ->
            assertThat(dl.partial).isTrue()
            assertThat(dl.totalLength).isEqualTo(10)
            assertThat(dl.body.readBytes().decodeToString()).isEqualTo("3456")
        }
        val request = server.takeRequest()
        assertThat(request.getHeader("Range")).isEqualTo("bytes=3-6")
        assertThat(request.getHeader("If-Match")).isEqualTo("\"v1\"")
    }

    @Test
    fun `range get on a server that ignores ranges reports full content`() {
        server.enqueue(MockResponse().setResponseCode(200).setBody("0123456789"))

        client.get(root.resolve("f.bin")!!, auth, range = 3L..6L).use { dl ->
            assertThat(dl.partial).isFalse()
            assertThat(dl.totalLength).isEqualTo(10)
        }
    }

    @Test
    fun `get of a changed file throws precondition failed`() {
        server.enqueue(MockResponse().setResponseCode(412))

        assertThrows<PreconditionFailedException> { client.get(root.resolve("f.bin")!!, auth, ifMatch = "\"old\"").close() }
    }

    @Test
    fun `put with stale etag throws precondition failed`() {
        server.enqueue(MockResponse().setResponseCode(412))

        assertThrows<PreconditionFailedException> {
            client.put(root.resolve("a.txt")!!, auth, "x".toRequestBody(TEXT), ifMatch = "\"old\"")
        }
        assertThat(server.takeRequest().getHeader("If-Match")).isEqualTo("\"old\"")
    }

    @Test
    fun `put of a new file sends If-None-Match and returns the new etag`() {
        server.enqueue(MockResponse().setResponseCode(201).setHeader("ETag", "\"n1\""))

        val etag = client.put(root.resolve("new.txt")!!, auth, "x".toRequestBody(TEXT), createOnly = true)

        assertThat(etag).isEqualTo("\"n1\"")
        assertThat(server.takeRequest().getHeader("If-None-Match")).isEqualTo("*")
    }

    @Test
    fun `move and copy send absolute destination without overwrite`() {
        server.enqueue(MockResponse().setResponseCode(201))
        server.enqueue(MockResponse().setResponseCode(201))
        val from = root.resolve("a b.txt")!!
        val to = DavPaths.urlFor(root, "Docs/ä.txt")

        client.move(from, to, auth)
        client.copy(from, to, auth)

        val move = server.takeRequest()
        assertThat(move.method).isEqualTo("MOVE")
        assertThat(move.getHeader("Destination")).isEqualTo(to.toString())
        assertThat(move.getHeader("Overwrite")).isEqualTo("F")
        assertThat(server.takeRequest().method).isEqualTo("COPY")
    }

    @Test
    fun `mkcol and delete fail with the http status`() {
        server.enqueue(MockResponse().setResponseCode(201))
        server.enqueue(MockResponse().setResponseCode(403))

        client.mkcol(root.resolve("New/")!!, auth)
        val e = assertThrows<DavHttpException> { client.delete(root.resolve("x")!!, auth) }

        assertThat(server.takeRequest().method).isEqualTo("MKCOL")
        assertThat(server.takeRequest().method).isEqualTo("DELETE")
        assertThat(e.code).isEqualTo(403)
    }

    @Test
    fun `search support follows the DASL header`() {
        server.enqueue(MockResponse().setResponseCode(200).setHeader("DASL", "<DAV:basicsearch>"))
        server.enqueue(MockResponse().setResponseCode(200))

        assertThat(client.supportsSearch(root, auth)).isTrue()
        assertThat(client.supportsSearch(root, auth)).isFalse()
        assertThat(server.takeRequest().method).isEqualTo("OPTIONS")
    }

    @Test
    fun `search sends basicsearch on displayname within the user scope`() {
        server.enqueue(MockResponse().setResponseCode(207).setBody(searchResult()))
        val davRoot = server.url("/remote.php/dav/")

        val hits = client.search(davRoot, "/files/alice", "bericht", auth)

        val request = server.takeRequest()
        val body = request.body.readUtf8()
        assertThat(request.method).isEqualTo("SEARCH")
        assertThat(body).contains("basicsearch")
        assertThat(body).contains("<d:href>/files/alice</d:href>")
        assertThat(body).contains("%bericht%")
        assertThat(hits.map { it.name }).containsExactly("Bericht.pdf")
    }

    @Test
    fun `chunked upload creates the upload folder, sends numbered chunks and assembles`() {
        repeat(5) { server.enqueue(MockResponse().setResponseCode(201).setHeader("ETag", "\"final\"")) }
        val source = Files.createTempFile("davy", ".bin").toFile().apply { writeBytes(ByteArray(25) { it.toByte() }) }
        val destination = root.resolve("big.bin")!!

        val etag = ChunkedUploader(client).upload(destination, server.url("/remote.php/dav/uploads/alice/"), source, auth, chunkSize = 10)

        val mkcol = server.takeRequest()
        assertThat(mkcol.method).isEqualTo("MKCOL")
        assertThat(mkcol.getHeader("Destination")).isEqualTo(destination.toString())
        val chunks = (1..3).map { server.takeRequest() }
        assertThat(chunks.map { it.path!!.substringAfterLast('/') }).containsExactly("00001", "00002", "00003").inOrder()
        assertThat(chunks.map { it.bodySize }).containsExactly(10L, 10L, 5L).inOrder()
        assertThat(chunks[0].getHeader("OC-Total-Length")).isEqualTo("25")
        val assemble = server.takeRequest()
        assertThat(assemble.method).isEqualTo("MOVE")
        assertThat(assemble.path).endsWith("/.file")
        assertThat(assemble.getHeader("Destination")).isEqualTo(destination.toString())
        assertThat(etag).isEqualTo("\"final\"")
        source.delete()
    }

    private fun stat(href: String, etag: String) = MockResponse().setResponseCode(207).setBody(
        """<?xml version="1.0"?><d:multistatus xmlns:d="DAV:"><d:response><d:href>$href</d:href><d:propstat><d:prop>""" +
            """<d:resourcetype/><d:getcontentlength>25</d:getcontentlength><d:getetag>$etag</d:getetag></d:prop>""" +
            """<d:status>HTTP/1.1 200 OK</d:status></d:propstat></d:response></d:multistatus>"""
    )

    @Test
    fun `RV12-C1 a chunked update makes the server check the destination ETag on the MOVE`() {
        val destination = root.resolve("my big.bin")!!
        server.enqueue(stat(destination.encodedPath, "\"e1\""))
        repeat(4) { server.enqueue(MockResponse().setResponseCode(201)) }
        server.enqueue(stat(destination.encodedPath, "\"e1\""))
        server.enqueue(MockResponse().setResponseCode(204).setHeader("ETag", "\"n1\""))
        val source = Files.createTempFile("davy", ".bin").toFile().apply { writeBytes(ByteArray(25) { it.toByte() }) }

        ChunkedUploader(client).upload(destination, server.url("/remote.php/dav/uploads/alice/"), source, auth, chunkSize = 10, ifMatch = "\"e1\"")

        val move = List(7) { server.takeRequest() }.last()
        assertThat(move.method).isEqualTo("MOVE")
        assertThat(move.getHeader("If")).isEqualTo("</remote.php/dav/files/alice/my%20big.bin> ([\"e1\"])")
        assertThat(move.getHeader("If-Match")).isNull()
        source.delete()
    }

    @Test
    fun `RV12-C1 a MOVE the server refuses with 412 fails the upload and removes the upload folder`() {
        val destination = root.resolve("big.bin")!!
        server.enqueue(stat(destination.encodedPath, "\"e1\""))
        repeat(4) { server.enqueue(MockResponse().setResponseCode(201)) }
        server.enqueue(stat(destination.encodedPath, "\"e1\""))
        server.enqueue(MockResponse().setResponseCode(412))
        server.enqueue(MockResponse().setResponseCode(204))
        val source = Files.createTempFile("davy", ".bin").toFile().apply { writeBytes(ByteArray(25) { it.toByte() }) }

        assertThrows<PreconditionFailedException> {
            ChunkedUploader(client).upload(destination, server.url("/remote.php/dav/uploads/alice/"), source, auth, chunkSize = 10, ifMatch = "\"e1\"")
        }

        val requests = List(8) { server.takeRequest() }
        assertThat(requests[6].method).isEqualTo("MOVE")
        assertThat(requests[7].method).isEqualTo("DELETE")
        assertThat(requests[7].path).isEqualTo(requests[1].path)
        source.delete()
    }

    @Test
    fun `RV12-M1 a MOVE answered 404 because the checked destination was deleted counts as changed`() {
        val destination = root.resolve("big.bin")!!
        server.enqueue(stat(destination.encodedPath, "\"e1\""))
        repeat(4) { server.enqueue(MockResponse().setResponseCode(201)) }
        server.enqueue(stat(destination.encodedPath, "\"e1\""))
        server.enqueue(MockResponse().setResponseCode(404))
        server.enqueue(MockResponse().setResponseCode(404))
        server.enqueue(MockResponse().setResponseCode(204))
        val source = Files.createTempFile("davy", ".bin").toFile().apply { writeBytes(ByteArray(25) { it.toByte() }) }

        assertThrows<PreconditionFailedException> {
            ChunkedUploader(client).upload(destination, server.url("/remote.php/dav/uploads/alice/"), source, auth, chunkSize = 10, ifMatch = "\"e1\"")
        }

        val requests = List(9) { server.takeRequest() }
        assertThat(requests[7].method).isEqualTo("PROPFIND")
        assertThat(requests[8].method).isEqualTo("DELETE")
        source.delete()
    }

    @Test
    fun `RV12-M1 a MOVE answered 404 while the destination exists stays a 404`() {
        val destination = root.resolve("big.bin")!!
        server.enqueue(stat(destination.encodedPath, "\"e1\""))
        repeat(4) { server.enqueue(MockResponse().setResponseCode(201)) }
        server.enqueue(stat(destination.encodedPath, "\"e1\""))
        server.enqueue(MockResponse().setResponseCode(404))
        server.enqueue(stat(destination.encodedPath, "\"e1\""))
        server.enqueue(MockResponse().setResponseCode(204))
        val source = Files.createTempFile("davy", ".bin").toFile().apply { writeBytes(ByteArray(25) { it.toByte() }) }

        val e = assertThrows<DavHttpException> {
            ChunkedUploader(client).upload(destination, server.url("/remote.php/dav/uploads/alice/"), source, auth, chunkSize = 10, ifMatch = "\"e1\"")
        }

        assertThat(e).isNotInstanceOf(PreconditionFailedException::class.java)
        assertThat(e.code).isEqualTo(404)
        source.delete()
    }

    @Test
    fun `conflict name keeps the extension`() {
        val time = java.time.LocalDateTime.of(2026, 12, 7, 23, 5)

        assertThat(DavPaths.conflictName("Bericht.final.pdf", time)).isEqualTo("Bericht.final (conflict 2026-12-07 2305).pdf")
        assertThat(DavPaths.conflictName("README", time)).isEqualTo("README (conflict 2026-12-07 2305)")
    }

    @Test
    fun `nextcloud dav root and user come from the files url`() {
        val (davRoot, user) = DavPaths.nextcloudDavRoot(server.url("/nc/remote.php/dav/files/alice%40x/"))!!

        assertThat(davRoot.encodedPath).isEqualTo("/nc/remote.php/dav/")
        assertThat(user).isEqualTo("alice@x")
        assertThat(DavPaths.nextcloudDavRoot(server.url("/webdav/"))).isNull()
    }

    @Test
    fun `nextcloud server and home path come from the files url with install prefix and subfolder`() {
        val filesUrl = server.url("/nextcloud/remote.php/dav/files/alice/Work/")

        assertThat(DavPaths.nextcloudServer(filesUrl)!!.encodedPath).isEqualTo("/nextcloud/")
        assertThat(DavPaths.nextcloudHomePath(filesUrl, "Docs/Bericht März.pdf")).isEqualTo("/Work/Docs/Bericht März.pdf")
        assertThat(DavPaths.nextcloudHomePath(server.url("/remote.php/dav/files/alice/"), "a.txt")).isEqualTo("/a.txt")
        assertThat(DavPaths.nextcloudServer(server.url("/webdav/"))).isNull()
    }

    @Test
    fun `preview asks the nextcloud preview endpoint and returns null on 404`() {
        server.enqueue(MockResponse().setResponseCode(200).setHeader("Content-Type", "image/jpeg").setBody("JPEG"))
        server.enqueue(MockResponse().setResponseCode(404).setBody("[]"))
        val ncServer = server.url("/nextcloud/")

        val bytes = client.preview(ncServer, "18", 256, auth)
        val none = client.preview(ncServer, "11", 256, auth)

        val request = server.takeRequest()
        assertThat(request.requestUrl!!.encodedPath).isEqualTo("/nextcloud/index.php/core/preview")
        assertThat(request.requestUrl!!.queryParameter("fileId")).isEqualTo("18")
        assertThat(request.requestUrl!!.queryParameter("x")).isEqualTo("256")
        assertThat(request.requestUrl!!.queryParameter("y")).isEqualTo("256")
        assertThat(request.requestUrl!!.queryParameter("a")).isEqualTo("1")
        assertThat(request.getHeader("Authorization")).startsWith("Basic ")
        assertThat(String(bytes!!)).isEqualTo("JPEG")
        assertThat(none).isNull()
    }

    @Test
    fun `existing read-only public link is found, other shares are ignored`() {
        // Nextcloud stores a read-only link as permissions 17 (read + share).
        server.enqueue(MockResponse().setResponseCode(200).setBody(ocsShares(
            share(type = 0, permissions = 19, url = null),
            share(type = 3, permissions = 19, url = "https://cloud.example/s/editable"),
            share(type = 3, permissions = 17, url = "https://cloud.example/s/iExWM2Rj92atatW"),
        )))
        server.enqueue(MockResponse().setResponseCode(200).setBody(ocsShares()))

        val found = client.findPublicLink(server.url("/nextcloud/"), "/Photos/Birdie.jpg", auth)
        val none = client.findPublicLink(server.url("/nextcloud/"), "/Photos/Other.jpg", auth)

        val request = server.takeRequest()
        assertThat(request.method).isEqualTo("GET")
        assertThat(request.requestUrl!!.encodedPath).isEqualTo("/nextcloud/ocs/v2.php/apps/files_sharing/api/v1/shares")
        assertThat(request.requestUrl!!.queryParameter("path")).isEqualTo("/Photos/Birdie.jpg")
        assertThat(request.getHeader("OCS-APIRequest")).isEqualTo("true")
        assertThat(found).isEqualTo("https://cloud.example/s/iExWM2Rj92atatW")
        assertThat(none).isNull()
    }

    @Test
    fun `public link is created read-only with optional password and expiry`() {
        server.enqueue(MockResponse().setResponseCode(200).setBody(
            """{"ocs":{"meta":{"status":"ok","statuscode":200,"message":"OK"},"data":${share(3, 17, "https://cloud.example/s/new")}}}"""
        ))
        server.enqueue(MockResponse().setResponseCode(200).setBody(
            """{"ocs":{"meta":{"status":"ok","statuscode":200,"message":"OK"},"data":${share(3, 17, "https://cloud.example/s/plain")}}}"""
        ))

        val url = client.createPublicLink(server.url("/"), "/Docs/a b.pdf", auth, password = "pw&1", expireDate = java.time.LocalDate.of(2027, 1, 5))
        client.createPublicLink(server.url("/"), "/Docs/c.pdf", auth, password = null, expireDate = null)

        val request = server.takeRequest()
        val form = request.body.readUtf8()
        assertThat(request.method).isEqualTo("POST")
        assertThat(request.getHeader("OCS-APIRequest")).isEqualTo("true")
        assertThat(form).contains("path=%2FDocs%2Fa%20b.pdf")
        assertThat(form).contains("shareType=3")
        assertThat(form).contains("permissions=1")
        assertThat(form).contains("password=pw%261")
        assertThat(form).contains("expireDate=2027-01-05")
        assertThat(url).isEqualTo("https://cloud.example/s/new")
        val plain = server.takeRequest().body.readUtf8()
        assertThat(plain).doesNotContain("password")
        assertThat(plain).doesNotContain("expireDate")
    }

    @Test
    fun `ocs errors carry the server message`() {
        server.enqueue(MockResponse().setResponseCode(404).setBody(
            """{"ocs":{"meta":{"status":"failure","statuscode":404,"message":"Wrong path, file\/folder does not exist"},"data":[]}}"""
        ))
        server.enqueue(MockResponse().setResponseCode(400).setBody(
            """{"ocs":{"meta":{"status":"failure","statuscode":400,"message":"Passwords are enforced for link and mail shares"},"data":[]}}"""
        ))

        val missing = assertThrows<DavHttpException> { client.findPublicLink(server.url("/"), "/nope.txt", auth) }
        val policy = assertThrows<DavHttpException> { client.createPublicLink(server.url("/"), "/a.txt", auth, null, null) }

        assertThat(missing.code).isEqualTo(404)
        assertThat(missing.message).isEqualTo("Wrong path, file/folder does not exist")
        assertThat(policy.code).isEqualTo(400)
        assertThat(policy.message).isEqualTo("Passwords are enforced for link and mail shares")
    }

    private fun share(type: Int, permissions: Int, url: String?) =
        """{"id":"1","share_type":$type,"uid_owner":"alice","permissions":$permissions,"expiration":null,"token":"t","path":"\/Photos\/Birdie.jpg","item_type":"file","mimetype":"image\/jpeg","share_with":null,"password":null,"url":${url?.let { "\"${it.replace("/", "\\/")}\"" } ?: "null"},"hide_download":0}"""

    private fun ocsShares(vararg shares: String) =
        """{"ocs":{"meta":{"status":"ok","statuscode":200,"message":"OK"},"data":[${shares.joinToString(",")}]}}"""

    private fun nextcloudListing() = """
        <?xml version="1.0"?>
        <d:multistatus xmlns:d="DAV:" xmlns:oc="http://owncloud.org/ns" xmlns:nc="http://nextcloud.org/ns">
         <d:response><d:href>/remote.php/dav/files/alice/Docs/</d:href>
          <d:propstat><d:prop><d:resourcetype><d:collection/></d:resourcetype><d:getetag>"dir1"</d:getetag></d:prop><d:status>HTTP/1.1 200 OK</d:status></d:propstat>
         </d:response>
         <d:response><d:href>/remote.php/dav/files/alice/Docs/Bericht%20M%C3%A4rz%202026.pdf</d:href>
          <d:propstat><d:prop>
            <d:resourcetype/><d:getcontentlength>48213</d:getcontentlength><d:getcontenttype>application/pdf</d:getcontenttype>
            <d:getetag>"abc123"</d:getetag><d:getlastmodified>Tue, 02 Dec 2025 14:40:00 GMT</d:getlastmodified>
            <oc:fileid>4711</oc:fileid><oc:permissions>RGDNVW</oc:permissions>
          </d:prop><d:status>HTTP/1.1 200 OK</d:status></d:propstat>
          <d:propstat><d:prop><nc:has-preview/></d:prop><d:status>HTTP/1.1 404 Not Found</d:status></d:propstat>
         </d:response>
         <d:response><d:href>/remote.php/dav/files/alice/Docs/Sub/</d:href>
          <d:propstat><d:prop><d:resourcetype><d:collection/></d:resourcetype></d:prop><d:status>HTTP/1.1 200 OK</d:status></d:propstat>
         </d:response>
        </d:multistatus>
    """.trimIndent()

    private fun unprefixedListing() = """
        <?xml version="1.0" encoding="utf-8"?>
        <multistatus xmlns="DAV:">
         <response><href>${root.encodedPath}</href><propstat><prop><resourcetype><collection/></resourcetype></prop><status>HTTP/1.1 200 OK</status></propstat></response>
         <response><href>${root}a%20b.txt</href><propstat><prop><resourcetype/><getcontentlength>5</getcontentlength><getetag>"e1"</getetag></prop><status>HTTP/1.1 200 OK</status></propstat></response>
        </multistatus>
    """.trimIndent()

    private fun searchResult() = """
        <?xml version="1.0"?>
        <d:multistatus xmlns:d="DAV:">
         <d:response><d:href>/remote.php/dav/files/alice/Docs/Bericht.pdf</d:href>
          <d:propstat><d:prop><d:resourcetype/><d:getcontentlength>3</d:getcontentlength></d:prop><d:status>HTTP/1.1 200 OK</d:status></d:propstat>
         </d:response>
        </d:multistatus>
    """.trimIndent()

    private companion object {
        val TEXT = "text/plain".toMediaType()
    }
}
