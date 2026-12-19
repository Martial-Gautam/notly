package app.notly

import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Close
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.text.style.TextOverflow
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
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

object Settings {
    private fun prefs(c: Context) = c.getSharedPreferences("settings", Context.MODE_PRIVATE)

    fun count(c: Context, k: String) = prefs(c).getInt(k, 0)
    fun bump(c: Context, k: String) = prefs(c).edit().putInt(k, count(c, k) + 1).apply()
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
    val live = rows.filter { it.state != "rejected" }

    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text("Category", style = MaterialTheme.typography.titleMedium)
        if (live.isEmpty()) Text("Not sorted yet.", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        live.forEach { r ->
            val label = tax.path(r.categoryId)
            val (paint, ink) = Paint.of(tax.top(r.categoryId))
            val suggested = r.state == "suggested"
            Surface(shape = RoundedCornerShape(12.dp), color = paint, contentColor = ink) {
                Row(Modifier.padding(start = 14.dp, top = 6.dp, bottom = 6.dp, end = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(if (suggested) "Is it $label?" else label, style = MaterialTheme.typography.titleSmall)
                        Text(when { suggested -> "Notly's guess"; r.source == "user" -> "Filed by you"; else -> "Filed by Notly" },
                            style = MaterialTheme.typography.labelSmall, color = ink.copy(alpha = 0.85f))
                    }
                    if (suggested) IconButton({ scope.launch { Corrections.file(c, itemId, r.categoryId) } }) {
                        Icon(Icons.Filled.Check, "Yes, file under $label")
                    }
                    if (r.source != "user") IconButton({ scope.launch { Corrections.reject(c, itemId, r.categoryId) } }) {
                        Icon(Icons.Filled.Close, "No, not $label")
                    }
                }
            }
        }
        OutlinedButton({ picking = true }, Modifier.heightIn(min = 48.dp)) { Text(if (live.isEmpty()) "Choose category" else "Change category") }
        if (tags.isNotEmpty()) Text(tags.joinToString("   ") { "#$it" }, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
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
                    val top = cat.parentId == null
                    Row(
                        Modifier.fillMaxWidth().heightIn(min = 48.dp).clickable { onPick(cat.id) }.padding(start = (depth(cat.id) * 20).dp),
                        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        if (top) Box(Modifier.size(14.dp).clip(RoundedCornerShape(4.dp)).background(Paint.of(cat.id).first))
                        Text(cat.name, style = if (top) MaterialTheme.typography.titleSmall else MaterialTheme.typography.bodyLarge)
                    }
                }
            }
        },
    )
}

/** One item at a time: its poster, Notly's best guesses as painted buttons, one tap files it, Skip moves on. */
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
    val left = queue.count { it.item.id !in skipped }

    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text("Sort", Modifier.semantics { heading() }, style = MaterialTheme.typography.displaySmall)
                Text(if (left == 0) "All done" else "$left left", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            TextButton(onDone) { Text("Done") }
        }
        if (current == null) {
            Text("Everything has a category. Nice work.", style = MaterialTheme.typography.headlineSmall)
            Button(onDone, Modifier.heightIn(min = 48.dp)) { Text("Back to library") }
            return@Column
        }
        val it = current.item
        val (paint, ink) = Paint.of(current.catId?.let(tax::top))
        Row(horizontalArrangement = Arrangement.spacedBy(14.dp)) {
            Thumb(it, paint, ink, Modifier.width(120.dp).aspectRatio(4f / 5f).clip(RoundedCornerShape(14.dp)))
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(displayTitle(it), style = MaterialTheme.typography.titleMedium, maxLines = 4, overflow = TextOverflow.Ellipsis)
                Text(listOfNotNull(platformLabel(platformOf(it)), it.author, it.userHint?.let { h -> "“$h”" }).joinToString(" · "),
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        it.originalText?.takeIf { t -> t != it.originalUrl && t != it.title }?.let { t -> Text(t.take(300), style = MaterialTheme.typography.bodyMedium) }
        Text("Where does it go?", style = MaterialTheme.typography.titleMedium)
        options.forEach { id ->
            val (p, i) = Paint.of(tax.top(id))
            Button({ app.scope.launch { Corrections.file(c, it.id, id) } }, Modifier.fillMaxWidth().heightIn(min = 52.dp),
                colors = ButtonDefaults.buttonColors(containerColor = p, contentColor = i), shape = RoundedCornerShape(12.dp)) {
                Text(tax.path(id), Modifier.fillMaxWidth())
            }
        }
        OutlinedButton({ picking = true }, Modifier.fillMaxWidth().heightIn(min = 52.dp), shape = RoundedCornerShape(12.dp)) { Text("Other category") }
        TextButton({ skipped = skipped + it.id }, Modifier.fillMaxWidth().heightIn(min = 48.dp)) { Text("Skip") }
        if (picking) CategoryPicker(onDismiss = { picking = false }) { id ->
            picking = false
            app.scope.launch { Corrections.file(c, it.id, id) }
        }
    }
}

