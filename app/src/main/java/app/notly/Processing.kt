package app.notly

import android.content.Context
import androidx.room.withTransaction
import com.google.android.gms.tasks.Tasks
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import java.io.IOException
import java.net.URI
import java.util.UUID
import java.util.concurrent.TimeUnit

private const val MAX_BODY = 2L * 1024 * 1024
private const val MAX_TEXT = 20_000
private const val MAX_ATTEMPTS = 5
private val EXTRACT_TYPES = listOf("title", "description", "article_text", "yt_category", "yt_tags", "yt_channel")
private val SEARCH_TYPES = setOf("title", "description", "caption", "article_text", "ocr", "transcript")

/** Workers never return failure(): that would cancel the re-index after it. Failures live in processing_jobs. */
class IndexWorker(c: Context, p: WorkerParameters) : CoroutineWorker(c, p) {
    override suspend fun doWork(): Result {
        Indexer.run(applicationContext, inputData.getString("id")!!)
        return Result.success()
    }
}

/** Reclassifies every item below the current lexicon version (Phase 1 items, or after a lexicon edit). */
class ReclassifyWorker(c: Context, p: WorkerParameters) : CoroutineWorker(c, p) {
    override suspend fun doWork(): Result {
        val app = App.of(applicationContext)
        app.db.items().idsBelowVersion(app.classifier.lexicon.version).forEach { id ->
            // One bad item must not starve the rest.
            runCatching { Indexer.run(applicationContext, id) }.onFailure { android.util.Log.e("Notly", "reclassify $id failed", it) }
        }
        return Result.success()
    }
}

object Indexer {
    private val NO_RULE_HOSTS = setOf("youtube.com", "youtu.be", "instagram.com", "x.com", "twitter.com", "reddit.com", "medium.com", "t.co", "bit.ly", "linkedin.com", "facebook.com")

    /**
     * YouTube: the channel's identity (API channelId or oEmbed author_url), never the host or display name:
     * three Music corrections must not send all of YouTube, or every channel called "Music", to Music.
     */
    fun sourceKey(item: SavedItem, contents: List<ExtractedContent>): String? = when (item.platform) {
        "youtube" -> contents.firstOrNull { it.sourceType == "yt_channel" }?.content?.let { "yt:$it" }
        "web" -> host(item)?.takeIf { it !in NO_RULE_HOSTS }?.let { "host:$it" }
        else -> null
    }

    private fun host(item: SavedItem) = item.originalUrl?.let { runCatching { URI(it).host }.getOrNull() }?.lowercase()?.removePrefix("www.")

    /**
     * Classify + tag + FTS in one transaction that reads current rows inside it, so two concurrent runs for
     * one item serialize and a hint saved meanwhile is never indexed stale. User-assigned rows are never touched.
     */
    suspend fun run(c: Context, id: String) {
        val app = App.of(c)
        val dao = app.db.items()
        val cats = app.db.cats()
        val clf = app.classifier
        app.db.withTransaction {
            val item = dao.get(id) ?: return@withTransaction
            val contents = dao.contents(id)
            val host = host(item)
            val key = sourceKey(item, contents)
            val signals = signals(item, contents)
            val rows = cats.forItem(id)
            val result = clf.classify(signals, cats.ruleRows().associate { it.pattern to it.categoryId },
                rows.filter { it.state == "rejected" }.map { it.categoryId }.toSet())
            if (rows.none { it.source == "user" && it.state == "assigned" }) {
                cats.clearAuto(id)
                cats.put(result.picks.map { ItemCategory(id, it.categoryId, it.confidence, it.source, it.state) })
            }
            cats.clearAutoTags(id)
            result.tags.forEach { (t, _) -> cats.putTag(Tag(t, t)) }
            cats.putItemTags(result.tags.map { (t, src) -> ItemTag(id, t, src) })

            val labels = cats.forItem(id).filter { it.state == "assigned" }.map { clf.taxonomy.path(it.categoryId) }
            val body = (listOfNotNull(item.originalText, item.author, host) + contents.filter { it.sourceType in SEARCH_TYPES }.map { it.content } + labels + result.tags.map { it.first })
                .joinToString("\n").take(MAX_TEXT)
            dao.replaceFts(ItemFts(id, item.title.orEmpty(), body, item.userHint.orEmpty()))

            val status = when (item.platform) {
                "text" -> "ready"
                "youtube", "web" -> when (dao.job(id, "extract")?.status) {
                    null -> "saved"
                    "done" -> "ready"
                    else -> "partial"
                }
                "image" -> when (dao.job(id, "ocr")?.status) {
                    null, "retrying" -> "saved"
                    "done" -> "ready"
                    else -> "partial"
                }
                else -> "partial" // instagram: URL only
            }
            if (status != item.status) dao.setStatus(id, status)
            dao.setClassified(id, clf.lexicon.version, key)
        }
    }

