package app.notly

import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.room.withTransaction
import kotlinx.coroutines.launch
import java.security.MessageDigest

object Settings {
    private fun prefs(c: Context) = c.getSharedPreferences("settings", Context.MODE_PRIVATE)

    // ponytail: plain app-private prefs, not EncryptedSharedPreferences (deprecated, and breaks on backup restore).
    // The key is restricted to this app's package + signing cert, so a leaked copy is of little use.
    fun youtubeKey(c: Context) = prefs(c).getString("youtube_key", null)?.ifBlank { null }
    fun setYoutubeKey(c: Context, k: String) = prefs(c).edit().putString("youtube_key", k.trim()).apply()

    fun count(c: Context, k: String) = prefs(c).getInt(k, 0)
    fun bump(c: Context, k: String) = prefs(c).edit().putInt(k, count(c, k) + 1).apply()

    /** Package name + signing-cert SHA-1, as Google's Android key restriction expects. */
    fun appIdentity(c: Context): Pair<String, String> {
        val pm = c.packageManager
        @Suppress("DEPRECATION")
        val sig = if (Build.VERSION.SDK_INT >= 28)
            pm.getPackageInfo(c.packageName, PackageManager.GET_SIGNING_CERTIFICATES).signingInfo?.apkContentsSigners?.firstOrNull()
        else pm.getPackageInfo(c.packageName, PackageManager.GET_SIGNATURES).signatures?.firstOrNull()
        val sha1 = sig?.toByteArray()?.let { MessageDigest.getInstance("SHA-1").digest(it).joinToString("") { b -> "%02X".format(b) } }.orEmpty()
        return c.packageName to sha1
    }
}

/** A user's decision is stored as source=user, confidence 1.0, and automation never overwrites it. */
object Corrections {
    const val AUTO_CHANGED = "stat_auto_changed"
    const val SUGGEST_YES = "stat_suggest_yes"
    const val SUGGEST_NO = "stat_suggest_no"
    const val FILED = "stat_filed"

    // One transaction: a concurrent Indexer run can't slip between clear and put and leave stale auto rows.
    suspend fun file(c: Context, itemId: String, categoryId: String) {
        val db = App.of(c).db
        db.withTransaction {
            if (db.items().get(itemId) == null) return@withTransaction // purged meanwhile
            fileInTx(c, itemId, categoryId)
        }
        Pipeline.reindex(c, itemId)
    }

    private suspend fun fileInTx(c: Context, itemId: String, categoryId: String) {
        val db = App.of(c).db
        val rows = db.cats().forItem(itemId)
        val active = rows.filter { it.state != "rejected" }
        when {
            active.any { it.categoryId == categoryId && it.state == "suggested" } -> Settings.bump(c, SUGGEST_YES)
            active.any { it.state == "assigned" && it.source != "user" && it.categoryId != categoryId } -> Settings.bump(c, AUTO_CHANGED)
            else -> Settings.bump(c, FILED)
        }
        db.cats().clearAllButRejected(itemId)
        db.cats().put(listOf(ItemCategory(itemId, categoryId, 1.0, "user", "assigned")))
        learnRule(c, itemId, categoryId)
    }

    suspend fun reject(c: Context, itemId: String, categoryId: String) {
        val db = App.of(c).db
        db.withTransaction {
            if (db.items().get(itemId) == null) return@withTransaction
            val row = db.cats().forItem(itemId).firstOrNull { it.categoryId == categoryId }
            Settings.bump(c, if (row?.state == "assigned" && row.source != "user") AUTO_CHANGED else SUGGEST_NO)
            db.cats().put(listOf(ItemCategory(itemId, categoryId, 1.0, "user", "rejected")))
        }
        Pipeline.reindex(c, itemId) // may come back with the next-best suggestion
    }

    /** Three items from one channel or site filed the same way → a rule for that source. */
    private suspend fun learnRule(c: Context, itemId: String, categoryId: String) {
        val db = App.of(c).db
        val key = db.items().get(itemId)?.sourceKey ?: return
        val n = db.cats().userFiledCount(key, categoryId)
        if (n >= 3) db.cats().putRule(Rule("sk:$key", "source_key", key, categoryId, n, "learned"))
    }
}

