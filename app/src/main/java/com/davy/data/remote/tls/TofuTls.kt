package com.davy.data.remote.tls

import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Response
import okhttp3.internal.tls.OkHostnameVerifier
import java.net.Socket
import java.security.KeyStore
import java.security.MessageDigest
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import java.util.concurrent.ConcurrentHashMap
import javax.net.ssl.HostnameVerifier
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLEngine
import javax.net.ssl.SSLPeerUnverifiedException
import javax.net.ssl.SSLSession
import javax.net.ssl.SSLSocket
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509ExtendedTrustManager
import javax.net.ssl.X509TrustManager

/** Fingerprints (see [sha256Fingerprint]) the user accepted for a host. */
fun interface PinLookup {
    /** Pins [scope] may use for [host]. */
    fun pinsForHost(host: String, scope: PinScope): Set<String>
}

/**
 * A server certificate the platform does not trust and no stored pin covers.
 * [previousFingerprint] is set when the host has a pin for a different certificate.
 */
class UntrustedCertificateException(
    val host: String,
    /** Peer port of the rejected connection, -1 when unknown. */
    val port: Int,
    val certificate: X509Certificate,
    val fingerprint: String,
    val previousFingerprint: String?,
    cause: Throwable?
) : CertificateException("Untrusted certificate for $host: $fingerprint", cause)

/** Walks the cause chain of a failed request for a TOFU rejection. */
fun Throwable.findUntrustedCertificate(): UntrustedCertificateException? {
    var t: Throwable? = this
    while (t != null) {
        if (t is UntrustedCertificateException) return t
        t = t.cause
    }
    return null
}

/** SHA-256 of the DER certificate, upper-case hex with colons. */
fun sha256Fingerprint(cert: X509Certificate): String =
    MessageDigest.getInstance("SHA-256").digest(cert.encoded).joinToString(":") { "%02X".format(it) }

/**
 * Trust on first use for self-signed servers. The platform trust manager decides first, so
 * CA-valid servers behave exactly as without this class. Only when the platform rejects a
 * chain is the leaf fingerprint compared with the pins the request's [PinScope] holds for the host.
 */
object TofuTls {

    fun install(
        builder: OkHttpClient.Builder,
        pins: PinLookup,
        platform: X509TrustManager = platformTrustManager()
    ): OkHttpClient.Builder {
        val pinned = ConcurrentHashMap.newKeySet<String>()
        val trustManager = TofuTrustManager(platform, pins, pinned)
        val context = SSLContext.getInstance("TLS").apply { init(null, arrayOf(trustManager), null) }
        return builder
            .addInterceptor { chain -> PinScope.on(PinScope.of(chain.request())) { chain.proceed(chain.request()) } }
            .addNetworkInterceptor(PinnedConnectionCheck(pins, pinned))
            .sslSocketFactory(context.socketFactory, trustManager)
            .hostnameVerifier(PinnedHostnameVerifier(pins, pinned))
    }

    fun platformTrustManager(): X509TrustManager {
        val factory = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm())
        factory.init(null as KeyStore?)
        return factory.trustManagers.filterIsInstance<X509TrustManager>().first()
    }
}

