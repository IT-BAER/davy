package com.davy.data.remote.carddav

import com.google.common.truth.Truth.assertThat
import org.junit.jupiter.api.Test

class ContactTextAndUrlTest {

    @Test
    fun `decodes XML entities in address-data once`() {
        val xml = "<d:multistatus xmlns:d=\"DAV:\" xmlns:card=\"urn:ietf:params:xml:ns:carddav\">" +
            "<d:response><d:href>/a.vcf</d:href><d:propstat><d:prop>" +
            "<card:address-data>BEGIN:VCARD&#13;\nFN:Smith &amp; Co&#13;\n" +
            "NOTE:&lt;b&gt; &quot;q&quot; &apos;s&apos; &#228;&#xE4; &amp;lt;&#13;\nEND:VCARD</card:address-data>" +
            "</d:prop><d:status>HTTP/1.1 200 OK</d:status></d:propstat></d:response></d:multistatus>"

        val vcard = AddressBookQuery().parseQueryResponse(xml).single().vcardData!!

        assertThat(vcard).contains("FN:Smith & Co\r\n")
        assertThat(vcard).contains("NOTE:<b> \"q\" 's' ää &lt;\r\n")
    }

    @Test
    fun `resolves a Nextcloud href in a subfolder without doubling the folder`() {
        val url = ContactPut.resolveContactUrl(
            "https://host.example/nextcloud/remote.php/dav/addressbooks/users/u/contacts/",
            "/nextcloud/remote.php/dav/addressbooks/users/u/contacts/a.vcf"
        )

        assertThat(url).isEqualTo("https://host.example/nextcloud/remote.php/dav/addressbooks/users/u/contacts/a.vcf")
    }

    @Test
    fun `names the doubled prefix that older versions stored for a subfolder install`() {
        val repair = ContactPut.legacyUrlRepair(
            "https://host.example/nextcloud/remote.php/dav/addressbooks/users/u/contacts/"
        )

        assertThat(repair).isEqualTo(
            "https://host.example/nextcloud/nextcloud/remote.php/" to "https://host.example/nextcloud/remote.php/"
        )
    }

    @Test
    fun `needs no URL repair for a root install or a non-Nextcloud server`() {
        assertThat(ContactPut.legacyUrlRepair("https://cloud.example/remote.php/dav/addressbooks/users/u/c/")).isNull()
        assertThat(ContactPut.legacyUrlRepair("https://nas.example:5001/carddav/u/repro/")).isNull()
    }
}
