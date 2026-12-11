package com.agentshell.feature.chat

import com.agentshell.core.widgets.ConnectionModeBar

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.filled.ArrowDownward
import androidx.compose.material.icons.filled.AttachFile
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.ScaffoldDefaults
import androidx.compose.material3.SmallFloatingActionButton
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filter
import android.Manifest
import android.content.pm.PackageManager
import android.provider.OpenableColumns
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.InsertDriveFile
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.filled.Stop
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.core.content.ContextCompat
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.agentshell.data.model.AiUsage
import com.agentshell.data.model.ChatSplitPreferences
import com.agentshell.data.model.ConnectionStatus
import com.agentshell.feature.splitscreen.TerminalPanelContent
import com.agentshell.feature.common.SwipeableSessionContainer
import java.time.Instant
import java.time.temporal.ChronoUnit

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ChatScreen(
    sessionName: String,
    windowIndex: Int = 0,
    isAcp: Boolean = false,
    cwd: String = "",
    onNavigateBack: () -> Unit = {},
    onSwitchToTerminal: ((sessionName: String) -> Unit)? = null,
    onNavigateToFileBrowser: ((String) -> Unit)? = null,
    onOpenServerPath: (String) -> Unit = {},
    onSwipeToChatSession: ((sessionName: String, windowIndex: Int, isAcp: Boolean) -> Unit)? = null,
    isSwipeNavigation: Boolean = false,
    viewModel: ChatViewModel = hiltViewModel(),
    layoutViewModel: ChatLayoutViewModel = hiltViewModel(),
    onOpenDeployment: (() -> Unit)? = null,
    embedded: Boolean = false,
) {
    val uiState by viewModel.uiState.collectAsStateWithLifecycle()
    val claudeUsage by viewModel.claudeUsage.collectAsStateWithLifecycle()
    val codexUsage by viewModel.codexUsage.collectAsStateWithLifecycle()
    val chatKey = if (isAcp) "acp:$sessionName" else "tmux:$sessionName\u0000$windowIndex"
    // Preserve the current conversation scope while its reconnect is checking.
    var lastConversationKey by rememberSaveable(chatKey) { mutableStateOf<String?>(null) }
    val conversationKey = uiState.bindingState?.binding?.conversationKey
    SideEffect { if (conversationKey != null) lastConversationKey = conversationKey }
    val scrollKey = "$chatKey|${conversationKey ?: lastConversationKey.orEmpty()}"
    val speechConversation = "${uiState.fileBaseUrl}|$chatKey|${conversationKey ?: uiState.historyConversationKey.orEmpty()}"
    val listState = key(scrollKey) { rememberLazyListState() }
    val savedLayout by layoutViewModel.layout.collectAsStateWithLifecycle()
    val connectionStatus by layoutViewModel.connectionStatus.collectAsStateWithLifecycle()
    val splitLayout = savedLayout ?: ChatSplitPreferences()
    val splitEnabled = !embedded && !isAcp && splitLayout.enabled
    var showDetails by rememberSaveable(chatKey) { mutableStateOf(false) }
    var showSplitOptions by rememberSaveable(chatKey) { mutableStateOf(false) }
    var terminalFocused by remember(chatKey) { mutableStateOf(false) }
    var showClearConfirm by remember { mutableStateOf(false) }
    var showVoiceButton by remember { mutableStateOf(false) }
    val snackbarHostState = remember { SnackbarHostState() }
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current

    LaunchedEffect(chatKey) {
        layoutViewModel.bind(sessionName, windowIndex, isAcp)
    }
    LaunchedEffect(layoutViewModel) {
        layoutViewModel.saveErrors.collect { snackbarHostState.showSnackbar(it) }
    }

    // Swipe navigation state
    val recentChatSessions by viewModel.recentChatSessions.collectAsStateWithLifecycle()
    var hasSkippedInitialResume by remember(chatKey) { mutableStateOf(false) }
    var screenActive by remember(chatKey) { mutableStateOf(lifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) }
    val chatScroll = rememberChatScrollState(
        scrollKey, listState, uiState.messages, uiState.isStreaming,
        ready = !uiState.isLoading && uiState.readTrackingReady && !uiState.isLocatingUnread,
        active = screenActive,
        firstUnreadId = uiState.firstUnreadMessageId,
    )

    LaunchedEffect(chatKey) {
        if (!isSwipeNavigation) {
            viewModel.pushRecentChatSession(chatKey)
        }
    }

    // Load voice button preference
    LaunchedEffect(Unit) {
        showVoiceButton = viewModel.isVoiceButtonVisible()
    }

    // Show snackbar on chat cleared
    LaunchedEffect(Unit) {
        viewModel.chatCleared.collect { success ->
            snackbarHostState.showSnackbar(
                if (success) "Chat history cleared" else "Failed to clear chat"
            )
        }
    }

    // Show transcription error with retry option
    LaunchedEffect(uiState.transcriptionError, uiState.failedTranscriptionJobId) {
        val error = uiState.transcriptionError ?: return@LaunchedEffect
        val jobId = uiState.failedTranscriptionJobId ?: return@LaunchedEffect
        val result = snackbarHostState.showSnackbar(
            message = "Voice transcription failed: $error",
            actionLabel = "Retry",
        )
        if (result == SnackbarResult.ActionPerformed) {
            viewModel.retryTranscription(jobId)
        } else {
            viewModel.dismissTranscriptionError()
        }
    }

    // Mic permission launcher
    val micPermissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) viewModel.startVoiceRecording()
    }

    // File picker launcher
    val filePickerLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        val cr = context.contentResolver
        val mimeType = cr.getType(uri) ?: "application/octet-stream"
        var filename = "file"
        var size = 0L
        cr.query(uri, null, null, null, null)?.use { cursor ->
            if (cursor.moveToFirst()) {
                val nameIdx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                val sizeIdx = cursor.getColumnIndex(OpenableColumns.SIZE)
                if (nameIdx >= 0) filename = cursor.getString(nameIdx) ?: "file"
                if (sizeIdx >= 0) size = cursor.getLong(sizeIdx)
            }
        }
        viewModel.attachFile(uri.toString(), filename, mimeType, size)
    }

    // Auto-insert transcribed voice text into draft
    LaunchedEffect(uiState.transcribedText) {
        viewModel.consumeTranscribedText()
    }

    // Initialise the chat watch on first composition
    LaunchedEffect(sessionName, windowIndex, isAcp) {
        if (isAcp) {
            viewModel.startAcpChat(sessionName, cwd)
        } else {
            viewModel.watchChatLog(sessionName, windowIndex)
        }
    }

    DisposableEffect(viewModel, lifecycleOwner, chatKey) {
        // Navigation and split transitions can briefly compose two screens backed by the same model.
        val owner = Any()
        viewModel.setScreenActive(lifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED), owner)
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                screenActive = true
                viewModel.setScreenActive(true, owner)
                if (!hasSkippedInitialResume) {
                    hasSkippedInitialResume = true
                } else {
                    viewModel.refreshActiveChat("screen-resume")
                }
            } else if (event == Lifecycle.Event.ON_PAUSE) {
                screenActive = false
                viewModel.setScreenActive(false, owner)
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            viewModel.setScreenActive(false, owner)
            lifecycleOwner.lifecycle.removeObserver(observer)
        }
    }

    // A reply is read only when its row has actually entered the foreground viewport.
    LaunchedEffect(listState, lifecycleOwner, chatKey, screenActive, chatScroll.initialized, uiState.readTrackingReady) {
        if (!screenActive || !chatScroll.initialized || !uiState.readTrackingReady) return@LaunchedEffect
        snapshotFlow {
            val layout = listState.layoutInfo
            val lastVisibleMessage = lastVisibleChatMessageKey(layout.visibleItemsInfo.map { it.key })
            val viewingLatest = chatScroll.followingLatest && chatScroll.atEnd &&
                lastVisibleMessage != null && lastVisibleMessage == uiState.messages.lastOrNull()?.id
            lastVisibleMessage to viewingLatest
        }.distinctUntilChanged().collect { (messageId, viewingLatest) ->
            viewModel.setFollowingLive(viewingLatest)
            messageId?.let(viewModel::markReadThrough)
        }
    }

    // Load more when near the top
    LaunchedEffect(listState) {
        snapshotFlow { listState.firstVisibleItemIndex }
            .filter { it < 3 }
            .collect {
                if (uiState.hasMoreMessages && !uiState.isLoadingMore && !uiState.isLoading) {
                    viewModel.loadMore()
                }
            }
    }

    Scaffold(
        topBar = {
          Column {
            ChatCompactHeader(
                title = if (isAcp) "AI Chat" else sessionName,
                windowIndex = windowIndex,
                activity = uiState.agentActivity,
                connected = connectionStatus == ConnectionStatus.CONNECTED,
                detailsExpanded = showDetails,
                onToggleDetails = { showDetails = !showDetails },
                onNavigateBack = onNavigateBack,
                onClearChat = { showClearConfirm = true },
                splitEnabled = splitEnabled,
                embedded = embedded,
                onOpenDeployment = onOpenDeployment,
                splitAvailable = !embedded && !isAcp && savedLayout != null,
                onToggleSplit = {
                    terminalFocused = false
                    layoutViewModel.toggleSplit()
                },
                onConfigureSplit = { showSplitOptions = true },
                onOpenTerminal = if (!isAcp && onSwitchToTerminal != null) {
                    { onSwitchToTerminal(sessionName) }
                } else null,
                onBrowseFiles = if (!isAcp && onNavigateToFileBrowser != null) {
                    { viewModel.navigateToFileBrowser { path -> onNavigateToFileBrowser(path) } }
                } else null,
            )
            val questionSocket = viewModel.webSocketService
            val questionGeneration by questionSocket.connectionGeneration.collectAsStateWithLifecycle()
            AgentQuestions(chatKey, if (isAcp) sessionName.removePrefix("acp_").takeIf { it.startsWith("codex:") }
                else uiState.bindingState?.questionScope, connectionStatus == ConnectionStatus.CONNECTED,
                questionGeneration, questionSocket.currentWebSocketUrl, questionSocket.messages, questionSocket::sendIfConnected,
                uiState.agentActivity.detail == "Question open in terminal",
                onSwitchToTerminal?.let { open -> { open(sessionName) } })
          }
        },
        snackbarHost = { SnackbarHost(snackbarHostState) },
        contentWindowInsets = if (embedded) WindowInsets(0, 0, 0, 0) else ScaffoldDefaults.contentWindowInsets,
        modifier = if (embedded) Modifier else Modifier.navigationBarsPadding().imePadding(),
    ) { innerPadding ->
        SwipeableSessionContainer(
            recentSessions = if (splitEnabled || embedded) emptyList() else recentChatSessions,
            currentSessionKey = chatKey,
            sessionLabel = { key ->
                if (key.startsWith("acp:")) key.removePrefix("acp:")
                else key.removePrefix("tmux:").substringBefore("\u0000")
            },
            onSwipeToSession = { key ->
                if (!viewModel.canSwipeToSession(key)) return@SwipeableSessionContainer
                if (key.startsWith("acp:")) {
                    onSwipeToChatSession?.invoke(key.removePrefix("acp:"), 0, true)
                } else {
                    val parts = key.removePrefix("tmux:").split("\u0000")
                    onSwipeToChatSession?.invoke(parts[0], parts.getOrNull(1)?.toIntOrNull() ?: 0, false)
                }
            },
        ) {
            ChatSplitPane(
                preferences = splitLayout.copy(enabled = splitEnabled),
                onResize = layoutViewModel::resize,
                onSwap = layoutViewModel::swapPanes,
                onConfigure = { showSplitOptions = true },
                onChatInteraction = { terminalFocused = false },
                modifier = Modifier.fillMaxSize().padding(innerPadding),
                companionPaneName = "terminal",
                companionPane = {
                    TerminalPanelContent(
                        panelId = "inline:$chatKey",
                        sessionName = sessionName,
                        windowIndex = windowIndex,
                        isFocused = terminalFocused,
                        onRequestFocus = { terminalFocused = true },
                        autoFocus = false,
                    )
                },
                chat = {
                    Box(modifier = Modifier.fillMaxSize()) {
                        Column(modifier = Modifier.fillMaxSize()) {
                            AnimatedVisibility(visible = showDetails) {
                                Column {
                                    ConnectionModeBar()
                                    AgentActivityBar(uiState.agentActivity, connected = connectionStatus == ConnectionStatus.CONNECTED)
                                    // Provider usage banner for tmux-backed AI chats
                                    if (uiState.detectedTool == "claude" || uiState.detectedTool == "codex") {
                                        val usage = when (uiState.detectedTool) {
                                            "codex" -> codexUsage?.takeIf { it.error == null }
                                            else -> claudeUsage?.takeIf { it.error == null }
                                        }
                                        val hasUsage = usage?.primary != null || usage?.secondary != null
                                        val hasCtxUsage = uiState.contextWindowUsage != null
                                        if (hasUsage || hasCtxUsage) {
                                            ChatUsageBanner(
                                                usage = usage,
                                                contextWindowUsage = uiState.contextWindowUsage,
                                                modelName = uiState.modelName,
                                            )
                                        }
                                    }

                                }
                            }

                            // Loading indicator at top for load-more
                            if (uiState.isLoadingMore) {
                                Box(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(8.dp),
                                    contentAlignment = Alignment.Center,
                                ) {
                                    CircularProgressIndicator(
                                        modifier = Modifier.size(24.dp),
                                        strokeWidth = 2.dp,
                                    )
                                }
                            }

                            // Message list
                            if (uiState.isLoading) {
                                Box(modifier = Modifier.weight(1f), contentAlignment = Alignment.Center) {
                                    CircularProgressIndicator()
                                }
                            } else {
                                val messageRows = ChatMessageRows(uiState.messages, uiState.firstUnreadMessageId)
                                LazyColumn(
                                    state = listState,
                                    modifier = Modifier.weight(1f),
                                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
                                    verticalArrangement = Arrangement.spacedBy(4.dp),
                                ) {
                                    items(
                                        count = messageRows.count,
                                        key = messageRows::key,
                                    ) { index ->
                                        // Keep the divider outside the message's scroll anchor:
                                        // removing it on resume must not shift a tall reply's text.
                                        if (messageRows.isUnread(index)) {
                                            UnreadDivider()
                                        } else {
                                            val message = messageRows.message(index)
                                            MessageBubble(
                                                message = message,
                                                conversation = speechConversation,
                                                showThinking = uiState.showThinking,
                                                showToolCalls = uiState.showToolCalls,
                                                fileBaseUrl = uiState.fileBaseUrl,
                                                audioPlayerManager = viewModel.audioPlayerManager,
                                                serverPathBase = uiState.sessionCwd.ifBlank { null },
                                                onOpenServerPath = onOpenServerPath,
                                                onWidgetAction = viewModel::sendWidgetAction,
                                            )
                                        }
                                    }

                                    if (uiState.isStreaming) {
                                        item(key = ChatListAnchor.Streaming) {
                                            StreamingIndicator()
                                        }
                                    }
                                    item(key = ChatListAnchor.End) {
                                        Spacer(Modifier.height(1.dp))
                                    }
                                }
                            }

                            // Error banner
                            if (uiState.error != null) {
                                Surface(
                                    modifier = Modifier.fillMaxWidth(),
                                    color = MaterialTheme.colorScheme.errorContainer,
                                ) {
                                    Text(
                                        text = uiState.error ?: "",
                                        modifier = Modifier.padding(12.dp),
                                        color = MaterialTheme.colorScheme.onErrorContainer,
                                        style = MaterialTheme.typography.bodySmall,
                                    )
                                }
                            }

                            // Bottom input bar
                            ConversationLinkBar(uiState.bindingState,
                                onRetry = { viewModel.refreshActiveChat("conversation link retry") })
                            uiState.submissionNotice?.let { notice ->
                                Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                                    Text(notice, Modifier.weight(1f), style = MaterialTheme.typography.bodySmall)
                                    TextButton(onClick = { viewModel.refreshActiveChat("check delivery") }) { Text("Check") }
                                }
                            }
                            ChatInputBar(
                                value = uiState.draftMessage,
                                onValueChange = viewModel::updateDraft,
                                onSend = { viewModel.sendMessage(uiState.draftMessage) },
                                isStreaming = uiState.isStreaming,
                                showVoiceButton = showVoiceButton || splitEnabled || embedded,
                                onCancelRecording = viewModel::cancelVoiceRecording,
                                isRecording = uiState.isRecording,
                                isTranscribing = uiState.isTranscribing,
                                recordingDuration = uiState.recordingDuration,
                                onMicPressed = {
                                    if (uiState.isRecording) {
                                        viewModel.stopVoiceRecording()
                                    } else {
                                        if (ContextCompat.checkSelfPermission(
                                                context, Manifest.permission.RECORD_AUDIO,
                                            ) == PackageManager.PERMISSION_GRANTED
                                        ) {
                                            viewModel.startVoiceRecording()
                                        } else {
                                            micPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
                                        }
                                    }
                                },
                                attachedFile = uiState.attachedFile,
                                isUploading = uiState.isUploading,
                                isSending = uiState.isSending,
                                canSend = uiState.isAcp || uiState.bindingState?.canSend != false,
                                onAttachClick = { filePickerLauncher.launch(arrayOf("*/*")) },
                                onRemoveAttachment = viewModel::removeAttachedFile,
                            )
                        }

                        // Scroll to bottom FAB
                        AnimatedVisibility(
                            visible = chatScroll.initialized && !chatScroll.atEnd && uiState.messages.isNotEmpty(),
                            modifier = Modifier
                                .align(Alignment.BottomEnd)
                                .padding(end = 16.dp, bottom = 80.dp),
                            enter = fadeIn() + slideInVertically { it },
                            exit = fadeOut() + slideOutVertically { it },
                        ) {
                            SmallFloatingActionButton(
                                onClick = chatScroll::jumpToLatest,
                                containerColor = MaterialTheme.colorScheme.primaryContainer,
                            ) {
                                Icon(Icons.Default.ArrowDownward, contentDescription = "Scroll to bottom")
                            }
                        }

                        // Permission card overlay
                        val permission = uiState.pendingPermission
                        if (permission != null) {
                            Box(
                                modifier = Modifier
                                    .fillMaxSize()
                                    .background(Color.Black.copy(alpha = 0.4f)),
                                contentAlignment = Alignment.BottomCenter,
                            ) {
                                AcpPermissionCard(
                                    permission = permission,
                                    onRespond = { requestId, optionId ->
                                        viewModel.respondPermission(requestId, optionId)
                                    },
                                    modifier = Modifier.padding(16.dp),
                                )
                            }
                        }

                    }
                },
            )
        } // SwipeableSessionContainer
    }

    if (showSplitOptions && splitEnabled) {
        ChatSplitLayoutDialog(
            preferences = splitLayout,
            onOrientation = layoutViewModel::setOrientation,
            onSwap = layoutViewModel::swapPanes,
            onReset = layoutViewModel::resetSizes,
            onDismiss = { showSplitOptions = false },
        )
    }

    if (showClearConfirm) {
        AlertDialog(
            onDismissRequest = { showClearConfirm = false },
            title = { Text("Clear Chat") },
            text = { Text("Are you sure you want to clear the chat history? This cannot be undone.") },
            confirmButton = {
                TextButton(onClick = {
                    showClearConfirm = false
                    viewModel.clearChat()
                }) {
                    Text("Clear", color = MaterialTheme.colorScheme.error)
                }
            },
            dismissButton = {
                TextButton(onClick = { showClearConfirm = false }) { Text("Cancel") }
            },
        )
    }
}

