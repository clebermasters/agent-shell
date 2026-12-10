package com.agentshell.data.speech

import com.agentshell.data.model.ChatBlock
import com.agentshell.data.model.ChatMessage
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import com.agentshell.data.local.PreferencesDataStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import okhttp3.*
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.Base64

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class SpeechProviderTest {
    @Test fun replyTextPreservesCodeAndOmitsPrivateBlocks() {
        val message = ChatMessage("m", "assistant", "fallback", 0, blocks = listOf(
            ChatBlock("thinking", text = "secret"), ChatBlock("tool_result", text = "private"),
            ChatBlock("text", text = "**See** [guide](https://hidden.example)."), ChatBlock("text", text = "Use `git -n`.")))
        assertEquals("**See** [guide](https://hidden.example).\n\nUse `git -n`.", message.replyText())
        assertEquals("See guide.\n\nUse git -n.", speechText(message.replyText()))
        assertEquals("", message.copy(type = "user").replyText())
        assertEquals("fallback", message.copy(blocks = emptyList()).replyText())
    }

    @Test fun chunkingPreservesWordsAndUnicode() {
        val input = ("A paragraph with numbers 123. Next line! 😃\n\n").repeat(10)
        val segments = speechSegments(input, 55).toList()
        assertTrue(segments.size > 1)
        assertTrue(segments.all { it.length <= 55 && !it.last().isHighSurrogate() })
        assertEquals(input.filterNot(Char::isWhitespace), segments.joinToString("").filterNot(Char::isWhitespace))
    }

    @Test fun compatibleCatalogAndGenerationUseTheirOwnEndpointAndKey() = runBlocking {
        MockWebServer().use { server ->
            val api = SpeechApi()
            val p = SpeechProfile(SpeechProvider.COMPATIBLE, server.url("/v1").toString(), "tts-1", "test")
            server.enqueue(MockResponse().setBody("""{"data":[{"id":"tts-1"},{"id":"chat","output_modalities":["text"]}]}"""))
            assertEquals(listOf("tts-1"), api.models(p, "custom-key"))
            val listing = server.takeRequest()
            assertEquals("/v1/models", listing.path)
            assertEquals("Bearer custom-key", listing.getHeader("Authorization"))
            server.enqueue(MockResponse().setBody("""{"voices":[{"id":"test"},"sample"]}"""))
            assertEquals(listOf("test", "sample"), api.voices(p, "custom-key"))
            assertEquals("/v1/audio/voices?model=tts-1", server.takeRequest().path)
            server.enqueue(MockResponse().setBody("audio"))
            assertEquals("audio", api.synthesize(p, "", "hello").decodeToString())
            val speech = server.takeRequest()
            assertNull(speech.getHeader("Authorization"))
            assertFalse(JSONObject(speech.body.readUtf8()).has("instructions"))
            server.enqueue(MockResponse().setResponseCode(404))
            assertTrue(api.voices(p, "").isEmpty())
        }
    }

    @Test fun geminiPaginatesAndSeparatesReadingStyleFromPassage() = runBlocking {
        MockWebServer().use { server ->
            val http = OkHttpClient.Builder().addInterceptor { chain ->
                val original = chain.request()
                assertEquals("generativelanguage.googleapis.com", original.url.host)
                assertEquals("gemini-key", original.header("x-goog-api-key"))
                assertNull(original.header("Authorization"))
                val local = original.url.newBuilder().scheme("http").host(server.hostName).port(server.port).build()
                chain.proceed(original.newBuilder().url(local).build())
            }.build()
            val api = SpeechApi(http)
            val p = SpeechProfile.defaults(SpeechProvider.GEMINI)
            server.enqueue(MockResponse().setBody("""{"models":[{"name":"models/not-a-reader"}],"nextPageToken":"page2"}"""))
            server.enqueue(MockResponse().setBody("""{"models":[{"name":"models/gemini-3.8-flash-tts"}]}"""))
            assertEquals(listOf(p.model), api.models(p, "gemini-key"))
            server.takeRequest()
            assertEquals("page2", server.takeRequest().requestUrl!!.queryParameter("pageToken"))
            server.enqueue(MockResponse().setBody("""{"voices":[{"id":"voice_extra"}]}"""))
            assertTrue("voice_extra" in api.voices(p, "gemini-key"))
            server.takeRequest()
            server.enqueue(MockResponse().setBody("""{"steps":[{"type":"model_output","content":[{"type":"audio","mime_type":"audio/L16;rate=24000","data":"AAE="}]}]}"""))
            assertEquals("RIFF", api.synthesize(p, "gemini-key", "Is it Friday?").copyOf(4).decodeToString())
            val payload = JSONObject(server.takeRequest().body.readUtf8())
            val part = payload.getJSONArray("input").getJSONObject(0).getJSONArray("content").getJSONObject(0)
            assertEquals("Is it Friday?", part.getString("text"))
            assertEquals(p.instructions, part.getJSONArray("annotations").getJSONObject(0).getString("style"))
        }
    }

    @Test fun realtimeWaitsForCompletionAndWrapsPcmForAndroid() = runBlocking {
        MockWebServer().use { server ->
            val events = mutableListOf<JSONObject>()
            server.enqueue(MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
                override fun onOpen(ws: WebSocket, response: Response) {
                    ws.send("""{"type":"session.created"}""")
                }
                override fun onMessage(ws: WebSocket, text: String) {
                    val msg = JSONObject(text)
                    events += msg
                    if (msg.getString("type") == "session.update") ws.send("""{"type":"session.updated"}""") else {
                        ws.send("""{"type":"response.output_audio.delta","delta":"AQIDBA=="}""")
                        ws.send("""{"type":"response.done","response":{"status":"completed"}}""")
                    }
                }
                override fun onClosing(ws: WebSocket, code: Int, reason: String) { ws.close(code, null) }
            }))
            val bytes = realtimeSpeech(OkHttpClient(), Request.Builder().url(server.url("/v1/realtime")).build(), SpeechProfile(), "Hello?")
            assertEquals("RIFF", bytes.copyOf(4).decodeToString())
            assertArrayEquals(Base64.getDecoder().decode("AQIDBA=="), bytes.drop(44).toByteArray())
            assertTrue(events.first().getJSONObject("session").getString("instructions").contains(DEFAULT_READING_STYLE))
            assertEquals("Hello?", events.last().getJSONObject("response").getJSONArray("input").getJSONObject(0)
                .getJSONArray("content").getJSONObject(0).getString("text"))
        }
    }

    @Test fun updatingAnotherProviderNeverCopiesTheTranscriptionKey() = runBlocking {
        val dir = java.nio.file.Files.createTempDirectory("speech-store").toFile()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val prefs = PreferenceDataStoreFactory.create(scope = scope) { dir.resolve("test.preferences_pb") }
            val shared = PreferencesDataStore(prefs)
            shared.setOpenaiApiKey("existing-openai")
            val store = SpeechStore(prefs, shared)
            val a = SpeechProfile(SpeechProvider.COMPATIBLE, "https://a.example/v1", "reader", "voice-a")
            val b = a.copy(endpoint = "https://b.example/v1", voice = "voice-b")
            assertEquals("existing-openai", store.key(store.book.first().selected).first())
            assertEquals("", store.key(a).first())
            store.save(a, "key-a")
            assertEquals("", store.key(b).first())
            store.save(b, "key-b")
            assertEquals("key-a", store.key(a).first())
            assertEquals("existing-openai", shared.openaiApiKey.first())
            assertEquals(a, store.book.first().select(a.provider, a.endpoint))
            assertEquals(b, store.book.first().selected)
        } finally {
            scope.cancel()
            dir.deleteRecursively()
        }
    }

    @Test fun errorsAndRedirectsNeverForwardCredentialsToAnotherOrigin() = runBlocking {
        MockWebServer().use { origin -> MockWebServer().use { other ->
            val p = SpeechProfile.defaults(SpeechProvider.COMPATIBLE, origin.url("/v1").toString())
            origin.enqueue(MockResponse().setResponseCode(302).setHeader("Location", other.url("/models")))
            try { SpeechApi().models(p, "only-for-origin"); fail("Redirect followed") } catch (_: SpeechError) {}
            assertEquals(0, other.requestCount)
        } }
    }

    @Test fun failuresGiveAnActionWithoutEchoingProviderContent() {
        assertTrue(providerError(413, "").inputTooLong)
        assertTrue(providerError(429, "insufficient_quota").message!!.contains("billing"))
        assertEquals(17_000, providerError(429, "", "17").retryAfterMs)
        assertTrue(providerError(401, "private text").message!!.contains("key"))
        assertFalse(providerError(400, "private text").message!!.contains("private text"))
    }
}
