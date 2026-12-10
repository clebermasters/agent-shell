package com.agentshell.data.speech

import android.content.Context
import com.agentshell.data.services.AudioPlayerManager
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import java.io.File
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton

const val PREVIEW_ID = "speech:preview"
private const val CACHE_BYTES = 96L * 1024 * 1024
private const val SAMPLE = "This is your AgentShell voice. Your next reply will sound like this."

fun speechCardId(conversation: String, message: String, text: String) = "speech:" + digest(conversation, message, text)

enum class SpeechPhase { IDLE, GENERATING, LOADING, PLAYING, PAUSED, FINISHED, FAILED }
data class SpeechState(val id: String = "", val phase: SpeechPhase = SpeechPhase.IDLE, val detail: String = "", val retryAt: Long = 0)

@Singleton
class ReadAloud @Inject constructor(
    @ApplicationContext context: Context,
    val store: SpeechStore,
    val api: SpeechApi,
    private val player: AudioPlayerManager,
) {
    private val root = File(context.cacheDir, "reply-speech")
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var generation: Job? = null
    private var activeDirectory: File? = null
    private val mutable = MutableStateFlow(SpeechState())
    val state = mutable.asStateFlow()

    init {
        scope.launch {
            player.state.collect { audio ->
                val current = mutable.value
                if (current.id.isEmpty() || current.phase == SpeechPhase.FAILED) return@collect
                if (audio.activeAudioId != current.id) {
                    generation?.cancel()
                    mutable.value = SpeechState()
                } else if (audio.error != null) {
                    val failed = activeDirectory
                    if (failed != null) withContext(Dispatchers.IO) { File(failed, "complete").delete() }
                    if (mutable.value.id == current.id) mutable.value = current.copy(phase = SpeechPhase.FAILED, detail = "Playing audio: ${audio.error}")
                } else if (current.phase != SpeechPhase.GENERATING) {
                    val phase = when {
                        audio.ended -> SpeechPhase.FINISHED
                        audio.isPlaying -> SpeechPhase.PLAYING
                        audio.isBuffering || current.phase == SpeechPhase.LOADING -> SpeechPhase.LOADING
                        else -> SpeechPhase.PAUSED
                    }
                    mutable.value = current.copy(phase = phase)
                    if (phase == SpeechPhase.FINISHED) releaseTransient()
                }
            }
        }
    }

    private fun releaseTransient() {
        val dir = activeDirectory ?: return
        if (dir.name.startsWith("transient-")) {
            activeDirectory = null
            scope.launch(Dispatchers.IO) { dir.deleteRecursively() }
        }
    }

    fun stop() {
        generation?.cancel()
        val id = mutable.value.id
        mutable.value = SpeechState()
        if (id.isNotBlank() && player.state.value.activeAudioId == id) player.stop()
        releaseTransient()
    }

    fun card(id: String, markdown: String) {
        val current = mutable.value
        if (current.id == id) when (current.phase) {
            SpeechPhase.GENERATING, SpeechPhase.LOADING -> return stop()
            SpeechPhase.PLAYING -> return player.pause()
            SpeechPhase.PAUSED -> return player.resume()
            else -> Unit
        }
        start(id, markdown, null, null)
    }

    fun preview(profile: SpeechProfile, key: String) = start(PREVIEW_ID, SAMPLE, profile, key)

    private fun start(id: String, source: String, draft: SpeechProfile?, draftKey: String?) {
        if (mutable.value.id == id && System.currentTimeMillis() < mutable.value.retryAt) return
        stop()
        val ticket = player.reserve(id)
        activeDirectory = null
        mutable.value = SpeechState(id, SpeechPhase.GENERATING)
        generation = scope.launch {
            try {
                val profile = draft ?: store.book.first().selected
                val key = draftKey ?: store.key(profile).first()
                val files = withContext(Dispatchers.IO) {
                    val text = speechText(source)
                    if (text.isBlank()) throw SpeechError("This reply contains no readable text.")
                    val cacheKey = digest(id, text, profile.scope, profile.model, profile.voice, profile.instructions.takeIf { profile.supportsStyle }.orEmpty())
                    render(profile, key, text, cacheKey, id == PREVIEW_ID)
                }
                ensureActive()
                activeDirectory = files.first().parentFile
                mutable.value = SpeechState(id, SpeechPhase.LOADING)
                player.playReserved(ticket, files.map { it.toURI().toString() })
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                ensureActive()
                val error = e as? SpeechError ?: SpeechError("Could not prepare the audio. Check the provider settings and available storage.")
                mutable.value = SpeechState(id, SpeechPhase.FAILED, "Generating speech: ${error.message}", System.currentTimeMillis() + error.retryAfterMs)
            }
        }
    }

    private suspend fun render(profile: SpeechProfile, key: String, text: String, cacheKey: String, preview: Boolean): List<File> {
        root.mkdirs()
        var directory = File(root, if (preview) "transient-${UUID.randomUUID()}" else cacheKey)
        val marker = File(directory, "complete")
        if (!preview && marker.isFile) {
            val files = directory.listFiles { f -> f.extension == "audio" }?.sortedBy { it.name }.orEmpty()
            if (files.isNotEmpty() && files.all { it.length() > 0 }) {
                directory.setLastModified(System.currentTimeMillis())
                return files
            }
        }
        val temp = File(root, "part-${UUID.randomUUID()}")
        check(temp.mkdir())
        try {
            prune(directory)
            var index = 0
            suspend fun synthesizeSegment(segment: String) {
                currentCoroutineContext().ensureActive()
                val bytes = try {
                    api.synthesize(profile, key, segment)
                } catch (e: SpeechError) {
                    if (!e.inputTooLong || segment.length < 32) throw e
                    // A compatible provider can impose a smaller limit than its catalog advertises.
                    for (shorter in speechSegments(segment, segment.length / 2)) synthesizeSegment(shorter)
                    return
                }
                File(temp, (index++).toString().padStart(7, '0') + ".audio").writeBytes(bytes)
            }
            for (segment in speechSegments(text, 1600)) synthesizeSegment(segment)
            currentCoroutineContext().ensureActive()
            if (!preview && temp.listFiles().orEmpty().sumOf(File::length) > CACHE_BYTES) {
                directory = File(root, "transient-${UUID.randomUUID()}")
            }
            File(temp, "complete").writeText("")
            if (directory.exists()) directory.deleteRecursively()
            check(temp.renameTo(directory))
            prune(directory)
            return directory.listFiles { f -> f.extension == "audio" }!!.sortedBy { it.name }
        } finally {
            temp.deleteRecursively()
        }
    }

    private fun prune(keep: File) {
        val entries = root.listFiles().orEmpty()
        var size = keep.walkTopDown().filter(File::isFile).sumOf(File::length)
        for (dir in entries.sortedByDescending(File::lastModified)) {
            if (dir == keep) continue
            if (dir.name.startsWith("part-")) {
                if (dir.lastModified() < System.currentTimeMillis() - 86_400_000) dir.deleteRecursively()
                continue
            }
            val bytes = dir.walkTopDown().filter(File::isFile).sumOf(File::length)
            if (dir.name.startsWith("transient-") || size + bytes > CACHE_BYTES) dir.deleteRecursively()
            else size += bytes
        }
    }
}
