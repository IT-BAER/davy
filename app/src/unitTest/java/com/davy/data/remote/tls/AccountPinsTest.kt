package com.davy.data.remote.tls

import com.davy.data.local.entity.AccountEntity
import com.google.common.truth.Truth.assertThat
import org.junit.jupiter.api.Test

class AccountPinsTest {

    private fun account(server: String, files: String?, serverPin: String?, filesPin: String?) = AccountEntity(
        accountName = "a", serverUrl = server, username = "u",
        certificateFingerprint = serverPin, filesUrl = files, filesCertificateFingerprint = filesPin
    )

    @Test
    fun `server and files host each keep their own pin`() {
        val a = account("https://nas.lan/dav", "https://files.lan:8443/webdav/", "S", "F")

        assertThat(a.pinsForHost("nas.lan")).containsExactly("S")
        assertThat(a.pinsForHost("FILES.lan")).containsExactly("F")
        assertThat(a.pinsForHost("other.lan")).isEmpty()
    }

    @Test
    fun `one host for both uses the account pin`() {
        val a = account("https://nas.lan", "https://nas.lan/remote.php/dav/files/u/", "S", null)

        assertThat(a.pinsForHost("nas.lan")).containsExactly("S")
    }

    @Test
    fun `a files host without its own pin falls back to the account pin`() {
        val a = account("https://nas.lan", "https://files.lan/", "S", null)

        assertThat(a.pinsForHost("files.lan")).containsExactly("S")
        assertThat(account("https://nas.lan", "https://files.lan/", null, null).pinsForHost("files.lan")).isEmpty()
    }
}
