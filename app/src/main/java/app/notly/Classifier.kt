package app.notly

import org.json.JSONObject

/**
 * Pure Kotlin classifier cascade (no android.*). Each signal casts a weighted vote with a source;
 * votes combine by noisy-OR; thresholds and an evidence gate decide assigned / suggested / unsorted.
 * Embeddings (spec step 4) and the AI pass (step 5) plug in later as more votes.
 */
class Classifier(val taxonomy: Taxonomy, val lexicon: Lexicon) {

    data class Cat(val id: String, val name: String, val parent: String?, val youtube: List<Int>, val domains: List<String>)

    class Taxonomy(val cats: Map<String, Cat>) {
        val children = cats.values.groupBy { it.parent }
        fun top(id: String): String = cats[id]?.parent?.let(::top) ?: id
        fun path(id: String): String = cats[id]?.let { c -> c.parent?.let { path(it) + " › " } .orEmpty() + c.name } ?: id
        fun subtree(id: String): List<String> = listOf(id) + children[id].orEmpty().flatMap { subtree(it.id) }

        companion object {
            fun parse(json: String): Taxonomy {
                val out = LinkedHashMap<String, Cat>()
                fun walk(arr: org.json.JSONArray?, parent: String?) {
                    for (i in 0 until (arr?.length() ?: 0)) {
                        val o = arr!!.getJSONObject(i)
                        val id = o.getString("id")
                        out[id] = Cat(id, o.getString("name"), parent, o.ints("youtube"), o.strings("domains"))
                        walk(o.optJSONArray("children"), id)
                    }
                }
                walk(JSONObject(json).getJSONArray("categories"), null)
                return Taxonomy(out)
            }
        }
    }

    class Lexicon(val version: Int, val phrases: Map<String, Map<String, Double>>, val aliases: Map<String, String>) {
        companion object {
            fun parse(json: String): Lexicon {
                val o = JSONObject(json)
                val p = o.getJSONObject("phrases")
                val a = o.optJSONObject("aliases") ?: JSONObject()
                return Lexicon(
                    o.getInt("version"),
                    p.keys().asSequence().associateWith { c -> p.getJSONObject(c).let { m -> m.keys().asSequence().associateWith { m.getDouble(it) } } },
                    a.keys().asSequence().associateWith { a.getString(it) },
                )
            }
        }
    }

    data class Signals(
        val title: String? = null,
        val texts: List<String> = emptyList(), // description, caption, article text, OCR, shared text
        val hint: String? = null,
        val ytCategoryId: Int? = null,
        val ytTags: List<String> = emptyList(),
        val host: String? = null,
        val sourceKey: String? = null,
        val aiVotes: List<Pair<String, Double>> = emptyList(), // from the Worker (Groq / Workers AI)
        val aiTags: List<String> = emptyList(),
    )

    data class Pick(val categoryId: String, val confidence: Double, val source: String, val state: String) // assigned | suggested

    data class Result(val picks: List<Pick>, val ranked: List<Pair<String, Double>>, val tags: List<Pair<String, String>>, val evidence: Boolean)

    private data class Vote(val w: Double, val source: String, val strong: Boolean)

