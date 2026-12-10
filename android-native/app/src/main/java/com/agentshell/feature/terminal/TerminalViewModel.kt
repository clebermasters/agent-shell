package com.agentshell.feature.terminal

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.agentshell.core.config.AppConfig
import com.agentshell.data.local.CommandMacroDao
import com.agentshell.data.local.PreferencesDataStore
import com.agentshell.data.repository.RecentSessionsRepository
import com.agentshell.data.model.CommandMacro
import com.agentshell.data.model.ConnectionStatus
import com.agentshell.data.remote.WebSocketService
import com.agentshell.data.remote.getSessionCwd
import com.agentshell.data.remote.renameSession
import com.agentshell.data.remote.requestWindows
import com.agentshell.data.services.AudioService
import com.agentshell.data.services.TerminalService
import com.agentshell.data.services.TranscriptionQueueService
import com.agentshell.data.services.TranscriptionReceipt
import com.agentshell.data.services.TranscriptionSuccessEvent
import com.agentshell.terminal.XTermController
import android.app.Application
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.async
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import javax.inject.Inject

data class TerminalUiState(
    val isConnected: Boolean = false,
    val isLoading: Boolean = true,
    val sessionName: String = "",
    val windowIndex: Int = -1,
    val terminalError: String? = null,
    val fontSize: Float = AppConfig.DEFAULT_FONT_SIZE,
    val isRecording: Boolean = false,
    val recordingDuration: Int = 0,
    val isTranscribing: Boolean = false,
    val transcriptionError: String? = null,
    val failedTranscriptionJobId: String? = null,
)

