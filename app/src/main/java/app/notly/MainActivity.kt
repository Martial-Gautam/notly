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
        val snackbar = remember { SnackbarHostState() }
        val scope = rememberCoroutineScope()
        val dao = App.of(this).db.items()

        Scaffold(snackbarHost = { SnackbarHost(snackbar) }) { pad ->
            Box(Modifier.padding(pad)) {
                val id = openId
                if (id == null) Library(onOpen = { openId = it })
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
    private fun Library(onOpen: (String) -> Unit) {
        val dao = App.of(this).db.items()
        var query by rememberSaveable { mutableStateOf("") }
        var platform by rememberSaveable { mutableStateOf<String?>(null) }
        val match = ftsQuery(query)
        val items by remember(match) { if (match == null) dao.all() else dao.search(match) }.collectAsStateWithLifecycle(emptyList())
        val shown = items.filter { platform == null || it.platform == platform }

        Column(Modifier.fillMaxSize()) {
            OutlinedTextField(
                query, { query = it }, Modifier.fillMaxWidth().padding(16.dp, 8.dp),
                placeholder = { Text("Search your library") }, singleLine = true,
            )
            LazyRow(contentPadding = PaddingValues(horizontal = 16.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                items(listOf(null, "youtube", "instagram", "web", "text", "image")) { p ->
                    FilterChip(platform == p, { platform = p }, { Text(p?.let(::platformLabel) ?: "All") })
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
                items(shown, key = { it.id }) { item ->
                    ListItem(
                        headlineContent = { Text(displayTitle(item), maxLines = 2, overflow = TextOverflow.Ellipsis) },
                        supportingContent = {
                            Text(listOfNotNull(platformLabel(item.platform), item.author, item.userHint?.let { "“$it”" },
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
            it.originalText?.takeIf { t -> t != it.originalUrl }?.let { t -> Section("Shared text", t) }
            // Provenance on every piece of text: where it came from, never presented as more than it is.
            contents.forEach { c -> Section("${c.sourceType.replace('_', ' ')} · from ${c.origin}", c.content.take(1500)) }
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
