package com.davy.data.remote.tls

import com.davy.data.local.dao.AccountDao
import com.davy.data.local.entity.AccountEntity
import com.davy.domain.model.HostPin
import com.davy.domain.model.HostPins
import com.davy.ui.util.NotificationHelper
import com.google.common.truth.Truth.assertThat
import io.mockk.Runs
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkObject
import io.mockk.verify
import okhttp3.Interceptor
import okhttp3.Request
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import javax.net.ssl.SSLHandshakeException

class CertificatePinsTest {
    private val pins = CertificatePins(mockk(relaxed = true), mockk(relaxed = true))

    @Test
    fun `RV5-H1 an add keeps the accepted certificates of the hosts its endpoints use, nothing else`() {
        pins.accept("a.lan", "A")
        pins.accept("b.lan", "B")
        pins.accept("old.lan", "OLD")

        val extra =
            pins.consumeAcceptedHosts(
                urls = listOf("https://B.lan:8097/dav/", "https://a.lan/dav/", null, "https://b.lan/home/"),
                except = listOf("https://a.lan"),
            )

        assertThat(extra).containsExactly(HostPin("b.lan", "B", 8097))
        // The server host and the unused host stay with their own owners.
        assertThat(pins.consumeAccepted("https://a.lan")).isEqualTo("A")
        assertThat(pins.consumeAccepted("https://old.lan")).isEqualTo("OLD")
        assertThat(pins.consumeAccepted("https://b.lan")).isNull()
    }

    @Test
    fun `SEC-1 an account uses only its own pins, setup only those of its dialog`() {
        val dao = mockk<AccountDao>()
        every { dao.getByIdBlocking(1) } returns account(1, pin = "A")
        every { dao.getByIdBlocking(2) } returns account(2, pin = null)
        val scoped = CertificatePins(dao, mockk(relaxed = true))
        scoped.accept("nas.lan", "D")

        assertThat(scoped.pinsForHost("NAS.lan", PinScope.Account(1))).containsExactly("A")
        assertThat(scoped.pinsForHost("nas.lan", PinScope.Account(2))).isEmpty()
        assertThat(scoped.pinsForHost("nas.lan", PinScope.Account(2, withAccepted = true))).containsExactly("D")
        assertThat(scoped.pinsForHost("nas.lan", PinScope.Setup)).containsExactly("D")
        val adding = PinScope.Adding()
        assertThat(scoped.pinsForHost("nas.lan", adding)).containsExactly("D")
        adding.accountId = 1
        assertThat(scoped.pinsForHost("nas.lan", adding)).containsExactly("D", "A")
    }

    @Test
    fun `RV6-L4 two ports of one host keep both certificates through the add`() {
        pins.accept("nas.lan", "A", 443)
        pins.accept("nas.lan", "B", 8443)

        assertThat(pins.pinsForHost("nas.lan", PinScope.Setup)).containsExactly("A", "B")

        val serverPin = pins.consumeAccepted("https://nas.lan/dav")
        val extra = pins.consumeAcceptedHosts(listOf("https://nas.lan:8443/dav/", null), except = listOf("https://nas.lan/dav", null))
        assertThat(serverPin).isEqualTo("A")
        assertThat(extra).containsExactly(HostPin("nas.lan", "B", 8443))
        assertThat(pins.pinsForHost("nas.lan", PinScope.Setup)).isEmpty()
        val stored =
            AccountEntity(
                accountName = "a",
                serverUrl = "https://nas.lan/dav",
                username = "u",
                certificateFingerprint = serverPin,
                extraCertificatePins = HostPins.format(extra),
            )
        assertThat(stored.pinsForHost("nas.lan")).containsExactly("A", "B")
    }