@HiltViewModel
class TerminalViewModel @Inject constructor(
    private val app: Application,
    private val terminalService: TerminalService,
    private val webSocketService: WebSocketService,
    private val audioService: AudioService,
    private val transcriptionQueue: TranscriptionQueueService,
    private val prefs: PreferencesDataStore,
    private val macroDao: CommandMacroDao,
    private val recentSessions: RecentSessionsRepository,
) : ViewModel() {

    private val density: Float = app.resources.displayMetrics.scaledDensity
    private val transcriptionReceipt = TranscriptionReceipt()

    val macros: StateFlow<List<CommandMacro>> = macroDao.getAll()
        .stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    private val _uiState = MutableStateFlow(TerminalUiState())
    val uiState: StateFlow<TerminalUiState> = _uiState.asStateFlow()

    val xTermController = XTermController()
    val connectionGeneration = webSocketService.connectionGeneration

    // Last known terminal dimensions from xterm.js — used for reconnection
    private var lastCols = 80
    private var lastRows = 24
    private var requestedWindowIndex: Int? = null
    private var terminalReady = false
    private var attachJob: Job? = null

    private val _cwdResult = MutableSharedFlow<String>(replay = 1)
    val cwdResult: SharedFlow<String> = _cwdResult.asSharedFlow()

    init {
        // Observe connection status and re-attach terminal when reconnected
        viewModelScope.launch {
            webSocketService.connectionStatus.collect { status ->
                _uiState.update { it.copy(isConnected = status == ConnectionStatus.CONNECTED) }
            }
        }
        viewModelScope.launch {
            webSocketService.connectionStatus
                .map { it == ConnectionStatus.CONNECTED }
                .distinctUntilChanged()
                .collect { connected ->
                    if (connected) {
                        val state = _uiState.value
                        if (state.sessionName.isNotBlank() && terminalReady) attachTerminal()
                    } else {
                        attachJob?.cancel()
                    }
                }
        }

        // Load saved font size
        viewModelScope.launch {
            val fontSize = prefs.terminalFontSize.first()
            _uiState.update { it.copy(fontSize = fontSize) }
            // If terminal already loaded, apply immediately
            if (!_uiState.value.isLoading) {
                xTermController.setFontSize(fontSize)
            }
        }

        // Observe audio recording
        viewModelScope.launch {
            audioService.recordingDuration.collect { seconds ->
                _uiState.update { it.copy(recordingDuration = seconds) }
            }
        }
        viewModelScope.launch {
            audioService.isRecording.collect { recording ->
                _uiState.update { it.copy(isRecording = recording && audioService.isRecordingFor()) }
            }
        }

        // Observe transcription retry successes from the queue
        viewModelScope.launch {
            transcriptionQueue.successEvents.collect { event ->
                if (event.source == com.agentshell.data.model.TranscriptionJob.Source.TERMINAL) {
                    receiveTranscription(event.jobId, event.text)
                }
            }
        }
        viewModelScope.launch {
            transcriptionQueue.pendingResult.collect { result ->
                if (result == null || result.source != com.agentshell.data.model.TranscriptionJob.Source.TERMINAL) return@collect
                when (result) {
                    is TranscriptionQueueService.PendingResult.Success -> receiveTranscription(result.jobId, result.text)
                    is TranscriptionQueueService.PendingResult.Failed -> _uiState.update {
                        it.copy(isTranscribing = false, transcriptionError = result.error, failedTranscriptionJobId = result.jobId)
                    }
                }
                transcriptionQueue.clearPendingResult(result)
            }
        }

        // Listen for session-cwd responses from the backend
        viewModelScope.launch {
            webSocketService.messages.collect { message ->
                val type = message["type"] as? String ?: return@collect
                if (type == "session-cwd") {
                    val path = message["cwd"] as? String ?: return@collect
                    _cwdResult.emit(path)
                }
            }
        }
    }

    /**
     * Called when xterm.js is ready (WebView loaded).
     * Attaches to the backend session and starts piping data.
     */
    fun onTerminalReady(sessionName: String, windowIndex: Int?, cols: Int, rows: Int) {
        requestedWindowIndex = windowIndex ?: requestedWindowIndex.takeIf { _uiState.value.sessionName == sessionName }
        terminalReady = true
        _uiState.update {
            it.copy(sessionName = sessionName, windowIndex = requestedWindowIndex ?: -1, isLoading = true, terminalError = null)
        }
        lastCols = cols
        lastRows = rows

        // Wire: TerminalService output → XTermController → xterm.js WebView
        terminalService.onTerminalData = { data ->
            xTermController.writeData(data)
        }

        // Attach to backend (triggers history + live output)
        attachTerminal()

        // Persist last session for auto-attach on next app open
        viewModelScope.launch { prefs.setLastSessionName(sessionName) }

        // Apply persisted font size to xterm.js (it starts with hardcoded default 14px)
        val fontSize = _uiState.value.fontSize
        if (fontSize != AppConfig.DEFAULT_FONT_SIZE) {
            xTermController.setFontSize(fontSize)
        }
    }

    private fun attachTerminal() {
        if (!terminalReady || webSocketService.connectionStatus.value != ConnectionStatus.CONNECTED) return
        attachJob?.cancel()
        val sessionName = _uiState.value.sessionName
        attachJob = viewModelScope.launch {
            _uiState.update { it.copy(isLoading = true, terminalError = null) }
            // Home/swipe navigation names a session, while chat navigation names
            // an exact window. Resolve the active window once, then pin it for
            // reconnects and for the terminal-to-chat switch.
            val window = requestedWindowIndex ?: withTimeoutOrNull(5_000) {
                coroutineScope {
                    val response = async(start = CoroutineStart.UNDISPATCHED) {
                        webSocketService.messages.first {
                            it["type"] == "windows-list" && it["sessionName"] == sessionName
                        }
                    }
                    webSocketService.requestWindows(sessionName)
                    activeTerminalWindow(response.await()["windows"] as? List<*> ?: emptyList<Any>())
                }
            }
            if (window == null) {
                _uiState.update { it.copy(isLoading = false, terminalError = "Unable to identify this terminal's window. Reopen the session.") }
                return@launch
            }
            requestedWindowIndex = window
            _uiState.update { it.copy(windowIndex = window, isLoading = false) }
            terminalService.attachSession(sessionName, lastCols, lastRows, window)
        }
    }

    /** Called when user types in xterm.js. */
    fun onTerminalInput(data: String) {
        if (_uiState.value.isLoading || _uiState.value.terminalError != null) return
        terminalService.sendInput(data)
    }

    fun insertPaneDictation(text: String, session: String, window: Int, generation: Long): Boolean {
        val state = _uiState.value
        if (state.isLoading || state.terminalError != null || state.sessionName != session ||
            state.windowIndex != window || connectionGeneration.value != generation) return false
        val url = webSocketService.currentWebSocketUrl ?: return false
        return webSocketService.sendIfConnected(mapOf("type" to "input", "data" to text), url)
    }

    /** Called when xterm.js resizes (e.g. screen rotation, keyboard). */
    fun onTerminalResize(cols: Int, rows: Int) {
        lastCols = cols
        lastRows = rows
        if (!_uiState.value.isLoading) terminalService.resize(cols, rows)
    }

    fun detachSession() {
        terminalReady = false
        attachJob?.cancel()
        terminalService.detach()
    }

    // ── Zoom ────────────────────────────────────────────────────────────────

    fun zoomIn() {
        val newSize = (_uiState.value.fontSize + AppConfig.FONT_SIZE_STEP)
            .coerceAtMost(AppConfig.MAX_FONT_SIZE)
        _uiState.update { it.copy(fontSize = newSize) }
        // xterm.js fontSize is in CSS pixels — pass sp value directly (WebView handles scaling)
        xTermController.setFontSize(newSize)
        viewModelScope.launch { prefs.setTerminalFontSize(newSize) }
    }

    fun zoomOut() {
        val newSize = (_uiState.value.fontSize - AppConfig.FONT_SIZE_STEP)
            .coerceAtLeast(AppConfig.MIN_FONT_SIZE)
        _uiState.update { it.copy(fontSize = newSize) }
        xTermController.setFontSize(newSize)
        viewModelScope.launch { prefs.setTerminalFontSize(newSize) }
    }

    // ── Voice ───────────────────────────────────────────────────────────────

    fun startRecording() {
        viewModelScope.launch {
            audioService.startRecording()
        }
    }

    fun stopRecording() {
        viewModelScope.launch {
            val path = audioService.stopRecording() ?: return@launch
            _uiState.update { it.copy(isTranscribing = true, transcriptionError = null) }
            val apiKey = prefs.openaiApiKey.first()
            transcriptionQueue.enqueue(path, apiKey, com.agentshell.data.model.TranscriptionJob.Source.TERMINAL)
        }
    }

    private fun receiveTranscription(jobId: String, text: String) {
        if (!transcriptionReceipt.accept(jobId)) return
        if (text.isNotBlank()) terminalService.sendInput(text)
        _uiState.update { it.copy(isTranscribing = false, transcriptionError = null, failedTranscriptionJobId = null) }
    }

    fun retryTranscription(jobId: String) {
        viewModelScope.launch {
            _uiState.update { it.copy(isTranscribing = true, transcriptionError = null) }
            val apiKey = prefs.openaiApiKey.first()
            transcriptionQueue.retryJob(jobId, apiKey)
        }
    }

    fun dismissTranscriptionError() {
        _uiState.update { it.copy(transcriptionError = null, failedTranscriptionJobId = null) }
    }

    fun cancelRecording() {
        viewModelScope.launch { audioService.cancelRecording() }
    }

    suspend fun getShowVoiceButton(): Boolean = prefs.showVoiceButton.first()

    fun setShowVoiceButton(value: Boolean) {
        viewModelScope.launch { prefs.setShowVoiceButton(value) }
    }

    // ── Session rename ────────────────────────────────────────────────────

    fun renameSession(newName: String) {
        val currentName = _uiState.value.sessionName
        if (currentName.isNotBlank() && newName.isNotBlank()) {
            webSocketService.renameSession(currentName, newName)
            _uiState.update { it.copy(sessionName = newName) }
        }
    }

    // ── Recent sessions (swipe navigation) ─────────────────────────────────

    val recentTerminalSessions = recentSessions.terminal
    fun canSwipeToSession(name: String) = name in recentSessions.terminal.value
    suspend fun pushRecentTerminalSession(name: String) = recentSessions.visitTerminal(name)

    // ── Command macros ────────────────────────────────────────────────────

    fun addMacro(label: String, command: String) {
        if (label.isBlank() || command.isBlank()) return
        viewModelScope.launch { macroDao.upsert(CommandMacro(label = label.trim(), command = command.trim())) }
    }

    fun deleteMacro(macro: CommandMacro) {
        viewModelScope.launch { macroDao.delete(macro) }
    }

    // ── File browser CWD ──────────────────────────────────────────────────

    fun requestSessionCwd() {
        val currentName = _uiState.value.sessionName
        if (currentName.isNotBlank()) {
            webSocketService.getSessionCwd(currentName)
        }
    }

    /**
     * Request the session CWD and navigate to the file browser once the
     * response arrives. Handles the full async flow internally.
     */
    fun navigateToFileBrowser(onResult: (String) -> Unit) {
        val currentName = _uiState.value.sessionName
        if (currentName.isBlank()) return
        viewModelScope.launch {
            // Start collecting BEFORE sending the request to avoid race
            val deferred = viewModelScope.async {
                withTimeoutOrNull(3000L) {
                    _cwdResult.first()
                }
            }
            webSocketService.getSessionCwd(currentName)
            val path = deferred.await() ?: "/home"
            onResult(path)
        }
    }
}
