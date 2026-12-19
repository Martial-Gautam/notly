package app.notly

import android.content.Intent
import android.net.Uri
import android.text.format.DateUtils
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.staggeredgrid.LazyVerticalStaggeredGrid
import androidx.compose.foundation.lazy.staggeredgrid.StaggeredGridCells
import androidx.compose.foundation.lazy.staggeredgrid.StaggeredGridItemSpan
import androidx.compose.foundation.lazy.staggeredgrid.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.Notes
import androidx.compose.material.icons.automirrored.filled.OpenInNew
import androidx.compose.material.icons.filled.*
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import coil3.compose.AsyncImage
import kotlinx.coroutines.launch
import java.io.File

// ---------- item facts shared by every screen ----------

/** Instagram DMs arrive as caption text, so the channel decides the platform shown. */
fun platformOf(i: SavedItem) = if (i.sourceChannel == "instagram") "instagram" else i.platform

fun platformLabel(p: String) = when (p) {
    "youtube" -> "YouTube"; "instagram" -> "Instagram"; "web" -> "Web page"; "text" -> "Note"; "image" -> "Screenshot"; else -> p
}

fun platformIcon(p: String): ImageVector = when (p) {
    "youtube" -> Icons.Filled.SmartDisplay; "instagram" -> Icons.Filled.Movie; "web" -> Icons.Filled.Public
    "image" -> Icons.Filled.Image; else -> Icons.AutoMirrored.Filled.Notes
}

/** A bare link never shows as a raw URL: it reads as what it is until details arrive. */
fun displayTitle(i: SavedItem): String {
    i.title?.let { return it }
    val url = i.originalUrl
    val text = i.originalText?.trim()
    if (url != null && (text == null || text == url)) return when (platformOf(i)) {
        "instagram" -> if ("/reel" in url) "Instagram Reel" else "Instagram post"
        "youtube" -> "YouTube video"
        else -> Uri.parse(url).host?.removePrefix("www.") ?: "Web page"
    }
    return text?.lineSequence()?.firstOrNull { it.isNotBlank() }?.take(100) ?: if (i.platform == "image") "Screenshot" else "Saved item"
}

/** Arrived from Telegram, the computer or Instagram and not opened yet. */
fun isNew(i: SavedItem) = i.lastOpenedAt == null && i.sourceChannel in setOf("telegram", "bookmarklet", "instagram")

fun ago(ms: Long): String =
    DateUtils.getRelativeTimeSpanString(ms, System.currentTimeMillis(), DateUtils.MINUTE_IN_MILLIS, DateUtils.FORMAT_ABBREV_RELATIVE).toString()

private fun statusLabel(i: SavedItem) = when {
    i.sourceGone -> "The original was removed"
    i.status == "saved" -> "Fetching details…"
    else -> null
}

/** Local file for screenshots; YouTube's 16:9 frame (no letterbox bars); otherwise the page's own image. */
private fun thumbModels(i: SavedItem): List<Any> = listOfNotNull(
    i.thumbnailLocalPath?.let(::File),
    i.canonicalKey.takeIf { it.startsWith("yt:") }?.removePrefix("yt:")?.let { "https://i.ytimg.com/vi/$it/hq720.jpg" },
    i.canonicalKey.takeIf { it.startsWith("yt:") }?.removePrefix("yt:")?.let { "https://i.ytimg.com/vi/$it/mqdefault.jpg" },
    i.thumbnailUrl?.takeUnless { i.canonicalKey.startsWith("yt:") },
)

/** The thumbnail, or a flat painted panel with the platform's mark when there is none (Instagram, notes). */
@Composable
fun Thumb(item: SavedItem, paint: Color, ink: Color, modifier: Modifier) {
    val models = remember(item.id, item.thumbnailUrl, item.thumbnailLocalPath) { thumbModels(item) }
    var attempt by remember(models) { mutableIntStateOf(0) }
    Box(modifier.background(paint), contentAlignment = Alignment.Center) {
        Icon(platformIcon(platformOf(item)), null, Modifier.size(48.dp), tint = ink.copy(alpha = 0.55f))
        models.getOrNull(attempt)?.let { m ->
            AsyncImage(m, null, Modifier.matchParentSize(), contentScale = ContentScale.Crop, onError = { attempt++ })
        }
    }
}

