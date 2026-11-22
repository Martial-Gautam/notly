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

/** Notly's shared Cloudflare Worker: AI sorting votes, YouTube details and the Telegram/bookmarklet inbox. */
object Backend {
    private const val MAX_ATTEMPTS = 5
    private const val AI_TEXT_CAP = 3000
    private const val BACKLOG_PER_RUN = 50
    private val http = OkHttpClient.Builder().callTimeout(30, TimeUnit.SECONDS).build()
    private val JSON_TYPE = "application/json".toMediaType()

    /** Set at build time (gradle.properties › notly.workerUrl). Blank: the app runs on-device only. */
    val url: String? = BuildConfig.WORKER_URL.trimEnd('/').takeIf { it.startsWith("https://") }
    fun configured() = url != null

    private fun prefs(c: Context) = c.getSharedPreferences("settings", Context.MODE_PRIVATE)
    fun aiOn(c: Context) = configured() && prefs(c).getBoolean("ai_sorting", true)
    fun setAiOn(c: Context, on: Boolean) = prefs(c).edit().putBoolean("ai_sorting", on).apply()
    // Only phones that connected Telegram or took the bookmarklet poll the inbox: keeps everyone inside the free tier.
    private fun inboxUsed(c: Context) = prefs(c).getBoolean("inbox_used", false)
    private fun useInbox(c: Context) { prefs(c).edit().putBoolean("inbox_used", true).apply(); schedule(c) }

    private fun send(req: Request): JSONObject = http.newCall(req).execute().use { r ->
        if (!r.isSuccessful) throw HttpError(r.code)
        JSONObject(r.body!!.string())
    }

    /** First network use registers this install and stores its own token. */
    @Synchronized private fun token(c: Context): String {
        prefs(c).getString("device_token", null)?.let { return it }
        val r = send(Request.Builder().url("$url/register").post("{}".toRequestBody(JSON_TYPE)).build())
        prefs(c).edit().putString("device_token", r.getString("token")).putString("save_token", r.getString("save_token")).commit()
        return r.getString("token")
    }

    /** Drops the token only if nobody replaced it meanwhile, so parallel 401s register one new device, not several. */
    @Synchronized private fun forget(c: Context, stale: String) {
        if (prefs(c).getString("device_token", null) == stale) prefs(c).edit().remove("device_token").remove("save_token").commit()
    }

    @Synchronized private fun saveToken(c: Context): String { token(c); return prefs(c).getString("save_token", null)!! }

    private fun call(c: Context, path: String, body: JSONObject? = null, again: Boolean = true): JSONObject {
        val t = token(c)
        val req = Request.Builder().url(url!! + path).header("Authorization", "Bearer $t")
        if (body != null) req.post(body.toString().toRequestBody(JSON_TYPE))
        return try { send(req.build()) } catch (e: HttpError) {
            // The server no longer knows this token (database reset): register again, once.
            if (e.code != 401 || !again) throw e
            forget(c, t)
            call(c, path, body, false)
        }
    }

    /** Raw videos.list JSON, fetched with the server's key. */
    fun youtube(c: Context, videoId: String): JSONObject = call(c, "/youtube?id=$videoId")

    fun telegramLink(c: Context): String = call(c, "/telegram/link", JSONObject()).getString("url").also { useInbox(c) }

    fun bookmarklet(c: Context): String {
        val t = saveToken(c)
        useInbox(c)
        return "javascript:window.open('$url/save?t=$t&url='+encodeURIComponent(location.href)+'&title='+encodeURIComponent(document.title),'notly','width=420,height=200')"
    }

    /** Stored as an ai_votes row: [{"id":..,"confidence":..}] */
    fun parseVotes(json: String): List<Pair<String, Double>> = runCatching {
        val a = JSONArray(json)
        // One vote per category: duplicates would compound by noisy-OR into a false "assigned".
        List(a.length()) { a.getJSONObject(it).let { o -> o.getString("id") to o.optDouble("confidence", 0.0) } }
            .groupBy { it.first }.map { (id, v) -> id to v.maxOf { it.second } }
    }.getOrDefault(emptyList())

    enum class Outcome { DONE, SKIPPED, RETRY, FAILED, LIMITED }

    /**
     * Sends only what the spec's consent list names: title, caption/shared text, description, hint.
     * Never OCR text (screenshots often hold chats or bank details). Skips items the user already filed.
     */
    suspend fun aiVote(c: Context, id: String, attempt: Int): Outcome {
        if (!aiOn(c)) return Outcome.SKIPPED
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
            // 429 is the daily limit: no point retrying today. "failed" items rejoin the backlog on a later app open.
            if (e.code == 429) { app.db.items().putJob(job("failed", "daily limit")); return Outcome.LIMITED }
            val retry = e.code >= 500 && attempt < MAX_ATTEMPTS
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
        if (!configured() || !inboxUsed(c)) return 0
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

    /** On app open: inbox now + every 15 minutes (if used), and an AI pass over the unsorted backlog (if on). */
    fun schedule(c: Context) {
        if (!configured()) return
        val wm = WorkManager.getInstance(c)
        val net = Constraints(requiredNetworkType = NetworkType.CONNECTED)
        if (inboxUsed(c)) {
            wm.enqueueUniqueWork("inbox-now", ExistingWorkPolicy.KEEP, OneTimeWorkRequestBuilder<InboxWorker>().setConstraints(net).build())
            wm.enqueueUniquePeriodicWork("inbox", ExistingPeriodicWorkPolicy.KEEP,
                PeriodicWorkRequestBuilder<InboxWorker>(15, TimeUnit.MINUTES).setConstraints(net).build())
        }
        if (aiOn(c)) wm.enqueueUniqueWork("ai-backlog", ExistingWorkPolicy.KEEP, OneTimeWorkRequestBuilder<AiBacklogWorker>().setConstraints(net).build())
    }

    suspend fun backlog(c: Context) {
        val app = App.of(c)
        // ponytail: sequential, ≤50 per run, to stay far under free-tier limits. Next app open continues.
        for (id in app.db.items().aiBacklog(BACKLOG_PER_RUN)) {
            when (aiVote(c, id, MAX_ATTEMPTS)) {
                Outcome.DONE -> runCatching { Indexer.run(c, id) }.onFailure { Log.e("Notly", "index $id", it) }
                Outcome.LIMITED -> break // daily limit: the rest wait for tomorrow
                else -> {}
            }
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
