package app.notly

import android.content.ClipDescription
import android.content.ClipboardManager
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ChatBubble
import androidx.compose.material.icons.filled.GridView
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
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
        setContent { NotlyTheme { Root() } }
    }

    // Coming back from Instagram/Telegram to a Notly still in memory: fetch what was just sent.
    override fun onStart() {
        super.onStart()
        Backend.schedule(this)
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
        var tab by rememberSaveable { mutableStateOf("library") } // library | search | chat
        var screen by rememberSaveable { mutableStateOf<String?>(null) } // triage | settings, over the tabs
        val snackbar = remember { SnackbarHostState() }
        val scope = rememberCoroutineScope()
        val dao = App.of(this).db.items()
        val all by remember { dao.all() }.collectAsStateWithLifecycle(emptyList())
        val toSort = all.filter { it.catState != "assigned" }
        val c = applicationContext
        val chat = remember { mutableStateListOf<ChatMsg>() }

        // Back from Search or Chat returns to the wall before it leaves the app.
        BackHandler(enabled = openId == null && screen == null && tab != "library") { tab = "library" }

        val id = openId
        when {
            id != null -> DetailScreen(id, onBack = { openId = null }, onDeleted = {
                openId = null
                scope.launch {
                    if (snackbar.showSnackbar("Moved to trash", "Undo", duration = SnackbarDuration.Short) == SnackbarResult.ActionPerformed)
                        dao.setDeleted(id, null)
                }
            })
            screen == "triage" -> Scaffold { p -> Box(Modifier.padding(p)) { TriageScreen(toSort, onDone = { screen = null }) } }
            screen == "settings" -> SettingsScreen(all.size to (all.size - toSort.size), onBack = { screen = null })
            else -> Scaffold(
                snackbarHost = { SnackbarHost(snackbar) },
                bottomBar = { BottomBar(tab) { tab = it } },
            ) { pad ->
                Box(Modifier.padding(pad).consumeWindowInsets(pad)) {
                    when (tab) {
                        "search" -> SearchScreen(onOpen = { openId = it })
                        "chat" -> ChatScreen(chat, onOpen = { openId = it })
                        else -> LibraryScreen(
                            all, copiedLink.value, onOpen = { openId = it }, onSearch = { tab = "search" },
                            onTriage = { screen = "triage" }, onSettings = { screen = "settings" },
                            onSaveCopied = {
                                val url = copiedLink.value ?: return@LibraryScreen
                                copiedLink.value = null
                                App.of(c).scope.launch { Pipeline.save(c, Canonical.forUrl(url), url, url, null, "clipboard") }
                            },
                            onSkipCopied = { copiedLink.value = null },
                        )
                    }
                }
            }
        }
    }

    @Composable
    private fun BottomBar(tab: String, onTab: (String) -> Unit) {
        val dark = isSystemInDarkTheme()
        val bar = if (dark) MaterialTheme.colorScheme.surfaceContainerLowest else Paint.Ink
        val colors = NavigationBarItemDefaults.colors(
            selectedIconColor = Color.White, selectedTextColor = Paint.Paper, indicatorColor = Paint.Magenta,
            unselectedIconColor = Color(0xFFCFC6D6), unselectedTextColor = Color(0xFFCFC6D6),
        )
        NavigationBar(containerColor = bar) {
            listOf(
                Triple("library", "Library", Icons.Filled.GridView),
                Triple("search", "Search", Icons.Filled.Search),
                Triple("chat", "Ask", Icons.Filled.ChatBubble),
            ).forEach { (key, label, icon) ->
                NavigationBarItem(tab == key, { onTab(key) }, { Icon(icon, null) }, label = { Text(label) }, colors = colors)
            }
        }
    }
}
