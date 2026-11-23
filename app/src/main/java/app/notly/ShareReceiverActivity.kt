package app.notly

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.webkit.MimeTypeMap
import androidx.activity.ComponentActivity
import androidx.activity.addCallback
import androidx.activity.compose.setContent
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.io.File

/** No real screen: save immediately, show a 5-second "Add hint" card, then hand the user back. */
class ShareReceiverActivity : ComponentActivity() {
    private val ids = mutableStateOf<List<String>?>(null)
    private var saving: Job? = null
    private val fromTile by lazy { intent.action == ACTION_SAVE_CLIPBOARD }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // App scope: swiping the card away must not cancel the save. Images are copied before finish()
        // because the sender's URI grant ends with this activity.
        if (!fromTile) start(Payload.from(intent), "share")
        // Back waits for the save too: the sender's URI grant ends when this activity finishes.
        onBackPressedDispatcher.addCallback(this) { done() }
        setContent { NotlyTheme { HintCard() } }
    }

    private fun start(p: Payload, channel: String) {
        saving = App.of(this).scope.launch { ids.value = Payload.save(applicationContext, p, channel) }
    }

    // Quick Settings tile: Android 10+ only lets the focused app read the clipboard, so wait for focus.
    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (!hasFocus || !fromTile || saving != null) return
        val clip = getSystemService(android.content.ClipboardManager::class.java).primaryClip?.getItemAt(0)?.coerceToText(this)?.toString()
        start(Payload(clip, null, emptyList()), "tile")
    }

    private fun done() = App.of(this).scope.launch { saving?.join(); runOnUiThread { finish() } }

    companion object {
        const val ACTION_SAVE_CLIPBOARD = "app.notly.SAVE_CLIPBOARD"
    }

    @Composable
    private fun HintCard() {
        val saved = ids.value
        var editing by remember { mutableStateOf(false) }
        var hint by remember { mutableStateOf("") }
        LaunchedEffect(saved, editing) { if (saved != null && !editing) { delay(5000); done() } }

        Box(
            Modifier.fillMaxSize().clickable(remember { MutableInteractionSource() }, null) { done() },
            contentAlignment = Alignment.BottomCenter,
        ) {
            Surface(
                Modifier.navigationBarsPadding().imePadding().padding(16.dp).fillMaxWidth().clickable(remember { MutableInteractionSource() }, null) {},
                shape = androidx.compose.foundation.shape.RoundedCornerShape(16.dp),
                color = MaterialTheme.colorScheme.inverseSurface, contentColor = MaterialTheme.colorScheme.inverseOnSurface, shadowElevation = 6.dp,
            ) {
                Column(Modifier.padding(start = 20.dp, end = 8.dp, top = 12.dp, bottom = 12.dp)) {
                    val label = when {
                        saved == null -> "Saving…"
                        saved.isEmpty() -> if (fromTile) "Copy a link or text first, then tap the tile" else "Nothing to save in this share"
                        saved.size == 1 -> "Saved to Notly"
                        else -> "Saved ${saved.size} items to Notly"
                    }
                    if (!editing) Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(label, Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
                        if (!saved.isNullOrEmpty()) TextButton(onClick = { editing = true },
                            colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.inversePrimary)) { Text("Add hint") }
                    } else {
                        val focus = remember { FocusRequester() }
                        OutlinedTextField(
                            hint, { hint = it.take(60) }, Modifier.fillMaxWidth().focusRequester(focus),
                            singleLine = true, placeholder = { Text("A few words, like “pasta recipe”") },
                        )
                        LaunchedEffect(Unit) { focus.requestFocus() }
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                            TextButton(onClick = { done() }) { Text("Cancel") }
                            TextButton(onClick = {
                                val c = applicationContext
                                App.of(c).scope.launch {
                                    val dao = App.of(c).db.items()
                                    saved.orEmpty().forEach { dao.setHint(it, hint.trim().ifEmpty { null }, System.currentTimeMillis()); Pipeline.reindex(c, it) }
                                }
                                done()
                            }) { Text("Save") }
                        }
                    }
                }
            }
        }
    }
}

/** Everything read from the intent up front, on the main thread, before the activity can go away. */
internal data class Payload(val text: String?, val subject: String?, val images: List<Uri>) {
    companion object {
        fun from(i: Intent): Payload {
            val images = when (i.action) {
                Intent.ACTION_SEND_MULTIPLE -> i.streams()
                Intent.ACTION_SEND -> listOfNotNull(i.stream()).filter { i.type?.startsWith("image/") == true }
                else -> emptyList()
            }
            // CharSequence, not String: some apps send a SpannableString, which getStringExtra drops.
            return Payload(i.getCharSequenceExtra(Intent.EXTRA_TEXT)?.toString(), i.getCharSequenceExtra(Intent.EXTRA_SUBJECT)?.toString(), images)
        }

        @Suppress("DEPRECATION")
        private fun Intent.stream(): Uri? =
            if (Build.VERSION.SDK_INT >= 33) getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java) else getParcelableExtra(Intent.EXTRA_STREAM)

        @Suppress("DEPRECATION")
        private fun Intent.streams(): List<Uri> =
            (if (Build.VERSION.SDK_INT >= 33) getParcelableArrayListExtra(Intent.EXTRA_STREAM, Uri::class.java)
            else getParcelableArrayListExtra(Intent.EXTRA_STREAM)).orEmpty()

        /** One share can become several items: one per URL, one per image, else one text item. */
        suspend fun save(c: Context, p: Payload, channel: String): List<String> {
            val ids = mutableListOf<String>()
            val text = p.text?.trim().orEmpty()
            val urls = Canonical.extractUrls(text)
            urls.forEach { url ->
                ids += Pipeline.save(c, Canonical.forUrl(url), url, text, p.subject.takeIf { urls.size == 1 }, channel)
            }
            p.images.forEach { uri ->
                // One unreadable image (grant gone, file deleted) must not take the rest of the share with it.
                runCatching {
                    val bytes = c.contentResolver.openInputStream(uri)?.use { it.readBytes() } ?: return@forEach
                    val key = Canonical.forImage(bytes)
                    val ext = MimeTypeMap.getSingleton().getExtensionFromMimeType(c.contentResolver.getType(uri)) ?: "jpg"
                    val file = File(c.filesDir, "images/${key.key.removePrefix("img:")}.$ext").apply { parentFile?.mkdirs() }
                    if (!file.exists()) File(file.path + ".tmp").apply { writeBytes(bytes); renameTo(file) }
                    ids += Pipeline.save(c, key, null, text.ifEmpty { null }, p.subject, channel, "image", file.path)
                }.onFailure { android.util.Log.e("Notly", "image not saved: $uri", it) }
            }
            if (urls.isEmpty() && p.images.isEmpty() && text.isNotEmpty()) {
                ids += Pipeline.save(c, Canonical.forText(text), null, text, p.subject ?: text.lineSequence().first().take(80), channel, "text")
            }
            return ids.distinct()
        }
    }
}
