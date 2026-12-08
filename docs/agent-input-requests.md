# Answering Claude Code and Codex questions from WebMux chat

When an agent asks a blocking question, Android opens the choices in the active chat. In a split layout, focus the chat pane or tap **Waiting for your answer**. You can dismiss the form and reopen it from the same button. **Question 1 of 1** means the current batch contains one question, which can have several choices. For a larger batch, **Next** advances to the next question and keeps the draft on the phone. **Review** shows the batch, and **Submit answers** returns it to the agent in the same turn. A later batch in that turn appears as a follow-up. [Interactive design preview](prototypes/agent-questions.html)

## Availability

| Session | How WebMux answers |
| --- | --- |
| Claude Code in tmux | The installed Claude question hook keeps a local callback open for up to an hour. The phone or native terminal can answer. Install the backend and its hooks together, then start a fresh Claude session. |
| Direct Codex Chat | The daemon handles the app-server’s native `item/tool/requestUserInput` callback. Approval requests keep their own controls. |
| Codex in tmux | A shared app-server on an identifiable, user-owned Unix socket can replay the outstanding callback. WebMux checks the active pane, thread and visible prompt again on submission. A standalone terminal or ambiguous match offers **Answer in terminal** when its active form is recognizable. |

Chat retains draft selections in memory across rotation and a WebSocket reconnect. A fresh snapshot must confirm the request before the phone can submit again. Android masks secret answers in the form and review. After a daemon restart, a Codex shared terminal can replay a live callback. Claude’s existing hook connection ends, so an already-open question may need a terminal answer. New questions can open new hook connections.

If Claude is waiting and Chat only offers **Answer in terminal**, WebMux detected the terminal form but has no callback for it. On Linux, deploy the built daemon and its matching hook with `./install.sh --skip-dependencies --binary backend-rust/target/release/agentshell-backend` from the repository root. For a form that was already open at installation time, **Split chat and terminal** shows the live form alongside chat. A fresh Claude session loads the installed hook.

## WebSocket messages

| Message | Behavior |
| --- | --- |
| `agent-input-snapshot` | A watch pushes the complete list of pending requests for its scope, including an empty list when the last one closes. Each request has an opaque ID, ordered questions and options, blocking state, follow-up and sending flags. A sequence orders snapshots within a daemon connection. |
| `get-agent-input` | Refreshes the snapshot for the current terminal binding, pane or direct Codex chat. Terminal chat advertises its scope in `chat-binding.questionScope`. |
| `submit-agent-input` | Accepts a scope, request ID, UUID submission ID and one answer per question. Selected indices refer to the immutable options on that request. The daemon validates the whole batch, reserves it once, and replies on the provider transport that issued it. |
| `get-agent-input-result` / `agent-input-result` | Looks up or reports `sending`, `submitted`, `rejected` or `unknown`. Submitted means the adapter handed the answers to the provider transport. If delivery is uncertain the client looks up the receipt without resending answers. The daemon retains up to 1,024 in-memory receipts. |

## Verification

Build the release daemon from `backend-rust` with `cargo build --release`. From the repository root, run these tests with the relevant provider CLI and tmux installed. Each starts a temporary daemon and a local model fixture, reconnects the client, and checks the values the model received for a two-question batch and a separate follow-up.

```bash
uv run --with websockets python scripts/test_agent_question_delivery.py claude
uv run --with websockets python scripts/test_agent_question_delivery.py claude --keyboard-first
uv run --with websockets python scripts/test_agent_question_delivery.py codex
uv run --with websockets python scripts/test_agent_question_delivery.py codex-terminal
```

For Android tap-through tests, use the fixture APK built with `-PuiPoc=true` and an isolated AVD named `agentshell-questions`. Pass `--android-serial emulator-PORT --apk /path/to/app-debug.apk` on the Claude test. Add `--saved-layout` to exercise a saved two-pane workspace, which uses a separate WebSocket. The default path opens Chat’s built-in terminal split.

## Behavior before this change

| Session | What WebMux can see | Where the interaction breaks |
| --- | --- | --- |
| Claude Code in tmux | The pane displays a question, numbered options and navigation. Claude’s JSONL can already contain the `AskUserQuestion` input while the form is open. The chat parser retains the tool input. | The activity classifier recognizes several approval phrases. The captured clarification form classified as `Unknown`. The lifecycle reader can continue reporting an in-progress turn. A tool block in history provides neither a live responder nor evidence the question is still open. |
| Direct Codex chat | The app-server emits `thread/status/changed` with `waitingOnUserInput`. WebMux maps this flag and `waitingOnApproval` to the same waiting indicator. | The next message is an inbound JSON-RPC request, `item/tool/requestUserInput`. WebMux handles three approval methods and returns `-32601` for this one. Replaying that error on the installed Codex cleared the pause and gave the model an empty answer map. |
| Codex terminal bound to Chat | WebMux identifies the conversation shown by the terminal and can deliver a normal chat message to its pane. Direct Codex chat starts a separate app-server process. | A thread ID identifies the conversation. To answer an existing runtime callback, WebMux also needs a live connection to the app-server instance that owns it. A normal chat send, saved transcript, or new app-server process cannot supply that callback. |

