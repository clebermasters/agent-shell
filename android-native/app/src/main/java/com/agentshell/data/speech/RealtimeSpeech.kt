package com.agentshell.data.speech

import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.util.Base64
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

internal suspend fun realtimeSpeech(client: OkHttpClient, request: Request, profile: SpeechProfile, passage: String): ByteArray =
    withTimeoutOrNull(100_000) {
        suspendCancellableCoroutine { continuation ->
            val finished = AtomicBoolean()
            val pcm = ByteArrayOutputStream()
            val socket = client.newWebSocket(request, object : WebSocketListener() {
                fun fail(ws: WebSocket, error: SpeechError) {
                    if (!finished.compareAndSet(false, true)) return
                    ws.cancel()
                    continuation.resumeWithException(error)
                }

                override fun onMessage(webSocket: WebSocket, text: String) {
                    if (finished.get()) return
                    try {
                        val event = JSONObject(text)
                        when (event.optString("type")) {
                            "session.created" -> {
                                val format = obj("type" to "audio/pcm", "rate" to 24000)
                                val settings = obj("type" to "realtime", "output_modalities" to array("audio"),
                                    "instructions" to "$NARRATE\n${profile.instructions}",
                                    "audio" to obj("output" to obj("voice" to profile.voice, "format" to format)))
                                webSocket.send(obj("type" to "session.update", "session" to settings).toString())
                            }
                            "session.updated" -> {
                                val message = obj("type" to "message", "role" to "user", "content" to array(obj("type" to "input_text", "text" to passage)))
                                webSocket.send(obj("type" to "response.create", "response" to obj("conversation" to "none", "input" to array(message))).toString())
                            }
                            "response.output_audio.delta" -> {
                                val data = Base64.getDecoder().decode(event.getString("delta"))
                                if (pcm.size() + data.size > MAX_AUDIO_BYTES) throw SpeechError("The audio exceeded the size limit. Try a shorter passage.")
                                pcm.write(data)
                            }
                            "error" -> throw providerError(0, event.optJSONObject("error").toString())
                            "response.done" -> {
                                val result = event.getJSONObject("response")
                                if (result.optString("status") != "completed") throw providerError(0, result.optJSONObject("status_details").toString())
                                val audio = wav(pcm.toByteArray())
                                if (finished.compareAndSet(false, true)) {
                                    webSocket.close(1000, "Done")
                                    continuation.resume(audio)
                                }
                            }
                        }
                    } catch (e: Exception) {
                        fail(webSocket, e as? SpeechError ?: SpeechError("OpenAI returned unreadable audio. Retry the preview."))
                    }
                }

                override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                    val error = response?.use { providerError(it.code, runCatching { it.peekBody(8192).string() }.getOrDefault(""), it.header("Retry-After")) }
                    fail(webSocket, error ?: SpeechError("OpenAI's audio connection was interrupted. Check the network and retry."))
                }
                override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                    webSocket.close(code, null)
                    fail(webSocket, SpeechError("OpenAI closed the connection before finishing the audio. Retry."))
                }
            })
            continuation.invokeOnCancellation { finished.set(true); socket.cancel() }
        }
    } ?: throw SpeechError("OpenAI took too long to generate the audio. Retry.")
