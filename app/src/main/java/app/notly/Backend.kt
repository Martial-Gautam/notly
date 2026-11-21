package app.notly

import android.content.Context
import android.util.Log
import androidx.work.*
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.util.UUID
import java.util.concurrent.TimeUnit

/** The user's own Cloudflare Worker: AI sorting votes and the Telegram/bookmarklet inbox. Off until configured. */
object Backend {
    private const val MAX_ATTEMPTS = 5
    private const val AI_TEXT_CAP = 3000
    private const val BACKLOG_PER_RUN = 50
    private val http = OkHttpClient.Builder().callTimeout(30, TimeUnit.SECONDS).build()

    private fun prefs(c: Context) = c.getSharedPreferences("settings", Context.MODE_PRIVATE)
    fun url(c: Context) = prefs(c).getString("worker_url", null)?.trimEnd('/')?.ifBlank { null }
    fun token(c: Context) = prefs(c).getString("worker_token", null)?.ifBlank { null }
    fun configured(c: Context) = url(c) != null && token(c) != null
    fun save(c: Context, url: String, token: String) =
        prefs(c).edit().putString("worker_url", url.trim()).putString("worker_token", token.trim()).apply()

    private fun call(c: Context, path: String, body: JSONObject? = null): JSONObject {
        val req = Request.Builder().url(url(c)!! + path).header("Authorization", "Bearer ${token(c)}")
        if (body != null) req.post(body.toString().toRequestBody("application/json".toMediaType()))
        http.newCall(req.build()).execute().use { r ->
            if (!r.isSuccessful) throw HttpError(r.code)
            return JSONObject(r.body!!.string())
        }
    }

    /** For Settings › Test connection. */
    fun health(c: Context): String = runCatching {
        val j = call(c, "/health")
        "Connected. AI sorting: ${if (j.optBoolean("groq")) "Groq + Workers AI" else "Workers AI only"}. " +
            "Telegram: ${if (j.optBoolean("telegram")) "linked" else "not linked yet"}."
    }.getOrElse { e -> if (e is HttpError && e.code == 401) "The token doesn't match the Worker's APP_TOKEN." else "Couldn't reach the Worker: ${e.message}" }

    /** Stored as an ai_votes row: [{"id":..,"confidence":..}] */
    fun parseVotes(json: String): List<Pair<String, Double>> = runCatching {
        val a = JSONArray(json)
        // One vote per category: duplicates would compound by noisy-OR into a false "assigned".
        List(a.length()) { a.getJSONObject(it).let { o -> o.getString("id") to o.optDouble("confidence", 0.0) } }
            .groupBy { it.first }.map { (id, v) -> id to v.maxOf { it.second } }
    }.getOrDefault(emptyList())

    enum class Outcome { DONE, SKIPPED, RETRY, FAILED }

    /**
     * Sends only what the spec's consent list names: title, caption/shared text, description, hint.
     * Never OCR text (screenshots often hold chats or bank details). Skips items the user already filed.
     */
    suspend fun aiVote(c: Context, id: String, attempt: Int): Outcome {
        if (!configured(c)) return Outcome.SKIPPED
        val app = App.of(c)
        val item = app.db.items().get(id) ?: return Outcome.SKIPPED
        if (app.db.cats().forItem(id).any { it.source == "user" && it.state == "assigned" }) return Outcome.SKIPPED
        val contents = app.db.items().contents(id)
        fun job(status: String, err: String? = null) = ProcessingJob(id, "ai", status, attempt, err)
        // An image's title may be its first OCR line: that must not leave the phone either.
        val title = item.title.takeUnless { item.platform == "image" && contents.any { it.sourceType == "ocr" } }
        val text = (listOfNotNull(title, item.userHint?.let { "Hint: $it" }, item.originalText) +
            contents.filter { it.sourceType in setOf("description", "caption") }.map { it.content })
            .joinToString("\n").take(AI_TEXT_CAP)
        if (Classifier.stripUrls(text).isBlank()) { app.db.items().putJob(job("skipped")); return Outcome.SKIPPED }
        val tax = app.classifier.taxonomy
        val cats = JSONArray().apply {
            tax.cats.values.filter { it.id != Classifier.UNSORTED }.forEach { put(JSONObject().put("id", it.id).put("path", tax.path(it.id))) }
        }
        return try {
            val r = call(c, "/classify", JSONObject().put("text", text).put("categories", cats))
            val votes = r.optJSONArray("categories") ?: JSONArray()
            val tags = r.optJSONArray("tags") ?: JSONArray()
            val now = System.currentTimeMillis()
            app.db.items().replaceContents(id, listOf("ai_votes", "ai_tags"), listOfNotNull(
                ExtractedContent(UUID.randomUUID().toString(), id, "ai_votes", votes.toString(), origin = r.optString("origin", "ai"), fetchedAt = now),
                tags.takeIf { it.length() > 0 }?.let { t ->
                    ExtractedContent(UUID.randomUUID().toString(), id, "ai_tags", List(t.length()) { t.getString(it) }.joinToString("\n"), origin = r.optString("origin", "ai"), fetchedAt = now)
                },
            ))
            app.db.items().putJob(job("done"))
            Outcome.DONE
        } catch (e: HttpError) {
            val retry = (e.code >= 500 || e.code == 429) && attempt < MAX_ATTEMPTS
            app.db.items().putJob(job(if (retry) "retrying" else "failed", "HTTP ${e.code}"))
            if (retry) Outcome.RETRY else Outcome.FAILED
        } catch (e: IOException) {
            val retry = attempt < MAX_ATTEMPTS
            app.db.items().putJob(job(if (retry) "retrying" else "failed", e.toString()))
            if (retry) Outcome.RETRY else Outcome.FAILED
        } catch (e: Exception) {
            app.db.items().putJob(job("failed", e.toString())); Outcome.FAILED
        }
    }