    /** [rules]: learned sourceKey → categoryId. [rejected]: categories the user said ✗ to; never suggested again. */
    fun classify(s: Signals, rules: Map<String, String> = emptyMap(), rejected: Set<String> = emptySet()): Result {
        val body = (listOfNotNull(s.title) + s.texts).joinToString("\n")
        val clean = stripUrls(body).lowercase()
        val tokens = tokens(clean)
        val hashtags = HASHTAG.findAll(body.lowercase()).map { it.groupValues[1].replace("_", "") }.toSet()
        val hintTokens = tokens(s.hint.orEmpty().lowercase())
        val joined = " " + tokens.joinToString(" ") + " "
        val joinedHint = " " + hintTokens.joinToString(" ") + " "

        val votes = HashMap<String, MutableList<Vote>>()
        fun vote(cat: String, v: Vote) { votes.getOrPut(cat) { mutableListOf() } += v }

        for (c in taxonomy.cats.values) {
            if (s.ytCategoryId != null && s.ytCategoryId in c.youtube) vote(c.id, Vote(0.8, "yt_category", true))
            if (s.host != null && c.domains.any { s.host == it || s.host.endsWith(".$it") }) vote(c.id, Vote(0.9, "rule", true))
        }
        // AI is a vote, not evidence: a confident guess on "wait for it 😂" must not auto-file it (acceptance #7).
        s.aiVotes.filter { it.first in taxonomy.cats }.forEach { (cat, conf) -> vote(cat, Vote(conf.coerceIn(0.0, 1.0) * 0.85, "ai", false)) }
        s.sourceKey?.let { k -> rules[k]?.takeIf { it in taxonomy.cats }?.let { vote(it, Vote(0.9, "rule", true)) } }

        for ((cat, phrases) in lexicon.phrases) {
            if (cat !in taxonomy.cats) continue
            val hits = mutableListOf<Vote>()
            for ((phrase, w) in phrases) {
                val p = " $phrase "
                when {
                    p in joinedHint -> hits += Vote(minOf(0.95, w + 0.3), "user_hint", true)
                    phrase.replace(" ", "") in hashtags -> hits += Vote(minOf(0.9, w + 0.1), "hashtag", true)
                    p in joined -> hits += Vote(w, "lexicon", false)
                }
            }
            if (hits.isNotEmpty()) {
                val best = hits.maxBy { it.w }
                vote(cat, Vote(minOf(0.92, noisyOr(hits.map { it.w })), best.source, hits.any { it.strong }))
            }
        }

        // Remove rejected categories and everything under them.
        val blocked = rejected.flatMap { taxonomy.subtree(it) }.toSet()
        blocked.forEach { votes.remove(it) }

        fun subtreeScore(id: String) = noisyOr(taxonomy.subtree(id).flatMap { votes[it].orEmpty() }.map { it.w })
        val tops = taxonomy.cats.values.filter { it.parent == null && it.id != UNSORTED && it.id !in blocked }
            .map { it.id to subtreeScore(it.id) }.filter { it.second > 0 }.sortedByDescending { it.second }

        val meaningful = tokens.count { it.length >= 3 && it !in STOP }
        val tags = tags(s, hashtags)
        if (tops.isEmpty()) return Result(emptyList(), emptyList(), tags, meaningful >= MIN_WORDS)

        fun pick(top: String, score: Double): Pick? {
            if (score < SUGGEST) return null
            // Descend to the most specific category that still has real support.
            var node = top
            while (true) {
                val next = taxonomy.children[node].orEmpty().filter { it.id !in blocked }
                    .map { it.id to subtreeScore(it.id) }.maxByOrNull { it.second }
                if (next == null || next.second < SUGGEST) break
                node = next.first
            }
            val sub = taxonomy.subtree(top).flatMap { votes[it].orEmpty() }
            // Two independent signals on one category (AI + word list) also count, so short captions can file.
            val agree = taxonomy.subtree(top).any { id -> votes[id].orEmpty().let { v -> v.any { it.source == "ai" } && v.any { it.source == "lexicon" } } }
            val evidence = meaningful >= MIN_WORDS || sub.any { it.strong } || agree
            val state = if (score >= ASSIGN && evidence) "assigned" else "suggested"
            return Pick(node, score, sub.maxBy { it.w }.source, state)
        }

        val picks = mutableListOf<Pick>()
        pick(tops[0].first, tops[0].second)?.let { picks += it }
        // A second category only from another top level, both auto-assigned, within 0.10.
        if (picks.firstOrNull()?.state == "assigned" && tops.size > 1 && tops[1].second >= ASSIGN && tops[0].second - tops[1].second <= 0.10) {
            pick(tops[1].first, tops[1].second)?.takeIf { it.state == "assigned" }?.let { picks += it }
        }
        return Result(picks, tops.take(3), tags, meaningful >= MIN_WORDS || votes.values.flatten().any { it.strong })
    }

    private fun tags(s: Signals, hashtags: Set<String>): List<Pair<String, String>> {
        val out = LinkedHashMap<String, String>()
        fun add(raw: String, source: String) { normTag(raw)?.let { out.putIfAbsent(it, source) } }
        s.hint?.takeIf { it.isNotBlank() }?.let { add(it, "user_hint") }
        hashtags.forEach { add(it, "hashtag") }
        s.ytTags.forEach { add(it, "yt_tags") }
        s.aiTags.forEach { add(it, "ai") }
        return out.entries.take(5).map { it.key to it.value }
    }

    /** lowercase kebab-case, alias table, naive singular. */
    fun normTag(raw: String): String? {
        var t = raw.lowercase().trim().replace(Regex("[\\s_]+"), "-").replace(Regex("[^\\p{L}\\p{N}-]"), "").trim('-')
        if (t.length < 2 || t.length > 40) return null
        lexicon.aliases[t]?.let { return it }
        // ponytail: naive singular (drop trailing s); swap for a real stemmer if odd tags show up.
        if (t.length > 3 && t.endsWith("s") && !t.endsWith("ss")) t = t.dropLast(1)
        return lexicon.aliases[t] ?: t
    }

    companion object {
        const val ASSIGN = 0.75
        const val SUGGEST = 0.45
        const val MIN_WORDS = 12
        const val UNSORTED = "unsorted"
        private val URL = Regex("""https?://\S+|www\.\S+""", RegexOption.IGNORE_CASE)
        private val HASHTAG = Regex("""#([\p{L}\p{N}_]+)""")
        private val TOKEN = Regex("""[\p{L}\p{N}]+""")
        private val STOP = setOf(
            "the", "and", "for", "you", "this", "that", "with", "are", "was", "but", "not", "have", "has", "from", "your",
            "all", "can", "will", "just", "what", "when", "how", "who", "out", "get", "one", "our", "they", "its", "it's",
            "wait", "watch", "follow", "like", "share", "comment", "subscribe", "link", "bio", "video", "reel", "reels",
        )

        fun stripUrls(s: String) = s.replace(URL, " ")
        fun tokens(s: String) = TOKEN.findAll(s).map { it.value }.toList()
        fun noisyOr(ws: List<Double>) = 1 - ws.fold(1.0) { acc, w -> acc * (1 - w) }
    }
}

private fun JSONObject.ints(k: String) = optJSONArray(k)?.let { a -> List(a.length()) { a.getInt(it) } }.orEmpty()
private fun JSONObject.strings(k: String) = optJSONArray(k)?.let { a -> List(a.length()) { a.getString(it) } }.orEmpty()
