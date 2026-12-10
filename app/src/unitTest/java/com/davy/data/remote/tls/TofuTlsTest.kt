package com.davy.data.remote.tls

import com.google.common.truth.Truth.assertThat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.tls.HandshakeCertificates
import okhttp3.tls.HeldCertificate
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.io.IOException
import java.net.Socket
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import javax.net.ssl.SSLEngine
import javax.net.ssl.X509ExtendedTrustManager

/**
 * Trust on first use: the platform CA check decides first; a stored pin only rescues a
 * certificate the platform rejects, and only for the host it was accepted for.
 */
class TofuTlsTest {

    private lateinit var server: MockWebServer
    private lateinit var host: String
    private val ca = HeldCertificate.Builder().certificateAuthority(0).commonName("Test CA").build()
    private val platform = HandshakeCertificates.Builder().addTrustedCertificate(ca.certificate).build().trustManager
    private val pins = FakePins()

    @BeforeEach
    fun setUp() {
        server = MockWebServer()
        server.start()
        host = server.hostName
    }

    @AfterEach
    fun tearDown() {
        server.shutdown()
    }

    @Test
    fun `CA-valid server passes without a pin and never consults pins`() {
        serve(HeldCertificate.Builder().signedBy(ca).addSubjectAlternativeName(host).build())

        assertThat(get()).isEqualTo(200)
        assertThat(pins.lookups).isEqualTo(0)
    }

    @Test
    fun `self-signed server without pin fails with its fingerprint`() {
        val selfSigned = HeldCertificate.Builder().commonName("nas").addSubjectAlternativeName(host).build()
        serve(selfSigned)

        val e = assertThrows<IOException> { get() }
        val untrusted = e.findUntrustedCertificate()

        assertThat(untrusted).isNotNull()
        assertThat(untrusted!!.fingerprint).isEqualTo(sha256Fingerprint(selfSigned.certificate))
        assertThat(untrusted.host).isEqualTo(host)
        assertThat(untrusted.previousFingerprint).isNull()
    }

    @Test
    fun `LOW-12 the rejection names the port`() {
        serve(HeldCertificate.Builder().commonName("nas").addSubjectAlternativeName(host).build())

        val untrusted = assertThrows<IOException> { get() }.findUntrustedCertificate()

        assertThat(untrusted!!.port).isEqualTo(server.port)
    }

    @Test
    fun `pinned self-signed certificate passes even when it names another host`() {
        val selfSigned = HeldCertificate.Builder().commonName("nas").addSubjectAlternativeName("nas.example").build()
        serve(selfSigned)
        pins.byHost[host] = setOf(sha256Fingerprint(selfSigned.certificate))

        assertThat(get()).isEqualTo(200)
    }

    @Test
    fun `changed self-signed certificate is blocked and reports the old pin`() {
        val old = HeldCertificate.Builder().commonName("nas").build()
        val current = HeldCertificate.Builder().commonName("nas").addSubjectAlternativeName(host).build()
        serve(current)
        pins.byHost[host] = setOf(sha256Fingerprint(old.certificate))

        val untrusted = assertThrows<IOException> { get() }.findUntrustedCertificate()

        assertThat(untrusted!!.fingerprint).isEqualTo(sha256Fingerprint(current.certificate))
        assertThat(untrusted.previousFingerprint).isEqualTo(sha256Fingerprint(old.certificate))
    }

    @Test
    fun `pin of another host does not help`() {
        val selfSigned = HeldCertificate.Builder().commonName("nas").addSubjectAlternativeName(host).build()
        serve(selfSigned)
        pins.byHost["other.example"] = setOf(sha256Fingerprint(selfSigned.certificate))

        assertThat(assertThrows<IOException> { get() }.findUntrustedCertificate()).isNotNull()
    }

    @Test
    fun `LOW-14 a platform check that needs the host gets the connection`() {
        serve(HeldCertificate.Builder().signedBy(ca).addSubjectAlternativeName(host).build())
        val real = platform as X509ExtendedTrustManager
        // Android's RootTrustManager under a domain-config refuses the host-unaware call.
        val hostAware = object : X509ExtendedTrustManager() {
            override fun checkServerTrusted(chain: Array<X509Certificate>, authType: String) =
                throw CertificateException("Domain specific configurations require that hostname aware checkServerTrusted is used")
            override fun checkServerTrusted(chain: Array<X509Certificate>, authType: String, socket: Socket?) =
                real.checkServerTrusted(chain, authType, socket)
            override fun checkServerTrusted(chain: Array<X509Certificate>, authType: String, engine: SSLEngine?) =
                real.checkServerTrusted(chain, authType, engine)
            override fun checkClientTrusted(chain: Array<X509Certificate>, authType: String) = real.checkClientTrusted(chain, authType)
            override fun checkClientTrusted(chain: Array<X509Certificate>, authType: String, socket: Socket?) = real.checkClientTrusted(chain, authType, socket)
            override fun checkClientTrusted(chain: Array<X509Certificate>, authType: String, engine: SSLEngine?) = real.checkClientTrusted(chain, authType, engine)
            override fun getAcceptedIssuers(): Array<X509Certificate> = real.acceptedIssuers
        }
        val client = TofuTls.install(OkHttpClient.Builder(), pins, hostAware).build()

        assertThat(client.newCall(Request.Builder().url(server.url("/")).build()).execute().use { it.code }).isEqualTo(200)
        assertThat(pins.lookups).isEqualTo(0)
    }