Before this change the Android activity bar rendered **Waiting for you**. It expired a snapshot after 15 seconds and showed connection loss separately. Pending permissions use a single dialog with permission option IDs. Neither model carries a batch of questions or a reply address. The Smart UI widget can illustrate this design, but its normal follow-up action starts a chat message. Sending a native answer requires the provider adapter. [Activity classifier](../backend-rust/src/chat_activity/terminal.rs) · [Lifecycle reader](../backend-rust/src/chat_activity/lifecycle.rs) · [Claude chat parser](../backend-rust/src/chat_log/claude_parser.rs) · [Codex client](../backend-rust/src/codex_app/client.rs) · [Android activity bar](../android-native/app/src/main/java/com/agentshell/feature/chat/AgentActivityBar.kt) · [Chat ViewModel](../android-native/app/src/main/java/com/agentshell/feature/chat/ChatViewModel.kt) · [Shared-daemon binding](codex-daemon-validation.md)

## Provider behavior observed during design

The model responses were synthetic and served on loopback. The CLI processes, tool execution, callbacks and tmux panes were real. Each run used a temporary home and project. Versions were Claude Code **2.1.337**, Codex **0.174.0** and tmux **3.8**.

- **Claude terminal.** A command hook matching exactly `PermissionRequest` / `AskUserQuestion` received both complete questions while the native form remained visible. The native user saw tabs for Layout, Theme and Submit, with choices for the current question. Answering through the hook closed the form. Answering through the keyboard while the hook was outstanding also worked. Both runs delivered the two selected answers to the model and continued in the same terminal. In the keyboard run a later conflicting hook reply produced no second tool result during observation. The hook supplied a session ID and prompt ID. This installed version omitted the tool-use ID from this hook event. [Claude permission request hook](https://code.claude.com/docs/en/hooks#permissionrequest)
- **An alternative Claude hook.** An exact `PreToolUse` matcher also received the whole batch, including the tool-use ID, and could answer it. This hook runs before Claude opens its form. Returning no decision allowed the native form to open, and the JSONL already contained the tool call while the question was still pending. Prefer the permission-prompt hook when both terminal and phone should be able to answer. [Claude pre-tool hook](https://code.claude.com/docs/en/hooks#pretooluse)
- **Claude with a host.** In stream-JSON mode, explicitly passing `--permission-prompt-tool stdio` delivered a `can_use_tool` control request for `AskUserQuestion`. The same probe with only `--permission-prompts host` reported the tool disabled on this version. Two choices submitted by exact question text reached the model. A separate multi-select probe returned both selected labels. This gives embedded Claude sessions an alternative to the terminal hook. [Claude Agent SDK user input](https://code.claude.com/docs/en/agent-sdk/user-input)
- **Codex direct.** In Plan mode, the native request carried `threadId`, `turnId`, `itemId`, two questions, descriptions, option labels and `isBlocking: true`. Answering the original RPC ID produced `serverRequest/resolved`, cleared `waitingOnUserInput`, and delivered both selected values by question ID. The negative control reproduced the empty answers described above. The resolution notification can also mean that the provider cleared a request, including on interruption. [Codex app-server events](https://developers.openai.com/codex/app-server/#events)
- **Codex with a shared daemon.** Two clients used one private Unix socket. A second client subscribed via `thread/resume` and independently answered the first client’s turn. This worked both before the question opened on an active thread and after it was already pending. Both clients received the resolution. A third run attached a real Codex TUI to the pending thread. It displayed **Question 1/2 (2 unanswered)**, then dismissed the form and displayed the agent’s continuation after the other client answered. The original terminal classifier returned `Unknown` for this captured Codex form as well. An attempted resume of a newly created thread before its first rollout returned `no rollout found`. Defer attachment until the owner has materialized the thread. Keep the reader active during resume so an incoming request can be handled regardless of the order of the resume response.
- **Batches and follow-ups.** With each provider, the fixture first asked two questions in one request. After receiving both answers it issued a new one-question request in the same turn. Both agents received the separate follow-up answer and completed. This distinguishes stepping through a form locally from waiting for a provider to decide its next question.

Rerun the two direct integrations, both Claude terminal answer paths and the Codex negative control from the repository root. The probe checks the content of the *next model request*, including the exact question-to-answer mapping. It requires Python 3, the corresponding CLI, tmux for the terminal cases, and the `zstd` executable if the Codex client compresses its HTTP request. [Probe source](../scripts/probe_agent_questions.py)

```bash
python3 scripts/probe_agent_questions.py claude
python3 scripts/probe_agent_questions.py claude --terminal hook
python3 scripts/probe_agent_questions.py claude --terminal keyboard
python3 scripts/probe_agent_questions.py codex
python3 scripts/probe_agent_questions.py codex --reject
```
