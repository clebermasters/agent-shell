# Android chat read-aloud plan

Add a small speaker button beside **Copy** on assistant replies. A tap reads the selected card using the voice configured in **Settings → Read aloud**. The speech provider is independent of the agent that wrote the reply, so the same selection works for Claude Code, Codex, and other agents.

## 1. Connect speech providers

Start with OpenAI, selected by default. Resolve its credential through `PreferencesDataStore.openaiApiKey`, the same value Android passes to `WhisperService` for transcription. Read the current value when making a request so changing the key takes effect in both features. Run speech generation on demand from Android. It needs the selected reply and outbound network access, with no microphone or active terminal attachment.

Each speech provider lists models, returns voices and reading-style capabilities for a model, and converts text into playable audio. The provider handles authentication, request format, audio decoding, and input limits. Keep credentials scoped to their provider and endpoint. Switching providers must never send the saved OpenAI key to another host.

| Provider | Implementation |
| --- | --- |
| OpenAI | Discover accessible model IDs with `GET /v1/models`. Default to `gpt-realtime-2.1-mini` and `marin` when available. Open a text-input, audio-output Realtime session for the narration. Send the reading instructions separately from the card text, collect the audio, and close the session on completion or cancellation. OpenAI schedules the older Speech API models for shutdown on January 6, 2027. [Models API](https://developers.openai.com/api/reference/resources/models/methods/list) · [Realtime voices and audio](https://developers.openai.com/api/docs/guides/realtime-conversations) · [Deprecation schedule](https://developers.openai.com/api/docs/deprecations) |
| Other OpenAI-compatible speech services | Offer a custom endpoint with its own credential. Support services exposing a models list and a compatible speech-generation endpoint. Allow an explicit model or voice ID when a service omits capability or voice metadata. Validate the choice with **Test voice**. |
| Providers with a different protocol | Add a small native adapter behind the same three operations. Use Gemini as the second concrete provider to verify that the interface handles a different authentication scheme, voice catalog, and audio response without changing chat or settings. [Gemini models](https://ai.google.dev/api/models) · [Gemini speech generation](https://ai.google.dev/gemini-api/docs/speech-generation) |

## 2. Build Settings → Read aloud

- Show **Provider**, **Model**, **Voice**, **Reading instructions**, **Restore default**, and **Test voice**. Remember model and voice per provider. Label the preview as AI-generated speech.
- Automatically request the provider's model list whenever the settings section or model picker opens, and after the provider, endpoint, or saved key changes. Coalesce overlapping requests and discard late results from the previous provider. Use API capability metadata when available. OpenAI's list exposes basic model records, so match returned IDs to documented audio-output families. Refresh the voices when the model changes. Prefer the provider's voice API when available and use its documented per-model voices otherwise. [OpenAI model records](https://developers.openai.com/api/reference/resources/models/methods/list) · [OpenAI Realtime voices](https://developers.openai.com/api/docs/guides/realtime-conversations)
- Keep the last successful list visible during refresh. Label it as cached if refresh fails and offer **Retry**. If the saved model or voice disappears from a successful refresh, explain what changed and ask the user to choose a replacement. For models without reading-style controls, disable the instructions field with a short explanation and preserve the user's draft.
- The editable default is **“Read the text in its original language. Use a clear, conversational voice at a moderate pace. Pause briefly between paragraphs and list items. Preserve names, numbers, and technical terms.”** Keep the instruction to narrate the supplied text faithfully separate from the editable style. A question in a card should sound like a question and should never start a new exchange.
- **Test voice** makes a fresh synthesis request using the settings currently on screen, including unsaved edits. Use a fixed sample such as “This is your AgentShell voice. Your next reply will sound like this.” Play it through the same player as a card. Show success only once playback starts.

## 3. Add the player action to every assistant card

Extract the visible-reply text selection from `CopyMessageButton`. Use it in the normal and expanded headers in `MessageBubble.kt` and the compact split-screen card in `ChatPanelContent.kt`. Read assistant text blocks in display order, with the existing fallback for older plain-text messages. Omit thinking, tool calls, attachments, and widget payloads. Preserve the clipboard's Markdown. For speech, remove formatting markers, read link labels, and preserve inline code, commands, and numbers.

Enable **Read aloud** when a reply finishes and contains readable text. While generating, the button offers **Cancel**. During playback it offers **Pause** and **Resume**. Starting another card or the settings preview takes over playback. Use one shared controller around the existing Media3 `AudioPlayerManager` so the same card shows matching state across views. Surface player initialization and decoding failures as well as provider failures.

Split long replies at paragraph or sentence boundaries within each provider's limits and play the segments in order. Keep completed audio in a bounded, app-private cache so replay can work offline without a second synthesis charge. Scope entries to the conversation and message, exact spoken text, provider/endpoint, model, voice, and instructions. Cancel pending segments when the user stops or switches cards, and discard incomplete files.

## 4. Make failures actionable and verify the result

Show the failure beside **Test voice** or on the originating message card. Say whether the app was loading models, generating speech, or playing audio. For an invalid key, offer **Open API key settings**. For a restricted or removed model, offer **Choose another model**. Distinguish exhausted quota from a temporary rate limit, honor a supplied retry delay, and offer **Retry** for a timeout. If the provider returns empty or unplayable audio, report that explicitly. For example, “OpenAI returned no audio for this reply. Try again or test a different voice in Settings.” Diagnostics may include the provider, status code, and request ID. Omit credentials and message contents.

### Acceptance checks

- An existing transcription user can hear a reply using OpenAI without entering the key again. Changing to a different provider uses only its own credentials.
- Opening the picker queries the API. Cover an empty list, a removed model, offline cached results, two providers returning results out of order, and a model without style support.
- A settings preview audibly reflects a voice or style change. A card containing a question, a command, or a number reads the supplied text faithfully. A preview bypasses the replay cache.
- Exercise normal, expanded, and split Android chat. Cover a streaming reply becoming eligible, long replies, cancellation, replay, and two cards tapped in quick succession.
- Use mock provider responses for repeatable failure tests. Finish with an audible device test for OpenAI and a second provider using a short sample.
