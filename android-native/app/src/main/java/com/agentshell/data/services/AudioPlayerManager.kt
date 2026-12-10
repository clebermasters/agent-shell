package com.agentshell.data.services

import android.content.ComponentName
import android.content.Context
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import com.agentshell.core.service.AudioPlaybackService
import com.agentshell.data.local.PreferencesDataStore
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import javax.inject.Inject
import javax.inject.Singleton

data class AudioPlaybackState(
    val activeAudioId: String? = null,
    val isPlaying: Boolean = false,
    val isBuffering: Boolean = false,
    val positionMs: Long = 0L,
    val durationMs: Long = 0L,
    val ended: Boolean = false,
    val error: String? = null,
)

@Singleton
class AudioPlayerManager @Inject constructor(
    @ApplicationContext private val context: Context,
    private val preferencesDataStore: PreferencesDataStore,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private val _state = MutableStateFlow(AudioPlaybackState())
    val state: StateFlow<AudioPlaybackState> = _state.asStateFlow()

    private var controller: MediaController? = null
    private var positionPollJob: Job? = null

    private var connection: CompletableDeferred<MediaController>? = null
    private var generation = 0L

    fun connect() {
        if (connection != null) return
        val ready = CompletableDeferred<MediaController>()
        connection = ready
        val token = SessionToken(
            context,
            ComponentName(context, AudioPlaybackService::class.java),
        )
        val future = MediaController.Builder(context, token).buildAsync()
        future.addListener({
            try {
                val result = future.get()
                controller = result
                attachPlayerListener()
                startPositionPolling()
                ready.complete(result)
            } catch (e: Exception) {
                connection = null
                ready.completeExceptionally(e)
            }
        }, androidx.core.content.ContextCompat.getMainExecutor(context))
    }

    // Reserve playback before an asynchronous download so a later tap always wins.
    fun reserve(audioId: String): Long {
        stop()
        _state.value = AudioPlaybackState(activeAudioId = audioId, isBuffering = true)
        return generation
    }

    fun play(audioId: String, audioUrl: String) {
        val ticket = reserve(audioId)
        scope.launch {
            val position = preferencesDataStore.getAudioPosition(audioId)
            playReserved(ticket, listOf(audioUrl), position)
        }
    }

    suspend fun playReserved(ticket: Long, urls: List<String>, position: Long = 0L) {
        if (ticket != generation) return
        try {
            connect()
            val ctrl = controller ?: connection?.await() ?: error("Player unavailable")
            if (ticket != generation) return
            ctrl.setMediaItems(urls.map(MediaItem::fromUri), 0, position)
            ctrl.prepare()
            ctrl.play()
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (_: Exception) {
            if (ticket == generation) _state.update { it.copy(isBuffering = false, error = "Could not start the Android audio player. Retry playback.") }
        }
    }

    fun resume() { controller?.play() }

    fun pause() {
        controller?.pause()
        saveCurrentPosition()
    }

    fun stop() {
        generation++
        saveCurrentPosition()
        controller?.stop()
        controller?.clearMediaItems()
        _state.update { AudioPlaybackState() }
    }

    fun seekTo(fraction: Float) {
        val duration = _state.value.durationMs
        if (duration > 0) controller?.seekTo((fraction * duration).toLong())
    }

    private fun saveCurrentPosition() {
        val audioId = _state.value.activeAudioId ?: return
        if (audioId.startsWith("speech:") || _state.value.ended) return
        val posMs = _state.value.positionMs
        scope.launch { preferencesDataStore.setAudioPosition(audioId, posMs) }
    }

    private fun attachPlayerListener() {
        controller?.addListener(object : Player.Listener {
            override fun onPlayerError(error: PlaybackException) {
                _state.update { it.copy(isPlaying = false, isBuffering = false, error = "Android could not play this audio. Test a different voice or model.") }
            }

            override fun onIsPlayingChanged(isPlaying: Boolean) {
                _state.update { it.copy(isPlaying = isPlaying) }
                if (!isPlaying) saveCurrentPosition()
            }

            override fun onPlaybackStateChanged(playbackState: Int) {
                val buffering = playbackState == Player.STATE_BUFFERING
                val dur = controller?.duration?.coerceAtLeast(0L) ?: 0L
                _state.update { it.copy(isBuffering = buffering, durationMs = dur) }
                if (playbackState == Player.STATE_ENDED) {
                    val id = _state.value.activeAudioId ?: return
                    if (!id.startsWith("speech:")) scope.launch { preferencesDataStore.setAudioPosition(id, 0L) }
                    _state.update { it.copy(isPlaying = false, positionMs = 0L, ended = true) }
                }
            }
        })
    }

    private fun startPositionPolling() {
        positionPollJob?.cancel()
        positionPollJob = scope.launch {
            while (isActive) {
                delay(200)
                val ctrl = controller ?: continue
                if (ctrl.isPlaying) {
                    _state.update { it.copy(positionMs = ctrl.currentPosition) }
                }
            }
        }
    }
}