@Composable
private fun SettingsGroup(title: String, body: String, content: @Composable ColumnScope.() -> Unit = {}) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(title, Modifier.semantics { heading() }, style = MaterialTheme.typography.titleMedium)
        Text(body, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        content()
    }
}

@Composable
private fun ServerSettings() {
    val c = androidx.compose.ui.platform.LocalContext.current
    val scope = rememberCoroutineScope()
    var ai by remember { mutableStateOf(Backend.aiOn(c)) }
    var reels by remember { mutableStateOf(Backend.reelsOn(c)) }
    var status by remember { mutableStateOf<String?>(null) }
    fun attempt(block: suspend () -> Unit) = scope.launch {
        status = null
        runCatching { block() }.onFailure { status = "Notly's server is busy. Try again in a moment." }
    }

    Row(
        Modifier.fillMaxWidth().toggleable(ai, role = Role.Switch) { ai = it; Backend.setAiOn(c, it); Backend.schedule(c) },
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text("AI sorting", style = MaterialTheme.typography.titleMedium)
            Text("Sends each item's title, caption, description and your hint to Notly's server and Groq to help sort it. Screenshot text stays on your phone.",
                style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Switch(ai, null)
    }
    HorizontalDivider()
    Row(
        Modifier.fillMaxWidth().toggleable(reels, role = Role.Switch) { reels = it; Backend.setReelsOn(c, it) },
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text("Read Reels and posts", style = MaterialTheme.typography.titleMedium)
            Text("Notly opens each public Instagram Reel or post you save, reads its audio, on-screen text and top comments, then deletes the file. Audio goes to Notly's server to be written out; on-screen text is read on your phone. For personal use: Instagram's terms forbid downloading.",
                style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Switch(reels, null)
    }
    HorizontalDivider()
    InstagramSettings()
    HorizontalDivider()
    SettingsGroup("Save from Telegram", "Send or forward links to Notly's Telegram bot and they appear here.") {
        OutlinedButton({
            attempt {
                val link = withContext(Dispatchers.IO) { Backend.telegramLink(c) }
                c.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(link)))
            }
        }, Modifier.heightIn(min = 48.dp)) { Text("Connect Telegram") }
    }
    HorizontalDivider()
    SettingsGroup("Save from your computer", "Send yourself the bookmarklet, then add it as a bookmark in your computer's browser with the text as its address. Clicking it saves the page you're on.") {
        OutlinedButton({
            attempt {
                val code = withContext(Dispatchers.IO) { Backend.bookmarklet(c) }
                c.startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, code), null))
            }
        }, Modifier.heightIn(min = 48.dp)) { Text("Share bookmarklet") }
    }
    status?.let { Text(it, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.error) }
}