/** Solid plate = filed; dashed plate = Notly's guess, waiting for a yes. Shape carries the state, not only colour. */
@Composable
fun CategoryPlate(label: String, suggested: Boolean, ink: Color, modifier: Modifier = Modifier) {
    val shape = RoundedCornerShape(6.dp)
    val m = if (suggested) modifier.drawBehind {
        drawRoundRect(ink, style = Stroke(1.5.dp.toPx(), pathEffect = PathEffect.dashPathEffect(floatArrayOf(6.dp.toPx(), 4.dp.toPx()))),
            cornerRadius = CornerRadius(6.dp.toPx()))
    } else modifier.border(1.5.dp, ink, shape)
    Text(if (suggested) "$label?" else label, m.padding(horizontal = 6.dp, vertical = 2.dp),
        color = ink, style = MaterialTheme.typography.labelMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
}

@Composable
private fun Badge(text: String, bg: Color, fg: Color, modifier: Modifier = Modifier) =
    Text(text, modifier.clip(RoundedCornerShape(50)).background(bg).padding(horizontal = 8.dp, vertical = 3.dp),
        color = fg, style = MaterialTheme.typography.labelSmall)

/** One save as a poster: picture on top, a band painted in its category's colour, fixed furniture on every one. */
@Composable
fun Poster(row: ItemRow, onOpen: (String) -> Unit) {
    val tax = App.of(LocalContext.current).classifier.taxonomy
    val item = row.item
    val top = row.catId?.let(tax::top)
    val (paint, ink) = Paint.of(top)
    val cat = row.catId?.let { tax.cats[it]?.name }
    val suggested = row.catState == "suggested"
    val platform = platformLabel(platformOf(item))
    val said = listOfNotNull(displayTitle(item), platform, cat?.let { if (suggested) "maybe $it" else it } ?: "unsorted",
        if (isNew(item)) "new" else null, ago(item.createdAt)).joinToString(", ")

    Column(
        Modifier.clip(RoundedCornerShape(14.dp)).background(paint)
            .clickable(onClickLabel = "Open") { onOpen(item.id) }.clearAndSetSemantics { contentDescription = said; role = Role.Button },
    ) {
        Box {
            Thumb(item, paint, ink, Modifier.fillMaxWidth().aspectRatio(4f / 5f))
            Badge(platform, Paint.Ink.copy(alpha = 0.82f), Paint.Paper, Modifier.align(Alignment.TopStart).padding(8.dp))
            if (isNew(item)) Badge("New", Paint.Turmeric, Paint.Ink, Modifier.align(Alignment.TopEnd).padding(8.dp))
        }
        Column(Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(displayTitle(item), color = ink, style = MaterialTheme.typography.titleSmall, maxLines = 3, overflow = TextOverflow.Ellipsis)
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                CategoryPlate(cat ?: "Unsorted", suggested || cat == null, ink, Modifier.weight(1f, fill = false))
                Text(ago(item.createdAt), color = ink.copy(alpha = 0.85f), style = MaterialTheme.typography.labelSmall, maxLines = 1)
            }
        }
    }
}

// ---------- Library ----------

