package com.agentshell.data.local

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.floatPreferencesKey
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.core.stringSetPreferencesKey
import com.agentshell.data.model.BrowserContentSize
import com.agentshell.data.model.ChatSplitPreferences
import com.agentshell.data.model.ChatTarget
import com.agentshell.data.model.DeploymentPreferences
import com.agentshell.core.power.ConnectionMode
import com.agentshell.core.power.ConnectionModeState
import com.agentshell.core.power.ConnectionModeCodec
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class PreferencesDataStore @Inject constructor(
    private val dataStore: DataStore<Preferences>
) {

    // ─── Keys ────────────────────────────────────────────────────────────────

    private object Keys {
        val SELECTED_HOST_ID = stringPreferencesKey("selected_host_id")
        val IMPORTED_DEFAULT_HOSTS = stringSetPreferencesKey("imported_default_hosts")
        val THEME_MODE = stringPreferencesKey("theme_mode")
        val TERMINAL_FONT_SIZE = floatPreferencesKey("terminal_font_size")
        val OPENAI_API_KEY = stringPreferencesKey("openai_api_key")
        val VOICE_AUTO_ENTER = booleanPreferencesKey("voice_auto_enter")
        val SHOW_VOICE_BUTTON = booleanPreferencesKey("show_voice_button")
        val SHOW_THINKING = booleanPreferencesKey("show_thinking")
        val SHOW_TOOL_CALLS = booleanPreferencesKey("show_tool_calls")
        val WEB_AUTH_TOKEN = stringPreferencesKey("web_auth_token")
        val FILE_SORT_MODE = stringPreferencesKey("file_sort_mode")
        val FILE_SHOW_HIDDEN = booleanPreferencesKey("file_show_hidden")
        val FILE_EDITOR_FONT_SIZE = floatPreferencesKey("file_editor_font_size")
        val HOME_TAB_INDEX = intPreferencesKey("home_tab_index")
        val VOICE_BUTTON_POS_X = floatPreferencesKey("voice_button_pos_x")
        val VOICE_BUTTON_POS_Y = floatPreferencesKey("voice_button_pos_y")
        val LAST_SESSION_NAME = stringPreferencesKey("last_session_name")
        val AUTO_ATTACH_ENABLED = booleanPreferencesKey("auto_attach_enabled")
        val KEEP_SCREEN_ON = booleanPreferencesKey("keep_screen_on")
        val BATTERY_DIAGNOSTICS_ENABLED = booleanPreferencesKey("battery_diagnostics_enabled")
        val CONNECTION_MODE = stringPreferencesKey("connection_mode")
        val CHAT_NOTIFICATIONS_ENABLED = booleanPreferencesKey("chat_notifications_enabled")
        val CHAT_SUBMISSIONS = stringPreferencesKey("chat_pending_submissions")
        val CHAT_READ_STATES = stringPreferencesKey("chat_read_states")
        val AGENT_FINISHED_ENABLED = booleanPreferencesKey("agent_finished_enabled")
        val AGENT_QUIET_ENABLED = booleanPreferencesKey("agent_quiet_enabled")
        val AGENT_COMPLETION_RECEIPTS = stringPreferencesKey("agent_completion_receipts")
        val AGENT_SIGNAL_LEDGERS = stringPreferencesKey("agent_signal_ledgers")
    }

    // ─── selectedHostId ──────────────────────────────────────────────────────

    val batteryDiagnosticsEnabled: Flow<Boolean>
        get() = dataStore.data.map { it[Keys.BATTERY_DIAGNOSTICS_ENABLED] ?: false }

    suspend fun setBatteryDiagnosticsEnabled(enabled: Boolean) {
        dataStore.edit { it[Keys.BATTERY_DIAGNOSTICS_ENABLED] = enabled }
    }

    /** Mode, remembered preset and absolute deadline always change in one transaction. */
    val connectionMode: Flow<ConnectionModeState>
        get() = dataStore.data.map { readConnectionModeState(it) }

    private fun readConnectionModeState(prefs: Preferences): ConnectionModeState =
        runCatching { ConnectionModeCodec.decode(prefs[Keys.CONNECTION_MODE]) }
            .getOrElse { ConnectionModeState(mode = ConnectionMode.BATTERY_SAVER) }

    suspend fun setConnectionMode(mode: ConnectionMode, nowMillis: Long = System.currentTimeMillis()) {
        dataStore.edit { prefs ->
            val next = readConnectionModeState(prefs).selectMode(mode, nowMillis)
            prefs[Keys.CONNECTION_MODE] = ConnectionModeCodec.encode(next)
        }
    }

    suspend fun setLiveTimerMinutes(minutes: Int, nowMillis: Long = System.currentTimeMillis()) {
        require(minutes in ConnectionModeState.TIMER_PRESETS_MINUTES) { "Unsupported Live timer duration" }
        dataStore.edit { prefs ->
            val next = readConnectionModeState(prefs).selectTimer(minutes, nowMillis)
            prefs[Keys.CONNECTION_MODE] = ConnectionModeCodec.encode(next)
        }
    }

    /** Persist one already-selected UI intent without re-deriving it from older disk state. */
    internal suspend fun storeConnectionModeState(state: ConnectionModeState) {
        require(state.timerMinutes in ConnectionModeState.TIMER_PRESETS_MINUTES) { "Unsupported Live timer duration" }
        require(if (state.mode == ConnectionMode.LIVE) {
            (state.timerMinutes == 0) == (state.liveUntilEpochMillis == null)
        } else state.liveUntilEpochMillis == null) { "Invalid connection mode timer state" }
        dataStore.edit { prefs -> prefs[Keys.CONNECTION_MODE] = ConnectionModeCodec.encode(state) }
    }

    /** A stale timer callback cannot replace a newer user timer or mode choice. */
    suspend fun expireLiveTimer(expectedDeadline: Long, nowMillis: Long = System.currentTimeMillis()): Boolean {
        var expired = false
        dataStore.edit { prefs ->
            val current = readConnectionModeState(prefs)
            val next = current.expire(expectedDeadline, nowMillis)
            if (next != current) {
                prefs[Keys.CONNECTION_MODE] = ConnectionModeCodec.encode(next)
                expired = true
            }
        }
        return expired
    }

    val selectedHostId: Flow<String?>
        get() = dataStore.data.map { it[Keys.SELECTED_HOST_ID] }

    suspend fun setSelectedHostId(value: String?) {
        dataStore.edit { prefs ->
            if (value != null) prefs[Keys.SELECTED_HOST_ID] = value
            else prefs.remove(Keys.SELECTED_HOST_ID)
        }
    }

    val importedDefaultHosts: Flow<Set<String>>
        get() = dataStore.data.map { it[Keys.IMPORTED_DEFAULT_HOSTS] ?: emptySet() }

    suspend fun markDefaultHostsImported(endpoints: Set<String>) {
        dataStore.edit { prefs ->
            prefs[Keys.IMPORTED_DEFAULT_HOSTS] = (prefs[Keys.IMPORTED_DEFAULT_HOSTS] ?: emptySet()) + endpoints
        }
    }

    // ─── themeMode ───────────────────────────────────────────────────────────

    val themeMode: Flow<String>
        get() = dataStore.data.map { it[Keys.THEME_MODE] ?: "system" }

    suspend fun setThemeMode(value: String) {
        require(value in setOf("system", "light", "dark")) { "Invalid theme mode" }
        dataStore.edit { it[Keys.THEME_MODE] = value }
    }

    // ─── terminalFontSize ────────────────────────────────────────────────────

    val terminalFontSize: Flow<Float>
        get() = dataStore.data.map { it[Keys.TERMINAL_FONT_SIZE] ?: 14f }

    suspend fun setTerminalFontSize(value: Float) {
        dataStore.edit { it[Keys.TERMINAL_FONT_SIZE] = value }
    }

    // ─── openaiApiKey ────────────────────────────────────────────────────────

    val openaiApiKey: Flow<String>
        get() = dataStore.data.map { it[Keys.OPENAI_API_KEY] ?: com.agentshell.core.config.BuildConfig.DEFAULT_API_KEY }

    suspend fun setOpenaiApiKey(value: String) {
        dataStore.edit { it[Keys.OPENAI_API_KEY] = value }
    }

    // ─── voiceAutoEnter ──────────────────────────────────────────────────────

    val voiceAutoEnter: Flow<Boolean>
        get() = dataStore.data.map { it[Keys.VOICE_AUTO_ENTER] ?: false }

    suspend fun setVoiceAutoEnter(value: Boolean) {
        dataStore.edit { it[Keys.VOICE_AUTO_ENTER] = value }
    }

    // ─── showVoiceButton ─────────────────────────────────────────────────────

    val showVoiceButton: Flow<Boolean>
        get() = dataStore.data.map { it[Keys.SHOW_VOICE_BUTTON] ?: true }

    suspend fun setShowVoiceButton(value: Boolean) {
        dataStore.edit { it[Keys.SHOW_VOICE_BUTTON] = value }
    }

    // ─── showThinking ────────────────────────────────────────────────────────

    val showThinking: Flow<Boolean>
        get() = dataStore.data.map { it[Keys.SHOW_THINKING] ?: com.agentshell.core.config.BuildConfig.DEFAULT_SHOW_THINKING }

    suspend fun setShowThinking(value: Boolean) {
        dataStore.edit { it[Keys.SHOW_THINKING] = value }
    }

    // ─── showToolCalls ───────────────────────────────────────────────────────

    val showToolCalls: Flow<Boolean>
        get() = dataStore.data.map { it[Keys.SHOW_TOOL_CALLS] ?: com.agentshell.core.config.BuildConfig.DEFAULT_SHOW_TOOL_CALLS }

    suspend fun setShowToolCalls(value: Boolean) {
        dataStore.edit { it[Keys.SHOW_TOOL_CALLS] = value }
    }

    // ─── webAuthToken ────────────────────────────────────────────────────────

    val webAuthToken: Flow<String?>
        get() = dataStore.data.map { it[Keys.WEB_AUTH_TOKEN] }

    suspend fun setWebAuthToken(value: String?) {
        dataStore.edit { prefs ->
            if (value != null) prefs[Keys.WEB_AUTH_TOKEN] = value
            else prefs.remove(Keys.WEB_AUTH_TOKEN)
        }
    }

    // ─── fileSortMode ────────────────────────────────────────────────────────

    val fileSortMode: Flow<String>
        get() = dataStore.data.map { it[Keys.FILE_SORT_MODE] ?: "name" }

    suspend fun setFileSortMode(value: String) {
        dataStore.edit { it[Keys.FILE_SORT_MODE] = value }
    }

    // ─── fileShowHidden ──────────────────────────────────────────────────────

    val fileShowHidden: Flow<Boolean>
        get() = dataStore.data.map { it[Keys.FILE_SHOW_HIDDEN] ?: false }

    suspend fun setFileShowHidden(value: Boolean) {
        dataStore.edit { it[Keys.FILE_SHOW_HIDDEN] = value }
    }

    // ─── fileEditorFontSize ──────────────────────────────────────────────────

    val fileEditorFontSize: Flow<Float>
        get() = dataStore.data.map { it[Keys.FILE_EDITOR_FONT_SIZE] ?: 14f }

    suspend fun setFileEditorFontSize(value: Float) {
        dataStore.edit { it[Keys.FILE_EDITOR_FONT_SIZE] = value }
    }

    // ─── homeTabIndex ────────────────────────────────────────────────────────

    val homeTabIndex: Flow<Int>
        get() = dataStore.data.map { it[Keys.HOME_TAB_INDEX] ?: 0 }

    suspend fun setHomeTabIndex(value: Int) {
        dataStore.edit { it[Keys.HOME_TAB_INDEX] = value }
    }

    // ─── voiceButtonPos ──────────────────────────────────────────────────

    val voiceButtonPosX: Flow<Float>
        get() = dataStore.data.map { it[Keys.VOICE_BUTTON_POS_X] ?: -1f }

    val voiceButtonPosY: Flow<Float>
        get() = dataStore.data.map { it[Keys.VOICE_BUTTON_POS_Y] ?: -1f }

    suspend fun setVoiceButtonPos(x: Float, y: Float) {
        dataStore.edit { prefs ->
            prefs[Keys.VOICE_BUTTON_POS_X] = x
            prefs[Keys.VOICE_BUTTON_POS_Y] = y
        }
    }

    // The backend owns the active browser profile. This remembered choice is only
    // a per-server picker fallback and never silently overrides a running browser.
    private fun browserProfileKey(hostId: String) = stringPreferencesKey("browser_profile_$hostId")

    fun browserProfileId(hostId: String): Flow<String?> = dataStore.data.map { it[browserProfileKey(hostId)] }

    suspend fun setBrowserProfileId(hostId: String, profileId: String) {
        require(hostId.isNotBlank() && profileId.isNotBlank())
        dataStore.edit { it[browserProfileKey(hostId)] = profileId }
    }

    private fun browserContentSizeKey(hostId: String) = intPreferencesKey("browser_content_density_$hostId")

    fun browserContentSize(hostId: String): Flow<BrowserContentSize> =
        dataStore.data.map { BrowserContentSize.fromDensityPercent(it[browserContentSizeKey(hostId)]) }

    suspend fun setBrowserContentSize(hostId: String, size: BrowserContentSize) {
        require(hostId.isNotBlank())
        dataStore.edit { it[browserContentSizeKey(hostId)] = size.densityPercent }
    }

    private val splitJson = Json { ignoreUnknownKeys = true }

    // ─── chat / browser deployment ────────────────────────────────────────────

    private fun deploymentKey(hostId: String) = stringPreferencesKey("deployment_workspace_$hostId")

    private fun readDeployment(hostId: String, prefs: Preferences): DeploymentPreferences =
        prefs[deploymentKey(hostId)]?.let { raw ->
            runCatching { splitJson.decodeFromString<DeploymentPreferences>(raw) }.getOrNull()
                ?.takeIf { it.hostId == hostId }?.normalized()
        } ?: DeploymentPreferences(hostId)

    fun deploymentPreferences(hostId: String): Flow<DeploymentPreferences> =
        dataStore.data.map { readDeployment(hostId, it) }

    /** Merge each pane edit with the latest persisted state, even when two destinations overlap. */
    suspend fun updateDeploymentPreferences(
        hostId: String,
        transform: (DeploymentPreferences) -> DeploymentPreferences,
    ) {
        require(hostId.isNotBlank())
        dataStore.edit { prefs ->
            val next = transform(readDeployment(hostId, prefs))
            require(next.hostId == hostId)
            prefs[deploymentKey(hostId)] = splitJson.encodeToString(next.normalized())
        }
    }

    // ─── chat / terminal split ───────────────────────────────────────────────

    private fun chatSplitKey(hostId: String, sessionName: String, windowIndex: Int) =
        stringPreferencesKey("chat_split_${ChatTarget.create(hostId, sessionName, windowIndex).key}")

    private fun readChatSplit(raw: String?): ChatSplitPreferences = raw?.let {
        runCatching { splitJson.decodeFromString<ChatSplitPreferences>(it).normalized() }.getOrNull()
    } ?: ChatSplitPreferences()

    fun chatSplitPreferences(hostId: String, sessionName: String, windowIndex: Int = 0): Flow<ChatSplitPreferences> =
        dataStore.data.map { readChatSplit(it[chatSplitKey(hostId, sessionName, windowIndex)]) }

    suspend fun openChatTerminalSplit(target: ChatTarget) {
        require(!target.isAcp && target.hostId.isNotBlank())
        dataStore.edit { prefs ->
            val key = chatSplitKey(target.hostId, target.sessionName, target.windowIndex)
            prefs[key] = splitJson.encodeToString(readChatSplit(prefs[key]).copy(enabled = true))
            val browser = readDeployment(target.hostId, prefs)
            if (browser.chat?.key == target.key && browser.layout.enabled) {
                prefs[deploymentKey(target.hostId)] = splitJson.encodeToString(browser.copy(layout = browser.layout.copy(enabled = false)))
            }
        }
    }

    /** One transaction saves orientation, ordering and both divider positions together. */
    suspend fun setChatSplitPreferences(
        hostId: String,
        sessionName: String,
        windowIndex: Int = 0,
        value: ChatSplitPreferences,
    ) {
        require(hostId.isNotBlank() && sessionName.isNotBlank() && windowIndex >= 0)
        dataStore.edit { prefs ->
            prefs[chatSplitKey(hostId, sessionName, windowIndex)] = splitJson.encodeToString(value.normalized())
        }
    }

    // ─── recent sessions (swipe navigation) ───────────────────────────────────
    // Each server owns its history. Legacy unscoped entries cannot be safely
    // attributed to a server, so new visits populate these scoped keys.
    private fun recentTerminalKey(hostId: String) = stringPreferencesKey("recent_terminal_sessions_$hostId")
    private fun recentChatKey(hostId: String) = stringPreferencesKey("recent_chat_sessions_$hostId")
    private fun recentEntries(raw: String?) = raw.orEmpty().split("|").filter(String::isNotEmpty).distinct().take(3)

    fun recentTerminalSessions(hostId: String): Flow<List<String>> =
        dataStore.data.map { recentEntries(it[recentTerminalKey(hostId)]) }

    fun recentChatSessions(hostId: String): Flow<List<String>> =
        dataStore.data.map { recentEntries(it[recentChatKey(hostId)]) }

    suspend fun pushRecentTerminalSession(hostId: String, sessionName: String) {
        dataStore.edit { prefs ->
            val key = recentTerminalKey(hostId)
            prefs[key] = (listOf(sessionName) + recentEntries(prefs[key]).filterNot { it == sessionName })
                .take(3).joinToString("|")
        }
    }

    suspend fun pushRecentChatSession(hostId: String, sessionKey: String) {
        dataStore.edit { prefs ->
            val key = recentChatKey(hostId)
            prefs[key] = (listOf(sessionKey) + recentEntries(prefs[key]).filterNot { it == sessionKey })
                .take(3).joinToString("|")
        }
    }

    /** Null catalogs are unknown; an authoritative empty catalog removes all of its targets. */
    suspend fun pruneRecentSessions(hostId: String, tmux: Set<String>? = null, acp: Set<String>? = null) {
        dataStore.edit { prefs ->
            val terminalKey = recentTerminalKey(hostId)
            if (tmux != null) prefs[terminalKey] = recentEntries(prefs[terminalKey])
                .filter { it in tmux }.joinToString("|")
            val chatKey = recentChatKey(hostId)
            prefs[chatKey] = recentEntries(prefs[chatKey]).filter { key ->
                if (key.startsWith("acp:")) acp == null || key.removePrefix("acp:") in acp
                else tmux == null || key.removePrefix("tmux:").substringBefore('\u0000') in tmux
            }.joinToString("|")
        }
    }

    // ─── chat draft messages ─────────────────────────────────────────────────
    // Keyed by "chat_draft_{sessionName}_{windowIndex}"; stored as plain strings.

    suspend fun getDraftMessage(key: String): String? {
        return dataStore.data.first()[stringPreferencesKey(key)]
    }

    suspend fun setDraftMessage(key: String, text: String, keepEmpty: Boolean = false) {
        dataStore.edit { prefs ->
            if (text.isEmpty() && !keepEmpty) prefs.remove(stringPreferencesKey(key))
            else prefs[stringPreferencesKey(key)] = text
        }
    }

    /**
     * Consume a legacy session draft when its native identity first becomes
     * known. Callers must not use this to move one native conversation's draft
     * into another. An existing native value, including an explicit empty value,
     * wins. Uncopied legacy text is removed only if the caller actually observed
     * that exact value; another view's newer text must remain intact.
     */
    suspend fun migrateDraftMessage(
        fromKey: String,
        toKey: String,
        allowLegacy: Boolean,
        expectedLegacyText: String? = null,
    ): String? {
        var selected: String? = null
        dataStore.edit { prefs ->
            val source = stringPreferencesKey(fromKey)
            val target = stringPreferencesKey(toKey)
            val canonical = prefs[target]
            if (fromKey == toKey) {
                selected = canonical
                return@edit
            }
            val legacy = prefs[source]
            val copyLegacy = canonical == null && allowLegacy && legacy != null
            selected = canonical ?: legacy.takeIf { copyLegacy }
            if (copyLegacy) prefs[target] = legacy!!
            if (copyLegacy || (expectedLegacyText != null && legacy == expectedLegacyText)) prefs.remove(source)
        }
        return selected
    }

    suspend fun clearDraftMessageIfMatches(key: String, text: String) {
        dataStore.edit { prefs ->
            val draft = stringPreferencesKey(key)
            if (prefs[draft] == text) prefs.remove(draft)
        }
    }

    val chatSubmissions: Flow<String>
        get() = dataStore.data.map { it[Keys.CHAT_SUBMISSIONS] ?: "[]" }

    /** Reserve or update a send and seed its missing draft in the same durable write. */
    suspend fun updateChatSubmissions(
        seedDraft: Pair<String, String>? = null,
        transform: (String) -> String?,
    ): Boolean {
        var changed = false
        dataStore.edit { prefs ->
            val next = transform(prefs[Keys.CHAT_SUBMISSIONS] ?: "[]") ?: return@edit
            seedDraft?.let { (key, text) ->
                val draft = stringPreferencesKey(key)
                if (prefs[draft] == null) prefs[draft] = text
            }
            prefs[Keys.CHAT_SUBMISSIONS] = next
            changed = true
        }
        return changed
    }

    // ─── last session / auto-attach ──────────────────────────────────────────

    val lastSessionName: Flow<String?>
        get() = dataStore.data.map { it[Keys.LAST_SESSION_NAME] }

    suspend fun setLastSessionName(name: String?) {
        dataStore.edit { prefs ->
            if (name != null) prefs[Keys.LAST_SESSION_NAME] = name
            else prefs.remove(Keys.LAST_SESSION_NAME)
        }
    }

    val autoAttachEnabled: Flow<Boolean>
        get() = dataStore.data.map { it[Keys.AUTO_ATTACH_ENABLED] ?: false }

    suspend fun setAutoAttachEnabled(value: Boolean) {
        dataStore.edit { it[Keys.AUTO_ATTACH_ENABLED] = value }
    }

    // ─── screen timeout ─────────────────────────────────────────────────────

    val keepScreenOn: Flow<Boolean>
        get() = dataStore.data.map { it[Keys.KEEP_SCREEN_ON] ?: false }

    suspend fun setKeepScreenOn(value: Boolean) {
        dataStore.edit { it[Keys.KEEP_SCREEN_ON] = value }
    }

    val chatNotificationsEnabled: Flow<Boolean>
        get() = dataStore.data.map { it[Keys.CHAT_NOTIFICATIONS_ENABLED] ?: true }

    suspend fun setChatNotificationsEnabled(value: Boolean) {
        dataStore.edit { it[Keys.CHAT_NOTIFICATIONS_ENABLED] = value }
    }

    val agentFinishedEnabled: Flow<Boolean> get() = dataStore.data.map { it[Keys.AGENT_FINISHED_ENABLED] ?: true }
    val agentQuietEnabled: Flow<Boolean> get() = dataStore.data.map { it[Keys.AGENT_QUIET_ENABLED] ?: true }
    val agentCompletionReceipts: Flow<String> get() = dataStore.data.map { it[Keys.AGENT_COMPLETION_RECEIPTS] ?: "{}" }
    suspend fun setAgentCompletionReceipts(value: String) { dataStore.edit { it[Keys.AGENT_COMPLETION_RECEIPTS] = value } }

    val agentSignalLedgers: Flow<String> get() = dataStore.data.map { it[Keys.AGENT_SIGNAL_LEDGERS] ?: "{}" }
    suspend fun setAgentFinishedEnabled(value: Boolean) { dataStore.edit { it[Keys.AGENT_FINISHED_ENABLED] = value } }
    suspend fun setAgentQuietEnabled(value: Boolean) { dataStore.edit { it[Keys.AGENT_QUIET_ENABLED] = value } }
    suspend fun setAgentSignalLedgers(value: String) { dataStore.edit { it[Keys.AGENT_SIGNAL_LEDGERS] = value } }

    val chatReadStates: Flow<String>
        get() = dataStore.data.map { it[Keys.CHAT_READ_STATES] ?: "{}" }

    suspend fun setChatReadStates(value: String) {
        dataStore.edit { it[Keys.CHAT_READ_STATES] = value }
    }

    // ─── audio playback position ──────────────────────────────────────────────

    suspend fun getAudioPosition(audioId: String): Long {
        val key = longPreferencesKey("audio_pos_$audioId")
        return dataStore.data.first()[key] ?: 0L
    }

    suspend fun setAudioPosition(audioId: String, positionMs: Long) {
        val key = longPreferencesKey("audio_pos_$audioId")
        dataStore.edit { prefs ->
            if (positionMs <= 0L) prefs.remove(key) else prefs[key] = positionMs
        }
    }
}
