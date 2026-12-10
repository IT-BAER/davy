package com.davy.domain.model

import com.google.common.truth.Truth.assertThat
import org.junit.jupiter.api.Test

class AccountFilesPinTest {

    private fun account(serverPin: String? = null, filesUrl: String? = null, filesPin: String? = null) = Account(
        id = 1, accountName = "a", serverUrl = "https://nas.lan/dav", username = "u", displayName = null, email = null,
        calendarEnabled = true, contactsEnabled = true, tasksEnabled = true, createdAt = 0, lastAuthenticatedAt = null,
        authType = AuthType.BASIC, certificateFingerprint = serverPin, filesUrl = filesUrl, filesCertificateFingerprint = filesPin
    )

    @Test
    fun `a files URL on the server host keeps the server pin or takes the accepted one`() {
        val kept = account(serverPin = "S").withFilesUrl("https://nas.lan/webdav/", accepted = null)
        assertThat(kept.filesUrl).isEqualTo("https://nas.lan/webdav/")
        assertThat(kept.filesEnabled).isTrue()
        assertThat(kept.certificateFingerprint).isEqualTo("S")
        assertThat(kept.filesCertificateFingerprint).isNull()

        val taken = account().withFilesUrl("https://nas.lan/webdav/", accepted = "A")
        assertThat(taken.certificateFingerprint).isEqualTo("A")
        assertThat(taken.filesCertificateFingerprint).isNull()
    }

    @Test
    fun `a files URL on another host gets its own pin and leaves the server pin alone`() {
        val updated = account(serverPin = "S").withFilesUrl("https://files.lan/webdav/", accepted = "F")

        assertThat(updated.certificateFingerprint).isEqualTo("S")
        assertThat(updated.filesCertificateFingerprint).isEqualTo("F")
    }

    @Test
    fun `the files pin stays for the same files host and goes with a new one`() {
        val old = account(serverPin = "S", filesUrl = "https://files.lan/a/", filesPin = "F")

        assertThat(old.withFilesUrl("https://FILES.lan/b/", accepted = null).filesCertificateFingerprint).isEqualTo("F")
        assertThat(old.withFilesUrl("https://cloud.example.org/dav/", accepted = null).filesCertificateFingerprint).isNull()
        assertThat(old.withFilesUrl("https://nas.lan/webdav/", accepted = null).filesCertificateFingerprint).isNull()
    }

    @Test
    fun `LOW-10 hosts with an underscore or non-ASCII letters keep their pins on a new save`() {
        val underscore = account(serverPin = "S", filesUrl = "https://files_box.lan/a/", filesPin = "F")
        assertThat(underscore.withFilesUrl("https://files_box.lan/a/", accepted = null).filesCertificateFingerprint).isEqualTo("F")

        val idn = account(serverPin = "S", filesUrl = "https://dateien.müller.de/a/", filesPin = "F")
        assertThat(idn.withFilesUrl("https://dateien.müller.de/b/", accepted = null).filesCertificateFingerprint).isEqualTo("F")

        val sameHost = account(serverPin = "S").copy(serverUrl = "https://nas_box.lan/dav")
            .withFilesUrl("https://nas_box.lan/webdav/", accepted = "A")
        assertThat(sameHost.certificateFingerprint).isEqualTo("S")
        assertThat(sameHost.filesCertificateFingerprint).isEqualTo("A")
    }

    @Test
    fun `RV5-M2 a files URL on another port of the server host keeps the certificate accepted for it`() {
        val updated = account(serverPin = "S").withFilesUrl("https://nas.lan:8095/", accepted = "F")

        assertThat(updated.certificateFingerprint).isEqualTo("S")
        assertThat(updated.filesCertificateFingerprint).isEqualTo("F")
        // The accepted certificate is the server's own: one pin is enough.
        assertThat(account(serverPin = "S").withFilesUrl("https://nas.lan/webdav/", accepted = "S").filesCertificateFingerprint).isNull()
    }

    @Test
    fun `RV6-I1 saving the files URL again on another port of the server host keeps its pin`() {
        val pinned = account(serverPin = "S", filesUrl = "https://nas.lan:8095/a/", filesPin = "F")

        assertThat(pinned.withFilesUrl("https://nas.lan:8095/b/", accepted = null).filesCertificateFingerprint).isEqualTo("F")
        assertThat(pinned.withFilesUrl("https://nas.lan:8095/b/", accepted = null).certificateFingerprint).isEqualTo("S")
    }

    @Test
    fun `RV5-H1 host pins are stored one line per host and replaced per host`() {
        val one = HostPins.with(null, "B.lan", "B1")
        val two = HostPins.with(one, "c.lan", "C1")
        val replaced = HostPins.with(two, "b.lan", "B2")

        assertThat(HostPins.parse(replaced)).containsExactly(HostPin("b.lan", "B2"), HostPin("c.lan", "C1"))
        assertThat(HostPins.parse("broken\n\nd.lan D")).containsExactly(HostPin("d.lan", "D"))
        assertThat(HostPins.parse(null)).isEmpty()
    }

    @Test
    fun `RV6-L4b two ports of one host keep both pins, a known port replaces its own and the port-less line`() {
        // A line stored before ports were kept: replaced by the first trust with a known port.
        val legacy = "cal.lan OLD"
        val first = HostPins.with(legacy, "cal.lan", "A", 443)
        val both = HostPins.with(first, "Cal.lan", "B", 8443)
        val renewed = HostPins.with(both, "cal.lan", "A2", 443)

        assertThat(HostPins.forHost(first, "cal.lan")).containsExactly("A")
        assertThat(HostPins.forHost(both, "cal.lan")).containsExactly("A", "B")
        assertThat(HostPins.forHost(renewed, "CAL.lan")).containsExactly("A2", "B")
        assertThat(HostPins.parse(renewed)).containsExactly(HostPin("cal.lan", "B", 8443), HostPin("cal.lan", "A2", 443))
        // A trust without a known port replaces every line of the host.
        assertThat(HostPins.forHost(HostPins.with(both, "cal.lan", "C"), "cal.lan")).containsExactly("C")
    }
}
