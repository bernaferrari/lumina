package com.lumina.ui.components.session

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.lumina.engine.protocol.ChatMessage
import com.lumina.ui.components.ConnectionFormField
import com.lumina.ui.components.LuminaConnectionDialog
import com.lumina.ui.components.OmarchyButton
import com.lumina.ui.res.*
import kotlinx.coroutines.launch
import org.jetbrains.compose.resources.stringResource

/**
 * In-session chat bottom sheet. Extracted from
 * [com.lumina.ui.screens.SessionScreen].
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun SessionChatSheet(visible: Boolean, messages: List<ChatMessage>, onSend: suspend (String) -> Boolean, onDismiss: () -> Unit) {
    if (!visible) return
    var draft by remember { mutableStateOf("") }
    var sending by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    val history = rememberLazyListState()
    var previousCount by remember { mutableStateOf(0) }
    var unread by remember { mutableStateOf(false) }
    LaunchedEffect(messages.size) {
        val wasAtEnd = previousCount == 0 ||
            (history.layoutInfo.visibleItemsInfo.lastOrNull()?.index ?: -1) >= previousCount - 1
        if (messages.isNotEmpty() && wasAtEnd) {
            history.scrollToItem(messages.lastIndex)
            unread = false
        } else if (messages.size > previousCount) {
            unread = true
        }
        previousCount = messages.size
    }
    LaunchedEffect(history.canScrollForward) {
        if (!history.canScrollForward) unread = false
    }
    fun send() {
        if (draft.isBlank() || sending) return
        val submitted = draft
        sending = true
        scope.launch {
            try {
                if (onSend(submitted) && draft == submitted) draft = ""
            } finally {
                sending = false
            }
        }
    }
    LuminaConnectionDialog(
        title = stringResource(Res.string.session_chat),
        onDismiss = onDismiss,
        footer = {
            Row(verticalAlignment = Alignment.Bottom, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                ConnectionFormField(
                    autoFocus = true,
                    value = draft,
                    onValueChange = { draft = it },
                    modifier = Modifier.weight(1f),
                    label = stringResource(Res.string.session_message),
                    singleLine = true,
                    keyboardOptions = androidx.compose.foundation.text.KeyboardOptions(
                        imeAction = androidx.compose.ui.text.input.ImeAction.Send,
                    ),
                    keyboardActions = androidx.compose.foundation.text.KeyboardActions(onSend = { send() }),
                )
                OmarchyButton(onClick = ::send, enabled = draft.isNotBlank() && !sending, modifier = Modifier.heightIn(min = 56.dp)) {
                    Icon(
                        com.lumina.ui.components.home.OmarchyHomeIcons.Send,
                        contentDescription = stringResource(Res.string.session_send_cd),
                    )
                }
            }
        },
    ) {
        if (unread) {
            com.lumina.ui.components.OmarchyTextButton(onClick = {
                scope.launch {
                    history.scrollToItem(messages.lastIndex)
                    unread = false
                }
            }) { Text(stringResource(Res.string.review_new_messages)) }
        }
        LazyColumn(
            state = history,
            modifier = Modifier.fillMaxWidth().heightIn(max = 300.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            if (messages.isEmpty()) {
                item {
                    Text(
                        stringResource(Res.string.ui_a_conversation_alongside_your_desktop_074539),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(vertical = 24.dp),
                    )
                }
            }
            items(messages) { message -> ChatBubble(message) }
        }
    }
}

@Composable
private fun ChatBubble(message: ChatMessage) {
    val align = if (message.fromHost) Alignment.Start else Alignment.End
    val container =
        if (message.fromHost) {
            MaterialTheme.colorScheme.surfaceContainerHighest
        } else {
            MaterialTheme.colorScheme.primary
        }
    val onContainer =
        if (message.fromHost) {
            MaterialTheme.colorScheme.onSurface
        } else {
            MaterialTheme.colorScheme.onPrimary
        }
    Column(
        modifier = Modifier.fillMaxWidth(),
        horizontalAlignment = align,
    ) {
        Surface(
            color = container,
            shape = androidx.compose.foundation.shape.RoundedCornerShape(4.dp),
            modifier = Modifier.widthIn(max = 420.dp),
        ) {
            Text(
                text = message.text,
                color = onContainer,
                modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                style = MaterialTheme.typography.bodyMedium,
            )
        }
    }
}