@Composable
fun CategorySection(itemId: String) {
    val c = androidx.compose.ui.platform.LocalContext.current
    val app = App.of(c)
    val tax = app.classifier.taxonomy
    val rows by remember(itemId) { app.db.cats().observeForItem(itemId) }.collectAsStateWithLifecycle(emptyList())
    val tags by remember(itemId) { app.db.cats().observeTags(itemId) }.collectAsStateWithLifecycle(emptyList())
    var picking by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()

    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text("Category", style = MaterialTheme.typography.labelLarge)
        if (rows.isEmpty()) Text("Unsorted", style = MaterialTheme.typography.bodyMedium)
        rows.forEach { r ->
            Row(verticalAlignment = Alignment.CenterVertically) {
                val label = tax.path(r.categoryId)
                Text(if (r.state == "suggested") "Probably $label?" else label, Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
                if (r.state == "suggested") TextButton(
                    { scope.launch { Corrections.file(c, itemId, r.categoryId) } },
                    Modifier.semantics { contentDescription = "Yes, file under $label" },
                ) { Text("✓") }
                if (r.source != "user") TextButton(
                    { scope.launch { Corrections.reject(c, itemId, r.categoryId) } },
                    Modifier.semantics { contentDescription = "No, not $label" },
                ) { Text("✗") }
            }
        }
        OutlinedButton({ picking = true }) { Text("Change category") }
        if (tags.isNotEmpty()) Text(tags.joinToString("  ") { "#$it" }, style = MaterialTheme.typography.bodySmall)
    }
    if (picking) CategoryPicker(onDismiss = { picking = false }) { id ->
        picking = false
        app.scope.launch { Corrections.file(c, itemId, id) }
    }
}

@Composable
fun CategoryPicker(onDismiss: () -> Unit, onPick: (String) -> Unit) {
    val c = androidx.compose.ui.platform.LocalContext.current
    val tax = App.of(c).classifier.taxonomy
    val cats by remember { App.of(c).db.cats().all() }.collectAsStateWithLifecycle(emptyList())
    fun depth(id: String?): Int = tax.cats[id]?.parent?.let { 1 + depth(it) } ?: 0
    AlertDialog(
        onDismissRequest = onDismiss,
        confirmButton = {},
        dismissButton = { TextButton(onDismiss) { Text("Cancel") } },
        title = { Text("Choose a category") },
        text = {
            LazyColumn {
                items(cats.filter { it.id != Classifier.UNSORTED }, key = { it.id }) { cat ->
                    Text(
                        cat.name,
                        Modifier.fillMaxWidth().clickable { onPick(cat.id) }.padding(start = (depth(cat.id) * 20).dp, top = 10.dp, bottom = 10.dp),
                        style = if (cat.parentId == null) MaterialTheme.typography.titleSmall else MaterialTheme.typography.bodyMedium,
                    )
                }
            }
        },
    )
}

/** One item at a time, three suggestions, one tap files it, Skip moves on. */
@Composable
fun TriageScreen(queue: List<ItemRow>, onDone: () -> Unit) {
    BackHandler(onBack = onDone)
    val c = androidx.compose.ui.platform.LocalContext.current
    val app = App.of(c)
    val tax = app.classifier.taxonomy
    var skipped by remember { mutableStateOf(setOf<String>()) }
    var picking by remember { mutableStateOf(false) }
    val current = queue.firstOrNull { it.item.id !in skipped }
    var options by remember(current?.item?.id) { mutableStateOf(emptyList<String>()) }
    LaunchedEffect(current?.item?.id) { current?.let { options = Indexer.suggestions(c, it.item.id) } }

    Column(Modifier.fillMaxSize().padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("${queue.count { it.item.id !in skipped }} to sort", Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
            TextButton(onDone) { Text("Done") }
        }
        if (current == null) {
            Text("All sorted. Nice work.", style = MaterialTheme.typography.headlineSmall)
            return@Column
        }
        val it = current.item
        Text(it.title ?: it.originalUrl ?: it.originalText?.take(80) ?: "Image", style = MaterialTheme.typography.headlineSmall)
        Text(listOfNotNull(it.platform, it.author, it.userHint?.let { h -> "“$h”" }).joinToString(" · "), style = MaterialTheme.typography.bodyMedium)
        it.originalText?.takeIf { t -> t != it.originalUrl }?.let { t -> Text(t.take(300), style = MaterialTheme.typography.bodySmall) }
        options.forEach { id ->
            Button({ app.scope.launch { Corrections.file(c, it.id, id) } }, Modifier.fillMaxWidth()) { Text(tax.path(id)) }
        }
        OutlinedButton({ picking = true }, Modifier.fillMaxWidth()) { Text("Other category") }
        TextButton({ skipped = skipped + it.id }, Modifier.fillMaxWidth()) { Text("Skip") }
        if (picking) CategoryPicker(onDismiss = { picking = false }) { id ->
            picking = false
            app.scope.launch { Corrections.file(c, it.id, id) }
        }
    }
}

