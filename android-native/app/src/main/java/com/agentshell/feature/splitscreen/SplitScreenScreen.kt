package com.agentshell.feature.splitscreen

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.ViewList
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.hilt.navigation.compose.hiltViewModel
import com.agentshell.feature.browser.BrowserScreen
import com.agentshell.feature.splitscreen.model.PanelState
import com.agentshell.feature.splitscreen.model.PanelType

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SplitScreenScreen(
    layoutId: String? = null,
    onNavigateBack: () -> Unit,
    viewModel: SplitScreenViewModel = hiltViewModel(),
) {
    val state by viewModel.state.collectAsState()

    val creatingLayout = state.panels.isEmpty() || state.showLayoutList
    fun back() {
        when {
            state.showLayoutList && state.panels.isNotEmpty() -> viewModel.closeLayoutList()
            state.maximizedPanelId != null -> viewModel.restoreFromMaximize()
            else -> onNavigateBack()
        }
    }
    BackHandler { back() }

    // Session picker sheet
    if (state.showSessionPicker && state.pickerTargetPanelId != null) {
        SessionPickerSheet(
            tmuxSessions = state.tmuxSessions,
            acpSessions = state.acpSessions,
            onSelectBrowser = if (state.panels.any { it.panelType == PanelType.BROWSER && it.id != state.pickerTargetPanelId }) null else ({
                viewModel.changePanelSession(state.pickerTargetPanelId!!, PanelType.BROWSER, sessionName = "")
            }),
            onSelectTerminal = { session ->
                viewModel.changePanelSession(
                    panelId = state.pickerTargetPanelId!!,
                    panelType = PanelType.TERMINAL,
                    windowIndex = -1,
                    sessionName = session.name,
                )
            },
            onSelectChat = { session, windowIndex ->
                viewModel.changePanelSession(
                    panelId = state.pickerTargetPanelId!!,
                    panelType = PanelType.CHAT,
                    sessionName = session.name,
                    windowIndex = windowIndex,
                )
            },
            onSelectAcpChat = { session ->
                viewModel.changePanelSession(
                    panelId = state.pickerTargetPanelId!!,
                    panelType = PanelType.CHAT,
                    sessionName = session.sessionId,
                    isAcp = true,
                )
            },
            onDismiss = { viewModel.closeSessionPicker() },
        )
    }

    val picker: @Composable () -> Unit = {
        LayoutPicker(
            layouts = state.availableLayouts,
            onCreate = viewModel::openLayoutEditor,
            onSelect = { viewModel.loadLayout(it.layout.id) },
            onDelete = { viewModel.deleteLayout(it.layout.id) },
        )
    }
    if (state.showLayoutList && state.panels.isNotEmpty() && !state.showLayoutEditor) {
        ModalBottomSheet(
            onDismissRequest = viewModel::closeLayoutList,
            sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        ) {
            Box(Modifier.fillMaxHeight(0.8f)) { picker() }
        }
    }

    // Layout editor sheet
    if (state.showLayoutEditor) {
        LayoutEditorSheet(
            currentName = if (creatingLayout) "" else state.layoutName,
            currentPanelCount = if (creatingLayout) 0 else state.panels.size,
            onSave = { name, panelCount ->
                if (creatingLayout || state.panels.size != panelCount) {
                    viewModel.createEmptyLayout(panelCount)
                }
                viewModel.saveLayout(name)
            },
            onDismiss = { viewModel.closeLayoutEditor() },
        )
    }

    Scaffold(
        topBar = {
            var showOverflow by remember { mutableStateOf(false) }
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .windowInsetsPadding(WindowInsets.statusBars)
                    .padding(horizontal = 4.dp, vertical = 0.dp),
                verticalAlignment = androidx.compose.ui.Alignment.CenterVertically,
            ) {
                IconButton(onClick = ::back, modifier = Modifier.size(32.dp)) {
                    Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back", modifier = Modifier.size(18.dp))
                }
                Text(
                    text = state.layoutName.ifEmpty { "Split Screen" },
                    style = MaterialTheme.typography.titleSmall,
                    modifier = Modifier.weight(1f).padding(start = 2.dp),
                    maxLines = 1,
                    overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
                )
                if (state.panels.isNotEmpty()) {
                    IconButton(onClick = { viewModel.toggleEditing() }, modifier = Modifier.size(32.dp)) {
                        Icon(
                            if (state.isEditing) Icons.Default.Check else Icons.Default.Edit,
                            contentDescription = if (state.isEditing) "Done" else "Edit",
                            modifier = Modifier.size(18.dp),
                            tint = if (state.isEditing) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface,
                        )
                    }
                    Box {
                        IconButton(onClick = { showOverflow = true }, modifier = Modifier.size(32.dp)) {
                            Icon(Icons.Default.MoreVert, contentDescription = "More", modifier = Modifier.size(18.dp))
                        }
                        DropdownMenu(expanded = showOverflow, onDismissRequest = { showOverflow = false }) {
                            DropdownMenuItem(
                                text = { Text("Save layout") },
                                leadingIcon = { Icon(Icons.Default.Save, contentDescription = null, modifier = Modifier.size(18.dp)) },
                                onClick = { showOverflow = false; viewModel.openLayoutEditor() },
                            )
                            DropdownMenuItem(
                                text = { Text("Layouts") },
                                leadingIcon = { Icon(Icons.AutoMirrored.Filled.ViewList, contentDescription = null, modifier = Modifier.size(18.dp)) },
                                onClick = { showOverflow = false; viewModel.openLayoutList() },
                            )
                        }
                    }
                }
            }
        },
    ) { paddingValues ->
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(paddingValues)
                .imePadding()
                .padding(2.dp),
        ) {
            when {
                state.isLoading -> {
                    CircularProgressIndicator(modifier = Modifier.align(Alignment.Center))
                }
                state.panels.isEmpty() -> picker()
                else -> {
                    PanelGrid(
                        panels = state.panels,
                        focusedPanelId = state.focusedPanelId,
                        maximizedPanelId = state.maximizedPanelId,
                        isEditing = state.isEditing,
                        onFocusPanel = { viewModel.setFocusedPanel(it) },
                        onToggleMaximize = { viewModel.toggleMaximize(it) },
                        onSwapSession = { viewModel.openSessionPicker(it) },
                        onRemovePanel = { viewModel.removePanel(it) },
                        panelContent = { panel ->
                            PanelContentRouter(
                                panel = panel,
                                isFocused = state.focusedPanelId == panel.id,
                                viewModel = viewModel,
                            )
                        },
                        modifier = Modifier.fillMaxSize(),
                    )
                }
            }
        }
    }
}

