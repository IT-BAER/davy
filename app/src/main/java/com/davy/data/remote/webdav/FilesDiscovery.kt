package com.davy.data.remote.webdav

import com.davy.data.remote.tls.findUntrustedCertificate
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.io.IOException
import javax.inject.Inject
import javax.inject.Singleton

/** Why a URL cannot be used as a files root. The UI maps [reason] to a message. */
class FilesUrlException(val reason: Reason, cause: Throwable? = null) : IOException(reason.name, cause) {
    enum class Reason { NOT_FOUND, NOT_A_FOLDER, UNAUTHORIZED, NOT_WEBDAV, CONNECTION }
}

/** Finds and validates the WebDAV files root of an account (spec R2 to R4). Blocking. */
@Singleton
class FilesDiscovery @Inject constructor(private val client: WebDavFileClient) {

    /**
     * Nextcloud files root `remote.php/dav/files/<user id>/`, or null when the server does not
     * serve it. The user id comes from current-user-principal, because e-mail logins differ from it.
     * An untrusted certificate is rethrown so the caller can ask the user.
     */
    fun discoverNextcloud(serverUrl: String, auth: DavAuth): HttpUrl? {
        val base = nextcloudBase(serverUrl) ?: return null
        val davRoot = DavPaths.urlFor(base, "remote.php/dav", dir = true)
        val userId = try {
            client.currentUserPrincipal(davRoot, auth)?.let(::userIdFromPrincipal)
        } catch (e: IOException) {
            e.findUntrustedCertificate()?.let { throw it }
            null
        } ?: auth.username
        val files = DavPaths.urlFor(davRoot, "files/$userId", dir = true)
        return try {
            validate(files, auth)
        } catch (e: FilesUrlException) {
            e.findUntrustedCertificate()?.let { throw it }
            null
        }
    }

    /** PROPFIND Depth 0 must answer 207 with a collection. Returns [url] with a trailing slash. */
    fun validate(url: HttpUrl, auth: DavAuth): HttpUrl {
        val dirUrl = if (url.encodedPath.endsWith("/")) url else url.newBuilder().addPathSegment("").build()
        val resource = try {
            client.stat(url, auth)
        } catch (e: DavHttpException) {
            throw FilesUrlException(
                when (e.code) {
                    401, 403 -> FilesUrlException.Reason.UNAUTHORIZED
                    404 -> FilesUrlException.Reason.NOT_FOUND
                    else -> FilesUrlException.Reason.NOT_WEBDAV
                }, e
            )
        } catch (e: IOException) {
            e.findUntrustedCertificate()?.let { throw it }
            throw FilesUrlException(FilesUrlException.Reason.CONNECTION, e)
        } catch (e: Exception) {
            // A non-XML 207 or another parse failure: the server does not speak WebDAV here.
            throw FilesUrlException(FilesUrlException.Reason.NOT_WEBDAV, e)
        } ?: throw FilesUrlException(FilesUrlException.Reason.NOT_FOUND)
        if (!resource.isDir) throw FilesUrlException(FilesUrlException.Reason.NOT_A_FOLDER)
        return dirUrl
    }

    companion object {
        /** The Nextcloud base URL: [serverUrl] cut before remote.php or index.php, with a trailing slash. */
        fun nextcloudBase(serverUrl: String): HttpUrl? {
            val url = serverUrl.trim().toHttpUrlOrNull() ?: return null
            val segments = url.pathSegments.filter { it.isNotEmpty() }
            val cut = segments.indexOfFirst { it == "remote.php" || it == "index.php" }.let { if (it < 0) segments.size else it }
            return url.newBuilder().encodedPath("/").query(null).fragment(null).apply {
                segments.take(cut).forEach { addPathSegment(it) }
                if (cut > 0) addPathSegment("")
            }.build()
        }

        /** "…/principals/users/<id>/" to the decoded id. */
        fun userIdFromPrincipal(principal: HttpUrl): String? {
            val segments = principal.pathSegments.filter { it.isNotEmpty() }
            val i = segments.indexOf("principals")
            return if (i >= 0 && segments.getOrNull(i + 1) == "users") segments.getOrNull(i + 2) else null
        }
    }
}