@Composable
private fun WorkerSettings() {
    val c = androidx.compose.ui.platform.LocalContext.current
    var url by remember { mutableStateOf(Backend.url(c).orEmpty()) }
    var token by remember { mutableStateOf(Backend.token(c).orEmpty()) }
    var status by remember { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()
    val valid = url.startsWith("https://") && token.isNotBlank()

    Text("AI sorting and Telegram (optional)", style = MaterialTheme.typography.titleMedium)
    Text(
        "Uses your own free Cloudflare Worker (see worker/README.md). Once it's set, each item's title, caption, " +
            "description and hint go to your Worker and Groq for sorting. Screenshot text stays on the phone.",
        style = MaterialTheme.typography.bodySmall,
    )
    OutlinedTextField(url, { url = it; status = null }, Modifier.fillMaxWidth(), singleLine = true,
        label = { Text("Worker address") }, placeholder = { Text("https://notly.you.workers.dev") })
    OutlinedTextField(token, { token = it; status = null }, Modifier.fillMaxWidth(), singleLine = true, label = { Text("App token") })
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Button({
            Backend.save(c, url, token)
            Backend.schedule(c)
            status = "Saved. Checking…"
            scope.launch { status = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { Backend.health(c) } }
        }, enabled = valid) { Text("Save") }
    }
    if (url.isNotBlank() && !url.startsWith("https://")) Text("The address starts with https://", style = MaterialTheme.typography.bodySmall)
    status?.let { Text(it, style = MaterialTheme.typography.bodyMedium) }
}

@Composable
fun SettingsScreen(totals: Pair<Int, Int>, onBack: () -> Unit) {
    BackHandler(onBack = onBack)
    val c = androidx.compose.ui.platform.LocalContext.current
    var key by remember { mutableStateOf(Settings.youtubeKey(c).orEmpty()) }
    var saved by remember { mutableStateOf(false) }
    val (total, filed) = totals

    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        TextButton(onBack) { Text("Back") }
        Text("Settings", style = MaterialTheme.typography.headlineSmall)

        Text("YouTube Data API key (optional)", style = MaterialTheme.typography.titleMedium)
        Text(
            "Adds video descriptions, tags and YouTube's own category, so videos sort far better. " +
                "Restrict the key to Android app ${c.packageName} with this SHA-1: ${Settings.appIdentity(c).second.chunked(2).joinToString(":")}",
            style = MaterialTheme.typography.bodySmall,
        )
        OutlinedTextField(key, { key = it; saved = false }, Modifier.fillMaxWidth(), singleLine = true, label = { Text("API key") })
        Button({ Settings.setYoutubeKey(c, key); saved = true }) { Text(if (saved) "Saved" else "Save") }

        HorizontalDivider()
        WorkerSettings()

        HorizontalDivider()
        Text("Sorting so far", style = MaterialTheme.typography.titleMedium)
        val pct = if (total == 0) 0 else filed * 100 / total
        Text("$filed of $total items have a category ($pct%). Target: 70%.", style = MaterialTheme.typography.bodyMedium)
        Text(
            "Your corrections: ${Settings.count(c, Corrections.AUTO_CHANGED)} auto-filed items changed, " +
                "${Settings.count(c, Corrections.SUGGEST_YES)} suggestions accepted, ${Settings.count(c, Corrections.SUGGEST_NO)} declined, " +
                "${Settings.count(c, Corrections.FILED)} filed by hand.",
            style = MaterialTheme.typography.bodyMedium,
        )
        Text(
            "These count only items you've acted on. A true precision figure needs the 100-item labelled test set.",
            style = MaterialTheme.typography.bodySmall,
        )
    }
}