    private fun signals(item: SavedItem, contents: List<ExtractedContent>): Classifier.Signals {
        val byType = contents.groupBy { it.sourceType }
        return Classifier.Signals(
            title = item.title,
            texts = listOfNotNull(item.originalText) + contents.filter { it.sourceType in TEXT_TYPES }.map { it.content },
            hint = item.userHint,
            ytCategoryId = byType["yt_category"]?.firstOrNull()?.content?.toIntOrNull(),
            ytTags = byType["yt_tags"]?.firstOrNull()?.content?.lines().orEmpty(),
            aiVotes = byType["ai_votes"]?.firstOrNull()?.content?.let(Backend::parseVotes).orEmpty(),
            aiTags = byType["ai_tags"]?.firstOrNull()?.content?.lines().orEmpty(),
            host = host(item), sourceKey = sourceKey(item, contents),
        )
    }

    /** Up to 3 choices for triage: the stored suggestion first, then the best-scoring top levels. */
    suspend fun suggestions(c: Context, id: String): List<String> {
        val app = App.of(c)
        val item = app.db.items().get(id) ?: return emptyList()
        val rows = app.db.cats().forItem(id)
        val r = app.classifier.classify(signals(item, app.db.items().contents(id)),
            app.db.cats().ruleRows().associate { it.pattern to it.categoryId }, rows.filter { it.state == "rejected" }.map { it.categoryId }.toSet())
        return (rows.filter { it.state == "suggested" }.map { it.categoryId } + r.picks.map { it.categoryId } + r.ranked.map { it.first })
            .distinctBy { app.classifier.taxonomy.top(it) }.take(3)
    }

    private val TEXT_TYPES = setOf("description", "caption", "article_text", "ocr", "transcript")
}

class ExtractWorker(c: Context, p: WorkerParameters) : CoroutineWorker(c, p) {
    override suspend fun doWork(): Result {
        val dao = App.of(applicationContext).db.items()
        val item = dao.get(inputData.getString("id")!!) ?: return Result.success()
        val url = item.originalUrl ?: return Result.success()
        val attempt = runAttemptCount + 1
        fun job(status: String, err: String? = null) = ProcessingJob(item.id, "extract", status, attempt, err)

        return try {
            val e = if (item.platform == "youtube") Extract.youtube(item.canonicalKey.removePrefix("yt:"), Settings.youtubeKey(applicationContext)?.let { it to Settings.appIdentity(applicationContext) }) else Extract.web(url.replaceFirst(Regex("^http://", RegexOption.IGNORE_CASE), "https://")) // cleartext is blocked on API 28+
            val now = System.currentTimeMillis()
            dao.replaceContents(item.id, EXTRACT_TYPES, e.texts.map { (type, origin, text) ->
                ExtractedContent(UUID.randomUUID().toString(), item.id, type, text, origin = origin, fetchedAt = now)
            })
            dao.fillMeta(item.id, e.title, e.author, e.thumbnail)
            dao.clearSourceGone(item.id)
            dao.putJob(job("done"))
            Result.success()
        } catch (e: HttpError) {
            val gone = e.code == 404 || e.code == 410
            if (gone) dao.setSourceGone(item.id)
            if ((e.code >= 500 || e.code == 408 || e.code == 429) && attempt < MAX_ATTEMPTS) { dao.putJob(job("retrying", "HTTP ${e.code}")); Result.retry() }
            else { dao.putJob(job("failed", "HTTP ${e.code}")); Result.success() }
        } catch (e: IOException) {
            if (attempt < MAX_ATTEMPTS) { dao.putJob(job("retrying", e.toString())); Result.retry() }
            else { dao.putJob(job("failed", e.toString())); Result.success() }
        } catch (e: Exception) { // parse errors etc: not worth retrying
            dao.putJob(job("failed", e.toString())); Result.success()
        }
    }
}

