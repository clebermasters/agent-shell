package com.agentshell.feature.splitscreen

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.interaction.collectIsDraggedAsState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import com.agentshell.data.model.ChatBlock
import com.agentshell.data.model.ChatBlockType
import com.agentshell.data.model.ChatMessage
import com.agentshell.data.model.ChatMessageType
import com.agentshell.data.model.ChatMessageParser
import com.agentshell.data.model.ChatTarget
import com.agentshell.data.model.AgentActivity
import com.agentshell.data.model.ConnectionStatus
import com.agentshell.feature.chat.ChatComposerLayout
import com.agentshell.feature.chat.ChatListAnchor
import com.agentshell.feature.chat.ChatSubmission
import com.agentshell.feature.chat.ChatDraftWriter
import com.agentshell.feature.chat.AgentQuestions
import com.agentshell.feature.chat.AgentActivityBar
import com.agentshell.feature.chat.preferRemoteChatHistory
import com.agentshell.feature.chat.remoteChatHistoryOffset
import com.agentshell.feature.chat.advanceRemoteChatHistoryOffset
import com.agentshell.data.model.ChatCursor
import com.agentshell.data.remote.SessionSocket
import com.agentshell.feature.chat.MarkdownText
import com.agentshell.feature.chat.ReplyActions
import com.agentshell.feature.chat.ConversationLinkBar
import com.agentshell.data.model.ChatBindingState
import com.agentshell.data.model.acceptsConversationPacket
import com.agentshell.data.model.matchesConversationTarget
import com.agentshell.feature.chat.UnreadDivider
import com.agentshell.feature.chat.UiWidgetBlock
import kotlinx.coroutines.flow.sample
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.UUID

/**
 * Lightweight chat panel for the split-screen feature.
 * Displays messages with text content and a compact input bar.
 * Uses a dedicated WebSocket so multiple panels can stay live concurrently.
 */