/** Link once by DM'ing a code; after that, sharing any Reel to the Notly account saves it with its caption. */
@Composable
private fun InstagramSettings() {
    val c = androidx.compose.ui.platform.LocalContext.current
    val scope = rememberCoroutineScope()
    var link by remember { mutableStateOf<Backend.InstagramLink?>(null) }
    var linked by remember { mutableStateOf(false) }
    var problem by remember { mutableStateOf<String?>(null) }
    val clipboard = androidx.compose.ui.platform.LocalClipboardManager.current
    suspend fun status() = runCatching { withContext(Dispatchers.IO) { Backend.instagramStatus(c) } }.getOrNull()
    LaunchedEffect(Unit) { linked = status()?.first ?: false }
    // While a code is showing, check every few seconds whether the DM arrived: done once the code is used up.
    LaunchedEffect(link) {
        if (link == null) return@LaunchedEffect
        repeat(300) { // the code's whole 15 minutes
            kotlinx.coroutines.delay(3000)
            val (isLinked, pending) = status() ?: return@repeat
            if (!pending) { linked = isLinked; link = null; return@LaunchedEffect }
        }
        link = null
    }

    SettingsGroup(
        "Save from Instagram",
        if (linked) "Connected. Share any Reel or post to the Notly account on Instagram and it appears here with its caption."
        else "Connect once, then share Reels to the Notly account on Instagram. They arrive here with their captions, so they sort better.",
    ) {
        val l = link
        when {
            l != null -> Surface(shape = RoundedCornerShape(14.dp), color = MaterialTheme.colorScheme.secondaryContainer, contentColor = MaterialTheme.colorScheme.onSecondaryContainer) {
                Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text("Send this code to @${l.username} as an Instagram message:", style = MaterialTheme.typography.bodyMedium)
                    Text(l.code, style = MaterialTheme.typography.headlineMedium, modifier = Modifier.semantics { contentDescription = "Code ${l.code.toList().joinToString(" ")}" })
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton({ clipboard.setText(androidx.compose.ui.text.AnnotatedString(l.code)) }, Modifier.heightIn(min = 48.dp),
                            colors = ButtonDefaults.outlinedButtonColors(contentColor = MaterialTheme.colorScheme.onSecondaryContainer)) { Text("Copy code") }
                        Button({ c.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(l.url))) }, Modifier.heightIn(min = 48.dp),
                            colors = ButtonDefaults.buttonColors(containerColor = Paint.Turmeric, contentColor = Paint.Ink)) { Text("Open Instagram") }
                    }
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp, color = MaterialTheme.colorScheme.onSecondaryContainer)
                        Text("Waiting for your message. The code works for 15 minutes.", style = MaterialTheme.typography.bodySmall)
                    }
                }
            }
            else -> OutlinedButton({
                problem = null
                scope.launch {
                    runCatching { withContext(Dispatchers.IO) { Backend.instagramLink(c) } }
                        .onSuccess { link = it }
                        .onFailure { problem = if (it is HttpError && it.code == 503) "Instagram saving isn't switched on yet." else "Notly's server is busy. Try again in a moment." }
                }
            }, Modifier.heightIn(min = 48.dp)) { Text(if (linked) "Connect a different account" else "Connect Instagram") }
        }
        problem?.let { Text(it, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.error) }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingsScreen(totals: Pair<Int, Int>, onBack: () -> Unit) {
    BackHandler(onBack = onBack)
    val c = androidx.compose.ui.platform.LocalContext.current
    val (total, filed) = totals

    Scaffold(topBar = {
        TopAppBar(
            title = { Text("Settings") },
            navigationIcon = { IconButton(onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Back") } },
        )
    }) { pad ->
        Column(Modifier.padding(pad).fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp), verticalArrangement = Arrangement.spacedBy(20.dp)) {
            if (Backend.configured()) {
                ServerSettings()
                HorizontalDivider()
            }
            val pct = if (total == 0) 0 else filed * 100 / total
            SettingsGroup("Sorting so far", "$filed of $total saves have a category ($pct%). The goal is 70%.") {
                Text(
                    "You changed ${Settings.count(c, Corrections.AUTO_CHANGED)} of Notly's choices, accepted ${Settings.count(c, Corrections.SUGGEST_YES)} guesses, " +
                        "declined ${Settings.count(c, Corrections.SUGGEST_NO)} and filed ${Settings.count(c, Corrections.FILED)} yourself. Every correction teaches Notly.",
                    style = MaterialTheme.typography.bodyMedium,
                )
            }
        }
    }
}
