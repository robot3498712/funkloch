package app.simple.felicity.repository.subsonic

import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.Assert.*
import org.junit.Test

class StationSiteTest {
    @Test fun websites() {
        assertEquals("https://www.intergalactic.fm/", stationSite(" www.Intergalactic.fm ")?.toString())
        assertNull(stationSite("file:///etc/hosts"))
        assertNull(stationSite("javascript:alert(1)"))
        assertNull(stationSite("https://user@example.com"))
        assertEquals(listOf("http://radio.example.co.uk/live?a=b", "http://example.co.uk/"),
                sites("http://radio.example.co.uk/live?a=b".toHttpUrl()) { "example.co.uk" }.map { it.toString() }.toList())
        assertTrue(sites("https://co.uk".toHttpUrl()) { null }.none())
    }

    @Test fun priorityAndResolution() {
        val page = iconPage("https://example.com/new/page".toHttpUrl(), """
            <LINK sizes='512x512' href=/big.png rel="shortcut icon">
            <link rel=icon href="hidden.svg?q=1"><link rel=icon href="tiny" sizes="16x16 32x32">
            <base href="../assets/">
            <link rel="apple-touch-icon" href='apple?a=1&amp;b=2'>
            <link rel=manifest href=m.json><link rel=icon href="file:///x">
            <link rel=icon sizes="16x16 96x96" href=small>
        """)
        assertEquals("https://example.com/assets/m.json", page.manifest.toString())
        var calls = 0
        val icons = page.candidates {
            calls++
            manifestIcons("https://cdn.example.com/app/file".toHttpUrl(),
                    """{"icons":[{"src":"logo","sizes":"256x256"},{"src":"/tiny","sizes":"32x32"}]}""")
        }
        assertEquals("https://example.com/assets/apple?a=1&b=2", icons.first().toString())
        assertEquals(0, calls)
        assertEquals(listOf("/assets/apple", "/big.png", "/app/logo", "/assets/small"),
                icons.map { it.encodedPath }.toList())
        assertTrue(manifestIcons(page.manifest!!, "{").isEmpty())
    }

    @Test fun stationLogoBeatsSmallIconAndLaterParentLogo() {
        val home = "https://oe1.orf.at/".toHttpUrl()
        val page = iconPage(home, """
            <link rel=icon href="/favicon.ico">
            <a id="logo"><img src="/static/img/logo_oe1.png" alt="Ö1"></a>
            <a href="https://orf.at"><img src="/img/orf-logo.png"></a>
        """)
        val choice = IconChoice<String>()
        val paths = page.candidates { emptyList() } + page.picturesAt(home, home, true).map { it.first }
        val tried = mutableListOf<String>()
        for (url in paths.distinct()) {
            tried.add(url.encodedPath)
            if (url.encodedPath.contains("apple")) continue
            if (choice.offer(if (url.encodedPath.endsWith(".ico")) 64 else 170, url.encodedPath)) break
        }
        assertEquals(listOf("/favicon.ico", "/apple-touch-icon.png", "/static/img/logo_oe1.png"), tried)
        assertEquals("/static/img/logo_oe1.png", choice.best)
        assertEquals(1, page.images.size)
    }

    @Test fun onlyHomepagePicturesAndSquareImages() {
        val home = "https://radio.example.org/".toHttpUrl()
        val page = iconPage(home, """
            <meta property='og:image' content='/banner.png'>
            <meta name=twitter:image content='card.jpg'>
            <img class=logo src='https://unrelated.com/a.png'>
            <img alt='Sponsor logo' src='sponsor.png'>
            <a class='site-logo'> <img src='https://cdn.example.org/brand.webp'></a>
            <footer><img src='logo.png'></footer>
        """) { "example.org" }
        assertEquals(listOf("/brand.webp", "/banner.png", "/card.jpg"), page.images.map { it.encodedPath })
        assertFalse(page.picturesAt(home, home, false).any { it.second })
        assertFalse(page.picturesAt(home, "https://example.org/".toHttpUrl(), true).any { it.second })
        assertTrue(squareEnough(120, 160))
        assertTrue(squareEnough(160, 120))
        assertFalse(squareEnough(160, 119))
        assertFalse(squareEnough(120, 240))
    }

    @Test fun goodDeclaredAppleIconStopsBeforeManifestAndLogo() {
        val home = "https://fm4.orf.at/".toHttpUrl()
        val page = iconPage(home, """
            <link rel=icon href="favicon.ico">
            <link rel=apple-touch-icon href="/apple.png">
            <img id=logo src="/brand.png">
        """)
        val choice = IconChoice<String>()
        val first = page.candidates { error("manifest should stay lazy") }.first()
        assertTrue(choice.offer(180, first.encodedPath))
        assertEquals("/apple.png", choice.best)
    }

    @Test fun keepLargestUntilGoodAppleIcon() {
        val choice = IconChoice<String>()
        assertFalse(choice.offer(64, "first"))
        assertFalse(choice.offer(96, "second"))
        assertFalse(choice.offer(48, "third"))
        assertEquals("second", choice.best)
        assertTrue(choice.offer(180, "apple"))
        assertEquals("apple", choice.best)
    }

    @Test fun artworkChangesWithoutChangingTheStation() {
        val api = SubsonicClient(Server("https://example.com", "u", "p"), "app.test")
        fun ref(site: String): SongUri {
            val data = SubsonicClient.parse("""{"subsonic-response":{"status":"ok","internetRadioStations":{
                "internetRadioStation":[{"streamUrl":"https://audio.example.org/a.m3u","coverArt":"art/1",
                "homePageUrl":"$site"}]}}}""")
            return checkNotNull(SongUri.parse(api.stationList(data).single().uri))
        }
        val a = ref("https://one.example.org")
        val b = ref("https://two.example.org")
        assertEquals("art/1\nhttps://one.example.org/", a.cover)
        assertNotEquals(a.cover, b.cover)
        assertEquals(a.hash, b.hash)
        val old = SongUri.parse(a.copy(cover = "").uri("app.test"))!!
        assertEquals(a.hash, old.hash)
        assertEquals(a.id, old.id)
        assertTrue(old.radio)
    }
}