@OptIn(kotlinx.coroutines.FlowPreview::class)
@Composable
fun ChatPanelContent(
    panelId: String,
    sessionName: String,
    windowIndex: Int,
    isAcp: Boolean,
    isFocused: Boolean,
    onRequestFocus: () -> Unit = {},
) {
    val services = rememberSplitScreenServices()
    val activityRepository = services.chatActivityRepository()
    val offlineCache = services.offlineCacheRepository()
    val submissions = services.chatSubmissionStore()
    val submissionRecords by submissions.records.collectAsStateWithLifecycle(initialValue = emptyList())
    val selectedHost by remember(services) { services.hostRepository().getSelectedHost() }.collectAsStateWithLifecycle(initialValue = null)
    val target = remember(selectedHost?.id, sessionName, windowIndex, isAcp) {
        selectedHost?.let { ChatTarget.create(it.id, sessionName, windowIndex, isAcp) }
    }
    val readStates by activityRepository.states.collectAsStateWithLifecycle()
    val agentActivities by activityRepository.agentActivities.collectAsStateWithLifecycle()
    val readOwner = "split-chat:$panelId"
    val lifecycleOwner = LocalLifecycleOwner.current
    var screenActive by remember { mutableStateOf(lifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) }
    var readReady by remember(target?.key) { mutableStateOf(false) }
    var historyReady by remember(target?.key) { mutableStateOf(false) }
    var initialScrollComplete by remember(target?.key) { mutableStateOf(false) }
    var firstUnreadId by remember(target?.key) { mutableStateOf<String?>(null) }
    var visitUnreadCursor by remember(target?.key) { mutableStateOf<ChatCursor?>(null) }
    var followLive by remember(target?.key) { mutableStateOf(true) }
    val mainConnection by services.webSocketService().connectionStatus.collectAsStateWithLifecycle()
    val webSocketUrl = services.webSocketService().currentWebSocketUrl?.takeIf {
        mainConnection == ConnectionStatus.CONNECTED && it.substringBefore('?') == selectedHost?.let { host -> "${host.wsUrl}/ws" }
    }
    val panelSocket = remember(panelId, target?.hostId) { SessionSocket(services.okHttpClient()) }
    val isSocketConnected by panelSocket.isConnected.collectAsStateWithLifecycle()
    val socketGeneration by panelSocket.connectionGeneration.collectAsStateWithLifecycle()

    val messages = remember(target?.key) { mutableStateListOf<ChatMessage>() }
    val history = remember(target?.key) { PanelChatHistoryState() }
    val draftState = remember(target?.key) { PanelChatDraftState() }
    val draftWriter = remember(panelId, target?.key, submissions) { ChatDraftWriter({ key, text -> submissions.saveDraft(key, text) },
        onError = { android.util.Log.w("ChatDraft", "draft_save_failed") }) }
    var bindingState by remember(target?.key) { mutableStateOf<ChatBindingState?>(if (isAcp) null else ChatBindingState("checking", "", "", null, emptyList(), "Linking this terminal…")) }
    var startingSend by remember(target?.key) { mutableStateOf(false) }
    var sendReceiptsAvailable by remember(target?.key) { mutableStateOf(false) }
    var receiptCheckVersion by remember(target?.key) { mutableIntStateOf(0) }
    val serverUrl = selectedHost?.let { "${it.wsUrl}/ws" }
    val activeSubmission = panelSubmission(submissionRecords, serverUrl, sessionName, windowIndex, isAcp, bindingState?.binding?.id)
    val pendingSend = activeSubmission?.takeIf { it.waiting }
    val awaitingSend = startingSend || pendingSend != null
    var submissionError by remember(target?.key) { mutableStateOf<String?>(null) }
    val settledSubmissions = remember(target?.key) { linkedSetOf<String>() }
    val conversationDrafts = remember { mutableMapOf<String, String>() }
    val listState = rememberLazyListState()
    val isDragging by listState.interactionSource.collectIsDraggedAsState()
    val coroutineScope = rememberCoroutineScope()
    val focusRequester = remember { FocusRequester() }
    val showOlderHistory = history.hasOlderCachedMessages || (isSocketConnected && history.remoteHasMore)

    fun fallbackDraftKey() = "split_chat_draft_${serverUrl.orEmpty()}:${sessionName}_$windowIndex"
    fun draftKey(): String = (bindingState?.binding?.conversationKey ?: history.cachedConversationKey.takeIf { !isAcp })?.let { "chat_draft_native_${serverUrl.orEmpty()}:$it" }
        ?: fallbackDraftKey()

    fun editDraft(text: String) {
        val key = draftKey()
        val ticket = activeSubmission
        draftState.text = text
        draftState.revision++
        draftState.activeKey = key
        draftWriter.save(key, text)
        draftWriter.afterWrites { ticket?.let { submissions.draftEdited(it.id, text, null) } }
    }

    fun refreshWatch() = panelSocket.send(mapOf("type" to if (isAcp) "watch-acp-chat-log" else "watch-chat-log",
        "sessionName" to sessionName, "sessionId" to sessionName, "windowIndex" to windowIndex))

    fun submitBound(text: String, widgetId: String? = null) {
        val binding = bindingState?.binding ?: return
        val url = webSocketUrl ?: return
        val server = serverUrl ?: return
        if (awaitingSend || draftState.restoring || !isSocketConnected || bindingState?.canSend != true) return
        val ticket = ChatSubmission(UUID.randomUUID().toString(), server, binding.conversationKey, binding.id,
            sessionName, windowIndex, text, draftKey(), widgetId = widgetId)
        startingSend = true
        submissionError = null
        coroutineScope.launch {
            try {
                if (!submissions.begin(ticket)) { submissionError = "A previous message is still being checked"; return@launch }
                panelSocket.checkConnection()
                if (!panelSocket.sendIfConnected(mapOf("type" to if (widgetId == null) "send-bound-chat-message" else "send-bound-ui-action",
                    "bindingId" to binding.id, "requestId" to ticket.id, "sessionName" to sessionName,
                    "windowIndex" to windowIndex, "message" to text.trim(), "widgetId" to widgetId), url)) {
                    submissions.record(server, mapOf("requestId" to ticket.id, "bindingId" to ticket.bindingId,
                        "status" to "complete", "success" to false, "error" to "Unable to send. Your draft is still here"))
                    return@launch
                }
                startingSend = false
                receiptCheckVersion += 1
                kotlinx.coroutines.delay(30_000)
                submissions.checking(ticket.id, sendReceiptsAvailable)
            } finally { startingSend = false }
        }
    }

    LaunchedEffect(target?.key, draftKey(), activeSubmission?.id) {
        val key = draftKey()
        val previousKey = draftState.activeKey
        val before = draftState.text
        val revision = draftState.revision
        val generation = ++draftState.restoreGeneration
        draftState.restoring = true
        try {
            val saved = restorePanelDraft(key, fallbackDraftKey(), previousKey, draftState.cachedNativeIdentity,
                submissionRecords, draftWriter, submissions)
            if (generation == draftState.restoreGeneration && revision == draftState.revision && draftKey() == key &&
                (previousKey != key || before.isBlank()) && draftState.text == before) {
                draftState.activeKey = key
                draftState.text = saved ?: recoverablePanelDraft(activeSubmission)
            }
        } finally { if (generation == draftState.restoreGeneration) draftState.restoring = false }
    }

    LaunchedEffect(activeSubmission, screenActive, history.cacheReady, bindingState?.binding?.id, draftState.restoring) {
        val ticket = activeSubmission ?: return@LaunchedEffect
        if (ticket.phase != "complete" || draftState.restoring || !screenActive || !history.cacheReady || bindingState?.binding?.id != ticket.bindingId || ticket.id in settledSubmissions) return@LaunchedEffect
        val revision = draftState.revision
        val savedSerial = draftWriter.snapshot(ticket.draftKey)?.serial
        draftWriter.flush()
        if (revision != draftState.revision || bindingState?.binding?.id != ticket.bindingId) return@LaunchedEffect
        if (ticket.success == true) {
            if (ticket.widgetId == null && ticket.matchesDraft(draftState.text, null)) { draftState.text = ""; draftState.revision++ }
            submissions.clearSavedDraft(ticket)
            if (ticket.widgetId == null && !ticket.draftEdited) draftWriter.forget(ticket.draftKey, savedSerial ?: 0L)
            submissionError = null
        } else submissionError = ticket.error ?: "Unable to send this draft"
        settledSubmissions.add(ticket.id)
        if (settledSubmissions.size > 64) settledSubmissions.remove(settledSubmissions.first())
        if (ticket.success == true && isSocketConnected) refreshWatch()
    }

    LaunchedEffect(target?.key, activeSubmission?.id, isSocketConnected, socketGeneration, screenActive, sendReceiptsAvailable, receiptCheckVersion) {
        if (!screenActive || !isSocketConnected || !sendReceiptsAvailable) return@LaunchedEffect
        val ticket = activeSubmission ?: return@LaunchedEffect
        val url = webSocketUrl ?: return@LaunchedEffect
        for (pause in listOf(500L, 1_500L, 3_000L, 5_000L, 10_000L, 15_000L, 20_000L, 30_000L, 30_000L)) {
            kotlinx.coroutines.delay(pause)
            if (submissions.records.first().none { it.id == ticket.id && it.unresolved }) break
            panelSocket.sendIfConnected(ticket.lookup, url)
        }
        submissions.unconfirmed(ticket.id)
    }

    fun loadOlderHistory() {
        val chat = target ?: return
        if (history.loadingOlder) return
        history.loadingOlder = true
        val expectedVersion = history.pagingVersion
        coroutineScope.launch {
            try {
                if (!preferRemoteChatHistory(isSocketConnected, history.cacheComplete, history.remoteHasMore, history.remoteGapIds.isNotEmpty())) {
                    val page = offlineCache.historyPage(chat, history.oldestCachedPosition, beforeMessageId = messages.firstOrNull()?.id)
                    if (expectedVersion != history.pagingVersion) return@launch
                    if (page != null && (history.cachedConversationKey == null || history.cachedConversationKey == page.conversation.conversationKey)) {
                        history.oldestCachedPosition = page.oldestPosition ?: history.oldestCachedPosition
                        history.hasOlderCachedMessages = page.hasMore
                        history.cacheComplete = page.conversation.complete
                        val ids = messages.mapTo(hashSetOf()) { it.id }
                        val older = page.messages.filter { it.id !in ids }
                        if (older.isNotEmpty()) {
                            messages.addAll(0, older)
                            if (history.cacheComplete && history.remoteGapIds.isEmpty()) history.remoteOffset = maxOf(history.remoteOffset, messages.size)
                            if (history.cacheComplete) history.remoteHasMore = false
                            history.loadingOlder = false
                            activityRepository.olderHistory(chat, older)
                            return@launch
                        }
                        if (history.cacheComplete) { history.remoteHasMore = false; history.remoteGapIds = emptySet() }
                    }
                }
                if (!isSocketConnected || !history.remoteHasMore) { history.loadingOlder = false; return@launch }
                panelSocket.send(mapOf(
                    "type" to if (bindingState?.binding?.id == null) "load-more-chat-history" else "load-more-bound-chat-history",
                    "sessionName" to if (isAcp) "acp_${sessionName.removePrefix("acp_")}" else sessionName,
                    "windowIndex" to windowIndex, "bindingId" to bindingState?.binding?.id,
                    "offset" to history.remoteOffset, "limit" to 100,
                ))
            } catch (error: Exception) {
                if (error is kotlinx.coroutines.CancellationException) throw error
                history.loadingOlder = false
                submissionError = "Could not load older saved history"
            }
        }
    }

    LaunchedEffect(target?.key) {
        val chat = target ?: return@LaunchedEffect
        visitUnreadCursor = activityRepository.register(chat).unread.firstOrNull()
        try {
            offlineCache.historyPage(chat)?.let { cached ->
                history.cachedConversationKey = cached.conversation.conversationKey.takeIf { it.isNotBlank() }
                draftState.cachedNativeIdentity = !isAcp && history.cachedConversationKey != null
                history.oldestCachedPosition = cached.oldestPosition
                history.hasOlderCachedMessages = cached.hasMore
                history.cacheComplete = cached.conversation.complete
                messages.addAll(cached.messages)
            }
        } finally {
            historyReady = true
            history.cacheReady = true
            readReady = true
        }
    }

    DisposableEffect(lifecycleOwner, target?.key) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) screenActive = true
            if (event == Lifecycle.Event.ON_PAUSE) {
                screenActive = false
                initialScrollComplete = false
                firstUnreadId = null
                visitUnreadCursor = null
                activityRepository.setChatOpen(readOwner, null, false)
                activityRepository.setViewing(readOwner, null, false)
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
            activityRepository.setChatOpen(readOwner, null, false)
            activityRepository.setViewing(readOwner, null, false)
            if (history.cacheDirty) target?.let { offlineCache.saveHistoryAsync(it, messages.toList(), false, history.cachedConversationKey) }
        }
    }

    LaunchedEffect(webSocketUrl, panelSocket) {
        if (!webSocketUrl.isNullOrEmpty()) {
            panelSocket.connect(webSocketUrl)
        }
    }

    DisposableEffect(panelSocket) {
        onDispose {
            panelSocket.dispose()
        }
    }
    DisposableEffect(draftWriter) { onDispose { draftWriter.close() } }

    LaunchedEffect(isSocketConnected, socketGeneration, history.cacheReady, sessionName, windowIndex, isAcp) {
        if (!history.cacheReady) return@LaunchedEffect
        if (!isSocketConnected) {
            pendingSend?.let { submissions.checking(it.id, sendReceiptsAvailable) }
            return@LaunchedEffect
        }
        if (sessionName.isEmpty()) return@LaunchedEffect
        if (isAcp) {
            panelSocket.send(
                mapOf(
                    "type" to "watch-acp-chat-log",
                    "sessionId" to sessionName,
                    "windowIndex" to windowIndex,
                ),
            )
        } else {
            panelSocket.send(
                mapOf(
                    "type" to "watch-chat-log",
                    "sessionName" to sessionName,
                    "windowIndex" to windowIndex,
                ),
            )
        }
    }

    // Collect messages — runs once on composition, filters by session
    LaunchedEffect(panelId, target?.key, panelSocket, sessionName, windowIndex, isAcp) {
        if (sessionName.isEmpty()) return@LaunchedEffect

        panelSocket.messages.collect { message ->
            if (message["type"] == "chat-send-result") {
                serverUrl?.let { submissions.record(it, message) }
                return@collect
            }
            if (message["type"] == "chat-binding") {
                if (!matchesTmuxSession(message, sessionName, windowIndex, isAcp)) return@collect
                val next = ChatBindingState.parse(message) ?: return@collect
                sendReceiptsAvailable = message["sendReceipts"] == true
                val oldKey = bindingState?.binding?.conversationKey ?: history.cachedConversationKey
                val newKey = next.binding?.conversationKey
                if (newKey != null && oldKey != newKey) {
                    if (history.cacheDirty) target?.let { offlineCache.saveHistoryAsync(it, messages.toList(), false, oldKey) }
                    history.cacheDirty = false
                    history.pagingVersion += 1
                    history.oldestCachedPosition = null
                    history.hasOlderCachedMessages = false
                    history.remoteHasMore = false
                    history.remoteOffset = 0
                    history.remoteGapIds = emptySet()
                    history.loadingOlder = false
                    if (oldKey != null) conversationDrafts[oldKey] = draftState.text
                    if (oldKey != null) draftState.text = conversationDrafts[newKey].orEmpty()
                    messages.clear(); historyReady = false; initialScrollComplete = false; firstUnreadId = null; visitUnreadCursor = null
                }
                if (newKey != null) history.cachedConversationKey = newKey
                bindingState = next
                target?.let { activityRepository.linkConversation(it, next) }
                return@collect
            }
            if (!bindingState.acceptsConversationPacket(message)) return@collect
            target?.let { activityRepository.handleAgentActivity(it.hostId, message, it) }
            val type = message["type"] as? String ?: return@collect
            val beforeMessages = messages.toList()
            when (type) {
                "chat-log-error" -> {
                    submissionError = message["error"] as? String
                    historyReady = true
                    history.loadingOlder = false
                }
                "chat-history" -> {
                    if (!bindingState.matchesConversationTarget(message, sessionName, windowIndex, isAcp)) return@collect
                    if (message["bindingId"] == null && bindingState?.status == "checking") bindingState = null
                    val parsed = withContext(Dispatchers.Default) { parseMessageList(message["messages"]) }
                    history.pagingVersion += 1
                    history.loadingOlder = false
                    history.oldestCachedPosition = null
                    val tool = message["tool"] as? String ?: bindingState?.tool
                    val replaceHead = tool == "agy"
                    val previousMessages = if (replaceHead) emptyList() else messages.toList()
                    val incomingIds = parsed.mapTo(hashSetOf()) { it.id }
                    val overlaps = previousMessages.any { it.id in incomingIds }
                    history.remoteHasMore = message["hasMore"] == true
                    if (replaceHead) {
                        history.hasOlderCachedMessages = false
                        history.cacheComplete = false
                    }
                    history.remoteGapIds = if (history.remoteHasMore && previousMessages.isNotEmpty() && !overlaps) previousMessages.mapTo(hashSetOf()) { it.id } else emptySet()
                    if (!history.remoteHasMore) { history.hasOlderCachedMessages = false; history.oldestCachedPosition = null; history.cacheComplete = true }
                    val merged = if (history.remoteHasMore) com.agentshell.data.repository.mergeCachedMessages(previousMessages, parsed) else parsed
                    history.remoteOffset = remoteChatHistoryOffset(parsed.size, merged.size, history.cacheComplete, overlaps)
                    history.cacheDirty = false
                    withContext(Dispatchers.Main) {
                        messages.clear()
                        messages.addAll(merged)
                    }
                    target?.let {
                        activityRepository.history(it, parsed)
                        if (replaceHead) {
                            history.cacheComplete = offlineCache.saveAgyHistoryHead(it, parsed, !history.remoteHasMore, history.cachedConversationKey, message["historyRevision"] as? String)
                            history.hasOlderCachedMessages = history.remoteHasMore && history.cacheComplete
                        } else {
                            offlineCache.saveHistoryAsync(it, parsed, !history.remoteHasMore, history.cachedConversationKey, tool)
                        }
                    }
                    historyReady = true
                }
                "chat-history-chunk" -> {
                    if (!history.loadingOlder) return@collect
                    val expectedVersion = history.pagingVersion
                    if (!bindingState.matchesConversationTarget(message, sessionName, windowIndex, isAcp)) return@collect
                    val parsed = withContext(Dispatchers.Default) { parseMessageList(message["messages"]) }
                    if (expectedVersion != history.pagingVersion) return@collect
                    val previousRemoteOffset = history.remoteOffset
                    history.remoteHasMore = message["hasMore"] == true
                    if (parsed.any { it.id in history.remoteGapIds }) history.remoteGapIds = emptySet()
                    val beforeMessageId = if (bindingState?.tool == "agy") messages.firstOrNull()?.id else null
                    val merged = com.agentshell.data.repository.mergeCachedMessages(messages.toList(), parsed)
                    messages.clear()
                    messages.addAll(merged)
                    history.remoteOffset = advanceRemoteChatHistoryOffset(previousRemoteOffset, parsed.size, merged.size, history.cacheComplete && history.remoteGapIds.isEmpty())
                    target?.let { offlineCache.saveHistoryAsync(it, parsed, false, history.cachedConversationKey, beforeMessageId = beforeMessageId) }
                    history.loadingOlder = false
                }
                "chat-log-cleared" -> {
                    if (!bindingState.matchesConversationTarget(message, sessionName, windowIndex, isAcp) || message["success"] != true) return@collect
                    history.cacheDirty = false
                    history.pagingVersion += 1
                    messages.clear()
                    history.hasOlderCachedMessages = false
                    history.remoteHasMore = false
                    history.remoteGapIds = emptySet()
                    history.oldestCachedPosition = null
                    history.loadingOlder = false
                    history.cacheComplete = true
                    target?.let { offlineCache.saveHistoryAsync(it, emptyList(), true, history.cachedConversationKey) }
                }
                "chat-event" -> {
                    if (isAcp) return@collect
                    if (!bindingState.matchesConversationTarget(message, sessionName, windowIndex, isAcp)) return@collect
                    @Suppress("UNCHECKED_CAST")
                    val msgData = message["message"] as? Map<String, Any?> ?: return@collect
                    val source = message["source"] as? String
                    val parsed = parseMessage(msgData) ?: return@collect
                    // Skip echoed user messages from backend (already added locally)
                    if (parsed.messageType == ChatMessageType.USER && source != "webhook") return@collect
                    withContext(Dispatchers.Main) {
                        val existing = messages.indexOfFirst { it.id == parsed.id }
                        if (existing >= 0) messages[existing] = parsed else messages.add(parsed)
                    }
                }
                "acp-message-chunk" -> {
                    if (!isAcp) return@collect
                    val sid = message["sessionId"] as? String ?: return@collect
                    if (sid != sessionName) return@collect
                    val text = message["content"] as? String ?: message["text"] as? String ?: return@collect
                    val isThinking = message["isThinking"] as? Boolean ?: false
                    withContext(Dispatchers.Main) {
                        if (isThinking) {
                            // Merge thinking chunks
                            if (messages.isNotEmpty() &&
                                messages.last().messageType == ChatMessageType.ASSISTANT &&
                                messages.last().blocks.size == 1 &&
                                messages.last().blocks.first().blockType == ChatBlockType.THINKING
                            ) {
                                val last = messages.last()
                                val oldContent = last.blocks.first().content ?: ""
                                messages[messages.size - 1] = last.copy(
                                    blocks = listOf(ChatBlock(type = "thinking", content = oldContent + text)),
                                )
                            } else {
                                messages.add(ChatMessage(
                                    id = "think-${System.currentTimeMillis()}",
                                    type = "assistant",
                                    content = null,
                                    timestamp = System.currentTimeMillis(),
                                    blocks = listOf(ChatBlock(type = "thinking", content = text)),
                                ))
                            }
                        } else {
                            // Merge text chunks
                            if (messages.isNotEmpty() &&
                                messages.last().messageType == ChatMessageType.ASSISTANT &&
                                messages.last().blocks.isEmpty()
                            ) {
                                val last = messages.last()
                                messages[messages.size - 1] = last.copy(content = (last.content ?: "") + text)
                            } else {
                                messages.add(ChatMessage(
                                    id = "acp-${System.currentTimeMillis()}",
                                    type = "assistant",
                                    content = text,
                                    timestamp = System.currentTimeMillis(),
                                ))
                            }
                        }
                    }
                }
                "acp-history-loaded" -> {
                    if (!isAcp) return@collect
                    val sid = message["sessionId"] as? String ?: return@collect
                    // Backend sends sessionId with "acp_" prefix sometimes
                    if (sid != sessionName && sid != "acp_$sessionName") return@collect
                    val parsed = withContext(Dispatchers.Default) { parseMessageList(message["messages"]) }
                    history.pagingVersion += 1
                    history.loadingOlder = false
                    history.oldestCachedPosition = null
                    val previousMessages = messages.toList()
                    val incomingIds = parsed.mapTo(hashSetOf()) { it.id }
                    val overlaps = previousMessages.any { it.id in incomingIds }
                    history.remoteHasMore = message["hasMore"] == true
                    history.remoteGapIds = if (history.remoteHasMore && previousMessages.isNotEmpty() && !overlaps) previousMessages.mapTo(hashSetOf()) { it.id } else emptySet()
                    if (!history.remoteHasMore) { history.hasOlderCachedMessages = false; history.oldestCachedPosition = null; history.cacheComplete = true }
                    history.remoteOffset = remoteChatHistoryOffset(parsed.size, com.agentshell.data.repository.mergeCachedMessages(previousMessages, parsed).size, history.cacheComplete, overlaps)
                    history.cacheDirty = false
                    withContext(Dispatchers.Main) {
                        messages.clear()
                        messages.addAll(if (message["hasMore"] == true) com.agentshell.data.repository.mergeCachedMessages(previousMessages, parsed) else parsed)
                    }
                    target?.let {
                        activityRepository.history(it, parsed)
                        offlineCache.saveHistoryAsync(it, parsed, message["hasMore"] != true, history.cachedConversationKey, message["tool"] as? String)
                    }
                    historyReady = true
                }
                "acp-tool-call" -> {
                    if (!isAcp) return@collect
                    val sid = message["sessionId"] as? String ?: return@collect
                    if (sid != sessionName && sid != "acp_$sessionName") return@collect
                    val toolCallId = message["toolCallId"] as? String ?: UUID.randomUUID().toString()
                    val title = message["title"] as? String ?: "Unknown Tool"
                    val kind = message["kind"] as? String ?: ""
                    withContext(Dispatchers.Main) {
                        messages.add(
                            ChatMessage(
                                id = "tool_call:$toolCallId",
                                type = "tool_call",
                                timestamp = System.currentTimeMillis(),
                                blocks = listOf(
                                    ChatBlock(type = "tool_call", toolName = title, summary = kind),
                                ),
                            )
                        )
                    }
                }
                "acp-tool-result" -> {
                    if (!isAcp) return@collect
                    val sid = message["sessionId"] as? String ?: return@collect
                    if (sid != sessionName && sid != "acp_$sessionName") return@collect
                    val toolCallId = message["toolCallId"] as? String ?: UUID.randomUUID().toString()
                    val status = message["status"] as? String ?: ""
                    val output = message["output"] as? String ?: ""
                    withContext(Dispatchers.Main) {
                        messages.add(
                            ChatMessage(
                                id = "tool_result:$toolCallId",
                                type = "tool_result",
                                timestamp = System.currentTimeMillis(),
                                blocks = listOf(
                                    ChatBlock(type = "tool_result", content = output, summary = status),
                                ),
                            )
                        )
                    }
                }
            }
            if (beforeMessages !== messages.toList() && type !in setOf("chat-history", "chat-history-chunk", "acp-history-loaded", "chat-log-cleared")) {
                history.cacheDirty = true
                history.cacheRevision += 1
            }
        }
    }

    LaunchedEffect(isDragging) { if (isDragging) followLive = false }

    LaunchedEffect(messages.size, readStates[target?.key], historyReady, readReady, screenActive) {
        val chat = target ?: return@LaunchedEffect
        if (!readReady || !historyReady || messages.isEmpty() || !screenActive) return@LaunchedEffect
        val state = readStates[chat.key]
        if ((firstUnreadId == null || messages.none { it.id == firstUnreadId }) && state != null) {
            visitUnreadCursor = visitUnreadCursor ?: state.unread.firstOrNull()
            visitUnreadCursor?.let { cursor ->
                val index = state.copy(unread = listOf(cursor)).unreadIndex(messages, hasMore = false)
                firstUnreadId = index?.let { messages[it].id }
            }
        }
        if (!initialScrollComplete) {
            val unreadIndex = firstUnreadId?.let { id -> messages.indexOfFirst { it.id == id } } ?: -1
            listState.scrollToItem((if (unreadIndex >= 0) unreadIndex else messages.lastIndex) + if (showOlderHistory) 1 else 0)
            followLive = unreadIndex < 0
            initialScrollComplete = true
        } else if (followLive && !listState.isScrollInProgress) {
            listState.animateScrollToItem(messages.lastIndex + if (showOlderHistory) 1 else 0)
        }
    }

    LaunchedEffect(target?.key, history.cacheReady) {
        val chat = target ?: return@LaunchedEffect
        if (!history.cacheReady) return@LaunchedEffect
        snapshotFlow { history.cacheRevision }.drop(1).sample(1000).collect {
            if (history.cacheDirty) {
                offlineCache.saveHistoryAsync(chat, messages.toList(), false, history.cachedConversationKey)
                history.cacheDirty = false
            }
        }
    }

    LaunchedEffect(target?.key, screenActive) {
        activityRepository.setChatOpen(readOwner, target, screenActive)
    }

    LaunchedEffect(target?.key, initialScrollComplete, screenActive) {
        val chat = target ?: return@LaunchedEffect
        if (!initialScrollComplete || !screenActive) return@LaunchedEffect
        snapshotFlow {
            val layout = listState.layoutInfo
            val lastVisible = layout.visibleItemsInfo.lastOrNull { it.key is String }?.key as? String
            val lastItem = layout.visibleItemsInfo.lastOrNull()
            val atBottom = lastItem != null && lastItem.index == layout.totalItemsCount - 1 && lastItem.offset + lastItem.size <= layout.viewportEndOffset
            Triple(lastVisible, atBottom, lastVisible != null && lastVisible == messages.lastOrNull()?.id)
        }.distinctUntilChanged().collect { (messageId, atBottom, viewingLatest) ->
            activityRepository.setViewing(readOwner, chat, viewingLatest)
            if (atBottom) followLive = true
            val index = messages.indexOfFirst { it.id == messageId }
            if (index >= 0) activityRepository.readThrough(chat, messages.take(index + 1))
        }
    }

    // Focus text input when panel gains focus
    LaunchedEffect(isFocused) {
        if (isFocused) {
            try { focusRequester.requestFocus() } catch (_: Exception) {}
        }
    }

    var questionTerminal by remember(target?.key) { mutableStateOf(false) }
    if (questionTerminal) {
        Column(Modifier.fillMaxSize()) {
            TextButton(onClick = { questionTerminal = false }) { Text("Back to chat") }
            TerminalPanelContent("$panelId-question", sessionName, windowIndex, isFocused, onRequestFocus)
        }
        return
    }
    Column(modifier = Modifier.fillMaxSize()) {
        AgentQuestions("$panelId:$sessionName:$windowIndex", if (isAcp) sessionName.removePrefix("acp_").takeIf { it.startsWith("codex:") }
            else bindingState?.questionScope, isSocketConnected, socketGeneration, webSocketUrl, panelSocket.messages,
            panelSocket::sendIfConnected, agentActivities[target?.key]?.detail == "Question open in terminal",
            if (isAcp) null else ({ questionTerminal = true }), serverKey = serverUrl, autoOpen = isFocused)
        AgentActivityBar(agentActivities[target?.key] ?: AgentActivity(), isSocketConnected)
        ConversationLinkBar(bindingState,
            onRetry = { panelSocket.send(mapOf("type" to "watch-chat-log", "sessionName" to sessionName, "windowIndex" to windowIndex)) })
        val speechChatKey = if (isAcp) "acp:$sessionName" else "tmux:$sessionName\u0000$windowIndex"
        val conversation = bindingState?.binding?.conversationKey ?: history.cachedConversationKey.orEmpty()
        val speechConversation = "${selectedHost?.httpUrl.orEmpty()}/api/chat/files|$speechChatKey|$conversation"
        // Messages
        LazyColumn(
            state = listState,
            modifier = Modifier.weight(1f).fillMaxWidth(),
            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            if (showOlderHistory) {
                item(key = ChatListAnchor.OlderHistory) {
                    TextButton(onClick = ::loadOlderHistory, enabled = !history.loadingOlder, modifier = Modifier.fillMaxWidth()) {
                        Text(if (history.loadingOlder) "Loading older messages…" else "Load older messages")
                    }
                }
            }
            items(messages.toList(), key = { it.id }) { msg ->
                Column {
                    if (msg.id == firstUnreadId) UnreadDivider()
                    CompactMessageBubble(msg, speechConversation) { widgetId, text ->
                        if (!isAcp) submitBound(text, widgetId)
                    }
                }
            }
        }

        // Input bar
        submissionError?.let { Text(it, Modifier.padding(horizontal = 12.dp), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error) }
        activeSubmission?.notice?.let { notice ->
            Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(notice, Modifier.weight(1f), style = MaterialTheme.typography.bodySmall)
                TextButton(onClick = { receiptCheckVersion += 1; panelSocket.checkConnection() }) { Text("Check") }
            }
        }
        ChatComposerLayout(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 4.dp),
            field = {
                OutlinedTextField(
                    value = draftState.text,
                    onValueChange = ::editDraft,
                    placeholder = { Text("Message…", fontSize = 13.sp) },
                    modifier = Modifier.focusRequester(focusRequester),
                    singleLine = true,
                    textStyle = LocalTextStyle.current.copy(fontSize = 13.sp),
                )
            },
            voice = {
                key(panelId, target?.key, draftKey()) {
                    PaneDictationButton(
                        label = "chat",
                        enabled = target != null && !draftState.restoring,
                        onRecordingStarted = onRequestFocus,
                    ) { text ->
                        if (draftState.restoring) false else {
                            editDraft(if (draftState.text.isBlank()) text else "${draftState.text} $text")
                            true
                        }
                    }
                }
            },
            send = {
                IconButton(
                    onClick = {
                        val text = draftState.text.trim()
                        if (text.isEmpty()) return@IconButton
                        val binding = bindingState?.binding
                        if (!isAcp && binding != null) {
                            submitBound(draftState.text)
                            return@IconButton
                        }
                        val url = webSocketUrl ?: return@IconButton
                        val payload = if (isAcp) mapOf(
                            "type" to "acp-send-prompt",
                            "sessionId" to sessionName,
                            "message" to text,
                        ) else mapOf(
                            "type" to "send-chat-message",
                            "sessionName" to sessionName,
                            "windowIndex" to windowIndex,
                            "message" to text,
                            "notify" to false,
                        )
                        if (!sendPanelDraft(draftKey(), draftWriter) { panelSocket.sendIfConnected(payload, url) }) {
                            submissionError = "Unable to send. Your draft is still here"
                            return@IconButton
                        }
                        messages.add(ChatMessage(
                            id = "user-${System.currentTimeMillis()}",
                            type = "user",
                            content = text,
                            timestamp = System.currentTimeMillis(),
                        ))
                        history.cacheDirty = true
                        history.cacheRevision += 1
                        draftState.text = ""
                        draftState.revision++
                        coroutineScope.launch {
                            if (messages.isNotEmpty()) listState.animateScrollToItem(messages.size - 1 + if (showOlderHistory) 1 else 0)
                        }
                    },
                    enabled = draftState.text.isNotBlank() && !awaitingSend && !draftState.restoring && isSocketConnected && (isAcp || bindingState?.canSend != false),
                    modifier = Modifier.size(36.dp),
                ) {
                    Icon(Icons.AutoMirrored.Filled.Send, contentDescription = "Send", modifier = Modifier.size(18.dp))
                }
            },
        )
    }
}


