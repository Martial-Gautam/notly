package app.notly

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaMetadataRetriever
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import com.google.android.gms.tasks.Tasks
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import org.jsoup.Jsoup
import java.io.File
import java.io.IOException
import java.util.UUID
import java.util.concurrent.TimeUnit

/**
 * Plan 5: reads a public Instagram Reel, post or carousel the way a logged-out desktop browser sees it.
 * Personal-use setting, off by default. Media is downloaded, read, and deleted in the same run.
 */
object Reels {
    private const val DESKTOP_UA = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"
    private const val MAX_PAGE = 4L * 1024 * 1024
    const val MAX_AUDIO = 4_000_000L // the Worker's /transcribe limit
    const val MAX_VIDEO = 20L * 1024 * 1024
    const val MAX_IMAGE = 5L * 1024 * 1024
    private const val MAX_SLIDES = 10
    private const val MAX_COMMENTS = 10
    const val MAX_ATTEMPTS = 3 // fewer than other stages: each retry is another page load against the anonymous limit

    class LoginWall : IOException("Instagram asked to log in (anonymous limit or private post)")

    sealed interface Slide { val audioUrl: String? }
    data class Video(val videoUrl: String?, override val audioUrl: String?) : Slide
    data class Image(val imageUrl: String) : Slide { override val audioUrl: String? get() = null }
    data class Media(val caption: String?, val username: String?, val slides: List<Slide>, val comments: List<String>)

    private val http = OkHttpClient.Builder().callTimeout(30, TimeUnit.SECONDS).build()

    fun bytes(url: String, cap: Long, ua: String = DESKTOP_UA): ByteArray =
        http.newCall(Request.Builder().url(url).header("User-Agent", ua).build()).execute().use { r ->
            if (!r.isSuccessful) throw HttpError(r.code)
            if ("/accounts/login" in r.request.url.encodedPath) throw LoginWall()
            val src = r.body!!.source()
            src.request(cap + 1)
            if (src.buffer.size > cap) throw IOException("larger than $cap bytes")
            src.buffer.readByteArray()
        }

    /** Not retried: the page loaded, it just holds nothing we can read. The message says which case it was. */
    class NoMedia(why: String) : Exception(why)

    fun fetch(shortcode: String): Media {
        val html = String(bytes("https://www.instagram.com/p/$shortcode/", MAX_PAGE))
        return parse(html, shortcode) ?: throw NoMedia(
            // Seen 2026-12-19: HTTP 200 with Instagram's "post isn't available" route for logged-out visitors.
            if ("PolarisErrorRoot" in html) "error route: post unavailable to logged-out visitors" else "no media JSON in page")
    }

    // ponytail: walks every embedded JSON blob for the media object instead of one fixed path, since Instagram
    // moves the wrapper often. When this returns null for public posts, check yt-dlp's instagram extractor changelog.
    fun parse(html: String, shortcode: String): Media? {
        val blobs = Jsoup.parse(html).select("script[type=application/json]").mapNotNull { runCatching { JSONObject(it.data()) }.getOrNull() }
        val found = mutableListOf<JSONObject>()
        blobs.forEach { walk(it) { o -> if (o.has("video_versions") || o.has("carousel_media") || o.has("image_versions2")) found += o } }
        val m = found.firstOrNull { it.optString("code") == shortcode } ?: found.firstOrNull { it.has("caption") } ?: return null
        val slides = (m.optJSONArray("carousel_media")?.let { a -> List(a.length()) { a.optJSONObject(it) }.filterNotNull() } ?: listOf(m))
            .take(MAX_SLIDES).mapNotNull(::slide)
        val comments = mutableListOf<String>()
        walk(m) { o -> if (comments.size < MAX_COMMENTS) o.optJSONObject("node")?.optString("text")?.ifBlank { null }?.let { comments += it } }
        return Media(m.optJSONObject("caption")?.optString("text")?.ifBlank { null },
            m.optJSONObject("user")?.optString("username")?.ifBlank { null }, slides, comments.distinct())
    }