/** On-device text recognition for shared screenshots. Model comes from Play Services; until it has downloaded, process() fails and we retry. */
class OcrWorker(c: Context, p: WorkerParameters) : CoroutineWorker(c, p) {
    override suspend fun doWork(): Result {
        val dao = App.of(applicationContext).db.items()
        val item = dao.get(inputData.getString("id")!!) ?: return Result.success()
        val path = item.thumbnailLocalPath ?: return Result.success()
        val attempt = runAttemptCount + 1
        return try {
            val image = InputImage.fromFilePath(applicationContext, android.net.Uri.fromFile(java.io.File(path)))
            val recognizer = TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
            val text = try { Tasks.await(recognizer.process(image)).text.trim() } finally { recognizer.close() }
            dao.replaceContents(item.id, listOf("ocr"), listOfNotNull(text.ifEmpty { null }?.let {
                ExtractedContent(UUID.randomUUID().toString(), item.id, "ocr", it.take(MAX_TEXT), origin = "mlkit", fetchedAt = System.currentTimeMillis())
            }))
            if (item.title == null) text.lineSequence().firstOrNull { it.isNotBlank() }?.let { dao.fillMeta(item.id, it.take(80), null, null) }
            dao.putJob(ProcessingJob(item.id, "ocr", "done", attempt))
            Result.success()
        } catch (e: java.io.FileNotFoundException) {
            dao.putJob(ProcessingJob(item.id, "ocr", "failed", attempt, e.toString())); Result.success()
        } catch (e: Exception) {
            val retry = attempt < MAX_ATTEMPTS
            dao.putJob(ProcessingJob(item.id, "ocr", if (retry) "retrying" else "failed", attempt, e.toString()))
            if (retry) Result.retry() else Result.success()
        }
    }
}

class HttpError(val code: Int) : IOException("HTTP $code")

object Extract {
    /** texts: (source_type, origin, text) */
    data class Result(val title: String?, val author: String?, val thumbnail: String?, val texts: List<Triple<String, String, String>>)

    private val http = OkHttpClient.Builder().callTimeout(15, TimeUnit.SECONDS).build()

    private fun get(url: String, headers: Map<String, String> = emptyMap()): okhttp3.Response {
        val req = Request.Builder().url(url).header("User-Agent", "Notly/0.2 (personal link library)")
        headers.forEach { (k, v) -> req.header(k, v) }
        val r = http.newCall(req.build()).execute()
        if (!r.isSuccessful) { r.close(); throw HttpError(r.code) }
        return r
    }

    /**
     * With the user's own key: videos.list (1 quota unit) adds description, tags and YouTube's categoryId.
     * The key is restricted to this app, so Google needs the package and signing-cert headers.
     * A bad key or spent quota (400/403) falls back to keyless oEmbed instead of failing the item.
     */
    fun youtube(videoId: String, key: Pair<String, Pair<String, String>>?): Result {
        if (key != null) {
            val (apiKey, ident) = key
            val url = "https://www.googleapis.com/youtube/v3/videos".toHttpUrl().newBuilder()
                .addQueryParameter("part", "snippet").addQueryParameter("id", videoId).addQueryParameter("key", apiKey).build().toString()
            try {
                val j = get(url, mapOf("X-Android-Package" to ident.first, "X-Android-Cert" to ident.second)).use { JSONObject(it.body!!.string()) }
                val sn = j.optJSONArray("items")?.optJSONObject(0)?.optJSONObject("snippet") ?: throw HttpError(404) // private or deleted
                val title = sn.optString("title").ifBlank { null }
                val tags = sn.optJSONArray("tags")?.let { a -> List(a.length()) { a.getString(it) } }.orEmpty()
                return Result(title, sn.optString("channelTitle").ifBlank { null }, "https://i.ytimg.com/vi/$videoId/hqdefault.jpg", listOfNotNull(
                    title?.let { Triple("title", "youtube_api", it) },
                    sn.optString("description").ifBlank { null }?.let { Triple("description", "youtube_api", it.take(MAX_TEXT)) },
                    sn.optString("categoryId").ifBlank { null }?.let { Triple("yt_category", "youtube_api", it) },
                    sn.optString("channelId").ifBlank { null }?.let { Triple("yt_channel", "youtube_api", it) },
                    tags.takeIf { it.isNotEmpty() }?.let { Triple("yt_tags", "youtube_api", it.joinToString("\n")) },
                ))
            } catch (e: HttpError) {
                if (e.code != 400 && e.code != 403) throw e
            }
        }
        return youtube(videoId)
    }

