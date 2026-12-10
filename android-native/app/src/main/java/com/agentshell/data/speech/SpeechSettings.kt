package com.agentshell.data.speech

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import com.agentshell.data.local.PreferencesDataStore
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.security.MessageDigest
import javax.inject.Inject
import javax.inject.Singleton

const val DEFAULT_READING_STYLE = "Read the text in its original language. Use a clear, conversational voice at a moderate pace. Pause briefly between paragraphs and list items. Preserve names, numbers, and technical terms."

enum class SpeechProvider(val label: String) {
    OPENAI("OpenAI"), COMPATIBLE("OpenAI-compatible"), GEMINI("Google Gemini")
}

@Serializable
data class SpeechProfile(
    val provider: SpeechProvider = SpeechProvider.OPENAI,
    val endpoint: String = "",
    val model: String = "gpt-realtime-2.1-mini",
    val voice: String = "marin",
    val instructions: String = DEFAULT_READING_STYLE,
    val sendInstructions: Boolean = true,
) {
    val scope: String get() = provider.name + "/" + endpoint.trim().trimEnd('/')
    val fixedStyle: Boolean get() = provider == SpeechProvider.COMPATIBLE && model.matches(Regex("""tts-1(?:-hd)?(?:-\d+)?"""))
    val supportsStyle: Boolean get() = !fixedStyle && (provider != SpeechProvider.COMPATIBLE || sendInstructions)

    companion object {
        fun defaults(provider: SpeechProvider, endpoint: String = "") = when (provider) {
            SpeechProvider.OPENAI -> SpeechProfile()
            SpeechProvider.GEMINI -> SpeechProfile(provider, model = "gemini-3.8-flash-tts", voice = "Kore")
            SpeechProvider.COMPATIBLE -> SpeechProfile(provider, endpoint.trim().trimEnd('/'), model = "", voice = "")
        }
    }
}

@Serializable
data class SpeechBook(
    val selected: SpeechProfile = SpeechProfile(),
    val profiles: Map<String, SpeechProfile> = emptyMap(),
) {
    fun select(provider: SpeechProvider, endpoint: String? = null): SpeechProfile {
        val base = SpeechProfile.defaults(provider, endpoint ?: profiles.values.lastOrNull { it.provider == provider }?.endpoint.orEmpty())
        return profiles[base.scope] ?: base
    }
}

fun validatedEndpoint(text: String): String {
    val url = text.trim().trimEnd('/').toHttpUrlOrNull()
        ?: throw SpeechError("Enter the full speech API base URL, including /v1.")
    val loopback = url.host in setOf("localhost", "127.0.0.1", "::1")
    if ((!url.isHttps && !loopback) || url.username.isNotEmpty() || url.password.isNotEmpty() || url.query != null || url.fragment != null)
        throw SpeechError("Use an HTTPS API URL without credentials, query, or fragment. Localhost also supports HTTP.")
    return url.toString().trimEnd('/')
}

internal fun digest(vararg parts: String): String {
    val hash = MessageDigest.getInstance("SHA-256")
    for (part in parts) {
        val bytes = part.toByteArray()
        hash.update(java.nio.ByteBuffer.allocate(4).putInt(bytes.size).array())
        hash.update(bytes)
    }
    return hash.digest().joinToString("") { "%02x".format(it) }
}

@Singleton
class SpeechStore @Inject constructor(
    private val prefs: DataStore<Preferences>,
    private val shared: PreferencesDataStore,
) {
    private val bookKey = stringPreferencesKey("speech_profiles")
    private val json = Json { ignoreUnknownKeys = true }
    private fun decode(raw: String?) = raw?.let { runCatching { json.decodeFromString<SpeechBook>(it) }.getOrNull() } ?: SpeechBook()
    val book = prefs.data.map { decode(it[bookKey]) }
    private fun secret(profile: SpeechProfile) = stringPreferencesKey("speech_key_" + digest(profile.scope))
    fun key(profile: SpeechProfile): Flow<String> = if (profile.provider == SpeechProvider.OPENAI) shared.openaiApiKey
        else prefs.data.map { it[secret(profile)].orEmpty() }

    suspend fun save(profile: SpeechProfile, key: String) {
        if (profile.provider == SpeechProvider.COMPATIBLE) validatedEndpoint(profile.endpoint)
        if (profile.provider == SpeechProvider.OPENAI) shared.setOpenaiApiKey(key.trim())
        prefs.edit {
            val old = decode(it[bookKey])
            val profiles = old.profiles.minus(profile.scope) + (profile.scope to profile)
            it[bookKey] = json.encodeToString(SpeechBook(profile, profiles))
            if (profile.provider != SpeechProvider.OPENAI) it[secret(profile)] = key.trim()
        }
    }

    fun catalog(scope: String) = prefs.data.map { it[stringPreferencesKey("speech_list_$scope")]?.let { raw ->
        runCatching { json.decodeFromString<List<String>>(raw) }.getOrNull()
    } }
    suspend fun cacheCatalog(scope: String, values: List<String>) {
        prefs.edit { it[stringPreferencesKey("speech_list_$scope")] = json.encodeToString(values) }
    }
}

class SpeechError(message: String, val retryAfterMs: Long = 0L, val inputTooLong: Boolean = false) : Exception(message)
