package app.notly

import android.app.Application
import android.content.Context
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.work.*
import android.util.Log
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import java.util.UUID
import java.util.concurrent.TimeUnit

class App : Application() {
    /** Outlives activities: a share swiped away mid-insert still saves. */
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO + CoroutineExceptionHandler { _, e -> Log.e("Notly", "background task failed", e) })
    val classifier by lazy {
        Classifier(Classifier.Taxonomy.parse(asset("categories.json")), Classifier.Lexicon.parse(asset("lexicon.json")))
    }
    val db by lazy {
        Room.databaseBuilder(this, NotlyDb::class.java, "notly.db").addCallback(object : RoomDatabase.Callback() {
            // Seed on every open, not from an activity: after a reboot WorkManager may classify before any UI opens.
            // INSERT OR IGNORE keeps the user's renames and picks up categories added to the asset later.
            override fun onOpen(db: SupportSQLiteDatabase) {
                classifier.taxonomy.cats.values.forEachIndexed { i, c ->
                    db.execSQL("INSERT OR IGNORE INTO categories (id, name, parent_id, is_system, sort_order) VALUES (?, ?, ?, 1, ?)",
                        arrayOf(c.id, c.name, c.parent, i))
                }
            }
        }).build()
    }

    private fun asset(name: String) = assets.open(name).bufferedReader().use { it.readText() }

    companion object {
        fun of(c: Context) = c.applicationContext as App
    }
}

object Pipeline {
    private val NEEDS_FETCH = setOf("youtube", "web")

    /** Save a URL or text. The insert commits before any work is enqueued. Returns the item id. */
    suspend fun save(c: Context, key: Canonical.Key, url: String?, text: String?, title: String?, channel: String,
                     contentType: String = "link", localPath: String? = null): String {
        val now = System.currentTimeMillis()
        val item = SavedItem(
            id = UUID.randomUUID().toString(), canonicalKey = key.key, originalUrl = url, originalText = text,
            platform = key.platform, contentType = contentType, title = title, thumbnailLocalPath = localPath,
            sourceChannel = channel, createdAt = now, updatedAt = now,
        )
        val id = App.of(c).db.items().saveOrBump(item, now)
        enqueue(c, id, key.platform)
        return id
    }

    /** index (offline, makes it searchable now) → extract (network) → index again. */
    fun enqueue(c: Context, id: String, platform: String) {
        val wm = WorkManager.getInstance(c)
        val data = workDataOf("id" to id)
        val index = OneTimeWorkRequestBuilder<IndexWorker>().setInputData(data).build()
        if (platform == "image") { // OCR is on-device: no network constraint
            val ocr = OneTimeWorkRequestBuilder<OcrWorker>().setInputData(data)
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS).build()
            val reindex = OneTimeWorkRequestBuilder<IndexWorker>().setInputData(data).build()
            wm.beginUniqueWork("process-$id", ExistingWorkPolicy.KEEP, index).then(ocr).then(reindex).enqueue()
            return
        }
        if (platform !in NEEDS_FETCH) {
            wm.enqueueUniqueWork("process-$id", ExistingWorkPolicy.KEEP, index)
            return
        }
        val extract = OneTimeWorkRequestBuilder<ExtractWorker>().setInputData(data)
            .setConstraints(Constraints(requiredNetworkType = NetworkType.CONNECTED))
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS)
            .build()
        val reindex = OneTimeWorkRequestBuilder<IndexWorker>().setInputData(data).build()
        wm.beginUniqueWork("process-$id", ExistingWorkPolicy.KEEP, index).then(extract).then(reindex).enqueue()
    }

    fun reindex(c: Context, id: String) {
        WorkManager.getInstance(c).enqueueUniqueWork(
            "index-$id", ExistingWorkPolicy.REPLACE,
            OneTimeWorkRequestBuilder<IndexWorker>().setInputData(workDataOf("id" to id)).build(),
        )
    }

    /** On app open: resume anything unfinished (OEM battery savers kill background work) and purge old deletes. */
    fun resume(c: Context) = App.of(c).scope.launch {
        val dao = App.of(c).db.items()
        dao.purgeDeleted(System.currentTimeMillis() - TimeUnit.DAYS.toMillis(30)).forEach { java.io.File(it).delete() }
        dao.pendingIds().forEach { id -> dao.get(id)?.let { enqueue(c, id, it.platform) } }
        dao.staleYoutubeApi(System.currentTimeMillis() - TimeUnit.DAYS.toMillis(25)).forEach { enqueue(c, it, "youtube") }
        WorkManager.getInstance(c).enqueueUniqueWork("reclassify", ExistingWorkPolicy.KEEP, OneTimeWorkRequestBuilder<ReclassifyWorker>().build())
    }
}