    @Test
    fun `RV6-L4b two ports of a collection host keep both certificates through the add`() {
        pins.accept("cal.lan", "A", 443)
        pins.accept("cal.lan", "B", 8443)

        val extra = pins.consumeAcceptedHosts(listOf("https://cal.lan/dav/", "https://cal.lan:8443/dav/"), except = listOf("https://nas.lan/dav"))
        val stored = account(1, pin = "S").copy(extraCertificatePins = HostPins.format(extra))

        assertThat(stored.pinsForHost("cal.lan")).containsExactly("A", "B")
        assertThat(stored.serves("cal.lan", 8443)).isTrue()
        assertThat(stored.serves("cal.lan", 9000)).isFalse()
    }

    @Test
    fun `RV6-L4 a files-only add keeps the certificate of the files port on the server host`() {
        pins.accept("nas.lan", "A", 443)
        pins.accept("nas.lan", "B", 8443)

        assertThat(pins.consumeAccepted("https://nas.lan/dav")).isEqualTo("A")
        val files = pins.consumeAcceptedHosts(listOf("https://nas.lan:8443/files/"), except = listOf("https://nas.lan/dav"))
        assertThat(files).containsExactly(HostPin("nas.lan", "B", 8443))
    }

    @Test
    fun `RV6-L4 a certificate accepted without a known port counts for any port of its host`() {
        pins.accept("x.lan", "C")

        assertThat(pins.consumeAccepted("https://x.lan:8443/")).isEqualTo("C")
        assertThat(pins.pinsForHost("x.lan", PinScope.Setup)).isEmpty()
    }

    @Test
    fun `H1-R1 a rejected certificate of the requested host notifies, one of a redirect target does not`() {
        val dao = mockk<AccountDao>()
        every { dao.getByIdBlocking(1) } returns account(1, pin = "A")
        val scoped = CertificatePins(dao, mockk(relaxed = true))
        mockkObject(NotificationHelper)
        try {
            every { NotificationHelper.showCertificateNotification(any(), any(), any(), any(), any(), any()) } just Runs

            // A collection host found after setup: not the server host and not yet pinned.
            intercept(scoped, url = "https://cal.lan/dav/cal/", rejectedHost = "cal.lan", rejectedPort = 443)
            intercept(scoped, url = "https://cal.lan/dav/cal/", rejectedHost = "evil.lan", rejectedPort = 443)
            intercept(scoped, url = "https://cal.lan/dav/cal/", rejectedHost = "cal.lan", rejectedPort = 8443)

            verify(exactly = 1) { NotificationHelper.showCertificateNotification(any(), any(), any(), any(), any(), any()) }
            verify { NotificationHelper.showCertificateNotification(any(), 1, "a1", "cal.lan", "NEW", null) }
            // H1-R1b: the settings check probes the requested origin, so the user can trust it there.
            assertThat(scoped.rejectedOrigins(1)).containsExactly("https://cal.lan/")
            assertThat(scoped.rejectedOrigins(2)).isEmpty()
            // A probe without a rejected certificate forgets the origin: no stale prompt or error later.
            scoped.forgetRejected(1, "https://cal.lan/")
            assertThat(scoped.rejectedOrigins(1)).isEmpty()
        } finally {
            unmockkObject(NotificationHelper)
        }
    }

    private fun intercept(pins: CertificatePins, url: String, rejectedHost: String, rejectedPort: Int) {
        val request =
            Request
                .Builder()
                .url(url)
                .tag(PinScope::class.java, PinScope.Account(1))
                .build()
        val rejected = UntrustedCertificateException(rejectedHost, rejectedPort, mockk(), "NEW", null, null)
        val chain = mockk<Interceptor.Chain>()
        every { chain.request() } returns request
        every { chain.proceed(any()) } throws SSLHandshakeException("rejected").apply { initCause(rejected) }
        assertThrows<SSLHandshakeException> { pins.notifyingInterceptor.intercept(chain) }
    }

    private fun account(id: Long, pin: String?) =
        AccountEntity(id = id, accountName = "a$id", serverUrl = "https://nas.lan/dav", username = "u$id", certificateFingerprint = pin)
}