    @Test
    fun `SEC-1 a connection opened with one account's pin does not carry another account's request`() {
        val selfSigned = selfSigned()
        serve(selfSigned)
        server.enqueue(MockResponse().setResponseCode(200))
        val fingerprint = sha256Fingerprint(selfSigned.certificate)
        pins.byAccount[1] = mapOf(host to setOf(fingerprint))
        val client = TofuTls.install(OkHttpClient.Builder(), pins, platform).build()

        assertThat(client.call(PinScope.Account(1))).isEqualTo(200)
        val untrusted = assertThrows<IOException> { client.call(PinScope.Account(2)) }.findUntrustedCertificate()

        assertThat(untrusted!!.fingerprint).isEqualTo(fingerprint)
        assertThat(untrusted.previousFingerprint).isNull()
        // Account 2's request, with its credentials, never reached the server.
        assertThat(server.requestCount).isEqualTo(1)
        assertThat(client.call(PinScope.Account(1))).isEqualTo(200)
    }

    @Test
    fun `SEC-1 M1 a new connection to a certificate another account pinned asks this account to trust it`() {
        // Names another host: only the pin-aware hostname check lets it through, also on a resumed session.
        val nas =
            HeldCertificate
                .Builder()
                .commonName("nas")
                .addSubjectAlternativeName("nas.example")
                .build()
        serve(nas)
        val fingerprint = sha256Fingerprint(nas.certificate)
        pins.byAccount[1] = mapOf(host to setOf(fingerprint))
        val client = TofuTls.install(OkHttpClient.Builder(), pins, platform).build()

        assertThat(client.call(PinScope.Account(1))).isEqualTo(200)
        client.connectionPool.evictAll()
        val untrusted = assertThrows<IOException> { client.call(PinScope.Account(2)) }.findUntrustedCertificate()

        assertThat(untrusted!!.fingerprint).isEqualTo(fingerprint)
        assertThat(server.requestCount).isEqualTo(1)
    }

    @Test
    fun `RV5-L1 a removed pin stops working on a pooled or resumed connection`() {
        val nas =
            HeldCertificate
                .Builder()
                .commonName("nas")
                .addSubjectAlternativeName("nas.example")
                .build()
        serve(nas)
        server.enqueue(MockResponse().setResponseCode(200))
        val fingerprint = sha256Fingerprint(nas.certificate)
        pins.byAccount[1] = mapOf(host to setOf(fingerprint))
        val client = TofuTls.install(OkHttpClient.Builder(), pins, platform).build()
        assertThat(client.call(PinScope.Account(1))).isEqualTo(200)

        pins.byAccount.remove(1)

        assertThat(assertThrows<IOException> { client.call(PinScope.Account(1)) }.findUntrustedCertificate()).isNotNull()
        client.connectionPool.evictAll()
        assertThat(assertThrows<IOException> { client.call(PinScope.Account(1)) }.findUntrustedCertificate()).isNotNull()
        assertThat(server.requestCount).isEqualTo(1)
    }

    @Test
    fun `SEC-1 a new connection checks the pins of the requesting account only`() {
        val selfSigned = selfSigned()
        serve(selfSigned)
        pins.byAccount[1] = mapOf(host to setOf(sha256Fingerprint(selfSigned.certificate)))
        pins.byHost[host] = setOf(sha256Fingerprint(selfSigned.certificate))

        val untrusted = assertThrows<IOException> { get(PinScope.Account(2)) }.findUntrustedCertificate()

        assertThat(untrusted!!.previousFingerprint).isNull()
        assertThat(server.requestCount).isEqualTo(0)
    }

    @Test
    fun `SEC-1 a request without a tag takes the account of its coroutine`() {
        val selfSigned = selfSigned()
        serve(selfSigned)
        pins.byAccount[1] = mapOf(host to setOf(sha256Fingerprint(selfSigned.certificate)))
        val client = TofuTls.install(OkHttpClient.Builder(), pins, platform).build()

        val code =
            runBlocking(PinScope.context(PinScope.Account(1))) {
                withContext(Dispatchers.IO) {
                    client.newCall(Request.Builder().url(server.url("/")).build()).execute().use { it.code }
                }
            }

        assertThat(code).isEqualTo(200)
    }

    @Test
    fun `fingerprint is colon separated upper-case SHA-256`() {
        val fp = sha256Fingerprint(ca.certificate)

        assertThat(fp).matches("([0-9A-F]{2}:){31}[0-9A-F]{2}")
    }

    private fun serve(cert: HeldCertificate) {
        val serverCerts = HandshakeCertificates.Builder().heldCertificate(cert).build()
        server.useHttps(serverCerts.sslSocketFactory(), false)
        server.enqueue(MockResponse().setResponseCode(200))
    }

    private fun get(scope: PinScope? = null): Int = TofuTls.install(OkHttpClient.Builder(), pins, platform).build().call(scope)

    private fun OkHttpClient.call(scope: PinScope?): Int {
        val request =
            Request
                .Builder()
                .url(server.url("/"))
                .apply { scope?.let { tag(PinScope::class.java, it) } }
                .build()
        return newCall(request).execute().use { it.code }
    }

    private fun selfSigned(): HeldCertificate =
        HeldCertificate
            .Builder()
            .commonName("nas")
            .addSubjectAlternativeName(host)
            .build()

    /** [byHost] holds the pins of requests without an account (setup), [byAccount] those of each account. */
    private class FakePins : PinLookup {
        val byHost = mutableMapOf<String, Set<String>>()
        val byAccount = mutableMapOf<Long, Map<String, Set<String>>>()
        var lookups = 0

        override fun pinsForHost(host: String, scope: PinScope): Set<String> {
            lookups++
            return when (scope) {
                is PinScope.Account -> byAccount[scope.id]?.get(host).orEmpty()
                else -> byHost[host].orEmpty()
            }
        }
    }
}