    private fun slide(o: JSONObject): Slide? {
        val videos = o.optJSONArray("video_versions")
        if (videos != null && videos.length() > 0) {
            val smallest = List(videos.length()) { videos.optJSONObject(it) }.filterNotNull().minByOrNull { it.optInt("width", Int.MAX_VALUE) }
            return Video(smallest?.optString("url")?.ifBlank { null }, o.optString("video_dash_manifest").ifBlank { null }?.let(::audioUrl))
        }
        val c = o.optJSONObject("image_versions2")?.optJSONArray("candidates") ?: return null
        // Largest image: small text in a slide needs the pixels.
        return List(c.length()) { c.optJSONObject(it) }.filterNotNull().maxByOrNull { it.optInt("width") }
            ?.optString("url")?.ifBlank { null }?.let(::Image)
    }

    /** The audio-only BaseURL in the DASH manifest (XML inside a JSON string). */
    fun audioUrl(manifest: String): String? {
        val set = Regex("<AdaptationSet[^>]*>.*?</AdaptationSet>", RegexOption.DOT_MATCHES_ALL).findAll(manifest)
            .map { it.value }.firstOrNull { "contentType=\"audio\"" in it || "mimeType=\"audio/" in it } ?: return null
        return Regex("<BaseURL>(.*?)</BaseURL>").find(set)?.groupValues?.get(1)
            ?.replace("&amp;", "&")?.replace("&lt;", "<")?.replace("&gt;", ">")?.replace("&quot;", "\"")?.replace("&#39;", "'")
    }

    private fun walk(v: Any?, visit: (JSONObject) -> Unit) {
        when (v) {
            is JSONObject -> { visit(v); v.keys().forEach { walk(v.opt(it), visit) } }
            is JSONArray -> for (i in 0 until v.length()) walk(v.opt(i), visit)
        }
    }
}

enum class ReelOutcome { DONE, RETRY, FAILED, BLOCKED }

class ReelWorker(c: Context, p: WorkerParameters) : CoroutineWorker(c, p) {
    override suspend fun doWork(): Result =
        if (readReel(applicationContext, inputData.getString("id")!!, runAttemptCount + 1, Reels.MAX_ATTEMPTS) == ReelOutcome.RETRY) Result.retry()
        else Result.success() // never failure(): that would cancel the AI vote and re-index after it
}

/** Reels saved before the setting was on: one at a time, so we stay one polite visitor, not a burst. */
class ReelBackfillWorker(c: Context, p: WorkerParameters) : CoroutineWorker(c, p) {
    override suspend fun doWork(): Result {
        val ctx = applicationContext
        // Only Reels saved before the switch: later saves get ReelWorker, so the two never load the same page.
        val before = inputData.getLong("before", 0L)
        var blockedInRow = 0
        // ponytail: ≤50 per run, 3 s apart; switching the setting on again continues. No AI re-vote for these.
        for (id in App.of(ctx).db.items().unreadReels(before, 50)) {
            if (!Backend.reelsOn(ctx)) break
            val outcome = readReel(ctx, id, Reels.MAX_ATTEMPTS, Reels.MAX_ATTEMPTS)
            runCatching { Indexer.run(ctx, id) }.onFailure { android.util.Log.e("Notly", "index $id", it) }
            // Two blocked in a row: Instagram is refusing us, not one post. Stop; blocked items rejoin the next run.
            blockedInRow = if (outcome == ReelOutcome.BLOCKED) blockedInRow + 1 else 0
            if (blockedInRow >= 2) break
            kotlinx.coroutines.delay(3_000)
        }
        return Result.success()
    }
}

/**
 * Page load → audio to /transcribe, frames and images to on-device OCR → stored as extracted text.
 * BLOCKED (login wall, 429, error route) writes a "blocked" job, which the back-fill picks up again later.
 */
