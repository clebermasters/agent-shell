package com.agentshell.feature.speech

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.agentshell.data.speech.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

private data class Catalog(val values: List<String> = emptyList(), val loaded: Boolean = false, val loading: Boolean = true,
    val error: String? = null, val retryAt: Long = 0)

@Composable
private fun catalog(reader: ReadAloud, scope: String, enabled: Boolean, refresh: Int, load: suspend () -> List<String>): Catalog {
    var state by remember(scope) { mutableStateOf(Catalog()) }
    LaunchedEffect(scope, enabled, refresh) {
        if (!enabled) { state = Catalog(loading = false); return@LaunchedEffect }
        val cached = reader.store.catalog(scope).first()
        state = Catalog(cached.orEmpty(), loaded = cached != null)
        try {
            val result = load()
            reader.store.cacheCatalog(scope, result)
            state = Catalog(result, true, false)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            state = Catalog(cached.orEmpty(), cached != null, false, (e as? SpeechError)?.message ?: "Unexpected catalog response. Check the endpoint.",
                System.currentTimeMillis() + ((e as? SpeechError)?.retryAfterMs ?: 0))
        }
    }
    return state
}

@Composable
internal fun ReadAloudSettings(reader: ReadAloud = rememberReader(), dismiss: () -> Unit) {
    val book by reader.store.book.collectAsStateWithLifecycle(initialValue = null)
    val saved = book ?: return
    var draft by remember { mutableStateOf(saved.selected) }
    var endpoint by remember(draft.scope) { mutableStateOf(draft.endpoint) }
    var keyText by remember(draft.scope) { mutableStateOf("") }
    var appliedKey by remember(draft.scope) { mutableStateOf<String?>(null) }
    var issue by remember { mutableStateOf<String?>(null) }
    var saving by remember { mutableStateOf(false) }
    var picker by remember(draft.scope) { mutableStateOf("") }
    var modelRefresh by remember { mutableIntStateOf(0) }
    var voiceRefresh by remember { mutableIntStateOf(0) }
    val coroutine = rememberCoroutineScope()
    val audio by reader.state.collectAsStateWithLifecycle()
    val preview = audio.takeIf { it.id == PREVIEW_ID }
    val compatible = draft.provider == SpeechProvider.COMPATIBLE
    val endpointReady = !compatible || (endpoint.isNotBlank() && endpoint == draft.endpoint)
    LaunchedEffect(draft.scope) {
        reader.store.key(draft).distinctUntilChanged().collect { key -> keyText = key; appliedKey = key }
    }
    DisposableEffect(reader) { onDispose { if (reader.state.value.id == PREVIEW_ID) reader.stop() } }
    val key = appliedKey.orEmpty()
    val canLoad = appliedKey != null && endpointReady && (key.isNotBlank() || compatible)
    val identity = remember(draft.scope, key) { digest(draft.scope, key) }
    val models = catalog(reader, digest(identity, "models"), canLoad, modelRefresh) { reader.api.models(draft, key) }
    val voices = catalog(reader, digest(identity, "voices", draft.model), canLoad && draft.model.isNotBlank(), voiceRefresh) { reader.api.voices(draft, key) }
    val modelMissing = !compatible && models.loaded && models.error == null && !models.loading && draft.model !in models.values
    val voiceMissing = !compatible && voices.loaded && voices.error == null && !voices.loading && draft.voice !in voices.values
    val validChoice = endpointReady && appliedKey != null && draft.model.isNotBlank() && draft.voice.isNotBlank() &&
        (key != keyText.trim() || (!modelMissing && !voiceMissing))
    LaunchedEffect(draft, keyText) {
        if (reader.state.value.id == PREVIEW_ID && reader.state.value.phase == SpeechPhase.FAILED) reader.stop()
    }
    fun close() { if (!saving) dismiss() }

    Dialog(onDismissRequest = ::close) {
        Surface(shape = MaterialTheme.shapes.large) {
            Column(Modifier.fillMaxWidth().padding(16.dp).imePadding()) {
                Text("Read aloud", style = MaterialTheme.typography.titleLarge)
                Column(Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("Choose how AI-generated speech reads your replies.", style = MaterialTheme.typography.bodySmall)
                    Choice("Provider", draft.provider.label) { picker = "Provider" }
                    if (compatible) {
                        OutlinedTextField(endpoint, { endpoint = it; issue = null }, label = { Text("Speech API base URL") }, placeholder = { Text("https://host/v1") }, singleLine = true)
                        if (!endpointReady) TextButton(onClick = {
                            try { draft = saved.select(SpeechProvider.COMPATIBLE, validatedEndpoint(endpoint)); endpoint = draft.endpoint; issue = null }
                            catch (e: SpeechError) { issue = e.message }
                        }) { Text("Use endpoint") }
                    }
                    if (endpointReady) {
                        OutlinedTextField(keyText, { keyText = it }, modifier = Modifier.fillMaxWidth(), singleLine = true,
                            label = { Text(if (draft.provider == SpeechProvider.OPENAI) "OpenAI key · shared with transcription" else "Provider API key") },
                            visualTransformation = PasswordVisualTransformation())
                        if (keyText.trim() != appliedKey) TextButton(onClick = { appliedKey = keyText.trim() }) { Text("Load models with this key") }
                        Choice("Model", draft.model) {
                            if (!models.loading && System.currentTimeMillis() >= models.retryAt) modelRefresh++
                            picker = "Model"
                        }
                        CatalogStatus("models", models) { modelRefresh++ }
                        if (modelMissing) Text("Saved model unavailable. Choose an available model.", color = MaterialTheme.colorScheme.error)
                        if (compatible) OutlinedTextField(draft.model, { draft = draft.copy(model = it.trim()) }, label = { Text("Model ID") }, singleLine = true)
                        Choice("Voice", draft.voice) { picker = "Voice" }
                        CatalogStatus("voices", voices) { voiceRefresh++ }
                        if (voiceMissing) Text("Saved voice unavailable. Choose another voice.", color = MaterialTheme.colorScheme.error)
                        if (compatible) OutlinedTextField(draft.voice, { draft = draft.copy(voice = it.trim()) }, label = { Text("Voice ID") }, singleLine = true)
                    }
                    if (compatible && !draft.fixedStyle) {
                        Row(verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                            Checkbox(checked = draft.sendInstructions, onCheckedChange = { draft = draft.copy(sendInstructions = it) })
                            Text("Send reading instructions")
                        }
                    }
                    OutlinedTextField(draft.instructions, { draft = draft.copy(instructions = it) }, enabled = draft.supportsStyle,
                        modifier = Modifier.fillMaxWidth(), label = { Text("Reading instructions") }, minLines = 2, maxLines = 5)
                    if (draft.supportsStyle) TextButton(onClick = { draft = draft.copy(instructions = DEFAULT_READING_STYLE) }) { Text("Restore default") }
                    else Text("The provider will use its default reading style.")
                    val running = preview?.phase in listOf(SpeechPhase.GENERATING, SpeechPhase.LOADING, SpeechPhase.PLAYING, SpeechPhase.PAUSED)
                    if (running) TextButton(onClick = reader::stop) { Text("Stop test") }
                    else if (preview?.phase == SpeechPhase.FAILED) RetryButton(preview.retryAt) { reader.preview(draft, keyText.trim()) }
                    else OutlinedButton(onClick = { reader.preview(draft, keyText.trim()) }, enabled = validChoice) { Text("Test voice") }
                    when (preview?.phase) {
                        SpeechPhase.GENERATING, SpeechPhase.LOADING -> Text("Preparing sample…")
                        SpeechPhase.PLAYING -> Text("Playing sample")
                        SpeechPhase.FINISHED -> Text("Voice test complete")
                        SpeechPhase.FAILED -> Text(preview.detail, color = MaterialTheme.colorScheme.error)
                        else -> Unit
                    }
                    issue?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                    TextButton(onClick = ::close, enabled = !saving) { Text("Cancel") }
                    Button(enabled = !saving && validChoice, onClick = {
                        saving = true
                        coroutine.launch {
                            try { reader.store.save(draft, keyText); dismiss() }
                            catch (e: CancellationException) { throw e }
                            catch (_: Exception) { issue = "Could not save speech settings. Check the endpoint and retry." }
                            finally { saving = false }
                        }
                    }) { Text("Save") }
                }
            }
        }
    }
    if (picker.isNotBlank()) {
        val options = when (picker) {
            "Provider" -> SpeechProvider.entries.map { it.label }
            "Model" -> models.values
            else -> voices.values
        }
        AlertDialog(onDismissRequest = { picker = "" }, title = { Text("Choose ${picker.lowercase()}") },
            text = {
                if (options.isEmpty()) {
                    val current = if (picker == "Model") models else voices
                    Text(current.error ?: if (current.loading) "Loading…" else if (!canLoad) "Enter the API key and load the catalog." else "No options returned by this provider.")
                } else LazyColumn { items(options) { option ->
                    TextButton(onClick = {
                        draft = when (picker) {
                            "Provider" -> saved.select(SpeechProvider.entries.first { it.label == option })
                            "Model" -> draft.copy(model = option)
                            else -> draft.copy(voice = option)
                        }
                        issue = null
                        picker = ""
                    }, modifier = Modifier.fillMaxWidth()) { Text(option) }
                } }
            }, confirmButton = { TextButton(onClick = { picker = "" }) { Text("Close") } })
    }
}

@Composable
private fun Choice(label: String, value: String, click: () -> Unit) {
    OutlinedButton(onClick = click, modifier = Modifier.fillMaxWidth()) { Text("$label · ${value.ifBlank { "Choose" }}") }
}

@Composable
private fun CatalogStatus(name: String, state: Catalog, retry: () -> Unit) {
    if (state.error != null) {
        Text("Loading $name failed. ${state.error}" + if (state.loaded) " Showing saved list." else "", color = MaterialTheme.colorScheme.error)
        RetryButton(state.retryAt, retry)
    } else if (state.loading) LinearProgressIndicator(Modifier.fillMaxWidth())
}