/** [pinned] collects the fingerprints a pin let through, see [PinnedConnectionCheck]. */
private class TofuTrustManager(
    private val platform: X509TrustManager,
    private val pins: PinLookup,
    private val pinned: MutableSet<String>,
) : X509ExtendedTrustManager() {

    // The connection goes to the platform: under a domain-config Android rejects the host-unaware check.
    override fun checkServerTrusted(chain: Array<X509Certificate>, authType: String, socket: Socket?) {
        val session = (socket as? SSLSocket)?.handshakeSession
        check(chain, session?.peerHost, session?.peerPort ?: -1) {
            (platform as? X509ExtendedTrustManager)?.checkServerTrusted(chain, authType, socket) ?: platform.checkServerTrusted(chain, authType)
        }
    }

    override fun checkServerTrusted(chain: Array<X509Certificate>, authType: String, engine: SSLEngine?) =
        check(chain, engine?.peerHost, engine?.peerPort ?: -1) {
            (platform as? X509ExtendedTrustManager)?.checkServerTrusted(chain, authType, engine) ?: platform.checkServerTrusted(chain, authType)
        }

    override fun checkServerTrusted(chain: Array<X509Certificate>, authType: String) =
        check(chain, null, -1) { platform.checkServerTrusted(chain, authType) }

    private fun check(chain: Array<X509Certificate>, host: String?, port: Int, platformCheck: () -> Unit) {
        try {
            platformCheck()
        } catch (e: CertificateException) {
            val leaf = chain.firstOrNull() ?: throw e
            val fingerprint = sha256Fingerprint(leaf)
            val hostPins = host?.let { pins.pinsForHost(it, PinScope.current() ?: PinScope.Setup) }.orEmpty()
            if (fingerprint in hostPins) {
                pinned += fingerprint
                return
            }
            throw UntrustedCertificateException(host ?: "", port, leaf, fingerprint, hostPins.firstOrNull(), e)
        }
    }

    override fun checkClientTrusted(chain: Array<X509Certificate>, authType: String, socket: Socket?) =
        platform.checkClientTrusted(chain, authType)

    override fun checkClientTrusted(chain: Array<X509Certificate>, authType: String, engine: SSLEngine?) =
        platform.checkClientTrusted(chain, authType)

    override fun checkClientTrusted(chain: Array<X509Certificate>, authType: String) =
        platform.checkClientTrusted(chain, authType)

    override fun getAcceptedIssuers(): Array<X509Certificate> = platform.acceptedIssuers
}

/**
 * Standard hostname check, except for a certificate the user pinned for this host:
 * self-signed NAS certificates often name another host or only an IP address.
 */
private class PinnedHostnameVerifier(
    private val pins: PinLookup,
    private val pinned: MutableSet<String>,
) : HostnameVerifier {
    override fun verify(hostname: String, session: SSLSession): Boolean {
        if (OkHostnameVerifier.verify(hostname, session)) return true
        val leaf = session.peerCertificates.firstOrNull() as? X509Certificate ?: return false
        val fingerprint = sha256Fingerprint(leaf)
        val trusted = fingerprint in pins.pinsForHost(hostname, PinScope.current() ?: PinScope.Setup)
        if (trusted) pinned += fingerprint
        // Pinned by another scope, seen again on a resumed session: PinnedConnectionCheck rejects each request
        // of this scope with the certificate, so it can ask to trust it instead of failing on the host name.
        return trusted || fingerprint in pinned
    }
}

/**
 * A pooled or resumed connection skips the handshake checks. Each request on a connection a pin let
 * through therefore needs that pin in its own [PinScope]: one account's trust never carries another's
 * credentials.
 */
private class PinnedConnectionCheck(
    private val pins: PinLookup,
    private val pinned: Set<String>,
) : Interceptor {
    override fun intercept(chain: Interceptor.Chain): Response {
        val request = chain.request()
        // Raw session chain: OkHttp's handshake cleans it against trusted roots, which drops a self-signed leaf.
        val session = if (pinned.isEmpty()) null else (chain.connection()?.socket() as? SSLSocket)?.session
        val leaf = session?.peerCertificates?.firstOrNull() as? X509Certificate
        if (leaf != null) {
            val fingerprint = sha256Fingerprint(leaf)
            val url = request.url
            val scopePins = if (fingerprint in pinned) pins.pinsForHost(url.host, PinScope.of(request)) else null
            if (scopePins != null && fingerprint !in scopePins) {
                val previous = scopePins.firstOrNull()
                val untrusted = UntrustedCertificateException(url.host, url.port, leaf, fingerprint, previous, null)
                // Not retried by OkHttp, unlike other IOExceptions.
                throw SSLPeerUnverifiedException(untrusted.message).apply { initCause(untrusted) }
            }
        }
        return chain.proceed(request)
    }
}
