package com.davy.files

import android.provider.DocumentsContract.Document
import com.google.common.truth.Truth.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.io.FileNotFoundException

class DocumentIdsTest {

    @Test
    fun `ids round trip, the root has an empty path`() {
        assertThat(DocumentIds.parse(DocumentIds.of(7, ""))).isEqualTo(7L to "")
        assertThat(DocumentIds.parse("7/docs/a b.txt")).isEqualTo(7L to "docs/a b.txt")
        assertThat(DocumentIds.parse("7/docs/")).isEqualTo(7L to "docs")
    }

    @Test
    fun `foreign ids are not found`() {
        listOf("", "docs/a", "/a", "x/a").forEach { id ->
            assertThrows<FileNotFoundException> { DocumentIds.parse(id) }
        }
    }

    @Test
    fun `dot segments and bad names are refused, so a folder grant cannot reach outside`() {
        listOf("1/Docs/../secret.txt", "1/Docs/./a", "1/..", "1/Docs//a").forEach { id ->
            assertThrows<FileNotFoundException> { DocumentIds.parse(id) }
        }
        listOf("", ".", "..", "a/b").forEach { name ->
            assertThrows<IllegalArgumentException> { DocumentIds.checkName(name) }
        }
        DocumentIds.checkName("a..b.txt")
    }

    @Test
    fun `flags follow Nextcloud permissions and allow everything when unknown`() {
        val all = Document.FLAG_SUPPORTS_COPY or Document.FLAG_SUPPORTS_DELETE or
            Document.FLAG_SUPPORTS_RENAME or Document.FLAG_SUPPORTS_MOVE
        assertThat(DocumentFlags.of(isDir = false, permissions = null)).isEqualTo(all or Document.FLAG_SUPPORTS_WRITE)
        assertThat(DocumentFlags.of(isDir = true, permissions = null)).isEqualTo(all or Document.FLAG_DIR_SUPPORTS_CREATE)
        // A read-only share: readable and copyable, nothing else.
        assertThat(DocumentFlags.of(isDir = false, permissions = "SRG")).isEqualTo(Document.FLAG_SUPPORTS_COPY)
        assertThat(DocumentFlags.of(isDir = true, permissions = "RGDNVCK")).isEqualTo(all or Document.FLAG_DIR_SUPPORTS_CREATE)
    }
}