// ---------------------------------------------------------------------------
// Chat input bar
// ---------------------------------------------------------------------------

@Composable
private fun ChatInputBar(
    value: String,
    onValueChange: (String) -> Unit,
    onSend: () -> Unit,
    isStreaming: Boolean,
    showVoiceButton: Boolean = false,
    onCancelRecording: () -> Unit = {},
    isRecording: Boolean = false,
    isTranscribing: Boolean = false,
    recordingDuration: Int = 0,
    onMicPressed: () -> Unit = {},
    attachedFile: AttachedFile? = null,
    isUploading: Boolean = false,
    isSending: Boolean = false,
    canSend: Boolean = true,
    onAttachClick: () -> Unit = {},
    onRemoveAttachment: () -> Unit = {},
    modifier: Modifier = Modifier,
) {
    Surface(
        modifier = modifier.fillMaxWidth(),
        tonalElevation = 3.dp,
        shadowElevation = 4.dp,
    ) {
        Column(modifier = Modifier.fillMaxWidth()) {
            // File preview strip
            AnimatedVisibility(visible = attachedFile != null) {
                attachedFile?.let { file ->
                    Surface(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 8.dp, vertical = 4.dp),
                        shape = RoundedCornerShape(12.dp),
                        color = MaterialTheme.colorScheme.surfaceVariant,
                    ) {
                        Row(
                            modifier = Modifier.padding(8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Icon(
                                Icons.Default.InsertDriveFile,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.size(20.dp),
                            )
                            Spacer(Modifier.width(8.dp))
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = file.filename,
                                    style = MaterialTheme.typography.bodySmall,
                                    fontWeight = FontWeight.Medium,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                Text(
                                    text = formatFileSize(file.sizeBytes),
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                            IconButton(
                                onClick = onRemoveAttachment,
                                enabled = !isUploading,
                                modifier = Modifier.size(24.dp),
                            ) {
                                Icon(
                                    Icons.Default.Close,
                                    contentDescription = "Remove attachment",
                                    modifier = Modifier.size(16.dp),
                                )
                            }
                        }
                    }
                }
            }

            // Recording indicator strip
            AnimatedVisibility(visible = isRecording || isTranscribing) {
                Surface(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 8.dp, vertical = 4.dp),
                    shape = RoundedCornerShape(12.dp),
                    color = if (isRecording) Color(0x20EF4444) else Color(0x206366F1),
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        if (isTranscribing) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(14.dp),
                                strokeWidth = 2.dp,
                                color = Color(0xFF6366F1),
                            )
                            Text(
                                text = "Transcribing…",
                                style = MaterialTheme.typography.labelSmall,
                                color = Color(0xFF6366F1),
                            )
                        } else {
                            Box(
                                modifier = Modifier
                                    .size(8.dp)
                                    .background(Color(0xFFEF4444), CircleShape),
                            )
                            Text(
                                text = "Recording %d:%02d".format(
                                    recordingDuration / 60, recordingDuration % 60,
                                ),
                                style = MaterialTheme.typography.labelSmall,
                                color = Color(0xFFEF4444),
                                modifier = Modifier.weight(1f),
                            )
                            IconButton(
                                onClick = onCancelRecording,
                                modifier = Modifier.size(24.dp),
                            ) {
                                Icon(
                                    Icons.Default.Close,
                                    contentDescription = "Cancel recording",
                                    tint = Color(0xFFEF4444),
                                    modifier = Modifier.size(16.dp),
                                )
                            }
                        }
                    }
                }
            }

            ChatComposerLayout(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 6.dp),
                field = {
                    OutlinedTextField(
                        value = value,
                        onValueChange = onValueChange,
                        enabled = !isUploading,
                        placeholder = { Text("Message…") },
                        maxLines = 6,
                        keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Sentences),
                        shape = RoundedCornerShape(24.dp),
                    )
                },
                attach = {
                    IconButton(onClick = onAttachClick, enabled = !isUploading) {
                        Icon(
                            Icons.Default.AttachFile,
                            contentDescription = "Attach file",
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                },
                voice = if (showVoiceButton) {
                    {
                        IconButton(onClick = onMicPressed, enabled = !isTranscribing && !isUploading) {
                            when {
                                isTranscribing -> CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
                                isRecording -> Icon(Icons.Default.Stop, contentDescription = "Stop recording", tint = Color(0xFFEF4444))
                                else -> Icon(Icons.Default.Mic, contentDescription = "Voice input", tint = Color(0xFF6366F1))
                            }
                        }
                    }
                } else null,
                send = {
                    IconButton(
                        onClick = onSend,
                        enabled = canSend && (value.isNotBlank() || attachedFile != null) && !isStreaming && !isUploading && !isSending,
                    ) {
                        if (isStreaming || isUploading || isSending) {
                            CircularProgressIndicator(Modifier.size(24.dp), strokeWidth = 2.dp)
                        } else {
                            Icon(
                                Icons.AutoMirrored.Filled.Send,
                                contentDescription = "Send",
                                tint = if (value.isNotBlank() || attachedFile != null) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                },
            )
        }
    }
}

private fun formatFileSize(bytes: Long): String = when {
    bytes < 1024 -> "$bytes B"
    bytes < 1024 * 1024 -> "%.1f KB".format(bytes / 1024.0)
    bytes < 1024 * 1024 * 1024 -> "%.1f MB".format(bytes / (1024.0 * 1024.0))
    else -> "%.1f GB".format(bytes / (1024.0 * 1024.0 * 1024.0))
}

// ---------------------------------------------------------------------------
// Streaming dots indicator
// ---------------------------------------------------------------------------

@Composable
private fun StreamingIndicator(modifier: Modifier = Modifier) {
    Row(
        modifier = modifier.padding(start = 16.dp, top = 4.dp, bottom = 4.dp),
        horizontalArrangement = Arrangement.spacedBy(4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        repeat(3) { index ->
            val alpha by animateFloatAsState(
                targetValue = 1f,
                animationSpec = tween(
                    durationMillis = 500,
                    delayMillis = index * 150,
                ),
                label = "dotAlpha$index",
            )
            Box(
                modifier = Modifier
                    .size(6.dp)
                    .alpha(alpha)
                    .background(
                        MaterialTheme.colorScheme.onSurfaceVariant,
                        CircleShape,
                    ),
            )
        }
    }
}

// ── Claude Usage Banner (chat-specific, compact) ─────────────────────────────

private fun chatUsageColor(pct: Double): Color = when {
    pct >= 80 -> Color(0xFFEF4444)
    pct >= 50 -> Color(0xFFF59E0B)
    else -> Color(0xFF10B981)
}

private fun chatResetCountdown(resetsAt: String): String {
    return try {
        val reset = Instant.parse(resetsAt)
        val mins = ChronoUnit.MINUTES.between(Instant.now(), reset)
        if (mins <= 0) "now"
        else if (mins < 60) "${mins}m"
        else "${mins / 60}h ${mins % 60}m"
    } catch (_: Exception) { "" }
}

@Composable
private fun ChatUsageBanner(usage: AiUsage?, contextWindowUsage: Double? = null, modelName: String? = null) {
    val primary = usage?.primary
    val secondary = usage?.secondary
    val progressValue = primary?.utilization ?: contextWindowUsage
    val progressColor = progressValue?.let(::chatUsageColor)
    val metaParts = buildList {
        usage?.provider?.takeIf { it.isNotBlank() }?.let {
            add(it.replaceFirstChar { ch -> ch.titlecase() })
        }
        usage?.planType
            ?.takeIf { it.isNotBlank() && !it.equals("unknown", ignoreCase = true) }
            ?.let { add(it.replace('_', ' ')) }
        usage?.limitName?.takeIf { it.isNotBlank() && !it.equals("codex", ignoreCase = true) }?.let { add(it) }
        modelName?.takeIf { it.isNotBlank() }?.let { add(it) }
    }

    if (metaParts.isNotEmpty()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .background(MaterialTheme.colorScheme.surfaceContainerLow)
                .padding(horizontal = 12.dp, vertical = 2.dp),
        ) {
            Text(
                text = metaParts.joinToString(" · "),
                fontSize = 10.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .background(MaterialTheme.colorScheme.surfaceContainerLow)
            .padding(horizontal = 12.dp, vertical = 4.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            primary?.let {
                Text(
                    text = "${it.label} ${it.utilization.toInt()}%",
                    fontSize = 11.sp,
                    fontWeight = FontWeight.Medium,
                    color = chatUsageColor(it.utilization),
                )
            }
            secondary?.let {
                Text(
                    text = "${it.label} ${it.utilization.toInt()}%",
                    fontSize = 11.sp,
                    fontWeight = FontWeight.Medium,
                    color = chatUsageColor(it.utilization),
                )
            }
            contextWindowUsage?.let { pct ->
                Text(
                    text = "ctx ${pct.toInt()}%",
                    fontSize = 11.sp,
                    fontWeight = FontWeight.Medium,
                    color = chatUsageColor(pct),
                )
            }
        }
        primary?.resetsAt?.let { resetsAt ->
            val countdown = chatResetCountdown(resetsAt)
            if (countdown.isNotEmpty()) {
                Text(
                    text = "resets $countdown",
                    fontSize = 10.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
    if (progressValue != null && progressColor != null) {
        LinearProgressIndicator(
            progress = { (progressValue / 100.0).toFloat().coerceIn(0f, 1f) },
            modifier = Modifier.fillMaxWidth().height(2.dp),
            color = progressColor,
            trackColor = MaterialTheme.colorScheme.surfaceContainerHigh,
        )
    }
}