// ── Message Rendering ───────────────────────────────────────────────────────

@Composable
private fun CompactMessageBubble(message: ChatMessage, conversation: String, onWidgetAction: (String, String) -> Unit) {
    val isUser = message.messageType == ChatMessageType.USER
    val isToolCall = message.messageType == ChatMessageType.TOOL_CALL
    val isToolResult = message.messageType == ChatMessageType.TOOL_RESULT

    val bg = when {
        isUser -> MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.4f)
        isToolCall || isToolResult -> MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.3f)
        else -> MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.4f)
    }

    val label = when {
        isUser -> "You"
        isToolCall -> "Tool Call"
        isToolResult -> "Tool Result"
        else -> "Assistant"
    }

    // Extract display text from blocks or content
    val displayText = extractDisplayText(message)
    if (displayText.isBlank() && message.blocks.isEmpty()) return // Skip truly empty messages

    Surface(
        color = bg,
        shape = MaterialTheme.shapes.small,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text(text = label, fontSize = 10.sp, color = MaterialTheme.colorScheme.outline)
                Spacer(Modifier.weight(1f))
                ReplyActions(message, conversation)
            }

            // Render blocks if present
            if (message.blocks.isNotEmpty()) {
                message.blocks.forEach { block ->
                    when (block.blockType) {
                        ChatBlockType.UI_WIDGET -> UiWidgetBlock(block, onWidgetAction)
                        ChatBlockType.TEXT -> {
                            val text = block.text ?: ""
                            if (text.isNotEmpty()) {
                                MarkdownText(
                                    text = text,
                                    color = if (isUser) MaterialTheme.colorScheme.onPrimaryContainer
                                            else MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                        ChatBlockType.THINKING -> {
                            Text(
                                text = "💭 ${(block.content ?: "").take(200)}${if ((block.content?.length ?: 0) > 200) "…" else ""}",
                                fontSize = 11.sp,
                                color = MaterialTheme.colorScheme.outline,
                                maxLines = 3,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        ChatBlockType.TOOL_CALL -> {
                            Text(
                                text = "🔧 ${block.toolName ?: "tool"}: ${block.summary ?: ""}",
                                fontSize = 12.sp,
                                color = MaterialTheme.colorScheme.onSecondaryContainer,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        ChatBlockType.TOOL_RESULT -> {
                            Text(
                                text = "✓ ${block.toolName ?: "result"}: ${block.summary ?: block.content?.take(100) ?: ""}",
                                fontSize = 12.sp,
                                color = MaterialTheme.colorScheme.onSecondaryContainer,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        else -> {
                            Text(
                                text = "[${block.blockType.name.lowercase()}]",
                                fontSize = 11.sp,
                                color = MaterialTheme.colorScheme.outline,
                            )
                        }
                    }
                }
            } else if (displayText.isNotEmpty()) {
                // Fallback to content field — render as markdown
                MarkdownText(
                    text = displayText,
                    color = if (isUser) MaterialTheme.colorScheme.onPrimaryContainer
                            else MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

private fun extractDisplayText(message: ChatMessage): String {
    // First try content field
    if (!message.content.isNullOrBlank()) return message.content

    // Then try text blocks
    val textFromBlocks = message.blocks
        .filter { it.blockType == ChatBlockType.TEXT }
        .mapNotNull { it.text }
        .joinToString("\n")
    if (textFromBlocks.isNotBlank()) return textFromBlocks

    return ""
}

// ── Message Parsing (matches ChatViewModel.parseMessage) ────────────────────

private fun matchesTmuxSession(
    message: Map<String, Any?>,
    sessionName: String,
    windowIndex: Int,
    isAcp: Boolean,
): Boolean {
    val msgSession = (message["sessionName"] ?: message["session-name"]) as? String ?: return false
    val msgWindow = (message["windowIndex"] ?: message["window-index"])?.let { (it as? Number)?.toInt() } ?: return false
    return if (isAcp) msgSession.removePrefix("acp_") == sessionName.removePrefix("acp_") && msgWindow == windowIndex
        else msgSession == sessionName && msgWindow == windowIndex
}

@Suppress("UNCHECKED_CAST")
private fun parseMessageList(raw: Any?): List<ChatMessage> {
    val list = raw as? List<*> ?: return emptyList()
    return list.mapNotNull { item ->
        val map = item as? Map<String, Any?> ?: return@mapNotNull null
        parseMessage(map)
    }
}

private fun parseMessage(data: Map<String, Any?>): ChatMessage = ChatMessageParser.parse(data)
