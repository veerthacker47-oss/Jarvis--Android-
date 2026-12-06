package com.jarvis.assistant.ui.home

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material.icons.outlined.DeleteOutline
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.unit.dp
import com.jarvis.assistant.domain.model.ChatConversation
import com.jarvis.assistant.ui.theme.JarvisColors

@Composable
fun ConversationsSheet(
    conversations: List<ChatConversation>,
    activeConversationId: String,
    onSelect: (String) -> Unit,
    onDelete: (String) -> Unit,
    onNewConversation: () -> Unit,
    onClose: () -> Unit,
    listState: LazyListState = rememberLazyListState()
) {
    var searchQuery by remember { mutableStateOf("") }
    val filtered = remember(conversations, searchQuery) {
        val q = searchQuery.trim().lowercase()
        if (q.isEmpty()) conversations
        else conversations.filter { conv ->
            conv.title.lowercase().contains(q) ||
                conv.messages.any { it.content.lowercase().contains(q) }
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(JarvisColors.Obsidian)
            .padding(16.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically
        ) {
            IconButton(onClick = onClose, modifier = Modifier.size(40.dp)) {
                Icon(Icons.AutoMirrored.Outlined.ArrowBack, contentDescription = "Back", tint = JarvisColors.PureWhite)
            }
            Spacer(modifier = Modifier.width(6.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text("CONVERSATION HISTORY", style = MaterialTheme.typography.labelMedium, color = JarvisColors.AccentIce)
                Text("Sessions & Context", style = MaterialTheme.typography.headlineSmall, color = JarvisColors.TextPrimary)
            }
            OutlinedButton(onClick = onNewConversation) {
                Icon(Icons.Outlined.Add, contentDescription = null, tint = JarvisColors.PureWhite)
                Text(" New", color = JarvisColors.PureWhite)
            }
        }

        OutlinedTextField(
            value = searchQuery,
            onValueChange = { searchQuery = it },
            label = { Text("Search sessions or messages") },
            singleLine = true,
            colors = OutlinedTextFieldDefaults.colors(
                focusedContainerColor = JarvisColors.SurfaceDark,
                unfocusedContainerColor = JarvisColors.SurfaceDark,
                focusedBorderColor = JarvisColors.AccentSilver,
                unfocusedBorderColor = JarvisColors.Hairline,
                focusedTextColor = JarvisColors.TextPrimary,
                unfocusedTextColor = JarvisColors.TextPrimary
            ),
            modifier = Modifier
                .fillMaxWidth()
                .padding(top = 10.dp)
        )

        HorizontalDivider(color = JarvisColors.Hairline, modifier = Modifier.padding(vertical = 10.dp))

        LazyColumn(
            state = listState,
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            items(filtered, key = { it.id }) { conv ->
                val isCurrent = conv.id == activeConversationId
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(10.dp))
                        .background(if (isCurrent) JarvisColors.SurfaceElevated else JarvisColors.SurfaceDark)
                        .border(
                            1.dp,
                            if (isCurrent) JarvisColors.AccentSilver else JarvisColors.Hairline,
                            RoundedCornerShape(10.dp)
                        )
                        .clickable { onSelect(conv.id) }
                        .padding(12.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(conv.title, style = MaterialTheme.typography.titleMedium, color = JarvisColors.TextPrimary)
                        Text(
                            text = "${conv.messages.size} messages" + if (isCurrent) " • Active" else "",
                            style = MaterialTheme.typography.labelSmall,
                            color = JarvisColors.TextMuted
                        )
                    }
                    IconButton(onClick = { onDelete(conv.id) }) {
                        Icon(Icons.Outlined.DeleteOutline, contentDescription = "Delete Session", tint = JarvisColors.StatusDanger)
                    }
                }
            }
        }
    }
}
