package com.davy.data.remote.tls

import com.davy.data.local.dao.AccountDao
import com.davy.data.local.entity.AccountEntity
import com.google.common.truth.Truth.assertThat
import io.mockk.every
import io.mockk.mockk
import org.junit.jupiter.api.Test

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

        assertThat(extra).containsExactly("b.lan", "B")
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

    private fun account(id: Long, pin: String?) =
        AccountEntity(id = id, accountName = "a$id", serverUrl = "https://nas.lan/dav", username = "u$id", certificateFingerprint = pin)
}
