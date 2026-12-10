package com.agentshell.feature.splitscreen

import android.Manifest
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.agentshell.data.model.TranscriptionJob
import com.agentshell.data.services.TranscriptionQueueService.PendingResult
import java.util.UUID

/** The caller keys this control to a pane and its destination. Leaving that destination ends capture. */
@Composable
internal fun PaneDictationButton(
    label: String,
    enabled: Boolean,
    modifier: Modifier = Modifier,
    onRecordingStarted: () -> Unit = {},
    onTranscript: (String) -> Boolean,
) {
    val services = rememberSplitScreenServices()
    val audio = services.audioService()
    val queue = services.transcriptionQueue()
    val prefs = services.preferences()
    val context = LocalContext.current
    val apiKey by prefs.openaiApiKey.collectAsStateWithLifecycle(initialValue = null)
    val owner = remember { UUID.randomUUID().toString() }
    val micBusy by audio.isRecording.collectAsStateWithLifecycle()
    val recording = micBusy && audio.isRecordingFor(owner)
    var transcribing by remember { mutableStateOf(false) }
    var failure by remember { mutableStateOf<PendingResult.Failed?>(null) }
    val insert by rememberUpdatedState(onTranscript)
    val canRecord by rememberUpdatedState(enabled && apiKey != null)
    val started by rememberUpdatedState(onRecordingStarted)

    fun notify(message: String) = Toast.makeText(context, message, Toast.LENGTH_SHORT).show()
    fun start() {
        if (!canRecord) return
        if (audio.startRecording(owner) == null) notify("Microphone unavailable") else started()
    }
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) start() else notify("Allow microphone access to dictate")
    }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    DisposableEffect(lifecycle, audio, owner) {
        fun cancelCapture() {
            if (audio.isRecordingFor(owner)) audio.cancelRecording(owner)
        }
        val observer = LifecycleEventObserver { _, event -> if (event == Lifecycle.Event.ON_STOP) cancelCapture() }
        lifecycle.addObserver(observer)
        onDispose {
            lifecycle.removeObserver(observer)
            cancelCapture()
        }
    }
    LaunchedEffect(queue, owner) {
        queue.resultEvents.collect { result ->
            if (result.source != TranscriptionJob.Source.SPLIT_PANE || result.sourceSessionId != owner) return@collect
            transcribing = false
            when (result) {
                is PendingResult.Success -> when {
                    result.text.isBlank() -> notify("No speech detected")
                    !insert(result.text) -> notify("The pane is unavailable. Dictate again when it reconnects.")
                    else -> Unit
                }
                is PendingResult.Failed -> failure = result
            }
        }
    }
    val description = when {
        recording -> "Stop dictation in $label"
        transcribing -> "Transcribing in $label"
        else -> "Dictate in $label"
    }
    FilledTonalIconButton(
        modifier = modifier.semantics { contentDescription = description },
        enabled = recording || (canRecord && !transcribing && !micBusy),
        onClick = {
            if (recording) {
                val path = audio.stopRecording(owner)
                if (path == null) notify("Record for a moment before stopping")
                else {
                    transcribing = true
                    queue.enqueue(path, apiKey.orEmpty(), TranscriptionJob.Source.SPLIT_PANE, owner)
                }
            } else if (audio.hasPermission()) start()
            else permission.launch(Manifest.permission.RECORD_AUDIO)
        },
    ) {
        if (transcribing) CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
        else Icon(if (recording) Icons.Default.Stop else Icons.Default.Mic, contentDescription = null)
    }

    failure?.let { result ->
        val dismiss = { queue.dismissJob(result.jobId); failure = null }
        AlertDialog(
            onDismissRequest = dismiss,
            title = { Text("Transcription failed") },
            text = { Text(result.error) },
            confirmButton = {
                if (queue.jobs.value.any { it.id == result.jobId }) TextButton(onClick = {
                    failure = null
                    transcribing = true
                    queue.retryJob(result.jobId, apiKey.orEmpty())
                }) { Text("Retry") }
            },
            dismissButton = { TextButton(onClick = dismiss) { Text("Dismiss") } },
        )
    }
}

// Terminal input is literal typing. A line break or control byte from speech must not press Enter.
private val terminalControls = Regex("[\\p{Cc}\\p{Zl}\\p{Zp}]+")
internal fun terminalDictationText(text: String): String = text.replace(terminalControls, " ").trim()