@Composable
fun LibraryScreen(
    rows: List<ItemRow>, copiedLink: String?, onOpen: (String) -> Unit, onSearch: () -> Unit,
    onTriage: () -> Unit, onSettings: () -> Unit, onSaveCopied: () -> Unit, onSkipCopied: () -> Unit,
) {
    val tax = App.of(LocalContext.current).classifier.taxonomy
    var category by rememberSaveable { mutableStateOf<String?>(null) } // top-level id or "unsorted"
    val toSort = rows.count { it.catState != "assigned" }
    val newCount = rows.count { isNew(it.item) }
    val counts = rows.filter { it.catState == "assigned" }.groupingBy { it.catId?.let(tax::top) }.eachCount()
    val chips = tax.cats.values.filter { it.parent == null && it.id != Classifier.UNSORTED && (counts[it.id] ?: 0) > 0 }
        .sortedByDescending { counts[it.id] }
    val shown = rows.filter {
        when (category) {
            null -> true
            Classifier.UNSORTED -> it.catState != "assigned"
            else -> it.catState == "assigned" && it.catId?.let(tax::top) == category
        }
    }
    val pad = 16.dp

    LazyVerticalStaggeredGrid(
        StaggeredGridCells.Fixed(2), Modifier.fillMaxSize(),
        contentPadding = PaddingValues(start = pad, end = pad, bottom = 24.dp),
        horizontalArrangement = Arrangement.spacedBy(10.dp), verticalItemSpacing = 10.dp,
    ) {
        item(span = StaggeredGridItemSpan.FullLine) {
            Row(Modifier.fillMaxWidth().padding(top = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                Text("Notly", Modifier.weight(1f).semantics { heading() }, color = MaterialTheme.colorScheme.primary,
                    style = MaterialTheme.typography.displaySmall)
                IconButton(onSettings) { Icon(Icons.Outlined.Settings, "Settings") }
            }
        }
        item(span = StaggeredGridItemSpan.FullLine) { SearchPill(rows.size, onSearch) }
        item(span = StaggeredGridItemSpan.FullLine) {
            LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp), contentPadding = PaddingValues(vertical = 4.dp)) {
                item { PaintChip("All", category == null, MaterialTheme.colorScheme.onSurface, MaterialTheme.colorScheme.surface) { category = null } }
                if (toSort > 0) item { PaintChip("To sort · $toSort", category == Classifier.UNSORTED, Paint.Ink, Paint.Paper) { category = Classifier.UNSORTED } }
                items(chips, key = { it.id }) { c ->
                    val (paint, ink) = Paint.of(c.id)
                    PaintChip(c.name, category == c.id, paint, ink) { category = if (category == c.id) null else c.id }
                }
            }
        }
        copiedLink?.let { url ->
            item(span = StaggeredGridItemSpan.FullLine) {
                Banner("Save the link you copied?", url, "Save", onSaveCopied, "Skip", onSkipCopied)
            }
        }
        if (toSort > 0 && category == null) item(span = StaggeredGridItemSpan.FullLine) {
            Banner("$toSort ${if (toSort == 1) "item needs" else "items need"} a category", "One tap each. About 30 seconds.", "Start", onTriage)
        }
        item(span = StaggeredGridItemSpan.FullLine) {
            Column(Modifier.padding(top = 12.dp, bottom = 4.dp)) {
                Text(
                    when (category) { null -> "Recently saved"; Classifier.UNSORTED -> "To sort"; else -> tax.cats[category]?.name ?: "" },
                    Modifier.semantics { heading() }, style = MaterialTheme.typography.displaySmall,
                )
                Text(
                    listOfNotNull("${shown.size} ${if (shown.size == 1) "save" else "saves"}", if (newCount > 0 && category == null) "$newCount new" else null).joinToString(" · "),
                    color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodyMedium,
                )
            }
        }
        if (rows.isEmpty()) item(span = StaggeredGridItemSpan.FullLine) { EmptyLibrary() }
        items(shown, key = { it.item.id }) { Poster(it, onOpen) }
    }
}

@Composable
private fun SearchPill(total: Int, onClick: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().heightIn(min = 52.dp).clip(RoundedCornerShape(26.dp))
            .background(MaterialTheme.colorScheme.surfaceContainerLowest)
            .border(2.dp, MaterialTheme.colorScheme.outline, RoundedCornerShape(26.dp))
            .clickable(onClickLabel = "Search") { onClick() }.padding(horizontal = 18.dp, vertical = 12.dp)
            .semantics(mergeDescendants = true) { role = Role.Button },
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Icon(Icons.Filled.Search, null)
        Text(if (total > 0) "Search $total saves, even screenshots" else "Search your saves",
            color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodyLarge)
    }
}

@Composable
private fun PaintChip(label: String, selected: Boolean, paint: Color, ink: Color, onClick: () -> Unit) {
    FilterChip(
        selected, onClick, { Text(label) },
        Modifier.heightIn(min = 40.dp),
        leadingIcon = if (selected) ({ Icon(Icons.Filled.Check, null, Modifier.size(18.dp)) }) else null,
        shape = RoundedCornerShape(20.dp),
        colors = FilterChipDefaults.filterChipColors(
            containerColor = MaterialTheme.colorScheme.surface, labelColor = MaterialTheme.colorScheme.onSurface,
            selectedContainerColor = paint, selectedLabelColor = ink, selectedLeadingIconColor = ink,
        ),
        border = FilterChipDefaults.filterChipBorder(true, selected, borderColor = MaterialTheme.colorScheme.outline,
            selectedBorderColor = paint, borderWidth = 1.5.dp, selectedBorderWidth = 1.5.dp),
    )
}

