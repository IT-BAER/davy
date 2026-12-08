package com.davy.data.remote.webdav

import com.davy.data.remote.tls.PinScope
import okhttp3.Credentials
import okhttp3.FormBody
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import org.json.JSONObject
import org.w3c.dom.Element
import java.io.Closeable
import java.io.IOException
import java.io.InputStream
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Singleton
import javax.xml.parsers.DocumentBuilderFactory

/** [pinScope]: the account whose certificate pins the requests may use, see [PinScope]. */
data class DavAuth(
    val username: String,
    val password: String,
    val pinScope: PinScope? = null,
)

/** One PROPFIND or SEARCH result. [url] is absolute; folders end with a slash. */
data class DavResource(
    val url: HttpUrl,
    val name: String,
    val isDir: Boolean,
    val size: Long,
    val mimeType: String?,
    val etag: String?,
    val lastModified: Long?,
    val fileId: String?,
    val permissions: String?
)

open class DavHttpException(val code: Int, message: String) : IOException(message)

/** HTTP 412: the server copy no longer has the ETag the request named. */
class PreconditionFailedException(message: String) : DavHttpException(412, message)

/** A GET response; [partial] is true for 206. Close it to release the connection. */
class DavDownload(
    private val response: Response,
    val partial: Boolean,
    val etag: String?,
    val totalLength: Long?
) : Closeable {
    val body: InputStream get() = response.body!!.byteStream()
    override fun close() = response.close()
}

/**
 * Blocking WebDAV (RFC 4918) file operations. Blocking on purpose: DocumentsProvider calls
 * arrive on binder threads and workers already run off the main thread.
 */
@Singleton
class WebDavFileClient(private val httpClient: OkHttpClient, private val transferTimeoutSeconds: Long) {

    @Inject constructor(httpClient: OkHttpClient) : this(httpClient, TRANSFER_TIMEOUT_SECONDS)

    /** MOVE and COPY of a large folder answer only when the server is done, often after the normal read timeout. */
    private val transferClient by lazy { httpClient.newBuilder().readTimeout(transferTimeoutSeconds, TimeUnit.SECONDS).build() }

    fun list(url: HttpUrl, auth: DavAuth, depth: Int = 1): List<DavResource> {
        val request = request(url, auth)
            .method("PROPFIND", PROPFIND_BODY.toRequestBody(XML))
            .header("Depth", depth.toString())
            .build()
        httpClient.newCall(request).execute().use { response ->
            if (response.code != 207) throw httpError(response, "PROPFIND")
            return parseMultistatus(url, response.body!!.byteStream())
        }
    }

    fun stat(url: HttpUrl, auth: DavAuth): DavResource? = try {
        list(url, auth, depth = 0).firstOrNull()
    } catch (e: DavHttpException) {
        if (e.code == 404) null else throw e
    }

    fun get(url: HttpUrl, auth: DavAuth, range: LongRange? = null, ifMatch: String? = null): DavDownload {
        val builder = request(url, auth).get()
        range?.let { builder.header("Range", "bytes=${it.first}-${it.last}") }
        ifMatch?.let { builder.header("If-Match", it) }
        val response = httpClient.newCall(builder.build()).execute()
        if (response.code != 200 && response.code != 206) {
            response.close()
            throw httpError(response, "GET")
        }
        val partial = response.code == 206
        val total = if (partial) {
            response.header("Content-Range")?.substringAfterLast('/')?.toLongOrNull()
        } else {
            response.body?.contentLength()?.takeIf { it >= 0 }
        }
        return DavDownload(response, partial, response.header("ETag"), total)
    }

    /** Uploads [body]; returns the new ETag when the server sends one. */
    fun put(url: HttpUrl, auth: DavAuth, body: RequestBody, ifMatch: String? = null, createOnly: Boolean = false): String? {
        val builder = request(url, auth).put(body)
        ifMatch?.let { builder.header("If-Match", it) }
        if (createOnly) builder.header("If-None-Match", "*")
        httpClient.newCall(builder.build()).execute().use { response ->
            if (!response.isSuccessful) throw httpError(response, "PUT")
            return response.header("ETag") ?: response.header("OC-ETag")
        }
    }

