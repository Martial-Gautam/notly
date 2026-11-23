package app.notly

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.snapshots.SnapshotStateList
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** In memory only: a chat is a quick way to find something, not a record worth migrating a database for. */
data class ChatMsg(val fromUser: Boolean, val text: String, val items: List<ItemRow> = emptyList(), val problem: Boolean = false)

private val EXAMPLES = listOf("That paneer recipe reel", "Videos about investing", "What did I save about Goa?")

@Composable
fun ChatScreen(messages: SnapshotStateList<ChatMsg>, onOpen: (String) -> Unit) {
    val c = LocalContext.current
    val scope = rememberCoroutineScope()
    var input by rememberSaveable { mutableStateOf("") }
    var thinking by remember { mutableStateOf(false) }
    val list = rememberLazyListState()
    LaunchedEffect(messages.size, thinking) { if (messages.isNotEmpty()) list.animateScrollToItem(messages.size + if (thinking) 1 else 0) }

    fun send(q: String) {
        val question = q.trim()
        if (question.isEmpty() || thinking) return
        input = ""
        messages += ChatMsg(true, question)
        thinking = true
        scope.launch {
            try {
                val reply = withContext(Dispatchers.IO) { Backend.chat(c.applicationContext, question) }
                messages += when (reply) {
                    is Backend.ChatReply.Answer -> ChatMsg(false, reply.text, reply.items)
                    is Backend.ChatReply.Problem -> ChatMsg(false, if (reply.items.isEmpty()) reply.text.substringBefore(" Here's") else reply.text, reply.items, problem = true)
                }
            } finally {
                thinking = false
            }
        }
    }

    Column(Modifier.fillMaxSize().imePadding()) {
        Column(Modifier.padding(16.dp, 8.dp)) {
            Text("Ask", Modifier.semantics { heading() }, style = MaterialTheme.typography.displaySmall)
            Text("Answers come only from your saves.", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        LazyColumn(Modifier.weight(1f).fillMaxWidth(), state = list, contentPadding = PaddingValues(16.dp, 8.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            if (messages.isEmpty()) item {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text("Describe what you remember, in English or Hinglish.", style = MaterialTheme.typography.bodyLarge)
                    EXAMPLES.forEach { q ->
                        SuggestionChip({ send(q) }, { Text(q) }, Modifier.heightIn(min = 40.dp), shape = RoundedCornerShape(20.dp))
                    }
                    Text("To answer, the titles and captions of matching saves go to Notly's server. Screenshot text stays on your phone.",
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
            itemsIndexed(messages) { _, m -> if (m.fromUser) UserBubble(m.text) else AnswerBlock(m, onOpen) }
            if (thinking) item {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp),
                    modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite }) {
                    CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
                    Text("Looking through your saves…", style = MaterialTheme.typography.bodyMedium)
                }
            }
        }
        Row(Modifier.fillMaxWidth().padding(16.dp, 8.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedTextField(
                input, { input = it.take(500) }, Modifier.weight(1f),
                placeholder = { Text("Ask about your saves") }, shape = RoundedCornerShape(26.dp), maxLines = 4,
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send), keyboardActions = KeyboardActions(onSend = { send(input) }),
                colors = OutlinedTextFieldDefaults.colors(unfocusedContainerColor = MaterialTheme.colorScheme.surfaceContainerLowest,
                    focusedContainerColor = MaterialTheme.colorScheme.surfaceContainerLowest, unfocusedBorderColor = MaterialTheme.colorScheme.outline),
            )
            FilledIconButton({ send(input) }, Modifier.size(52.dp), enabled = input.isNotBlank() && !thinking) {
                Icon(Icons.AutoMirrored.Filled.Send, "Send")
            }
        }
    }
}

@Composable
private fun UserBubble(text: String) {
    Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.CenterEnd) {
        Text(text, Modifier.widthIn(max = 300.dp).clip(RoundedCornerShape(18.dp, 18.dp, 4.dp, 18.dp))
            .background(MaterialTheme.colorScheme.primary).padding(14.dp, 10.dp),
            color = MaterialTheme.colorScheme.onPrimary, style = MaterialTheme.typography.bodyLarge)
    }
}

@Composable
private fun AnswerBlock(m: ChatMsg, onOpen: (String) -> Unit) {
    Column(Modifier.fillMaxWidth().semantics { liveRegion = LiveRegionMode.Polite }, verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Text(m.text, Modifier.widthIn(max = 320.dp).clip(RoundedCornerShape(18.dp, 18.dp, 18.dp, 4.dp))
            .background(MaterialTheme.colorScheme.surfaceContainerHigh).padding(14.dp, 10.dp),
            color = if (m.problem) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.onSurface,
            style = MaterialTheme.typography.bodyLarge)
        if (m.items.isNotEmpty()) LazyRow(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            items(m.items, key = { it.item.id }) { row -> Box(Modifier.width(156.dp)) { Poster(row, onOpen) } }
        }
    }
}
