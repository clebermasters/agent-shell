package com.agentshell.feature.splitscreen

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.agentshell.data.model.PanelLayoutWithPanels
import com.agentshell.feature.splitscreen.model.PanelType

@Composable
internal fun LayoutPicker(
    layouts: List<PanelLayoutWithPanels>?,
    onCreate: () -> Unit,
    onSelect: (PanelLayoutWithPanels) -> Unit,
    onDelete: (PanelLayoutWithPanels) -> Unit,
) {
    LazyColumn(modifier = Modifier.fillMaxSize()) {
        item {
            Button(onClick = onCreate, modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp)) {
                Icon(Icons.Default.Add, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(8.dp))
                Text("Create New Layout")
            }
            Text(
                "Saved layouts",
                style = MaterialTheme.typography.titleMedium,
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
            )
        }
        when {
            layouts == null -> item { LinearProgressIndicator(Modifier.fillMaxWidth()) }
            layouts.isEmpty() -> item {
                Text("No saved layouts yet", Modifier.padding(16.dp), color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            else -> items(layouts, key = { it.layout.id }) { layout ->
                var showDeleteConfirm by remember { mutableStateOf(false) }

                if (showDeleteConfirm) {
                    AlertDialog(
                        onDismissRequest = { showDeleteConfirm = false },
                        title = { Text("Delete layout?") },
                        text = { Text("Delete \"${layout.layout.name}\"? This cannot be undone.") },
                        confirmButton = {
                            TextButton(onClick = { onDelete(layout); showDeleteConfirm = false }) {
                                Text("Delete", color = MaterialTheme.colorScheme.error)
                            }
                        },
                        dismissButton = {
                            TextButton(onClick = { showDeleteConfirm = false }) { Text("Cancel") }
                        },
                    )
                }

                ListItem(
                    headlineContent = { Text(layout.layout.name) },
                    supportingContent = {
                        val sessionNames = layout.panels
                            .sortedBy { it.position }
                            .map { p ->
                                val session = p.sessionName.ifEmpty { "?" }
                                when (PanelType.fromValue(p.panelType)) {
                                    PanelType.TERMINAL -> "🖥 $session"
                                    PanelType.CHAT -> "💬 $session"
                                    PanelType.BROWSER -> "🌐 Web Browser"
                                }
                            }
                            .joinToString(" | ")
                        Text(
                            "${layout.layout.panelCount} panels: $sessionNames",
                            fontSize = 12.sp,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    },
                    leadingContent = {
                        Icon(Icons.Default.Dashboard, contentDescription = null)
                    },
                    trailingContent = {
                        IconButton(onClick = { showDeleteConfirm = true }, modifier = Modifier.size(32.dp)) {
                            Icon(Icons.Default.Delete, contentDescription = "Delete", modifier = Modifier.size(18.dp), tint = MaterialTheme.colorScheme.error)
                        }
                    },
                    modifier = Modifier.clickable { onSelect(layout) },
                )
                HorizontalDivider()
            }
        }
    }
}