    fun mkcol(url: HttpUrl, auth: DavAuth, headers: Map<String, String> = emptyMap()) =
        simple(request(url, auth).method("MKCOL", null).apply { headers.forEach { (k, v) -> header(k, v) } }, "MKCOL")

    fun delete(url: HttpUrl, auth: DavAuth) = simple(request(url, auth).delete(), "DELETE")

    fun move(from: HttpUrl, to: HttpUrl, auth: DavAuth) = simple(transfer("MOVE", from, to, auth), "MOVE", transferClient)

    fun copy(from: HttpUrl, to: HttpUrl, auth: DavAuth) = simple(transfer("COPY", from, to, auth), "COPY", transferClient)

    /** RFC 5397 current-user-principal of [url], or null when the server does not report one. */
    fun currentUserPrincipal(url: HttpUrl, auth: DavAuth): HttpUrl? {
        val body = """<?xml version="1.0" encoding="UTF-8"?><d:propfind xmlns:d="DAV:"><d:prop><d:current-user-principal/></d:prop></d:propfind>"""
        val request = request(url, auth).method("PROPFIND", body.toRequestBody(XML)).header("Depth", "0").build()
        httpClient.newCall(request).execute().use { response ->
            if (response.code != 207) throw httpError(response, "PROPFIND")
            val doc = newDocumentBuilder().parse(response.body!!.byteStream())
            val principal = doc.getElementsByTagNameNS(DAV, "current-user-principal").item(0) as? Element ?: return null
            val href = principal.getElementsByTagNameNS(DAV, "href").item(0)?.textContent?.trim() ?: return null
            return url.resolve(href)
        }
    }

    /** True when OPTIONS advertises RFC 5323 basicsearch in the DASL header. A server without OPTIONS has no search. */
    fun supportsSearch(url: HttpUrl, auth: DavAuth): Boolean {
        val request = request(url, auth).method("OPTIONS", null).build()
        httpClient.newCall(request).execute().use { response ->
            if (response.code == 405 || response.code == 501) return false
            if (!response.isSuccessful) throw httpError(response, "OPTIONS")
            return response.headers("DASL").any { "basicsearch" in it.lowercase() }
        }
    }

    /** RFC 5323 SEARCH for names containing [query] below [scope] (a path relative to [davRoot]). */
    fun search(davRoot: HttpUrl, scope: String, query: String, auth: DavAuth, limit: Int = 100): List<DavResource> {
        val literal = "%" + xmlEscape(query.replace("%", "").replace("_", "")) + "%"
        val body = """
            <?xml version="1.0" encoding="UTF-8"?>
            <d:searchrequest xmlns:d="DAV:" xmlns:oc="http://owncloud.org/ns">
             <d:basicsearch>
              <d:select><d:prop>$PROPS</d:prop></d:select>
              <d:from><d:scope><d:href>${xmlEscape(scope)}</d:href><d:depth>infinity</d:depth></d:scope></d:from>
              <d:where><d:like><d:prop><d:displayname/></d:prop><d:literal>$literal</d:literal></d:like></d:where>
              <d:orderby/>
              <d:limit><d:nresults>$limit</d:nresults></d:limit>
             </d:basicsearch>
            </d:searchrequest>
        """.trimIndent()
        val request = request(davRoot, auth).method("SEARCH", body.toRequestBody(XML)).build()
        httpClient.newCall(request).execute().use { response ->
            if (response.code != 207) throw httpError(response, "SEARCH")
            return parseMultistatus(davRoot, response.body!!.byteStream())
        }
    }

