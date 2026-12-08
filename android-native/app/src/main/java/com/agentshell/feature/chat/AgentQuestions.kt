package com.agentshell.feature.chat

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewmodel.compose.viewModel
import java.util.UUID
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.launch

internal data class AgentChoice(val label: String, val description: String)
internal data class AgentQuestion(
    val id: String, val prompt: String, val header: String, val options: List<AgentChoice>,
    val multiple: Boolean, val other: Boolean, val secret: Boolean,
)
internal data class AgentRequest(val id: String, val questions: List<AgentQuestion>, val blocking: Boolean, val sending: Boolean, val followUp: Boolean)
internal data class QuestionDraft(val selected: Set<Int> = emptySet(), val custom: Boolean = false, val text: String = "") {
    fun complete(q: AgentQuestion): Boolean {
        val typed = custom || q.options.isEmpty()
        val count = selected.size + if (typed) 1 else 0
        return count > 0 && (q.multiple || count == 1) && (!typed || text.isNotBlank())
    }
    fun payload(q: AgentQuestion) = mapOf("selected" to selected.sorted(),
        "text" to text.takeIf { custom || q.options.isEmpty() })
}

internal fun parseAgentRequests(message: Map<String, Any?>): List<AgentRequest> =
    (message["requests"] as? List<*>).orEmpty().mapNotNull { raw ->
        val request = raw as? Map<*, *> ?: return@mapNotNull null
        val id = request["requestId"] as? String ?: return@mapNotNull null
        val questions = (request["questions"] as? List<*>)?.map { entry ->
            val q = entry as? Map<*, *> ?: return@mapNotNull null
            val options = (q["options"] as? List<*>).orEmpty().map { value ->
                val option = value as? Map<*, *> ?: return@mapNotNull null
                AgentChoice(option["label"] as? String ?: return@mapNotNull null, option["description"] as? String ?: "")
            }
            AgentQuestion(q["id"] as? String ?: return@mapNotNull null, q["question"] as? String ?: return@mapNotNull null,
                q["header"] as? String ?: "", options, q["multiSelect"] == true, q["isOther"] == true, q["isSecret"] == true)
        }.orEmpty()
        if (questions.isEmpty()) null else AgentRequest(id, questions, request["isBlocking"] != false, request["sending"] == true, request["followUp"] == true)
    }

internal class AgentQuestionState : ViewModel() {
    var requests by mutableStateOf(emptyList<AgentRequest>())
    var open by mutableStateOf<String?>(null)
    var message by mutableStateOf<String?>(null)
    val drafts = mutableStateMapOf<Pair<String,String>, QuestionDraft>()
    val pages = mutableStateMapOf<String, Int>()
    // Store only opaque delivery identities. The choices and secret text stay in memory.
    val tickets = mutableStateMapOf<String,String>()
    private val presented = mutableSetOf<String>()
    fun show(id: String) {
        presented.add(id)
        open = id
        message = null
    }
    fun showUnseenBlockingQuestion() {
        if (open == null) requests.firstOrNull { it.blocking && !it.sending && it.id !in presented }?.let { show(it.id) }
    }
    fun snapshot(next: List<AgentRequest>) {
        val ids = next.map { it.id }.toSet()
        if (open !in ids) open = null
        presented.retainAll(ids)
        drafts.keys.toList().filter { it.first !in ids }.forEach(drafts::remove)
        pages.keys.toList().filter { it !in ids }.forEach(pages::remove)
        requests = next
    }
}

