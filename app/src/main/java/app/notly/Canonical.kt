package app.notly

import java.net.URI
import java.security.MessageDigest

/** Pure Kotlin (no android.*) so it runs in plain JUnit. The canonical key is the dedup key. */
object Canonical {
    private val URL_RE = Regex("""https?://[^\s<>"']+""", RegexOption.IGNORE_CASE)
    private val YT_ID = Regex("^[A-Za-z0-9_-]{11}$")
    private val YT_PATH = Regex("^/(?:shorts|live|embed|v)/([A-Za-z0-9_-]{11})")
    private val IG_PATH = Regex("(?:^|/)(?:reels?|p|tv)/([A-Za-z0-9_-]+)")
    private val TRACKING = setOf("fbclid", "gclid", "ref", "ref_src", "igsh", "igshid", "si", "mc_cid", "mc_eid", "_ga")

    data class Key(val key: String, val platform: String)

    fun extractUrls(text: String): List<String> =
        URL_RE.findAll(text).map { it.value.trimEnd('.', ',', ';', ':', '!', '?', ')', ']', '}', '\'', '"') }.distinct().toList()

    fun forText(text: String) = Key("txt:" + sha1(text.trim().toByteArray()), "text")

    fun forImage(bytes: ByteArray) = Key("img:" + sha1(bytes), "image")

    fun forUrl(url: String): Key {
        val uri = runCatching { URI(url.trim()) }.getOrNull()
        val host = uri?.host?.lowercase()?.removePrefix("www.")
            ?: return Key("web:" + url.trim(), "web")
        val path = uri.rawPath.orEmpty()
        val params = parseQuery(uri.rawQuery)

        if (host == "youtu.be" || isHost(host, "youtube.com") || isHost(host, "youtube-nocookie.com")) {
            val id = when {
                host == "youtu.be" -> path.trim('/').substringBefore('/')
                path == "/watch" -> params.firstOrNull { it.first == "v" }?.second
                else -> YT_PATH.find(path)?.groupValues?.get(1)
            }
            if (id != null && YT_ID.matches(id)) return Key("yt:$id", "youtube")
        }
        if (isHost(host, "instagram.com")) {
            IG_PATH.find(path)?.let { return Key("ig:" + it.groupValues[1], "instagram") }
        }

        // Keep non-tracking params (sorted): news.ycombinator.com/item?id=1 and ?id=2 are different pages.
        val query = params.filterNot { (k, _) -> k.startsWith("utm_") || k in TRACKING }
            .sortedWith(compareBy({ it.first }, { it.second }))
            .joinToString("&") { (k, v) -> if (v.isEmpty()) k else "$k=$v" }
        val cleanPath = path.trimEnd('/')
        return Key("web:$host$cleanPath" + if (query.isEmpty()) "" else "?$query", if (isHost(host, "instagram.com")) "instagram" else "web")
    }

    private fun isHost(host: String, domain: String) = host == domain || host.endsWith(".$domain")

    private fun parseQuery(raw: String?): List<Pair<String, String>> =
        raw.orEmpty().split('&').filter { it.isNotEmpty() }
            .map { it.substringBefore('=').lowercase() to it.substringAfter('=', "") }

    private fun sha1(bytes: ByteArray) =
        MessageDigest.getInstance("SHA-1").digest(bytes).joinToString("") { "%02x".format(it) }
}