    /** Nextcloud preview image of [fileId], at most [px] square; null when the server has none (404). */
    fun preview(server: HttpUrl, fileId: String, px: Int, auth: DavAuth): ByteArray? {
        val url = server.newBuilder().addPathSegments("index.php/core/preview")
            .addQueryParameter("fileId", fileId)
            .addQueryParameter("x", px.toString())
            .addQueryParameter("y", px.toString())
            .addQueryParameter("a", "1")
            .build()
        httpClient.newCall(request(url, auth).get().build()).execute().use { response ->
            if (response.code == 404) return null
            if (!response.isSuccessful) throw httpError(response, "Preview")
            return response.body!!.bytes()
        }
    }

    /**
     * URL of an existing read-only public link of [homePath] (a path in the user's home, as
     * Nextcloud's OCS API names files), or null. Read-only means no update, create or delete
     * bit; Nextcloud adds the share bit to such links (permissions 17).
     */
    fun findPublicLink(server: HttpUrl, homePath: String, auth: DavAuth): String? {
        val url = sharesUrl(server).newBuilder().addQueryParameter("path", homePath).build()
        val data = ocs(request(url, auth).get(), "Shares").optJSONArray("data") ?: return null
        for (i in 0 until data.length()) {
            val share = data.getJSONObject(i)
            if (share.optInt("share_type", -1) != SHARE_TYPE_LINK) continue
            if (share.optInt("permissions") and WRITE_PERMISSIONS != 0) continue
            if (share.isNull("url")) continue
            share.optString("url").takeIf { it.isNotEmpty() }?.let { return it }
        }
        return null
    }

    /** Creates a read-only public link of [homePath]; returns its URL. */
    fun createPublicLink(server: HttpUrl, homePath: String, auth: DavAuth, password: String?, expireDate: LocalDate?): String {
        val form = FormBody.Builder()
            .add("path", homePath)
            .add("shareType", SHARE_TYPE_LINK.toString())
            .add("permissions", "1")
        password?.takeIf { it.isNotEmpty() }?.let { form.add("password", it) }
        expireDate?.let { form.add("expireDate", it.toString()) }
        val data = ocs(request(sharesUrl(server), auth).post(form.build()), "Share").optJSONObject("data")
        // optString turns a JSON null into the text "null".
        return data?.takeUnless { it.isNull("url") }?.optString("url")?.takeIf { it.isNotEmpty() }
            ?: throw IOException("Share created without a link")
    }

    private fun sharesUrl(server: HttpUrl) = server.newBuilder().addPathSegments("ocs/v2.php/apps/files_sharing/api/v1/shares").build()

    /** Runs an OCS v2 call; a failure carries the server's own message (password policy, missing file). */
    private fun ocs(builder: Request.Builder, what: String): JSONObject {
        val request = builder.header("OCS-APIRequest", "true").header("Accept", "application/json").build()
        httpClient.newCall(request).execute().use { response ->
            val ocs = runCatching { JSONObject(response.body!!.string()).getJSONObject("ocs") }.getOrNull()
            val meta = ocs?.optJSONObject("meta")
            val status = meta?.optInt("statuscode", response.code) ?: response.code
            if (!response.isSuccessful || ocs == null || status !in 100..299) {
                val message = meta?.optString("message")?.takeIf { it.isNotEmpty() } ?: "$what failed: HTTP ${response.code}"
                throw DavHttpException(if (response.isSuccessful) status else response.code, message)
            }
            return ocs
        }
    }

    internal fun execute(builder: Request.Builder, what: String, client: OkHttpClient = httpClient): Response {
        val response = client.newCall(builder.build()).execute()
        if (!response.isSuccessful) {
            response.close()
            throw httpError(response, what)
        }
        return response
    }

    internal fun request(url: HttpUrl, auth: DavAuth): Request.Builder =
        Request
            .Builder()
            .url(url)
            .header("Authorization", Credentials.basic(auth.username, auth.password, Charsets.UTF_8))
            .apply { auth.pinScope?.let { tag(PinScope::class.java, it) } }

    private fun transfer(method: String, from: HttpUrl, to: HttpUrl, auth: DavAuth) =
        request(from, auth).method(method, null).header("Destination", to.toString()).header("Overwrite", "F")

