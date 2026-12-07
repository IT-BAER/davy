package com.davy.data.remote.webdav

import com.google.common.truth.Truth.assertThat
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

class FilesDiscoveryTest {

    private lateinit var server: MockWebServer
    private lateinit var discovery: FilesDiscovery
    private val auth = DavAuth("alice@example.org", "secret")

    @BeforeEach
    fun setUp() {
        server = MockWebServer().apply { start() }
        discovery = FilesDiscovery(WebDavFileClient(OkHttpClient()))
    }

    @AfterEach
    fun tearDown() = server.shutdown()

    private fun xml(body: String) = MockResponse().setResponseCode(207)
        .setHeader("Content-Type", "application/xml")
        .setBody("""<?xml version="1.0"?><d:multistatus xmlns:d="DAV:">$body</d:multistatus>""")

    private fun collection(href: String) = xml(
        """<d:response><d:href>$href</d:href><d:propstat><d:prop><d:resourcetype><d:collection/></d:resourcetype></d:prop><d:status>HTTP/1.1 200 OK</d:status></d:propstat></d:response>"""
    )

    @Test
    fun `nextcloud base cuts the URL before remote php and keeps a subfolder`() {
        assertThat(FilesDiscovery.nextcloudBase("https://h.example/nc/remote.php/dav/")).isEqualTo("https://h.example/nc/".toHttpUrl())
        assertThat(FilesDiscovery.nextcloudBase("https://h.example/nc")).isEqualTo("https://h.example/nc/".toHttpUrl())
        assertThat(FilesDiscovery.nextcloudBase("https://h.example/index.php/apps/files")).isEqualTo("https://h.example/".toHttpUrl())
        assertThat(FilesDiscovery.nextcloudBase("not a url")).isNull()
    }

    @Test
    fun `nextcloud files URL uses the user id from current-user-principal, not the login name`() {
        server.enqueue(
            xml(
                """<d:response><d:href>/nc/remote.php/dav/</d:href><d:propstat><d:prop><d:current-user-principal><d:href>/nc/remote.php/dav/principals/users/alice%20x/</d:href></d:current-user-principal></d:prop><d:status>HTTP/1.1 200 OK</d:status></d:propstat></d:response>"""
            )
        )
        server.enqueue(collection("/nc/remote.php/dav/files/alice%20x/"))

        val url = discovery.discoverNextcloud(server.url("/nc").toString(), auth)

        assertThat(url!!.encodedPath).isEqualTo("/nc/remote.php/dav/files/alice%20x/")
        val principal = server.takeRequest()
        assertThat(principal.method).isEqualTo("PROPFIND")
        assertThat(principal.path).isEqualTo("/nc/remote.php/dav/")
        assertThat(principal.body.readUtf8()).contains("current-user-principal")
        assertThat(server.takeRequest().getHeader("Depth")).isEqualTo("0")
    }

    @Test
    fun `without a principal the login name is used, and a missing folder means not Nextcloud`() {
        server.enqueue(MockResponse().setResponseCode(404))
        server.enqueue(MockResponse().setResponseCode(404))

        assertThat(discovery.discoverNextcloud(server.url("/").toString(), auth)).isNull()

        server.takeRequest()
        assertThat(server.takeRequest().path).isEqualTo("/remote.php/dav/files/alice@example.org/")
    }

    @Test
    fun `validate accepts a collection and returns it with a trailing slash`() {
        server.enqueue(collection("/dav/files/"))

        assertThat(discovery.validate(server.url("/dav/files"), auth).encodedPath).isEqualTo("/dav/files/")
    }

    @Test
    fun `validate names the reason when the URL is not a usable folder`() {
        server.enqueue(xml("""<d:response><d:href>/a.txt</d:href><d:propstat><d:prop><d:resourcetype/></d:prop><d:status>HTTP/1.1 200 OK</d:status></d:propstat></d:response>"""))
        server.enqueue(MockResponse().setResponseCode(401))
        server.enqueue(MockResponse().setResponseCode(404))
        server.enqueue(MockResponse().setResponseCode(405))

        val reasons = listOf("/a.txt", "/x/", "/y/", "/z/").map { path ->
            assertThrows<FilesUrlException> { discovery.validate(server.url(path), auth) }.reason
        }

        assertThat(reasons).containsExactly(
            FilesUrlException.Reason.NOT_A_FOLDER,
            FilesUrlException.Reason.UNAUTHORIZED,
            FilesUrlException.Reason.NOT_FOUND,
            FilesUrlException.Reason.NOT_WEBDAV
        ).inOrder()
    }
}