@Composable
internal fun AgentQuestions(
    sessionKey: String, scope: String?, connected: Boolean, generation: Long, serverUrl: String?,
    packets: Flow<Map<String, Any?>>, send: (Map<String, Any?>, String) -> Boolean,
    terminalQuestion: Boolean = false, onTerminal: (() -> Unit)? = null, serverKey: String? = serverUrl?.substringBefore('?'),
    autoOpen: Boolean = true,
) {
    if (scope == null) {
        if (terminalQuestion && onTerminal != null && connected) TextButton(onClick = onTerminal) { Text("Answer in terminal") }
        return
    }
    val state: AgentQuestionState = viewModel(key = "agent-questions/$serverKey/$sessionKey/$scope")
    var fresh by remember(scope, serverUrl, generation, connected) { mutableStateOf(false) }
    val liveSend by rememberUpdatedState(send)
    LaunchedEffect(state, packets, connected, generation, serverUrl, scope) {
        if (!connected || serverUrl == null) return@LaunchedEffect
        var sequence = -1L
        launch(start = CoroutineStart.UNDISPATCHED) {
            packets.collect { event ->
                if (event["scope"] == scope) when (event["type"]) {
                    "agent-input-snapshot" -> {
                        val next = (event["sequence"] as? Number)?.toLong() ?: 0L
                        if (next >= sequence) {
                            sequence = next
                            state.snapshot(parseAgentRequests(event))
                            fresh = true
                        }
                    }
                    "agent-input-result" -> {
                        val id = event["requestId"] as? String
                        if (id != null && state.tickets[id] == event["submissionId"] && event["status"] != "sending") {
                            state.tickets.remove(id)
                            state.message = when (event["status"]) {
                                "submitted" -> "Answers submitted"
                                "rejected" -> event["error"] as? String ?: "Question closed"
                                else -> "Delivery unknown. Check the agent before submitting again."
                            }
                        }
                    }
                }
            }
        }
        // Terminal bindings advertise support. A direct chat discovers the
        // capability from the daemon's snapshot, including on older clients.
        if (!scope.startsWith("codex:") || state.requests.isNotEmpty()) {
            liveSend(mapOf("type" to "get-agent-input", "scope" to scope), serverUrl)
        }
    }
    LaunchedEffect(state, fresh, autoOpen, state.requests, state.open) {
        if (fresh && connected && autoOpen) state.showUnseenBlockingQuestion()
    }
    // Reconcile lost acknowledgements after rotation or a reconnect. Never replay an answer.
    val pending = state.tickets.toMap()
    LaunchedEffect(state, pending, fresh, serverUrl) {
        if (!fresh || pending.isEmpty() || serverUrl == null) return@LaunchedEffect
        repeat(6) {
            delay(if (it == 0) 300 else 2000)
            pending.forEach { (id, ticket) ->
                liveSend(mapOf("type" to "get-agent-input-result", "scope" to scope,
                    "requestId" to id, "submissionId" to ticket), serverUrl)
            }
        }
    }
    state.requests.forEach { request ->
        TextButton(onClick = { state.show(request.id) }, modifier = Modifier.fillMaxWidth()) {
            val label = when {
                !connected || !fresh -> "Reconnecting"
                request.sending || request.id in state.tickets -> "Sending answers"
                request.blocking -> "Waiting for your answer"
                else -> "Question available"
            }
            Text("$label · ${request.questions.size} " + if (request.questions.size == 1) "question" else "questions")
        }
    }
    if (state.requests.isEmpty() && terminalQuestion && onTerminal != null && connected) {
        TextButton(onClick = onTerminal) { Text("Answer in terminal") }
    }
    state.message?.let { message ->
        TextButton(onClick = { state.message = null }) { Text(message) }
    }
    val request = state.requests.firstOrNull { it.id == state.open } ?: return
    val page = state.pages[request.id] ?: 0
    val q = request.questions.getOrNull(page)
    val locked = !fresh || !connected || request.sending || request.id in state.tickets
    fun draft(question: AgentQuestion) = state.drafts[request.id to question.id] ?: QuestionDraft()
    AlertDialog(
        onDismissRequest = { state.open = null },
        properties = DialogProperties(securePolicy = if (request.questions.any { it.secret }) SecureFlagPolicy.SecureOn else SecureFlagPolicy.Inherit),
        title = {
            val title = if (q == null) "Review answers" else "Question ${page + 1} of ${request.questions.size}"
            Text(if (request.followUp) "Follow-up · $title" else title)
        },
        text = {
            key(request.id, page) {
                Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    if (q == null) {
                        request.questions.forEach { item ->
                            val answer = draft(item)
                            Text(item.prompt, style = MaterialTheme.typography.titleSmall)
                            Text(if (item.secret) "Hidden answer" else
                                (answer.selected.sorted().map { item.options[it].label } + listOfNotNull(
                                    answer.text.takeIf { answer.custom || item.options.isEmpty() })).joinToString(", "))
                        }
                    } else {
                        Text(q.prompt, style = MaterialTheme.typography.titleMedium)
                        if (q.multiple) Text("Select all that apply", style = MaterialTheme.typography.bodySmall)
                        val d = draft(q)
                        val key = request.id to q.id
                        q.options.forEachIndexed { index, option ->
                            ChoiceRow(option, index in d.selected, q.multiple, !locked) {
                                val choices = when {
                                    !q.multiple -> setOf(index)
                                    index in d.selected -> d.selected - index
                                    else -> d.selected + index
                                }
                                state.drafts[key] = d.copy(selected = choices, custom = q.multiple && d.custom)
                            }
                        }
                        if (q.options.isNotEmpty() && q.other) {
                            ChoiceRow(AgentChoice("Other", ""), d.custom, q.multiple, !locked) {
                                state.drafts[key] = d.copy(custom = !d.custom, selected = if (q.multiple) d.selected else emptySet())
                            }
                        }
                        if (d.custom || q.options.isEmpty()) OutlinedTextField(d.text, { state.drafts[key] = d.copy(text = it) },
                            modifier = Modifier.fillMaxWidth(), enabled = !locked, label = { Text("Your answer") },
                            keyboardOptions = if (q.secret) KeyboardOptions(keyboardType = KeyboardType.Password, autoCorrect = false) else KeyboardOptions.Default,
                            visualTransformation = if (q.secret) PasswordVisualTransformation() else VisualTransformation.None)
                    }
                }
            }
        },
        dismissButton = {
            TextButton(onClick = { if (page > 0) state.pages[request.id] = page - 1 else state.open = null }) {
                Text(if (page > 0) "Back" else "Close")
            }
        },
        confirmButton = {
            TextButton(enabled = !locked && (q?.let { draft(it).complete(it) } ?: request.questions.all { draft(it).complete(it) }), onClick = {
                if (q != null) state.pages[request.id] = page + 1
                else if (serverUrl != null) {
                    val ticket = UUID.randomUUID().toString()
                    val payload = request.questions.associate { it.id to draft(it).payload(it) }
                    if (liveSend(mapOf("type" to "submit-agent-input", "scope" to scope, "requestId" to request.id,
                            "submissionId" to ticket, "answers" to payload), serverUrl)) {
                        state.tickets[request.id] = ticket
                    } else state.message = "Connection unavailable"
                }
            }) { Text(when { !connected -> "Offline"; request.sending || request.id in state.tickets -> "Sending…"
                q == null -> "Submit answers"; page + 1 == request.questions.size -> "Review"; else -> "Next" }) }
        },
    )
}

@Composable
private fun ChoiceRow(option: AgentChoice, selected: Boolean, multiple: Boolean, enabled: Boolean, change: () -> Unit) {
    Row(Modifier.fillMaxWidth().toggleable(selected, enabled, role = if (multiple) Role.Checkbox else Role.RadioButton,
        onValueChange = { change() }).heightIn(min = 48.dp), verticalAlignment = Alignment.CenterVertically) {
        if (multiple) Checkbox(selected, onCheckedChange = null) else RadioButton(selected, onClick = null)
        Column(Modifier.padding(start = 10.dp)) {
            Text(option.label)
            if (option.description.isNotBlank()) Text(option.description, style = MaterialTheme.typography.bodySmall)
        }
    }
}