@Composable
private fun Banner(title: String, body: String, action: String, onAction: () -> Unit, second: String? = null, onSecond: () -> Unit = {}) {
    Surface(shape = RoundedCornerShape(14.dp), color = MaterialTheme.colorScheme.secondaryContainer, contentColor = MaterialTheme.colorScheme.onSecondaryContainer) {
        Row(Modifier.padding(start = 16.dp, top = 8.dp, bottom = 8.dp, end = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(title, style = MaterialTheme.typography.titleSmall)
                Text(body, style = MaterialTheme.typography.bodySmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            second?.let { TextButton(onSecond, colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.onSecondaryContainer)) { Text(it) } }
            Button(onAction, colors = ButtonDefaults.buttonColors(containerColor = Paint.Turmeric, contentColor = Paint.Ink)) { Text(action) }
        }
    }
}

@Composable
private fun EmptyLibrary() {
    Column(Modifier.fillMaxWidth().padding(vertical = 32.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text("Your wall is empty", style = MaterialTheme.typography.headlineSmall)
        Text("In Instagram, YouTube or Chrome, tap Share and choose Notly. It's saved in a second and sorted for you.",
            style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

// ---------- Search ----------

@Composable
fun SearchScreen(onOpen: (String) -> Unit) {
    val dao = App.of(LocalContext.current).db.items()
    var query by rememberSaveable { mutableStateOf("") }
    var platform by rememberSaveable { mutableStateOf<String?>(null) }
    val match = ftsQuery(query)
    val rows by remember(match) { if (match == null) kotlinx.coroutines.flow.flowOf(emptyList()) else dao.search(match) }.collectAsStateWithLifecycle(emptyList())
    val shown = rows.filter { platform == null || platformOf(it.item) == platform }
    val focus = remember { FocusRequester() }
    LaunchedEffect(Unit) { focus.requestFocus() }

    Column(Modifier.fillMaxSize()) {
        Text("Search", Modifier.padding(16.dp, 8.dp).semantics { heading() }, style = MaterialTheme.typography.displaySmall)
        OutlinedTextField(
            query, { query = it }, Modifier.fillMaxWidth().padding(horizontal = 16.dp).focusRequester(focus),
            placeholder = { Text("Paneer, SIP, Goa hotel…") }, singleLine = true, shape = RoundedCornerShape(26.dp),
            leadingIcon = { Icon(Icons.Filled.Search, null) },
            trailingIcon = { if (query.isNotEmpty()) IconButton({ query = "" }) { Icon(Icons.Filled.Close, "Clear search") } },
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search), keyboardActions = KeyboardActions(onSearch = {}),
            colors = OutlinedTextFieldDefaults.colors(unfocusedContainerColor = MaterialTheme.colorScheme.surfaceContainerLowest,
                focusedContainerColor = MaterialTheme.colorScheme.surfaceContainerLowest, unfocusedBorderColor = MaterialTheme.colorScheme.outline),
        )
        LazyRow(contentPadding = PaddingValues(16.dp, 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            items(listOf(null, "instagram", "youtube", "web", "image", "text")) { p ->
                PaintChip(p?.let(::platformLabel) ?: "All", platform == p, Paint.Ink, Paint.Paper) { platform = p }
            }
        }
        when {
            match == null -> Hint("Searches titles, captions, descriptions, your hints and the text inside screenshots.")
            shown.isEmpty() -> Hint("Nothing matches “${query.trim()}”. Try fewer or different words.")
            else -> LazyColumn(contentPadding = PaddingValues(bottom = 16.dp)) {
                item { Text("${shown.size} found", Modifier.padding(16.dp, 4.dp), style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant) }
                items(shown, key = { it.item.id }) { ResultRow(it, onOpen) }
            }
        }
    }
}

@Composable
private fun Hint(text: String) =
    Text(text, Modifier.padding(24.dp, 16.dp), style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)

@Composable
fun ResultRow(row: ItemRow, onOpen: (String) -> Unit) {
    val tax = App.of(LocalContext.current).classifier.taxonomy
    val item = row.item
    val (paint, ink) = Paint.of(row.catId?.let(tax::top))
    val cat = row.catId?.let { tax.cats[it]?.name }
    Row(
        Modifier.fillMaxWidth().clickable(onClickLabel = "Open") { onOpen(item.id) }.padding(16.dp, 8.dp).semantics(mergeDescendants = true) {},
        horizontalArrangement = Arrangement.spacedBy(14.dp), verticalAlignment = Alignment.CenterVertically,
    ) {
        Thumb(item, paint, ink, Modifier.width(64.dp).aspectRatio(4f / 5f).clip(RoundedCornerShape(10.dp)))
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(displayTitle(item), style = MaterialTheme.typography.titleSmall, maxLines = 2, overflow = TextOverflow.Ellipsis)
            Text(listOfNotNull(platformLabel(platformOf(item)), cat?.let { if (row.catState == "suggested") "$it?" else it }, ago(item.createdAt)).joinToString(" · "),
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1)
        }
    }
}

// ---------- Detail ----------

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun DetailScreen(id: String, onBack: () -> Unit, onDeleted: () -> Unit) {
    BackHandler(onBack = onBack)
    val c = LocalContext.current
    val app = App.of(c)
    val dao = app.db.items()
    val item by remember(id) { dao.observe(id) }.collectAsStateWithLifecycle(null)
    val contents by remember(id) { dao.observeContents(id) }.collectAsStateWithLifecycle(emptyList())
    val saves by remember(id) { dao.saveCount(id) }.collectAsStateWithLifecycle(0)
    val cats by remember(id) { app.db.cats().observeForItem(id) }.collectAsStateWithLifecycle(emptyList())
    LaunchedEffect(id) { dao.markOpened(id, System.currentTimeMillis()) }
    val it = item ?: return
    val scope = rememberCoroutineScope()
    var hint by remember(it.id) { mutableStateOf(it.userHint.orEmpty()) }
    val best = cats.filter { r -> r.state != "rejected" }.maxByOrNull { r -> (if (r.state == "assigned") 10.0 else 0.0) + r.confidence }
    val (paint, ink) = Paint.of(best?.categoryId?.let(app.classifier.taxonomy::top))
    val platform = platformOf(it)

    Scaffold(
        topBar = {
            TopAppBar(
                title = {},
                navigationIcon = { IconButton(onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Back") } },
                actions = {
                    it.originalUrl?.let { url ->
                        IconButton({ c.startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, url), null)) }) {
                            Icon(Icons.Filled.Share, "Share")
                        }
                    }
                    IconButton({ app.scope.launch { dao.setDeleted(it.id, System.currentTimeMillis()) }; onDeleted() }) { Icon(Icons.Filled.Delete, "Delete") }
                },
            )
        },
    ) { pad ->
        Column(Modifier.padding(pad).fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 16.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
            Thumb(it, paint, ink, Modifier.fillMaxWidth().aspectRatio(16f / 9f).clip(RoundedCornerShape(14.dp)))
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(displayTitle(it), Modifier.semantics { heading() }, style = MaterialTheme.typography.headlineSmall)
                Text(listOfNotNull(platformLabel(platform), it.author, ago(it.createdAt), if (saves > 1) "saved $saves times" else null, statusLabel(it)).joinToString(" · "),
                    style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            it.originalUrl?.let { url ->
                Button({ c.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url))) }, Modifier.fillMaxWidth().heightIn(min = 52.dp)) {
                    Icon(Icons.AutoMirrored.Filled.OpenInNew, null, Modifier.size(18.dp))
                    Spacer(Modifier.width(8.dp))
                    Text(when (platform) { "youtube" -> "Open in YouTube"; "instagram" -> "Open in Instagram"; else -> "Open page" })
                }
            }
            CategorySection(it.id)
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("Your hint", style = MaterialTheme.typography.titleMedium)
                OutlinedTextField(hint, { v -> hint = v.take(60) }, Modifier.fillMaxWidth(), singleLine = true,
                    placeholder = { Text("A few words, like “pasta recipe”") },
                    trailingIcon = {
                        if (hint != it.userHint.orEmpty()) TextButton({
                            scope.launch { dao.setHint(it.id, hint.trim().ifEmpty { null }, System.currentTimeMillis()); Pipeline.reindex(c, it.id) }
                        }) { Text("Save") }
                    })
            }
            it.originalText?.takeIf { t -> t != it.originalUrl && t != it.title }?.let { t -> Section("Shared text", null, t) }
            // Provenance on every piece of text: where it came from, never presented as more than it is.
            contents.filter { x -> x.sourceType !in setOf("title", "yt_category", "yt_tags", "yt_channel", "ai_votes", "ai_tags") }.forEach { x ->
                Section(when (x.sourceType) { "ocr" -> if (it.platform == "image") "Text in the screenshot" else "Text on screen"; "description" -> "Description"; "caption" -> "Caption"; "body" -> "Page text"; else -> x.sourceType.replace('_', ' ').replaceFirstChar(Char::uppercase) },
                    x.origin, x.content.take(1500))
            }
            Spacer(Modifier.height(24.dp))
        }
    }
}

@Composable
private fun Section(label: String, origin: String?, body: String) {
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(label, Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
            origin?.let { o -> Text("from ${o.replace('_', ' ')}", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant) }
        }
        Text(body, style = MaterialTheme.typography.bodyMedium)
    }
}
