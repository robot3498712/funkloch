package app.simple.felicity.repository.subsonic

import com.google.gson.JsonParser
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

internal fun HttpUrl.safeSite() = takeIf {
    username.isEmpty() && password.isEmpty() && toString().length <= 4096
}

internal fun stationSite(value: String?): HttpUrl? {
    val raw = value?.trim()?.takeIf { it.length in 1..4096 } ?: return null
    return (raw.toHttpUrlOrNull() ?: if (':' !in raw.substringBefore('/'))
        ("https://" + raw.removePrefix("//")).toHttpUrlOrNull() else null)?.safeSite()
}

// Only walk up from a station-supplied website. OkHttp's public suffix list includes private suffixes.
// That list is an Android asset, so unit tests pass their own rule.
internal fun sites(site: HttpUrl, registrable: (HttpUrl) -> String? = HttpUrl::topPrivateDomain): Sequence<HttpUrl> = sequence {
    // A literal IP may be the supplied homepage but can never have a parent domain.
    if (':' in site.host || site.host.all { it.isDigit() || it == '.' }) {
        yield(site)
        return@sequence
    }
    val root = registrable(site) ?: return@sequence
    yield(site)
    var host = site.host.trimEnd('.')
    while (host.endsWith(".$root")) {
        host = host.substringAfter('.')
        yield(site.newBuilder().host(host).encodedPath("/").query(null).fragment(null).build())
    }
}

private val tags = Regex("""<(base|link|meta)\b([^<>]{0,4096})>""", RegexOption.IGNORE_CASE)
private val attributes = Regex("""([\w:-]{1,64})\s*=\s*(?:"([^"]*)"|'([^']*)'|([^\s"'<>]+))""")
private val spaces = Regex("""\s+""")
private val dimensions = Regex("""(\d{1,6})[xX](\d{1,6})""")

internal data class Icon(val url: HttpUrl, val size: Int)
internal data class IconPage(val apple: List<Icon>, val manifest: HttpUrl?, val regular: List<Icon>,
        val images: List<HttpUrl>)

private fun HttpUrl.icon(path: String?, sizes: String?): Icon? {
    val url = resolve(path?.trim()?.takeIf { it.length in 1..4096 } ?: return null)?.safeSite() ?: return null
    if (url.encodedPath.endsWith(".svg", true)) return null
    val size = dimensions.findAll(sizes.orEmpty().take(512)).mapNotNull {
        minOf(it.groupValues[1].toIntOrNull() ?: return@mapNotNull null,
                it.groupValues[2].toIntOrNull() ?: return@mapNotNull null)
    }.maxOrNull() ?: 0
    return Icon(url, size).takeUnless { size in 1..47 }
}

private val pictures = Regex("""(?:<a\b([^<>]{0,2048})>\s*)?<img\b([^<>]{0,4096})>""", RegexOption.IGNORE_CASE)
private val footer = Regex("""<footer\b""", RegexOption.IGNORE_CASE)
private val unrelated = Regex("sponsor|partner|social|footer|facebook|instagram|youtube|advert", RegexOption.IGNORE_CASE)

private fun fields(text: String) = attributes.findAll(text).associate {
    it.groupValues[1].lowercase() to it.groupValues.drop(2).joinToString("").replace("&amp;", "&")
}

internal fun iconPage(finalUrl: HttpUrl, html: String, registrable: (HttpUrl) -> String? = HttpUrl::topPrivateDomain): IconPage {
    var base: HttpUrl? = null
    val links = mutableListOf<Map<String, String>>()
    for (tag in tags.findAll(html).take(128)) {
        val fields = fields(tag.groupValues[2])
        if (tag.groupValues[1].equals("base", true)) {
            if (base == null) base = fields["href"]?.let(finalUrl::resolve)?.safeSite()
        } else links.add(fields)
    }
    val origin = base ?: finalUrl
    val apple = mutableListOf<Icon>()
    val regular = mutableListOf<Icon>()
    var manifest: HttpUrl? = null
    for (link in links) {
        val rel = link["rel"]?.lowercase()?.split(spaces) ?: continue
        val href = link["href"] ?: continue
        if ("manifest" in rel && manifest == null) manifest = origin.resolve(href)?.safeSite()
        val icon = origin.icon(href, link["sizes"]) ?: continue
        when {
            "apple-touch-icon" in rel || "apple-touch-icon-precomposed" in rel -> apple.add(icon)
            "icon" in rel -> regular.add(icon)
        }
    }
    val images = mutableListOf<HttpUrl>()
    val body = html.take(footer.find(html)?.range?.first ?: html.length)
    for (match in pictures.findAll(body).take(64)) {
        val link = fields(match.groupValues[1])
        val img = fields(match.groupValues[2])
        val label = listOf(link["id"], link["class"], img["id"], img["class"], img["alt"], img["src"])
                .joinToString(" ")
        if (!label.contains("logo", true) || unrelated.containsMatchIn(label)) continue
        val url = origin.icon(img["src"], null)?.url ?: continue
        if (url.host != finalUrl.host && registrable(finalUrl)?.let { url.host.endsWith(".$it") || url.host == it } != true) continue
        images.add(url)
        break
    }
    for (link in links) {
        when ((link["property"] ?: link["name"])?.lowercase()) {
            "og:image", "og:image:url", "twitter:image", "twitter:image:src" ->
                origin.icon(link["content"], null)?.let { images.add(it.url) }
        }
    }
    return IconPage(apple, manifest, regular, images.distinct().take(3))
}

internal fun manifestIcons(finalUrl: HttpUrl, json: String): List<Icon> = runCatching {
    val icons = JsonParser.parseString(json).asJsonObject.get("icons")?.takeIf { it.isJsonArray }
        ?: return emptyList()
    icons.asJsonArray.take(64).mapNotNull { item ->
        if (!item.isJsonObject) return@mapNotNull null
        val obj = item.asJsonObject
        finalUrl.icon(obj.get("src")?.takeIf { it.isJsonPrimitive }?.asString,
                obj.get("sizes")?.takeIf { it.isJsonPrimitive }?.asString)
    }
}.getOrDefault(emptyList())

internal fun IconPage.candidates(manifestIcons: () -> List<Icon>): Sequence<HttpUrl> = sequence<Icon> {
    yieldAll(apple.sortedByDescending { it.size })
    yieldAll((regular + manifestIcons()).sortedByDescending { it.size })
}.map { it.url }.distinct().take(8)

internal fun IconPage?.picturesAt(site: HttpUrl, finalUrl: HttpUrl, exact: Boolean): Sequence<Pair<HttpUrl, Boolean>> = sequence {
    finalUrl.resolve("/apple-touch-icon.png")?.safeSite()?.let { yield(it to false) }
    if (exact && site.host.removePrefix("www.") == finalUrl.host.removePrefix("www.")) {
        this@picturesAt?.images?.forEach { yield(it to true) }
    }
    finalUrl.resolve("/favicon.ico")?.safeSite()?.let { yield(it to false) }
}

internal fun squareEnough(width: Int, height: Int) = minOf(width, height) * 4 >= maxOf(width, height) * 3

internal class IconChoice<T> {
    private var size = 0
    var best: T? = null
        private set

    fun offer(edge: Int, value: T): Boolean {
        if (edge > size) {
            best = value
            size = edge
        }
        return size >= 160
    }
}
