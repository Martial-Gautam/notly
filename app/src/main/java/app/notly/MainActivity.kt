package app.notly

import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.text.format.DateUtils
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.runtime.saveable.rememberSaveable
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {
    private val copiedLink = mutableStateOf<String?>(null)
    private var lastOffered: String? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        Pipeline.resume(this)
        setContent { MaterialTheme { Root() } }
    }

    // Android 10+ returns null from the clipboard until the window has focus.
    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (!hasFocus) return
        val cm = getSystemService(ClipboardManager::class.java)
        if (cm.primaryClipDescription?.hasMimeType(ClipDescription.MIMETYPE_TEXT_PLAIN) != true) return
        val url = cm.primaryClip?.getItemAt(0)?.text?.let { Canonical.extractUrls(it.toString()).firstOrNull() } ?: return
        if (url == lastOffered) return
        lastOffered = url
        App.of(this).scope.launch {
            if (App.of(this@MainActivity).db.items().idForKey(Canonical.forUrl(url).key) == null) copiedLink.value = url
        }
    }

    @Composable
    private fun Root() {
        var openId by rememberSaveable { mutableStateOf<String?>(null) }
        var screen by rememberSaveable { mutableStateOf("library") } // library | triage | settings
        val snackbar = remember { SnackbarHostState() }
        val scope = rememberCoroutineScope()
        val dao = App.of(this).db.items()
        val all by remember { dao.all() }.collectAsStateWithLifecycle(emptyList())
        val toSort = all.filter { it.catState != "assigned" }

        Scaffold(snackbarHost = { SnackbarHost(snackbar) }) { pad ->
            Box(Modifier.padding(pad)) {
                val id = openId
                if (id == null) when (screen) {
                    "triage" -> TriageScreen(toSort, onDone = { screen = "library" })
                    "settings" -> SettingsScreen(all.size to (all.size - toSort.size), onBack = { screen = "library" })
                    else -> Library(toSort.size, onOpen = { openId = it }, onTriage = { screen = "triage" }, onSettings = { screen = "settings" })
                }
                else Detail(id, onBack = { openId = null }, onDeleted = {
                    openId = null
                    scope.launch {
                        if (snackbar.showSnackbar("Moved to trash", "Undo", duration = SnackbarDuration.Short) == SnackbarResult.ActionPerformed)
                            dao.setDeleted(id, null)
                    }
                })
            }
        }
    }

    @Composable
    private fun Library(toSortCount: Int, onOpen: (String) -> Unit, onTriage: () -> Unit, onSettings: () -> Unit) {
        val dao = App.of(this).db.items()
        val tax = App.of(this).classifier.taxonomy
        var query by rememberSaveable { mutableStateOf("") }
        var platform by rememberSaveable { mutableStateOf<String?>(null) }
        var category by rememberSaveable { mutableStateOf<String?>(null) } // top-level id, or "unsorted"
        val match = ftsQuery(query)
        val items by remember(match) { if (match == null) dao.all() else dao.search(match) }.collectAsStateWithLifecycle(emptyList())
        val shown = items.filter { row ->
            (platform == null || row.item.platform == platform) && when (category) {
                null -> true
                Classifier.UNSORTED -> row.catState != "assigned"
                else -> row.catState == "assigned" && row.catId?.let(tax::top) == category
            }
        }

        Column(Modifier.fillMaxSize()) {
            Row(Modifier.padding(16.dp, 8.dp), verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                OutlinedTextField(query, { query = it }, Modifier.weight(1f), placeholder = { Text("Search your library") }, singleLine = true)
                TextButton(onSettings) { Text("Settings") }
            }
            LazyRow(contentPadding = PaddingValues(horizontal = 16.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                items(listOf(null, "youtube", "instagram", "web", "text", "image")) { p ->
                    FilterChip(platform == p, { platform = p }, { Text(p?.let(::platformLabel) ?: "All") })
                }
            }
            LazyRow(contentPadding = PaddingValues(horizontal = 16.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                items(listOf<String?>(null) + tax.cats.values.filter { it.parent == null }.map { it.id }) { id ->
                    FilterChip(category == id, { category = if (category == id) null else id }, { Text(id?.let { tax.cats[it]?.name } ?: "Any category") })
                }
            }
            if (toSortCount > 0 && query.isBlank()) {
                Card(Modifier.fillMaxWidth().padding(16.dp, 8.dp)) {
                    Row(Modifier.padding(start = 16.dp), verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                        Text("$toSortCount items to sort. Sort them in 30 seconds?", Modifier.weight(1f))
                        TextButton(onTriage) { Text("Start") }
                    }
                }
            }
            copiedLink.value?.let { url ->
                Card(Modifier.fillMaxWidth().padding(16.dp, 8.dp)) {
                    Row(Modifier.padding(start = 16.dp), verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                        Text("Copied link: $url", Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis)
                        TextButton({ copiedLink.value = null }) { Text("Skip") }
                        TextButton({
                            copiedLink.value = null
                            val c = applicationContext
                            App.of(c).scope.launch { Pipeline.save(c, Canonical.forUrl(url), url, url, null, "clipboard") }
                        }) { Text("Save") }
                    }
                }
            }
            if (shown.isEmpty()) {
                Text(
                    if (query.isBlank() && platform == null) "Share a link from any app to save it here." else "Try other words or another filter.",
                    Modifier.padding(24.dp), style = MaterialTheme.typography.bodyLarge,
                )
            }
            LazyColumn(Modifier.fillMaxSize()) {
                items(shown, key = { it.item.id }) { row ->
                    val item = row.item
                    val cat = row.catId?.let { tax.cats[it]?.name }?.let { if (row.catState == "suggested") "$it?" else it }
                    ListItem(
                        headlineContent = { Text(displayTitle(item), maxLines = 2, overflow = TextOverflow.Ellipsis) },
                        supportingContent = {
                            Text(listOfNotNull(cat, platformLabel(item.platform), item.author, item.userHint?.let { "“$it”" },
                                DateUtils.getRelativeTimeSpanString(item.updatedAt).toString()).joinToString(" · "), maxLines = 1)
                        },
                        modifier = Modifier.clickable { onOpen(item.id) },
                    )
                }
            }
        }
    }

    @Composable
    private fun Detail(id: String, onBack: () -> Unit, onDeleted: () -> Unit) {
        BackHandler(onBack = onBack)
        val dao = App.of(this).db.items()
        val item by remember(id) { dao.observe(id) }.collectAsStateWithLifecycle(null)
        val contents by remember(id) { dao.observeContents(id) }.collectAsStateWithLifecycle(emptyList())
        val saves by remember(id) { dao.saveCount(id) }.collectAsStateWithLifecycle(0)
        val it = item ?: return
        var hint by remember(it.id) { mutableStateOf(it.userHint.orEmpty()) }
        val scope = rememberCoroutineScope()

        Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            TextButton(onBack) { Text("Back") }
            Text(displayTitle(it), style = MaterialTheme.typography.headlineSmall)
            Text(listOfNotNull(platformLabel(it.platform), it.author, statusLabel(it), if (saves > 1) "saved $saves times" else null)
                .joinToString(" · "), style = MaterialTheme.typography.bodyMedium)
            it.originalUrl?.let { url ->
                Text(url, style = MaterialTheme.typography.bodySmall)
                Button({ startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url))) }) { Text("Open") }
            }
            OutlinedTextField(hint, { hint = it.take(60) }, Modifier.fillMaxWidth(), label = { Text("Hint") }, singleLine = true)
            if (hint != it.userHint.orEmpty()) Button({
                val c = applicationContext
                scope.launch { dao.setHint(it.id, hint.trim().ifEmpty { null }, System.currentTimeMillis()); Pipeline.reindex(c, it.id) }
            }) { Text("Save") }
            CategorySection(it.id)
            it.originalText?.takeIf { t -> t != it.originalUrl }?.let { t -> Section("Shared text", t) }
            // Provenance on every piece of text: where it came from, never presented as more than it is.
            contents.filter { c -> c.sourceType !in setOf("yt_category", "yt_tags", "yt_channel", "ai_votes", "ai_tags") }.forEach { c -> Section("${c.sourceType.replace('_', ' ')} · from ${c.origin}", c.content.take(1500)) }
            OutlinedButton({ App.of(this@MainActivity).scope.launch { dao.setDeleted(it.id, System.currentTimeMillis()) }; onDeleted() }) { Text("Delete") }
        }
    }

    @Composable
    private fun Section(label: String, body: String) {
        Column {
            Text(label, style = MaterialTheme.typography.labelLarge)
            Text(body, style = MaterialTheme.typography.bodyMedium)
        }
    }
}

private fun platformLabel(p: String) = when (p) {
    "youtube" -> "YouTube"; "instagram" -> "Instagram"; "web" -> "Web"; "text" -> "Text"; "image" -> "Image"; else -> p
}

private fun statusLabel(i: SavedItem) = when {
    i.sourceGone -> "original removed"
    i.status == "saved" -> "fetching details"
    i.status == "partial" && i.platform == "instagram" -> "link only"
    else -> null
}

private fun displayTitle(i: SavedItem) = i.title ?: i.originalUrl ?: i.originalText?.take(80) ?: "Image"
