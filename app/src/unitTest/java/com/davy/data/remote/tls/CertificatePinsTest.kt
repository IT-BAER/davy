package com.davy.data.remote.tls

import com.google.common.truth.Truth.assertThat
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
}