suspend fun readReel(ctx: Context, id: String, attempt: Int, maxAttempts: Int): ReelOutcome {
    val dao = App.of(ctx).db.items()
    val item = dao.get(id) ?: return ReelOutcome.FAILED
    val shortcode = item.canonicalKey.removePrefix("ig:").takeIf { item.canonicalKey.startsWith("ig:") && Backend.reelsOn(ctx) }
        ?: return ReelOutcome.FAILED // DM saves without a link have no shortcode: they keep their caption
    fun job(status: String, err: String? = null) = ProcessingJob(item.id, "media", status, attempt, err)

    val media = try {
        Reels.fetch(shortcode)
    } catch (e: Reels.LoginWall) {
        dao.putJob(job("blocked", e.message)); return ReelOutcome.BLOCKED
    } catch (e: HttpError) {
        val o = when {
            (e.code >= 500 || e.code == 429) && attempt < maxAttempts -> ReelOutcome.RETRY
            e.code == 429 -> ReelOutcome.BLOCKED
            else -> ReelOutcome.FAILED
        }
        dao.putJob(job(when (o) { ReelOutcome.RETRY -> "retrying"; ReelOutcome.BLOCKED -> "blocked"; else -> "failed" }, "HTTP ${e.code}")); return o
    } catch (e: IOException) {
        val retry = attempt < maxAttempts
        dao.putJob(job(if (retry) "retrying" else "failed", e.toString())); return if (retry) ReelOutcome.RETRY else ReelOutcome.FAILED
    } catch (e: Reels.NoMedia) {
        // The error route may mean "post gone" or "Instagram refuses this client": treated as blocked, so it's tried again later.
        val blocked = e.message.orEmpty().startsWith("error route")
        dao.putJob(job(if (blocked) "blocked" else "failed", e.message)); return if (blocked) ReelOutcome.BLOCKED else ReelOutcome.FAILED
    } catch (e: Exception) { // parse errors: not worth retrying
        dao.putJob(job("failed", e.toString())); return ReelOutcome.FAILED
    }

    // Each slide on its own: one bad slide (or today's transcription limit) keeps the rest.
    val transcripts = mutableListOf<String>()
    val screenText = mutableListOf<String>()
    val recognizer = TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
    try {
        for (s in media.slides) {
            s.audioUrl?.takeIf { Backend.configured() }?.let { url ->
                runCatching { Backend.transcribe(ctx, Reels.bytes(url, Reels.MAX_AUDIO)) }
                    .onSuccess { if (it.isNotBlank()) transcripts += it }.onFailure { android.util.Log.w("Notly", "transcribe ${item.id}", it) }
            }
            runCatching {
                when (s) {
                    is Reels.Image -> Reels.bytes(s.imageUrl, Reels.MAX_IMAGE).let { b -> ocr(recognizer, listOfNotNull(BitmapFactory.decodeByteArray(b, 0, b.size))) }
                    is Reels.Video -> s.videoUrl?.let { frames(ctx, it, item.id) }.orEmpty().let { ocr(recognizer, it) }
                }
            }.onSuccess { if (it.isNotBlank()) screenText += it }.onFailure { android.util.Log.w("Notly", "ocr ${item.id}", it) }
        }
    } finally { recognizer.close() }

    val now = System.currentTimeMillis()
    fun row(type: String, text: String?, origin: String) = text?.ifBlank { null }?.let { ExtractedContent(UUID.randomUUID().toString(), item.id, type, it.take(20_000), origin = origin, fetchedAt = now) }
    val rows = listOfNotNull(
        row("caption", media.caption, "instagram_page"),
        row("transcript", transcripts.joinToString("\n\n"), "whisper"),
        row("ocr", screenText.joinToString("\n\n"), "mlkit"),
        row("comments", media.comments.joinToString("\n"), "instagram_page"),
    )
    // Replace only what this run produced: a slide that failed today never wipes text an earlier run found.
    dao.replaceContents(item.id, rows.map { it.sourceType }, rows)
    dao.fillMeta(item.id, null, media.username, null)
    dao.putJob(job("done"))
    return ReelOutcome.DONE
}

/** ~6 frames from the smallest video version. The file lives only for this call. */
private fun frames(ctx: Context, url: String, id: String): List<Bitmap> {
    val file = File(ctx.cacheDir, "reel-$id.mp4")
    val mmr = MediaMetadataRetriever()
    try {
        file.writeBytes(Reels.bytes(url, Reels.MAX_VIDEO))
        mmr.setDataSource(file.path)
        val ms = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: return emptyList()
        return (1..6).mapNotNull { i -> mmr.getFrameAtTime(ms * 1000 * i / 7, MediaMetadataRetriever.OPTION_CLOSEST_SYNC) }
    } finally {
        mmr.release()
        file.delete()
    }
}

/** On-screen text repeats across frames: keep each line once, in first-seen order. */
private fun ocr(recognizer: com.google.mlkit.vision.text.TextRecognizer, images: List<Bitmap>): String =
    images.flatMap { bmp -> Tasks.await(recognizer.process(InputImage.fromBitmap(bmp, 0))).text.lines() }
        .map { it.trim() }.filter { it.isNotEmpty() }.distinct().joinToString("\n")