@Composable
private fun PanelContentRouter(
    panel: PanelState,
    isFocused: Boolean,
    viewModel: SplitScreenViewModel,
) {
    if (panel.panelType != PanelType.BROWSER && panel.sessionName.isEmpty()) {
        UnassignedPanel(onAssign = { viewModel.openSessionPicker(panel.id) })
        return
    }

    when (panel.panelType) {
        PanelType.BROWSER -> BrowserScreen(onBack = {}, embedded = true)
        PanelType.TERMINAL -> {
            TerminalPanelContent(
                panelId = panel.id,
                sessionName = panel.sessionName,
                windowIndex = panel.windowIndex,
                resolveSessionWindow = panel.windowIndex <= 0,
                isFocused = isFocused,
                onRequestFocus = { viewModel.setFocusedPanel(panel.id) },
            )
        }
        PanelType.CHAT -> {
            ChatPanelContent(
                panelId = panel.id,
                sessionName = panel.sessionName,
                windowIndex = panel.windowIndex,
                isAcp = panel.isAcp,
                isFocused = isFocused,
                onRequestFocus = { viewModel.setFocusedPanel(panel.id) },
            )
        }
    }
}

@Composable
private fun UnassignedPanel(onAssign: () -> Unit) {
    Box(
        modifier = Modifier.fillMaxSize(),
        contentAlignment = Alignment.Center,
    ) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Icon(
                Icons.Default.AddCircleOutline,
                contentDescription = null,
                modifier = Modifier.size(32.dp),
                tint = MaterialTheme.colorScheme.outline,
            )
            Spacer(Modifier.height(8.dp))
            TextButton(onClick = onAssign) {
                Text("Assign Session")
            }
        }
    }
}