    /** Pull Telegram/bookmarklet saves, save each through the normal path, then acknowledge (only after the save commits). */
    suspend fun syncInbox(c: Context): Int {
        if (!configured(c)) return 0
        val items = call(c, "/inbox").optJSONArray("items") ?: return 0
        val done = JSONArray()
        for (i in 0 until items.length()) {
            val o = items.getJSONObject(i)
            // One bad row must not block the queue forever: it's logged and acknowledged like the rest.
            runCatching { Payload.save(c, Payload(o.getString("text"), if (o.isNull("title")) null else o.getString("title"), emptyList()), o.getString("source")) }
                .onFailure { Log.e("Notly", "inbox row ${o.opt("id")} not saved", it) }
            done.put(o.getLong("id"))
        }
        if (done.length() > 0) call(c, "/inbox/ack", JSONObject().put("ids", done))
        return done.length()
    }

    /** On app open: inbox now + every 15 minutes, and an AI pass over the unsorted backlog. */
    fun schedule(c: Context) {
        if (!configured(c)) return
        val wm = WorkManager.getInstance(c)
        val net = Constraints(requiredNetworkType = NetworkType.CONNECTED)
        wm.enqueueUniqueWork("inbox-now", ExistingWorkPolicy.KEEP, OneTimeWorkRequestBuilder<InboxWorker>().setConstraints(net).build())
        wm.enqueueUniquePeriodicWork("inbox", ExistingPeriodicWorkPolicy.KEEP,
            PeriodicWorkRequestBuilder<InboxWorker>(15, TimeUnit.MINUTES).setConstraints(net).build())
        wm.enqueueUniqueWork("ai-backlog", ExistingWorkPolicy.KEEP, OneTimeWorkRequestBuilder<AiBacklogWorker>().setConstraints(net).build())
    }

    suspend fun backlog(c: Context) {
        val app = App.of(c)
        // ponytail: sequential, ≤50 per run, to stay far under free-tier limits. Next app open continues.
        app.db.items().aiBacklog(BACKLOG_PER_RUN).forEach { id ->
            if (aiVote(c, id, MAX_ATTEMPTS) == Outcome.DONE) runCatching { Indexer.run(c, id) }.onFailure { Log.e("Notly", "index $id", it) }
        }
    }
}

class AiWorker(c: Context, p: WorkerParameters) : CoroutineWorker(c, p) {
    override suspend fun doWork(): Result =
        if (Backend.aiVote(applicationContext, inputData.getString("id")!!, runAttemptCount + 1) == Backend.Outcome.RETRY) Result.retry()
        else Result.success() // never failure(): that would cancel the re-index after it
}

class AiBacklogWorker(c: Context, p: WorkerParameters) : CoroutineWorker(c, p) {
    override suspend fun doWork(): Result { Backend.backlog(applicationContext); return Result.success() }
}

class InboxWorker(c: Context, p: WorkerParameters) : CoroutineWorker(c, p) {
    override suspend fun doWork(): Result = try {
        Backend.syncInbox(applicationContext); Result.success()
    } catch (e: Exception) { // IOException, or a captive portal answering 200 with HTML
        if (runAttemptCount < 3) Result.retry() else Result.success()
    }
}