    private fun simple(builder: Request.Builder, what: String, client: OkHttpClient = httpClient) {
        execute(builder, what, client).close()
    }

    private fun httpError(response: Response, what: String): DavHttpException {
        val message = "$what ${response.request.url.encodedPath} failed: HTTP ${response.code}"
        return if (response.code == 412) PreconditionFailedException(message) else DavHttpException(response.code, message)
    }

    companion object {
        private val XML = "application/xml; charset=utf-8".toMediaType()
        private const val PROPS =
            "<d:resourcetype/><d:getcontentlength/><d:getcontenttype/><d:getetag/><d:getlastmodified/><d:displayname/><oc:fileid/><oc:permissions/><oc:size/>"
        private const val PROPFIND_BODY =
            """<?xml version="1.0" encoding="UTF-8"?><d:propfind xmlns:d="DAV:" xmlns:oc="http://owncloud.org/ns"><d:prop>$PROPS</d:prop></d:propfind>"""
        private const val DAV = "DAV:"
        private const val SHARE_TYPE_LINK = 3
        private const val WRITE_PERMISSIONS = 2 or 4 or 8
        private const val OC = "http://owncloud.org/ns"
        private const val TRANSFER_TIMEOUT_SECONDS = 600L

        private fun xmlEscape(s: String) = s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")

        /** Namespace-aware DOM parse, so any prefix (d:, D:, none) works. Only 200 propstats count. */
        private fun newDocumentBuilder() = DocumentBuilderFactory.newInstance().apply {
            isNamespaceAware = true
            // Android's factory rejects this feature (and loads no external DTDs anyway); the JDK honors it.
            runCatching { setFeature("http://apache.org/xml/features/disallow-doctype-decl", true) }
        }.newDocumentBuilder()

        internal fun parseMultistatus(requestUrl: HttpUrl, stream: InputStream): List<DavResource> {
            val doc = newDocumentBuilder().parse(stream)
            val responses = doc.getElementsByTagNameNS(DAV, "response")
            return (0 until responses.length).mapNotNull { i -> parseResponse(requestUrl, responses.item(i) as Element) }
        }

        private fun parseResponse(requestUrl: HttpUrl, response: Element): DavResource? {
            val href = response.child(DAV, "href")?.textContent?.trim() ?: return null
            val url = requestUrl.resolve(href) ?: return null
            val props = response.childrenNS(DAV, "propstat")
                .filter { ps -> ps.child(DAV, "status")?.textContent?.contains(" 200") != false }
                .mapNotNull { it.child(DAV, "prop") }
            fun prop(ns: String, name: String) = props.firstNotNullOfOrNull { it.child(ns, name) }
            val isDir = prop(DAV, "resourcetype")?.child(DAV, "collection") != null || href.endsWith("/")
            val segments = url.pathSegments.filter { it.isNotEmpty() }
            return DavResource(
                url = url,
                name = segments.lastOrNull() ?: "",
                isDir = isDir,
                // oc:size is the folder total on Nextcloud and ownCloud.
                size = (prop(DAV, "getcontentlength") ?: prop(OC, "size").takeIf { isDir })?.textContent?.trim()?.toLongOrNull() ?: 0,
                mimeType = prop(DAV, "getcontenttype")?.textContent?.trim()?.substringBefore(';')?.takeIf { it.isNotEmpty() },
                etag = prop(DAV, "getetag")?.textContent?.trim()?.takeIf { it.isNotEmpty() },
                lastModified = prop(DAV, "getlastmodified")?.textContent?.trim()?.let(::parseHttpDate),
                fileId = prop(OC, "fileid")?.textContent?.trim()?.takeIf { it.isNotEmpty() },
                permissions = prop(OC, "permissions")?.textContent?.trim()?.takeIf { it.isNotEmpty() }
            )
        }

        private fun parseHttpDate(value: String): Long? = try {
            ZonedDateTime.parse(value, DateTimeFormatter.RFC_1123_DATE_TIME).toInstant().toEpochMilli()
        } catch (e: Exception) {
            null
        }

        private fun Element.childrenNS(ns: String, name: String): List<Element> {
            val nodes = getElementsByTagNameNS(ns, name)
            return (0 until nodes.length).map { nodes.item(it) as Element }.filter { it.parentNode == this }
        }

        private fun Element.child(ns: String, name: String): Element? = childrenNS(ns, name).firstOrNull()
    }
}

