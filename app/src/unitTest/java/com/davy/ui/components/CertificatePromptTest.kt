package com.davy.ui.components

import com.google.common.truth.Truth.assertThat
import org.junit.jupiter.api.Test

class CertificatePromptTest {

    private fun prompt(host: String) = CertificatePrompt(host, "AA:BB", null, "CN=x", "CN=x", "2027")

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
}
