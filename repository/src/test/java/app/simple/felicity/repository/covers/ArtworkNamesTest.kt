package app.simple.felicity.repository.covers

import org.junit.Assert.*
import org.junit.Test

class ArtworkNamesTest {
    @Test fun caseInsensitiveAndOrdered() {
        val names = ArtworkNames("Some Album")
        val files = listOf("other.png", "SOME_ALBUM_cover.JPG", "ARTIST.webp", "Front.JpEg",
                "COVER.png", "Folder.JPG", "AlbumArt.jpg", "album.gif", "cover.jpg.tmp")
        assertEquals(listOf("Folder.JPG", "COVER.png", "Front.JpEg", "album.gif", "AlbumArt.jpg",
                "ARTIST.webp", "SOME_ALBUM_cover.JPG"), files.filter { names.rank(it) != null }.sortedBy(names::rank))
    }

    @Test fun cacheSeparatesAlbumNamesProvidersAndSizes() {
        fun key(album: String?, provider: String = "a", size: Int = 128) =
            ArtworkNames(album).cacheKey(provider, "primary:Music", size)
        assertNull(ArtworkNames(null).rank("Some_Album.jpg"))
        assertNotNull(ArtworkNames("Some Album").rank("Some_Album.jpg"))
        assertNotEquals(key(null), key("Some Album"))
        assertNotEquals(key("Other"), key("Some Album"))
        assertNotEquals(key(null), key(null, "b"))
        assertNotEquals(key(null), key(null, size = 512))
    }
}