/** Mapping between server URLs and document paths, plus Nextcloud-specific URL rules. */
object DavPaths {

    /** Decoded path of [resource] below [base] without leading or trailing slash; null when outside. */
    fun relativePath(base: HttpUrl, resource: HttpUrl): String? {
        val baseSegments = base.pathSegments.filter { it.isNotEmpty() }
        val segments = resource.pathSegments.filter { it.isNotEmpty() }
        if (segments.size < baseSegments.size || segments.subList(0, baseSegments.size) != baseSegments) return null
        return segments.drop(baseSegments.size).joinToString("/")
    }

    /** URL of [path] below [base]; folders get their trailing slash from the caller via [dir]. */
    fun urlFor(base: HttpUrl, path: String, dir: Boolean = false): HttpUrl {
        val builder = base.newBuilder()
        if (base.pathSegments.lastOrNull() == "") builder.removePathSegment(base.pathSegments.size - 1)
        path.split('/').filter { it.isNotEmpty() }.forEach { builder.addPathSegment(it) }
        if (dir) builder.addPathSegment("")
        return builder.build()
    }

    fun parentPath(path: String): String = path.substringBeforeLast('/', "")

    /** [n] 1 is [name] itself; then "a (2).txt" for files and "a (2)" for folders. */
    fun numberedName(name: String, n: Int, isDir: Boolean): String {
        if (n <= 1) return name
        val dot = name.lastIndexOf('.')
        return if (!isDir && dot > 0) "${name.substring(0, dot)} ($n)${name.substring(dot)}" else "$name ($n)"
    }

    fun conflictName(name: String, time: LocalDateTime): String {
        val stamp = time.format(DateTimeFormatter.ofPattern("yyyy-MM-dd HHmm"))
        val dot = name.lastIndexOf('.')
        return if (dot > 0) "${name.substring(0, dot)} (conflict $stamp)${name.substring(dot)}" else "$name (conflict $stamp)"
    }

    /** For a Nextcloud files URL (.../remote.php/dav/files/<user>/): the DAV root and the user id. */
    fun nextcloudDavRoot(filesUrl: HttpUrl): Pair<HttpUrl, String>? {
        val segments = filesUrl.pathSegments.filter { it.isNotEmpty() }
        val i = segments.indexOf("remote.php")
        if (i < 0 || segments.getOrNull(i + 1) != "dav" || segments.getOrNull(i + 2) != "files") return null
        val user = segments.getOrNull(i + 3) ?: return null
        val root = filesUrl.newBuilder().encodedPath("/").apply {
            segments.take(i + 2).forEach { addPathSegment(it) }
            addPathSegment("")
        }.build()
        return root to user
    }

    /** For a Nextcloud files URL: the server address before remote.php, with trailing slash. */
    fun nextcloudServer(filesUrl: HttpUrl): HttpUrl? {
        val (davRoot, _) = nextcloudDavRoot(filesUrl) ?: return null
        return davRoot.resolve("../../")
    }

    /** [path] (relative to [filesUrl]) as a path in the Nextcloud user's home, with leading slash. */
    fun nextcloudHomePath(filesUrl: HttpUrl, path: String): String? {
        val (davRoot, user) = nextcloudDavRoot(filesUrl) ?: return null
        val home = urlFor(davRoot, "files/$user", dir = true)
        val relative = relativePath(home, urlFor(filesUrl, path)) ?: return null
        return "/$relative"
    }

    fun parse(url: String): HttpUrl? = url.toHttpUrlOrNull()
}
