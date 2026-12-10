package com.agentshell.feature.speech

import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.agentshell.data.speech.*
import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.android.EntryPointAccessors
import dagger.hilt.components.SingletonComponent

@EntryPoint
@InstallIn(SingletonComponent::class)
internal interface ReadAloudEntryPoint {
    fun readAloud(): ReadAloud
}

@Composable
internal fun rememberReader(): ReadAloud {
    val context = LocalContext.current.applicationContext
    return remember(context) { EntryPointAccessors.fromApplication(context, ReadAloudEntryPoint::class.java).readAloud() }
}

@Composable
internal fun ReadAloudButton(conversation: String, messageId: String, text: String, streaming: Boolean) {
    if (streaming) {
        IconButton(onClick = {}, enabled = false, modifier = Modifier.size(36.dp)) {
            Icon(Icons.Default.VolumeUp, "Read aloud when reply finishes", modifier = Modifier.size(18.dp))
        }
        return
    }
    val reader = rememberReader()
    val id = remember(conversation, messageId, text) { speechCardId(conversation, messageId, text) }
    val state by reader.state.collectAsStateWithLifecycle()
    val phase = if (state.id == id) state.phase else SpeechPhase.IDLE
    var settings by remember { mutableStateOf(false) }
    var dismissedError by remember(id) { mutableStateOf(true) }
    val (icon, label) = when (phase) {
        SpeechPhase.GENERATING, SpeechPhase.LOADING -> Icons.Default.Close to "Cancel read aloud"
        SpeechPhase.PLAYING -> Icons.Default.Pause to "Pause read aloud"
        SpeechPhase.PAUSED -> Icons.Default.PlayArrow to "Resume read aloud"
        SpeechPhase.FAILED -> Icons.Default.ErrorOutline to "Read aloud error"
        else -> Icons.Default.VolumeUp to "Read aloud"
    }
    IconButton(onClick = {
        if (phase == SpeechPhase.FAILED) dismissedError = false else {
            dismissedError = false
            reader.card(id, text)
        }
    }, modifier = Modifier.size(36.dp)) {
        Icon(icon, contentDescription = label, modifier = Modifier.size(18.dp))
    }
    if (phase == SpeechPhase.FAILED && !dismissedError && !settings) {
        AlertDialog(onDismissRequest = { dismissedError = true }, title = { Text("Read aloud") },
            text = { Text(state.detail) }, confirmButton = {
                RetryButton(state.retryAt) { reader.card(id, text) }
            }, dismissButton = {
                TextButton(onClick = { dismissedError = true; settings = true }) { Text("Speech settings") }
            })
    }
    if (settings) ReadAloudSettings(reader) { settings = false }
}

@Composable
internal fun RetryButton(retryAt: Long, action: () -> Unit) {
    var ready by remember(retryAt) { mutableStateOf(System.currentTimeMillis() >= retryAt) }
    LaunchedEffect(retryAt) {
        kotlinx.coroutines.delay((retryAt - System.currentTimeMillis()).coerceAtLeast(0))
        ready = true
    }
    TextButton(onClick = action, enabled = ready) { Text("Retry") }
}
