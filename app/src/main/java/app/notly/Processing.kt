package app.notly

import android.content.Context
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

/** Workers never return failure(): that would cancel the re-index after it. Failures live in processing_jobs. */
class IndexWorker(c: Context, p: WorkerParameters) : CoroutineWorker(c, p) {
    override suspend fun doWork(): Result {
        val dao = App.of(applicationContext).db.items()
        val item = dao.get(inputData.getString("id")!!) ?: return Result.success()
        val contents = dao.contents(item.id)
        val host = item.originalUrl?.let { runCatching { URI(it).host }.getOrNull() }
        val body = (listOfNotNull(item.originalText, item.author, host) + contents.map { it.content })
            .joinToString("\n").take(MAX_TEXT)
        dao.replaceFts(ItemFts(item.id, item.title.orEmpty(), body, item.userHint.orEmpty()))

        val status = when (item.platform) {
            "text" -> "ready"
            "youtube", "web" -> when (dao.job(item.id, "extract")?.status) {
                null -> "saved"
                "done" -> "ready"
                else -> "partial"
            }
            else -> "partial" // instagram (URL only) and images (OCR is Phase 2)
        }
        if (status != item.status) dao.setStatus(item.id, status)
        return Result.success()
    }
}

class ExtractWorker(c: Context, p: WorkerParameters) : CoroutineWorker(c, p) {
    override suspend fun doWork(): Result {
        val dao = App.of(applicationContext).db.items()
        val item = dao.get(inputData.getString("id")!!) ?: return Result.success()
        val url = item.originalUrl ?: return Result.success()
        val attempt = runAttemptCount + 1
        fun job(status: String, err: String? = null) = ProcessingJob(item.id, "extract", status, attempt, err)

        return try {
            val e = if (item.platform == "youtube") Extract.youtube(item.canonicalKey.removePrefix("yt:")) else Extract.web(url.replaceFirst(Regex("^http://", RegexOption.IGNORE_CASE), "https://")) // cleartext is blocked on API 28+
            val now = System.currentTimeMillis()
            dao.replaceContents(item.id, e.texts.map { (type, origin, text) ->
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

class HttpError(val code: Int) : IOException("HTTP $code")

object Extract {
    /** texts: (source_type, origin, text) */
    data class Result(val title: String?, val author: String?, val thumbnail: String?, val texts: List<Triple<String, String, String>>)

    private val http = OkHttpClient.Builder().callTimeout(15, TimeUnit.SECONDS).build()

    private fun get(url: String): okhttp3.Response {
        val r = http.newCall(Request.Builder().url(url).header("User-Agent", "Notly/0.1 (personal link library)").build()).execute()
        if (!r.isSuccessful) { r.close(); throw HttpError(r.code) }
        return r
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
            listOfNotNull(title?.let { Triple("title", "oembed", it) }))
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
