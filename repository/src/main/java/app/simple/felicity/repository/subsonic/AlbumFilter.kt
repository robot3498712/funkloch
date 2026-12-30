package app.simple.felicity.repository.subsonic

/**
 * Album search by keyword: `y:`/`year:` (1979, 1975-1985, 1990-, 90s) and `g:`/`genre:`, combinable.
 * The server filters by one of them, year if given; genre and the remaining words are matched here.
 */
data class AlbumFilter(val years: IntRange?, val genre: String?, val words: List<String>) {
    fun matches(album: AlbumItem) = SubsonicClient.containsAll(words, album.artist, album.name) && (years == null || genre == null || album.genres.any { it.contains(genre, ignoreCase = true) })

    companion object {
        private val keyword = Regex("""(?i)(?<!\S)(year|y|genre|g):\s*(?:"([^"]+)"|(\S+))""")
        private val range = Regex("""(\d{4})?(-)?(\d{4})?""")
        private val decade = Regex("""(?i)(\d{2}|\d{4})s""")

        /** Null if [query] has no complete keyword, i.e. is a plain text search. */
        fun parse(query: String): AlbumFilter? {
            var years: IntRange? = null
            var genre: String? = null
            for (match in keyword.findAll(query)) {
                val value = match.groupValues[2].ifEmpty { match.groupValues[3] }
                if (match.groupValues[1].startsWith("g", true)) genre = value
                else years = years(value) ?: return null
            }
            if (years == null && genre == null) return null
            return AlbumFilter(years, genre, keyword.replace(query, " ").split(Regex("""\s+""")).filter { it.isNotBlank() })
        }

        private fun years(value: String): IntRange? {
            decade.matchEntire(value)?.let {
                val n = it.groupValues[1].toInt()
                val first = if (n < 30) 2000 + n else if (n < 100) 1900 + n else n
                return first..first + 9
            }
            val (from, dash, to) = range.matchEntire(value.replace('\u2013', '-'))?.destructured ?: return null
            if (from.isEmpty() && to.isEmpty() || dash.isEmpty() && to.isNotEmpty()) return null
            val first = from.toIntOrNull() ?: 0
            val last = to.toIntOrNull() ?: if (dash.isEmpty()) first else 9999
            return minOf(first, last)..maxOf(first, last)
        }
    }
}