    /** Keyless oEmbed: title, channel, thumbnail. Thumbnail link is stable, so store the link, not the image. */
    fun youtube(videoId: String): Result {
        val url = "https://www.youtube.com/oembed".toHttpUrl().newBuilder()
            .addQueryParameter("url", "https://www.youtube.com/watch?v=$videoId")
            .addQueryParameter("format", "json").build().toString()
        val j = get(url).use { JSONObject(it.body!!.string()) }
        val title = j.optString("title").ifBlank { null }
        return Result(title, j.optString("author_name").ifBlank { null },
            "https://i.ytimg.com/vi/$videoId/hqdefault.jpg",
            listOfNotNull(
                title?.let { Triple("title", "oembed", it) },
                // author_url is the channel page (/@handle or /channel/ID): stable identity without a key.
                j.optString("author_url").ifBlank { null }?.let { Triple("yt_channel", "oembed", it.substringAfter("youtube.com/").lowercase()) },
            ))
    }

    /** JSON-LD → main text → OpenGraph, HTML only, 2 MB cap. */
    fun web(url: String): Result {
        val doc = get(url).use { r ->
            val type = r.body!!.contentType()
            if (type == null || type.subtype !in setOf("html", "xhtml+xml")) throw IllegalStateException("not HTML: $type")
            val src = r.body!!.source()
            src.request(MAX_BODY)
            val bytes = src.buffer.readByteArray(minOf(src.buffer.size, MAX_BODY))
            Jsoup.parse(bytes.inputStream(), type.charset()?.name(), r.request.url.toString())
        }
        val ld = jsonLd(doc)
        val og = { p: String -> doc.selectFirst("meta[property=og:$p], meta[name=og:$p]")?.attr("content")?.ifBlank { null } }
        val description = ld?.optString("description")?.ifBlank { null } ?: og("description")
            ?: doc.selectFirst("meta[name=description]")?.attr("content")?.ifBlank { null }
        val title = ld?.let { it.optString("headline").ifBlank { it.optString("name") } }?.ifBlank { null }
            ?: og("title") ?: doc.title().ifBlank { null }
        val author = ld?.opt("author")?.let { a ->
            when (a) { is JSONObject -> a.optString("name"); is JSONArray -> a.optJSONObject(0)?.optString("name"); else -> a.toString() }
        }?.ifBlank { null }
        val text = mainText(doc)
        return Result(title, author, og("image"), listOfNotNull(
            title?.let { Triple("title", if (ld != null) "jsonld" else "opengraph", it) },
            description?.let { Triple("description", if (ld?.has("description") == true) "jsonld" else "opengraph", it) },
            text?.let { Triple("article_text", "readability", it) },
        ))
    }

    private val LD_TYPES = setOf("Article", "NewsArticle", "BlogPosting", "VideoObject", "Recipe", "Product", "WebPage")

    private fun jsonLd(doc: Document): JSONObject? {
        for (s in doc.select("script[type=application/ld+json]")) {
            val root = runCatching { s.data().trim().let { if (it.startsWith("[")) JSONArray(it) else JSONObject(it) } }.getOrNull() ?: continue
            val candidates = when (root) {
                is JSONArray -> List(root.length()) { root.optJSONObject(it) }
                is JSONObject -> root.optJSONArray("@graph")?.let { g -> List(g.length()) { g.optJSONObject(it) } } ?: listOf(root)
                else -> emptyList()
            }
            candidates.filterNotNull().firstOrNull { o ->
                val t = o.opt("@type"); (t is String && t in LD_TYPES) || (t is JSONArray && (0 until t.length()).any { t.optString(it) in LD_TYPES })
            }?.let { return it }
        }
        return null
    }

    // ponytail: <article>/<main> heuristic instead of Readability4J (it pins jsoup 1.11). Swap in a real
    // readability port if junk text shows up in search on your saved sites.
    private fun mainText(doc: Document): String? {
        doc.select("script, style, noscript, nav, header, footer, aside, form, iframe, svg").remove()
        val root = doc.selectFirst("article") ?: doc.selectFirst("main") ?: doc.selectFirst("[role=main]") ?: doc.body() ?: return null
        return root.text().take(MAX_TEXT).ifBlank { null }
    }
}
