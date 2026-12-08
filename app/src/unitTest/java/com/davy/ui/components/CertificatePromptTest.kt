package com.davy.ui.components

import com.google.common.truth.Truth.assertThat
import org.junit.jupiter.api.Test

class CertificatePromptTest {

    private fun prompt(host: String, port: Int = -1) = CertificatePrompt(host, "AA:BB", null, "CN=x", "CN=x", "2027", port)

    @Test
    fun `a certificate is for the account when its host is the server or files host`() {
        val urls = listOf("https://dav.example.org/remote.php/dav", "https://Files.Example.org:8443/dav/", null)

        assertThat(prompt("dav.example.org").isForHostOf(urls)).isTrue()
        assertThat(prompt("files.example.org").isForHostOf(urls)).isTrue()
        assertThat(prompt("evil.example.net").isForHostOf(urls)).isFalse()
        assertThat(prompt("").isForHostOf(urls)).isFalse()
        assertThat(prompt("dav.example.org").isForHostOf(listOf(null, "not a url"))).isFalse()
    }

    @Test
    fun `trust goes to the account for its own hosts, to memory for a typed files host, nowhere else`() {
        val server = "https://dav.example.org/remote.php/dav"
        val files = "https://files.example.org/dav/"
        val typed = "https://other.example.net/webdav/"

        assertThat(prompt("dav.example.org").trustFor(server, files, pendingFilesUrl = typed)).isEqualTo(TrustTarget.SERVER)
        assertThat(prompt("files.example.org").trustFor(server, files, pendingFilesUrl = null)).isEqualTo(TrustTarget.FILES)
        // One host for both: the server pin covers it.
        assertThat(prompt("dav.example.org").trustFor(server, "https://dav.example.org/webdav/", pendingFilesUrl = null)).isEqualTo(TrustTarget.SERVER)
        assertThat(prompt("other.example.net").trustFor(server, files, pendingFilesUrl = typed)).isEqualTo(TrustTarget.PENDING_FILES_URL)
        assertThat(prompt("other.example.net").trustFor(server, files, pendingFilesUrl = null)).isEqualTo(TrustTarget.NONE)
        assertThat(prompt("redirect.example.net").trustFor(server, null, pendingFilesUrl = typed)).isEqualTo(TrustTarget.NONE)
    }

    @Test
    fun `RV5-M2 a certificate on another port of the server host does not replace the server pin`() {
        val server = "https://localhost:8090/"
        val typed = "https://localhost:8095/"

        assertThat(prompt("localhost", 8095).trustFor(server, server, pendingFilesUrl = typed)).isEqualTo(TrustTarget.PENDING_FILES_URL)
        assertThat(prompt("localhost", 8095).trustFor(server, server, pendingFilesUrl = null)).isEqualTo(TrustTarget.NONE)
        assertThat(prompt("localhost", 8090).trustFor(server, typed, pendingFilesUrl = null)).isEqualTo(TrustTarget.SERVER)
        assertThat(prompt("localhost", 8095).trustFor(server, typed, pendingFilesUrl = null)).isEqualTo(TrustTarget.FILES)
        // Default ports count: https without a port is 443.
        assertThat(prompt("dav.example.org", 443).trustFor("https://dav.example.org/dav", null, null)).isEqualTo(TrustTarget.SERVER)
    }

    @Test
    fun `RV5-H1 a host of the account's collections takes its own pin`() {
        val server = "https://a.example.org/"
        val dav = listOf("https://b.example.org:8097/remote.php/dav/addressbooks/users/u/contacts/")

        assertThat(prompt("b.example.org", 8097).trustFor(server, null, null, dav)).isEqualTo(TrustTarget.DAV_HOST)
        assertThat(prompt("b.example.org", 443).trustFor(server, null, null, dav)).isEqualTo(TrustTarget.NONE)
        assertThat(prompt("a.example.org", 443).trustFor(server, null, null, dav)).isEqualTo(TrustTarget.SERVER)
    }
}
