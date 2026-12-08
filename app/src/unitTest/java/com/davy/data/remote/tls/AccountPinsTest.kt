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
    fun `LOW-12 an account serves its own host and port only`() {
        val nextcloud = account("https://localhost:8088/remote.php/dav", "https://localhost:8088/remote.php/dav/files/u/", "N", null)
        val rclone = account("https://localhost:8090", "https://localhost:8090/", "R", null)
        val nas = account("https://NAS.lan/dav", "https://files.lan:8443/webdav/", "S", "F")

        assertThat(nextcloud.serves("localhost", 8088)).isTrue()
        assertThat(rclone.serves("localhost", 8088)).isFalse()
        assertThat(nas.serves("nas.lan", 443)).isTrue()
        assertThat(nas.serves("files.lan", 8443)).isTrue()
        assertThat(nas.serves("files.lan", 443)).isFalse()
        // Port unknown: the host decides.
        assertThat(rclone.serves("localhost", -1)).isTrue()
    }

    @Test
    fun `a files host without its own pin falls back to the account pin`() {
        val a = account("https://nas.lan", "https://files.lan/", "S", null)

        assertThat(a.pinsForHost("files.lan")).containsExactly("S")
        assertThat(account("https://nas.lan", "https://files.lan/", null, null).pinsForHost("files.lan")).isEmpty()
    }

    @Test
    fun `RV5-H1 a DAV host besides the server and files host keeps its own pin and is served`() {
        val a = account("https://a.lan", null, "S", null).copy(extraCertificatePins = "b.lan B\nc.lan C")

        assertThat(a.pinsForHost("B.lan")).containsExactly("B")
        assertThat(a.pinsForHost("c.lan")).containsExactly("C")
        assertThat(a.pinsForHost("a.lan")).containsExactly("S")
        assertThat(a.serves("b.lan", 8443)).isTrue()
        assertThat(a.serves("d.lan", -1)).isFalse()
    }
}
