package app.simple.felicity.repository.subsonic

/** The first stream address in an M3U or PLS playlist. */
fun playlistTarget(text: String): String? = text.lineSequence()
    .map { it.trim() }
    .map { if (it.startsWith("File", true)) it.substringAfter('=').trim() else it }
    .firstOrNull { it.startsWith("http://", true) || it.startsWith("https://", true) }

fun isRadioPlaylist(type: String) = type.contains("mpegurl", true) || type.contains("scpls", true)
