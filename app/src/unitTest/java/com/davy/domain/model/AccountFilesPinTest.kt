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
        assertThat(sameHost.filesCertificateFingerprint).isNull()
    }
}
