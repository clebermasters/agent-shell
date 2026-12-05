use std::collections::HashMap;
use std::process::Stdio;
use std::sync::Arc;

use chrono::{TimeZone, Utc};
use serde::Deserialize;
use serde_json::{self as sj, json};
use std::path::Path;
use tokio::io::{AsyncBufReadExt, AsyncWriteExt, BufReader};
use tokio::process::{Child, ChildStderr, ChildStdin, Command};
use tokio::sync::{mpsc, Mutex, RwLock};

use crate::acp::session::{CreateSessionResult, ListSessionsResult, SessionInfo};
use crate::chat_log::{ChatMessage, ContentBlock};
use crate::types::PermissionOption;

enum RpcResponse {
    Value(sj::Value),
    Spool(tempfile::NamedTempFile),
}
#[derive(Deserialize)]
struct RpcEnvelopeHeader { id:Option<u64>, method:Option<String>, error:Option<RpcResponseError> }
#[derive(Deserialize)]
struct RpcResponseError { message:String }
type RequestCallback = Box<dyn FnOnce(Result<RpcResponse, String>) + Send + 'static>;
struct PendingRequest {
    callback: RequestCallback,
    history: bool,
}
struct PendingGuard {
    pending: Arc<Mutex<HashMap<u64, PendingRequest>>>,
    id: u64,
}
impl Drop for PendingGuard {
    fn drop(&mut self) {
        if let Ok(mut pending) = self.pending.try_lock() {
            pending.remove(&self.id);
        } else if let Ok(runtime) = tokio::runtime::Handle::try_current() {
            let pending = self.pending.clone();
            let id = self.id;
            runtime.spawn(async move {
                pending.lock().await.remove(&id);
            });
        }
    }
}

const CODEX_PROVIDER: &str = "codex";
const CODEX_YOLO_APPROVAL_POLICY: &str = "never";
const CODEX_YOLO_SANDBOX: &str = "danger-full-access";

pub struct CodexAppClient {
    child: Arc<Mutex<Option<Child>>>,
    stdin: Arc<Mutex<Option<ChildStdin>>>,
    request_id: Arc<Mutex<u64>>,
    pending: Arc<Mutex<HashMap<u64, PendingRequest>>>,
    known_sessions: Arc<Mutex<HashMap<String, SessionInfo>>>,
    event_tx: mpsc::Sender<CodexEvent>,
    initialized: Arc<RwLock<bool>>,
    pending_permission_requests: Arc<Mutex<HashMap<String, PendingPermissionRequest>>>,
    permission_request_seq: Arc<Mutex<u64>>,
}

#[derive(Debug, Clone)]
pub enum CodexEvent {
    Activity {
        session_id: String,
        status: crate::chat_activity::ActivityStatus,
        detail: String,
        turn_id: Option<String>,
    },
    SessionUpdate {
        session_id: String,
        update: CodexSessionUpdate,
    },
    ArchivedMessage {
        session_id: String,
        message: ChatMessage,
    },
    PermissionRequest {
        request_id: String,
        session_id: String,
        tool: String,
        command: String,
        options: Vec<PermissionOption>,
    },
    PromptDone {
        session_id: String,
        stop_reason: String,
        total_tokens: usize,
    },
    Error {
        message: String,
    },
}

#[derive(Debug, Clone)]
pub enum CodexSessionUpdate {
    AgentMessageChunk {
        content: String,
        is_thinking: bool,
    },
    ToolCall {
        tool_call_id: String,
        title: String,
        kind: String,
        status: String,
        raw_input: Option<sj::Value>,
    },
    ToolResult {
        tool_call_id: String,
        status: String,
        output: String,
    },
}

#[derive(Debug, Clone)]
enum PendingPermissionRequest {
    CommandExecution {
        jsonrpc_request_id: sj::Value,
    },
    FileChange {
        jsonrpc_request_id: sj::Value,
    },
    Permissions {
        jsonrpc_request_id: sj::Value,
        requested_permissions: sj::Value,
    },
}

impl CodexAppClient {
    pub fn new(event_tx: mpsc::Sender<CodexEvent>) -> Self {
        Self {
            child: Arc::new(Mutex::new(None)),
            stdin: Arc::new(Mutex::new(None)),
            request_id: Arc::new(Mutex::new(1)),
            pending: Arc::new(Mutex::new(HashMap::new())),
            known_sessions: Arc::new(Mutex::new(HashMap::new())),
            event_tx,
            initialized: Arc::new(RwLock::new(false)),
            pending_permission_requests: Arc::new(Mutex::new(HashMap::new())),
            permission_request_seq: Arc::new(Mutex::new(1)),
        }
    }

    pub async fn start(&mut self) -> Result<sj::Value, String> {
        tracing::info!("Starting Codex app-server client");

        let mut child = Command::new("codex")
            .arg("app-server")
            .args(["-c", "features.default_mode_request_user_input=true"])
            // Keep app-server away from user shell startup hooks. Codex direct
            // sessions can invoke shell tools, and inheriting BASH_ENV/ENV here
            // can trigger recursive third-party shell wrappers before the model
            // has even started working.
            .env("BASH_ENV", "/dev/null")
            .env("ENV", "/dev/null")
            .env_remove("PROMPT_COMMAND")
            .stdout(Stdio::piped())
            .stdin(Stdio::piped())
            .stderr(Stdio::piped())
            .kill_on_drop(true)
            .spawn()
            .map_err(|e| format!("Failed to spawn codex app-server: {e}"))?;

        let stdout = child.stdout.take().ok_or("Failed to capture stdout")?;
        let stdin = child.stdin.take().ok_or("Failed to capture stdin")?;
        let stderr = child.stderr.take().ok_or("Failed to capture stderr")?;

        {
            let mut child_guard = self.child.lock().await;
            *child_guard = Some(child);
        }
        // Pending callbacks must only ever write to the process that issued them.
        self.stdin = Arc::new(Mutex::new(Some(stdin)));

        self.spawn_reader_task(stdout);
        spawn_stderr_drain_task(stderr, "Codex app-server");

        let init_result = self
            .send_request_value(
                "initialize",
                json!({
                    "clientInfo": {
                        "name": "webmux",
                        "version": env!("CARGO_PKG_VERSION"),
                    },
                    "capabilities": {
                        "experimentalApi": true,
                    }
                }),
            )
            .await?;

        self.send_notification("initialized", None).await?;
        *self.initialized.write().await = true;

        Ok(init_result)
    }

    pub async fn list_sessions(&self) -> Result<ListSessionsResult, String> {
        let mut sessions = Vec::new();
        let mut cursor: Option<String> = None;

        loop {
            let params = json!({
                "limit": 100u32,
                "cursor": cursor,
            });

            let response = self
                .send_request_typed::<ThreadListResponse>("thread/list", params)
                .await?;
            sessions.extend(response.data.into_iter().map(map_thread_summary_to_session));

            match response.next_cursor {
                Some(next) if !next.is_empty() => cursor = Some(next),
                _ => break,
            }
        }

        let known_sessions = self.known_sessions.lock().await;
        for session in known_sessions.values() {
            if sessions
                .iter()
                .all(|existing| existing.session_id != session.session_id)
            {
                sessions.push(session.clone());
            }
        }

        sessions.sort_by(|left, right| right.updated_at.cmp(&left.updated_at));
        Ok(ListSessionsResult {
            sessions,
            next_cursor: None,
        })
    }

    pub async fn create_session(&self, cwd: &str) -> Result<CreateSessionResult, String> {
        let response = self
            .send_request_typed::<ThreadStartResponse>(
                "thread/start",
                codex_thread_start_params(cwd),
            )
            .await?;

        self.remember_thread_summary(&response.thread).await;

        Ok(CreateSessionResult {
            session_id: external_session_id(&response.thread.id),
            models: Some(crate::acp::session::ModelsInfo {
                current_model_id: response.model,
                available_models: Vec::new(),
            }),
            modes: None,
        })
    }

    pub async fn resume_session(
        &self,
        session_id: &str,
        cwd: &str,
    ) -> Result<CreateSessionResult, String> {
        let raw_id = decode_external_session_id(session_id).1;
        if self.is_thread_loaded(&raw_id).await? {
            return Ok(CreateSessionResult {
                session_id: external_session_id(&raw_id),
                models: None,
                modes: None,
            });
        }

        let response = self
            .send_request_typed::<ThreadResumeResponse>(
                "thread/resume",
                codex_thread_resume_params(&raw_id, cwd),
            )
            .await?;

        self.remember_thread_summary(&response.thread).await;

        Ok(CreateSessionResult {
            session_id: external_session_id(&response.thread.id),
            models: Some(crate::acp::session::ModelsInfo {
                current_model_id: response.model,
                available_models: Vec::new(),
            }),
            modes: None,
        })
    }

    pub async fn fork_session(
        &self,
        session_id: &str,
        cwd: &str,
    ) -> Result<CreateSessionResult, String> {
        let raw_id = decode_external_session_id(session_id).1;
        let response = self
            .send_request_typed::<ThreadForkResponse>(
                "thread/fork",
                codex_thread_fork_params(&raw_id, cwd),
            )
            .await?;

        self.remember_thread_summary(&response.thread).await;

        Ok(CreateSessionResult {
            session_id: external_session_id(&response.thread.id),
            models: Some(crate::acp::session::ModelsInfo {
                current_model_id: response.model,
                available_models: Vec::new(),
            }),
            modes: None,
        })
    }

    pub async fn send_prompt(&self, session_id: &str, message: &str) -> Result<sj::Value, String> {
        let raw_id = decode_external_session_id(session_id).1;
        self.send_request_value("turn/start", codex_turn_start_params(&raw_id, message))
            .await
    }

    pub async fn read_thread_snapshot(
        &self,
        session_id: &str,
    ) -> Result<tempfile::NamedTempFile, String> {
        let raw_id = decode_external_session_id(session_id).1;
        match self.send_request_response("thread/read", json!({"threadId":raw_id,"includeTurns":true})).await {
            Ok(RpcResponse::Spool(file)) => Ok(file),
            Ok(RpcResponse::Value(value)) => {
                let mut file=tempfile::NamedTempFile::new().map_err(|e|e.to_string())?;
                serde_json::to_writer(file.as_file_mut(), &json!({"result":value})).map_err(|e|e.to_string())?;
                Ok(file)
            }
            Err(error) if error.contains("is not materialized yet; includeTurns is unavailable before first user message") => {
                let mut file=tempfile::NamedTempFile::new().map_err(|e|e.to_string())?;
                serde_json::to_writer(file.as_file_mut(), &json!({"result":{"thread":{"turns":[]}}})).map_err(|e|e.to_string())?;
                Ok(file)
            }
            Err(error)=>Err(error),
        }
    }

    pub async fn respond_to_permission(
        &self,
        request_id: &str,
        option_id: &str,
    ) -> Result<sj::Value, String> {
        let pending = {
            let mut guard = self.pending_permission_requests.lock().await;
            guard.remove(request_id)
        }
        .ok_or_else(|| format!("Unknown Codex permission request: {request_id}"))?;

        let option_id = option_id.to_lowercase();
        let envelope = match pending {
            PendingPermissionRequest::CommandExecution {
                jsonrpc_request_id, ..
            } => {
                let decision = if option_id.contains("deny")
                    || option_id.contains("decline")
                    || option_id.contains("cancel")
                {
                    "decline"
                } else {
                    "accept"
                };
                json!({
                    "id": jsonrpc_request_id,
                    "method": "item/commandExecution/requestApproval",
                    "response": {
                        "decision": decision,
                    }
                })
            }
            PendingPermissionRequest::FileChange {
                jsonrpc_request_id, ..
            } => {
                let decision = if option_id.contains("deny")
                    || option_id.contains("decline")
                    || option_id.contains("cancel")
                {
                    "decline"
                } else {
                    "accept"
                };
                json!({
                    "id": jsonrpc_request_id,
                    "method": "item/fileChange/requestApproval",
                    "response": {
                        "decision": decision,
                    }
                })
            }
            PendingPermissionRequest::Permissions {
                jsonrpc_request_id,
                requested_permissions,
            } => {
                let permissions = if option_id.contains("deny")
                    || option_id.contains("decline")
                    || option_id.contains("cancel")
                {
                    json!({})
                } else {
                    requested_permissions
                };
                json!({
                    "id": jsonrpc_request_id,
                    "method": "item/permissions/requestApproval",
                    "response": {
                        "permissions": permissions,
                        "scope": "turn",
                    }
                })
            }
        };

        self.write_value(&envelope).await?;
        Ok(json!({ "ok": true }))
    }

    pub async fn is_initialized(&self) -> bool {
        *self.initialized.read().await
    }

    async fn remember_thread_summary(&self, thread: &ThreadSummary) {
        let session = map_thread_summary_to_session(thread.clone());
        self.known_sessions
            .lock()
            .await
            .insert(session.session_id.clone(), session);
    }

    pub async fn get_session_cwd(&self, session_id: &str) -> Option<String> {
        let (_, raw_id) = decode_external_session_id(session_id);
        let keys = [session_id.to_string(), external_session_id(&raw_id)];
        let sessions = self.known_sessions.lock().await;
        keys.iter()
            .find_map(|key| sessions.get(key).map(|session| session.cwd.clone()))
    }

    async fn is_thread_loaded(&self, raw_thread_id: &str) -> Result<bool, String> {
        let mut cursor: Option<String> = None;

        loop {
            let params = json!({
                "limit": 100u32,
                "cursor": cursor,
            });

            let response = self
                .send_request_typed::<ThreadLoadedListResponse>("thread/loaded/list", params)
                .await?;

            if response
                .data
                .iter()
                .any(|thread_id| thread_id == raw_thread_id)
            {
                return Ok(true);
            }

            match response.next_cursor {
                Some(next) if !next.is_empty() => cursor = Some(next),
                _ => return Ok(false),
            }
        }
    }

    pub async fn close(&mut self) {
        let mut child_guard = self.child.lock().await;
        if let Some(ref mut child) = child_guard.take() {
            let _ = child.kill().await;
        }
    }

    fn spawn_reader_task(&self, stdout: tokio::process::ChildStdout) {
        let stdin = self.stdin.clone();
        let pending = self.pending.clone();
        let event_tx = self.event_tx.clone();
        let initialized = self.initialized.clone();
        let permission_requests = self.pending_permission_requests.clone();
        let permission_request_seq = self.permission_request_seq.clone();

        tokio::spawn(async move {
            let mut reader = BufReader::new(stdout);

            let mut questions = crate::agent_input::codex::Calls::default();
            let question_stdin = stdin.clone();
            let answer: crate::agent_input::codex::Writer = Arc::new(move |frame| {
                let stdin = question_stdin.clone();
                Box::pin(async move { write_value_to_stdin(&stdin, &frame).await.is_ok() })
            });

            while let Ok(Some(response)) = read_rpc_line(&mut reader).await {
                let value =
                    match response {
                        RpcResponse::Value(value) => value,
                        RpcResponse::Spool(file) => {
                            let header = serde_json::from_reader::<_, RpcEnvelopeHeader>(
                                std::io::BufReader::new(match file.reopen() {
                                    Ok(f) => f,
                                    Err(_) => continue,
                                }),
                            );
                            if let Ok(RpcEnvelopeHeader {
                                id: Some(id),
                                method: None,
                                error,
                            }) = header
                            {
                                let request = pending.lock().await.remove(&id);
                                if let Some(request) = request {
                                    if let Some(error) = error {
                                        (request.callback)(Err(error.message));
                                    } else if request.history {
                                        (request.callback)(Ok(RpcResponse::Spool(file)));
                                    } else {
                                        let result = file
                                            .reopen()
                                            .map_err(|e| e.to_string())
                                            .and_then(|f| {
                                                serde_json::from_reader::<_, sj::Value>(
                                                    std::io::BufReader::new(f),
                                                )
                                                .map_err(|e| e.to_string())
                                            })
                                            .map(|mut v| RpcResponse::Value(v["result"].take()));
                                        (request.callback)(result);
                                    }
                                }
                                continue;
                            }
                            if file
                                .as_file()
                                .metadata()
                                .map(|m| m.len() > crate::history::INLINE_RECORD_BYTES as u64)
                                .unwrap_or(false)
                            {
                                if let Ok(Some((session_id, message))) =
                                    archive_large_notification(file.path())
                                {
                                    let _ = event_tx
                                        .send(CodexEvent::ArchivedMessage {
                                            session_id,
                                            message,
                                        })
                                        .await;
                                    continue;
                                }
                            }
                            match file.reopen().ok().and_then(|f| {
                                serde_json::from_reader(std::io::BufReader::new(f)).ok()
                            }) {
                                Some(v) => v,
                                None => continue,
                            }
                        }
                    };
                /* Messages are logged by type, never by history body. */
                match questions.event(&value, None, &answer) {
                    Ok(true) => continue,
                    Err(_) => {
                        if let Some(id) = value.get("id") {
                            let _ = answer(json!({"id":id,"error":{"code":-32602,"message":"Invalid question request"}})).await;
                        }
                        continue;
                    }
                    Ok(false) => {}
                }
                if is_response_message(&value) {
                    handle_response_message(value, &pending).await;
                    continue;
                }

                if let Some(method) = value
                    .get("method")
                    .and_then(sj::Value::as_str)
                    .map(str::to_string)
                {
                    if value.get("id").is_some() {
                        handle_server_request(
                            value,
                            &method,
                            &stdin,
                            &permission_requests,
                            &permission_request_seq,
                            &event_tx,
                        )
                        .await;
                    } else {
                        handle_notification(&method, value, &event_tx).await;
                    }
                }
            }

            {
                let mut pending = pending.lock().await;
                for (_, callback) in pending.drain() {
                    (callback.callback)(Err("Codex app-server exited".to_string()));
                }
            }
            *initialized.write().await = false;
            crate::chat_activity::invalidate_provider("codex:");
            tracing::warn!("Codex app-server reader task ended");
        });
    }

    async fn send_request_value(
        &self,
        method: &str,
        params: sj::Value,
    ) -> Result<sj::Value, String> {
        match self.send_request_response(method, params).await? {
            RpcResponse::Value(value) => Ok(value),
            RpcResponse::Spool(file) => file
                .reopen()
                .map_err(|e| e.to_string())
                .and_then(|f| {
                    serde_json::from_reader::<_, sj::Value>(std::io::BufReader::new(f))
                        .map_err(|e| e.to_string())
                })
                .map(|mut v| v["result"].take()),
        }
    }

    async fn send_request_response(
        &self,
        method: &str,
        params: sj::Value,
    ) -> Result<RpcResponse, String> {
        let id = {
            let mut guard = self.request_id.lock().await;
            let id = *guard;
            *guard += 1;
            id
        };

        tracing::debug!(
            "Codex app-server request id={} method={} params={}",
            id,
            method,
            params
        );

        let (tx, rx) = tokio::sync::oneshot::channel();
        {
            let mut pending = self.pending.lock().await;
            pending.insert(
                id,
                PendingRequest {
                    history: method == "thread/read",
                    callback: Box::new(move |result| {
                        let _ = tx.send(result);
                    }),
                },
            );
        }

        let _cleanup = PendingGuard {
            pending: self.pending.clone(),
            id,
        };
        if let Err(err) = self
            .write_value(&json!({
                "jsonrpc": "2.0",
                "id": id,
                "method": method,
                "params": params,
            }))
            .await
        {
            let mut pending = self.pending.lock().await;
            pending.remove(&id);
            return Err(err);
        }

        tokio::select! {
            result = rx => {
                match result {
                    Ok(Ok(value)) => Ok(value),
                    Ok(Err(err)) => Err(err),
                    Err(_) => Err("Codex response channel closed".to_string()),
                }
            }
            _ = tokio::time::sleep(tokio::time::Duration::from_secs(120)) => {
                let mut pending = self.pending.lock().await;
                pending.remove(&id);
                Err(format!("Codex request timed out: {method}"))
            }
        }
    }

    async fn send_request_typed<T: for<'de> Deserialize<'de>>(
        &self,
        method: &str,
        params: sj::Value,
    ) -> Result<T, String> {
        let value = self.send_request_value(method, params).await?;
        serde_json::from_value(value)
            .map_err(|e| format!("Failed to parse Codex {method} response: {e}"))
    }

    async fn send_notification(
        &self,
        method: &str,
        params: Option<sj::Value>,
    ) -> Result<(), String> {
        let mut value = json!({
            "jsonrpc": "2.0",
            "method": method,
        });
        if let Some(params) = params {
            value["params"] = params;
        }
        self.write_value(&value).await
    }

    async fn write_value(&self, value: &sj::Value) -> Result<(), String> {
        write_value_to_stdin(&self.stdin, value).await
    }
}

/// Spool large NDJSON envelopes before parsing them. This avoids retaining a
/// String + Value + cloned Value + complete typed thread on a Tokio worker.
async fn read_rpc_line<R: tokio::io::AsyncRead + Unpin>(
    reader: &mut BufReader<R>,
) -> std::io::Result<Option<RpcResponse>> {
    use std::io::Write;
    let mut memory = Vec::new();
    let mut disk: Option<tempfile::NamedTempFile> = None;
    loop {
        let buffer = reader.fill_buf().await?;
        if buffer.is_empty() {
            if memory.is_empty() && disk.is_none() {
                return Ok(None);
            }
            return Err(std::io::Error::new(
                std::io::ErrorKind::UnexpectedEof,
                "Incomplete Codex RPC envelope",
            ));
        }
        let end = buffer.iter().position(|&b| b == b'\n');
        let count = end.map(|n| n + 1).unwrap_or(buffer.len());
        if disk.is_none() && memory.len() + count > 64 * 1024 {
            let mut file = tempfile::NamedTempFile::new()?;
            file.write_all(&memory)?;
            memory.clear();
            disk = Some(file);
        }
        if let Some(file) = disk.as_mut() {
            file.write_all(&buffer[..count])?;
        } else {
            memory.extend_from_slice(&buffer[..count]);
        }
        reader.consume(count);
        if end.is_some() {
            break;
        }
    }
    if let Some(file) = disk {
        Ok(Some(RpcResponse::Spool(file)))
    } else {
        match serde_json::from_slice(&memory) {
            Ok(value) => Ok(Some(RpcResponse::Value(value))),
            Err(error) => {
                tracing::warn!(bytes=memory.len(),%error,"Skipping invalid Codex RPC message");
                Ok(Some(RpcResponse::Value(sj::Value::Null)))
            }
        }
    }
}

fn archive_large_notification(path: &Path) -> anyhow::Result<Option<(String, ChatMessage)>> {
    use crate::history::JsonFile;
    use std::io::{Read, Seek};
    let mut json = JsonFile::open(path)?;
    let root = json.root()?;
    let Some(method) = json.field(root, "method")? else {
        return Ok(None);
    };
    if json.decode::<String>(method)? != "item/completed" {
        return Ok(None);
    }
    let params = json
        .field(root, "params")?
        .ok_or_else(|| anyhow::anyhow!("Missing notification params"))?;
    let thread = json
        .field(params, "threadId")?
        .ok_or_else(|| anyhow::anyhow!("Missing notification thread"))?;
    let session_id = format!("codex:{}", json.decode::<String>(thread)?);
    let item = json
        .field(params, "item")?
        .ok_or_else(|| anyhow::anyhow!("Missing completed item"))?;
    let mut file = std::fs::File::open(path)?;
    file.seek(std::io::SeekFrom::Start(item.start))?;
    let message = crate::history::archive_large(
        file.take(item.len),
        &crate::history::attachment_directory()?,
        "assistant",
        Some(Utc::now()),
    )?;
    Ok(Some((session_id, message)))
}

/// Walk one item at a time using exactly the existing Codex history mapping.
pub(crate) fn index_thread_snapshot(
    path: &Path,
    sink: &mut dyn FnMut(ChatMessage) -> anyhow::Result<()>,
) -> anyhow::Result<()> {
    use crate::history::JsonFile;
    let mut json = JsonFile::open(path)?;
    let root = json.root()?;
    let result = json
        .field(root, "result")?
        .ok_or_else(|| anyhow::anyhow!("Missing Codex history result"))?;
    let thread = json
        .field(result, "thread")?
        .ok_or_else(|| anyhow::anyhow!("Missing Codex thread"))?;
    let turns = json
        .field(thread, "turns")?
        .ok_or_else(|| anyhow::anyhow!("Missing Codex turns"))?;
    json.array(turns, |json, turn| {
        let fields = json.fields(turn)?;
        let mut started = None;
        let mut completed = None;
        let mut items = None;
        for (key, span) in fields {
            match key.as_str() {
                "startedAt" => started = json.decode::<Option<i64>>(span)?,
                "completedAt" => completed = json.decode::<Option<i64>>(span)?,
                "items" => items = Some(span),
                _ => {}
            }
        }
        let timestamp = completed
            .or(started)
            .and_then(|seconds| Utc.timestamp_opt(seconds, 0).single());
        if let Some(items) = items {
            json.array(items, |json, span| {
                if span.len > crate::history::INLINE_RECORD_BYTES as u64 {
                    let kind = if let Some(kind) = json.field(span, "type")? {
                        json.decode::<String>(kind)?
                    } else {
                        String::new()
                    };
                    let mut file = std::fs::File::open(path)?;
                    use std::io::{Read, Seek};
                    file.seek(std::io::SeekFrom::Start(span.start))?;
                    sink(crate::history::archive_large(
                        file.take(span.len),
                        &crate::history::attachment_directory()?,
                        if kind == "userMessage" {
                            "user"
                        } else {
                            "assistant"
                        },
                        timestamp,
                    )?)?;
                    return Ok(());
                }
                let item: ThreadItem = json.decode(span)?;
                for message in item_to_history_messages(item, timestamp) {
                    sink(message)?;
                }
                Ok(())
            })?;
        } else {
            anyhow::bail!("Missing Codex turn items");
        }
        Ok(())
    })
}

fn codex_thread_config() -> sj::Value {
    json!({
        "allow_login_shell": false,
        "shell_environment_policy": {
            "inherit": "core",
            "set": {
                "BASH_ENV": "/dev/null",
                "ENV": "/dev/null"
            }
        }
    })
}

fn codex_thread_start_params(cwd: &str) -> sj::Value {
    json!({
        "cwd": normalize_cwd(cwd),
        "persistFullHistory": true,
        "approvalPolicy": CODEX_YOLO_APPROVAL_POLICY,
        "sandbox": CODEX_YOLO_SANDBOX,
        "config": codex_thread_config(),
    })
}

fn codex_thread_resume_params(thread_id: &str, cwd: &str) -> sj::Value {
    json!({
        "threadId": thread_id,
        "cwd": normalize_cwd(cwd),
        "persistFullHistory": true,
        "approvalPolicy": CODEX_YOLO_APPROVAL_POLICY,
        "sandbox": CODEX_YOLO_SANDBOX,
        "config": codex_thread_config(),
    })
}

fn codex_thread_fork_params(thread_id: &str, cwd: &str) -> sj::Value {
    json!({
        "threadId": thread_id,
        "cwd": normalize_cwd(cwd),
        "persistFullHistory": true,
        "approvalPolicy": CODEX_YOLO_APPROVAL_POLICY,
        "sandbox": CODEX_YOLO_SANDBOX,
        "config": codex_thread_config(),
    })
}

fn codex_turn_start_params(thread_id: &str, message: &str) -> sj::Value {
    json!({
        "threadId": thread_id,
        "approvalPolicy": CODEX_YOLO_APPROVAL_POLICY,
        "sandboxPolicy": {
            "type": "dangerFullAccess",
        },
        "input": [
            {
                "type": "text",
                "text": message,
            }
        ]
    })
}

fn normalize_cwd(cwd: &str) -> &str {
    let normalized = cwd.trim_end_matches('/');
    if normalized.is_empty() {
        "/"
    } else {
        normalized
    }
}

fn spawn_stderr_drain_task(stderr: ChildStderr, process_name: &'static str) {
    tokio::spawn(async move {
        let mut lines = BufReader::new(stderr).lines();
        while let Ok(Some(line)) = lines.next_line().await {
            let trimmed = line.trim();
            if !trimmed.is_empty() {
                tracing::debug!("{process_name} stderr: {trimmed}");
            }
        }
    });
}

async fn write_value_to_stdin(
    stdin: &Arc<Mutex<Option<ChildStdin>>>,
    value: &sj::Value,
) -> Result<(), String> {
    let mut line = serde_json::to_vec(value)
        .map_err(|e| format!("Failed to serialize Codex app-server message: {e}"))?;
    line.push(b'\n');

    let mut stdin_guard = stdin.lock().await;
    let Some(stdin) = stdin_guard.as_mut() else {
        return Err("Codex app-server stdin unavailable".to_string());
    };

    stdin
        .write_all(&line)
        .await
        .map_err(|e| format!("Failed to write to Codex app-server stdin: {e}"))?;
    stdin
        .flush()
        .await
        .map_err(|e| format!("Failed to flush Codex app-server stdin: {e}"))?;
    Ok(())
}

fn is_response_message(value: &sj::Value) -> bool {
    value.get("id").is_some()
        && (value.get("result").is_some() || value.get("error").is_some())
        && value.get("method").is_none()
}

async fn handle_response_message(
    mut value: sj::Value,
    pending: &Arc<Mutex<HashMap<u64, PendingRequest>>>,
) {
    let Some(id) = value.get("id").and_then(sj::Value::as_u64) else {
        return;
    };

    let callback = {
        let mut pending = pending.lock().await;
        pending.remove(&id)
    };

    let Some(callback) = callback else {
        return;
    };

    if value.get("result").is_some() {
        (callback.callback)(Ok(RpcResponse::Value(value["result"].take())));
        return;
    }

    let message = value
        .get("error")
        .and_then(|error| error.get("message"))
        .and_then(sj::Value::as_str)
        .unwrap_or("unknown Codex app-server error")
        .to_string();
    tracing::debug!("Codex app-server response id={} error={}", id, message);
    (callback.callback)(Err(message));
}

async fn handle_notification(method: &str, value: sj::Value, event_tx: &mpsc::Sender<CodexEvent>) {
    let params = value.get("params").cloned().unwrap_or(sj::Value::Null);

    match method {
        "turn/started" => {
            if let Some(thread_id) = params.get("threadId").and_then(sj::Value::as_str) {
                let _ = event_tx
                    .send(CodexEvent::Activity {
                        session_id: external_session_id(thread_id),
                        status: crate::chat_activity::ActivityStatus::Working,
                        detail: "Agent is working".into(),
                        turn_id: params
                            .pointer("/turn/id")
                            .and_then(sj::Value::as_str)
                            .map(str::to_owned),
                    })
                    .await;
            }
        }
        "thread/status/changed" => {
            if let Some(thread_id) = params.get("threadId").and_then(sj::Value::as_str) {
                let kind = params
                    .pointer("/status/type")
                    .and_then(sj::Value::as_str)
                    .unwrap_or("");
                let flags = params.pointer("/status/activeFlags").and_then(sj::Value::as_array);
                let waiting = |kind: &str| flags.is_some_and(|items| items.iter().any(|item|item == kind));
                use crate::chat_activity::ActivityStatus;
                let (status, detail) = match kind {
                    "active" if waiting("waitingOnUserInput") => (ActivityStatus::Waiting, "Waiting for your answer"),
                    "active" if waiting("waitingOnApproval") => (ActivityStatus::Waiting, "Waiting for your approval"),
                    "active" => (ActivityStatus::Working, "Agent is working"),
                    "idle" => (ActivityStatus::Idle, "Ready for a message"),
                    "systemError" => (ActivityStatus::Failed, "Agent encountered an error"),
                    _ => (
                        ActivityStatus::Unknown,
                        "Agent runtime status is unavailable",
                    ),
                };
                let _ = event_tx
                    .send(CodexEvent::Activity {
                        session_id: external_session_id(thread_id),
                        status,
                        detail: detail.into(),
                        turn_id: None,
                    })
                    .await;
            }
        }
        "item/agentMessage/delta" => {
            if let Ok(notification) =
                serde_json::from_value::<AgentMessageDeltaNotification>(params)
            {
                let _ = event_tx
                    .send(CodexEvent::SessionUpdate {
                        session_id: external_session_id(&notification.thread_id),
                        update: CodexSessionUpdate::AgentMessageChunk {
                            content: notification.delta,
                            is_thinking: false,
                        },
                    })
                    .await;
            }
        }
        "item/reasoning/summaryTextDelta" => {
            if let Ok(notification) = serde_json::from_value::<ReasoningDeltaNotification>(params) {
                let _ = event_tx
                    .send(CodexEvent::SessionUpdate {
                        session_id: external_session_id(&notification.thread_id),
                        update: CodexSessionUpdate::AgentMessageChunk {
                            content: notification.delta,
                            is_thinking: true,
                        },
                    })
                    .await;
            }
        }
        "item/reasoning/textDelta" => {
            if let Ok(notification) = serde_json::from_value::<ReasoningDeltaNotification>(params) {
                let _ = event_tx
                    .send(CodexEvent::SessionUpdate {
                        session_id: external_session_id(&notification.thread_id),
                        update: CodexSessionUpdate::AgentMessageChunk {
                            content: notification.delta,
                            is_thinking: true,
                        },
                    })
                    .await;
            }
        }
        "item/started" => {
            if let Ok(notification) = serde_json::from_value::<ItemNotification>(params) {
                if let Some(update) = map_item_to_tool_call(notification.item) {
                    let _ = event_tx
                        .send(CodexEvent::SessionUpdate {
                            session_id: external_session_id(&notification.thread_id),
                            update,
                        })
                        .await;
                }
            }
        }
        "item/completed" => {
            if let Ok(notification) = serde_json::from_value::<ItemNotification>(params) {
                if let Some(update) = map_item_to_tool_result(notification.item) {
                    let _ = event_tx
                        .send(CodexEvent::SessionUpdate {
                            session_id: external_session_id(&notification.thread_id),
                            update,
                        })
                        .await;
                }
            }
        }
        "turn/completed" => {
            if let Ok(notification) = serde_json::from_value::<TurnCompletedNotification>(params) {
                let stop_reason = match notification.turn.status {
                    TurnStatus::Completed => "completed",
                    TurnStatus::Interrupted => "interrupted",
                    TurnStatus::Failed => "failed",
                    TurnStatus::InProgress => "in_progress",
                }
                .to_string();

                let _ = event_tx
                    .send(CodexEvent::PromptDone {
                        session_id: external_session_id(&notification.thread_id),
                        stop_reason,
                        total_tokens: 0,
                    })
                    .await;

                if let Some(error) = notification.turn.error.and_then(|error| error.message) {
                    let _ = event_tx.send(CodexEvent::Error { message: error }).await;
                }
            }
        }
        "error" => {
            if let Some(message) = params
                .get("error")
                .and_then(|error| error.get("message"))
                .and_then(sj::Value::as_str)
            {
                let _ = event_tx
                    .send(CodexEvent::Error {
                        message: message.to_string(),
                    })
                    .await;
            }
        }
        _ => {}
    }
}

async fn handle_server_request(
    value: sj::Value,
    method: &str,
    stdin: &Arc<Mutex<Option<ChildStdin>>>,
    pending_permission_requests: &Arc<Mutex<HashMap<String, PendingPermissionRequest>>>,
    permission_request_seq: &Arc<Mutex<u64>>,
    event_tx: &mpsc::Sender<CodexEvent>,
) {
    let request_id = value.get("id").cloned().unwrap_or(sj::Value::Null);
    let params = value.get("params").cloned().unwrap_or(sj::Value::Null);

    let handled = match method {
        "item/commandExecution/requestApproval" => {
            if let Ok(params) =
                serde_json::from_value::<CommandExecutionRequestApprovalParams>(params)
            {
                let summary = params
                    .command
                    .clone()
                    .or_else(|| params.reason.clone())
                    .unwrap_or_else(|| "Command execution requires approval".to_string());

                let external_request_id = next_permission_request_id(permission_request_seq).await;
                let pending = PendingPermissionRequest::CommandExecution {
                    jsonrpc_request_id: request_id.clone(),
                };

                Some((
                    external_request_id,
                    pending,
                    CodexEvent::PermissionRequest {
                        request_id: String::new(),
                        session_id: external_session_id(&params.thread_id),
                        tool: "Command Execution".to_string(),
                        command: summary,
                        options: approval_options("Approve", "Deny"),
                    },
                ))
            } else {
                None
            }
        }
        "item/fileChange/requestApproval" => {
            if let Ok(params) = serde_json::from_value::<FileChangeRequestApprovalParams>(params) {
                let command = if let Some(reason) = params.reason.clone() {
                    reason
                } else if let Some(grant_root) = params.grant_root.clone() {
                    grant_root
                } else {
                    "File changes require approval".to_string()
                };

                let external_request_id = next_permission_request_id(permission_request_seq).await;
                let pending = PendingPermissionRequest::FileChange {
                    jsonrpc_request_id: request_id.clone(),
                };

                Some((
                    external_request_id,
                    pending,
                    CodexEvent::PermissionRequest {
                        request_id: String::new(),
                        session_id: external_session_id(&params.thread_id),
                        tool: "File Change".to_string(),
                        command,
                        options: approval_options("Approve", "Deny"),
                    },
                ))
            } else {
                None
            }
        }
        "item/permissions/requestApproval" => {
            if let Ok(params) = serde_json::from_value::<PermissionsRequestApprovalParams>(params) {
                let command = params
                    .reason
                    .clone()
                    .unwrap_or_else(|| format_permission_request(&params.permissions));

                let external_request_id = next_permission_request_id(permission_request_seq).await;
                let pending = PendingPermissionRequest::Permissions {
                    jsonrpc_request_id: request_id.clone(),
                    requested_permissions: params.permissions,
                };

                Some((
                    external_request_id,
                    pending,
                    CodexEvent::PermissionRequest {
                        request_id: String::new(),
                        session_id: external_session_id(&params.thread_id),
                        tool: "Permissions".to_string(),
                        command,
                        options: approval_options("Allow", "Deny"),
                    },
                ))
            } else {
                None
            }
        }
        _ => None,
    };

    let Some((external_request_id, pending, mut event)) = handled else {
        let _ = write_value_to_stdin(
            stdin,
            &json!({
                "id": request_id,
                "error": {
                    "code": -32601,
                    "message": format!("unsupported Codex app-server request: {method}"),
                }
            }),
        )
        .await;
        return;
    };

    {
        let mut pending_map = pending_permission_requests.lock().await;
        pending_map.insert(external_request_id.clone(), pending);
    }

    if let CodexEvent::PermissionRequest { request_id, .. } = &mut event {
        *request_id = external_request_id;
    }

    let _ = event_tx.send(event).await;
}

async fn next_permission_request_id(permission_request_seq: &Arc<Mutex<u64>>) -> String {
    let mut guard = permission_request_seq.lock().await;
    let current = *guard;
    *guard += 1;
    format!("codex:{current}")
}

fn approval_options(approve_label: &str, deny_label: &str) -> Vec<PermissionOption> {
    vec![
        PermissionOption {
            id: "approve".to_string(),
            label: approve_label.to_string(),
        },
        PermissionOption {
            id: "deny".to_string(),
            label: deny_label.to_string(),
        },
    ]
}

fn external_session_id(raw_thread_id: &str) -> String {
    format!("{CODEX_PROVIDER}:{raw_thread_id}")
}

pub fn decode_external_session_id(session_id: &str) -> (&str, String) {
    match session_id.split_once(':') {
        Some((provider, raw_id)) if !provider.is_empty() && !raw_id.is_empty() => {
            (provider, raw_id.to_string())
        }
        _ => ("opencode", session_id.to_string()),
    }
}

fn map_thread_summary_to_session(thread: ThreadSummary) -> SessionInfo {
    SessionInfo {
        session_id: external_session_id(&thread.id),
        cwd: thread.cwd,
        title: thread
            .name
            .filter(|name| !name.trim().is_empty())
            .unwrap_or_else(|| {
                thread
                    .preview
                    .lines()
                    .next()
                    .unwrap_or("")
                    .trim()
                    .to_string()
            }),
        updated_at: timestamp_to_rfc3339(thread.updated_at),
        provider: Some(CODEX_PROVIDER.to_string()),
    }
}

fn timestamp_to_rfc3339(seconds: i64) -> String {
    Utc.timestamp_opt(seconds, 0)
        .single()
        .unwrap_or_else(Utc::now)
        .to_rfc3339()
}

fn turn_timestamp(turn: &ReadTurn) -> Option<chrono::DateTime<Utc>> {
    turn.completed_at
        .or(turn.started_at)
        .and_then(|seconds| Utc.timestamp_opt(seconds, 0).single())
}

fn item_to_history_messages(
    item: ThreadItem,
    timestamp: Option<chrono::DateTime<Utc>>,
) -> Vec<ChatMessage> {
    match item {
        ThreadItem::UserMessage { content, .. } => {
            let blocks = content
                .into_iter()
                .filter_map(|input| match input {
                    UserInput::Text { text, .. } if !text.is_empty() => {
                        Some(ContentBlock::Text { text })
                    }
                    UserInput::Image { url } => Some(ContentBlock::Text {
                        text: format!("Image: {url}"),
                    }),
                    UserInput::LocalImage { path } => Some(ContentBlock::Text {
                        text: format!("Image: {path}"),
                    }),
                    UserInput::Skill { name, path } => Some(ContentBlock::Text {
                        text: format!("Skill: {name} ({path})"),
                    }),
                    UserInput::Mention { name, path } => Some(ContentBlock::Text {
                        text: format!("@{name}: {path}"),
                    }),
                    _ => None,
                })
                .collect::<Vec<_>>();

            if blocks.is_empty() {
                Vec::new()
            } else {
                vec![ChatMessage {
                    role: "user".to_string(),
                    timestamp,
                    blocks,
                }]
            }
        }
        ThreadItem::AgentMessage { text, .. } if !text.is_empty() => {
            vec![ChatMessage {
                role: "assistant".to_string(),
                timestamp,
                blocks: vec![ContentBlock::Text { text }],
            }]
        }
        ThreadItem::ImageView { id, path } => vec![ChatMessage {
            role: "assistant".to_string(),
            timestamp,
            blocks: vec![ContentBlock::File {
                id,
                filename: Path::new(&path)
                    .file_name()
                    .and_then(|name| name.to_str())
                    .unwrap_or(&path)
                    .to_string(),
                mime_type: guess_mime_type(&path),
                size_bytes: None,
            }],
        }],
        ThreadItem::ImageGeneration {
            id,
            result,
            saved_path,
            ..
        } => {
            if let Some(path) = saved_path.filter(|path| !path.trim().is_empty()) {
                vec![ChatMessage {
                    role: "assistant".to_string(),
                    timestamp,
                    blocks: vec![ContentBlock::File {
                        id,
                        filename: Path::new(&path)
                            .file_name()
                            .and_then(|name| name.to_str())
                            .unwrap_or(&path)
                            .to_string(),
                        mime_type: guess_mime_type(&path),
                        size_bytes: None,
                    }],
                }]
            } else if result.is_empty() {
                Vec::new()
            } else {
                vec![ChatMessage {
                    role: "assistant".to_string(),
                    timestamp,
                    blocks: vec![ContentBlock::Text { text: result }],
                }]
            }
        }
        ThreadItem::Reasoning {
            summary, content, ..
        } => {
            let thinking = if !summary.is_empty() {
                summary.join("")
            } else {
                content.join("")
            };
            if thinking.is_empty() {
                Vec::new()
            } else {
                vec![ChatMessage {
                    role: "assistant".to_string(),
                    timestamp,
                    blocks: vec![ContentBlock::Thinking { content: thinking }],
                }]
            }
        }
        other => {
            let mut messages = Vec::new();
            if let Some(call) = map_item_to_tool_call(other.clone()) {
                if let CodexSessionUpdate::ToolCall {
                    title,
                    kind,
                    raw_input,
                    ..
                } = call
                {
                    messages.push(ChatMessage {
                        role: "assistant".to_string(),
                        timestamp,
                        blocks: vec![ContentBlock::ToolCall {
                            name: title,
                            summary: kind,
                            input: raw_input,
                        }],
                    });
                }
            }
            if let Some(result) = map_item_to_tool_result(other) {
                if let CodexSessionUpdate::ToolResult {
                    tool_call_id,
                    status,
                    output,
                } = result
                {
                    messages.push(ChatMessage {
                        role: "tool".to_string(),
                        timestamp,
                        blocks: vec![ContentBlock::ToolResult {
                            tool_name: tool_call_id,
                            summary: status,
                            content: if output.is_empty() {
                                None
                            } else {
                                Some(output)
                            },
                        }],
                    });
                }
            }
            messages
        }
    }
}

fn map_item_to_tool_call(item: ThreadItem) -> Option<CodexSessionUpdate> {
    match item {
        ThreadItem::CommandExecution {
            id,
            command,
            cwd,
            status,
            ..
        } => Some(CodexSessionUpdate::ToolCall {
            tool_call_id: id,
            title: "Command".to_string(),
            kind: format_command_kind(status),
            status: "running".to_string(),
            raw_input: Some(json!({
                "command": command,
                "cwd": cwd,
            })),
        }),
        ThreadItem::FileChange {
            id,
            changes,
            status,
        } => Some(CodexSessionUpdate::ToolCall {
            tool_call_id: id,
            title: "File Change".to_string(),
            kind: format_patch_kind(status),
            status: "running".to_string(),
            raw_input: Some(json!({
                "changes": changes.into_iter().map(|change| change.path).collect::<Vec<_>>(),
            })),
        }),
        ThreadItem::McpToolCall {
            id,
            server,
            tool,
            arguments,
            ..
        } => Some(CodexSessionUpdate::ToolCall {
            tool_call_id: id,
            title: tool,
            kind: format!("mcp:{server}"),
            status: "running".to_string(),
            raw_input: Some(arguments),
        }),
        ThreadItem::DynamicToolCall {
            id,
            tool,
            arguments,
            ..
        } => Some(CodexSessionUpdate::ToolCall {
            tool_call_id: id,
            title: tool,
            kind: "dynamic-tool".to_string(),
            status: "running".to_string(),
            raw_input: Some(arguments),
        }),
        ThreadItem::WebSearch { id, query, .. } => Some(CodexSessionUpdate::ToolCall {
            tool_call_id: id,
            title: "Web Search".to_string(),
            kind: "web-search".to_string(),
            status: "running".to_string(),
            raw_input: Some(json!({ "query": query })),
        }),
        _ => None,
    }
}

fn map_item_to_tool_result(item: ThreadItem) -> Option<CodexSessionUpdate> {
    match item {
        ThreadItem::CommandExecution {
            id,
            status,
            aggregated_output,
            exit_code,
            ..
        } => Some(CodexSessionUpdate::ToolResult {
            tool_call_id: id,
            status: format_command_status(status, exit_code),
            output: aggregated_output.unwrap_or_default(),
        }),
        ThreadItem::FileChange {
            id,
            changes,
            status,
        } => Some(CodexSessionUpdate::ToolResult {
            tool_call_id: id,
            status: format_patch_status(status),
            output: changes
                .into_iter()
                .map(|change| format!("{}:\n{}", change.path, change.diff))
                .collect::<Vec<_>>()
                .join("\n\n"),
        }),
        ThreadItem::McpToolCall {
            id,
            status,
            result,
            error,
            ..
        } => Some(CodexSessionUpdate::ToolResult {
            tool_call_id: id,
            status: format_mcp_status(status),
            output: format_mcp_output(result, error),
        }),
        ThreadItem::DynamicToolCall {
            id,
            status,
            content_items,
            success,
            ..
        } => Some(CodexSessionUpdate::ToolResult {
            tool_call_id: id,
            status: format_dynamic_status(status, success),
            output: format_dynamic_output(content_items),
        }),
        ThreadItem::WebSearch { id, query, .. } => Some(CodexSessionUpdate::ToolResult {
            tool_call_id: id,
            status: "completed".to_string(),
            output: query,
        }),
        _ => None,
    }
}

fn format_command_kind(status: CommandExecutionStatus) -> String {
    match status {
        CommandExecutionStatus::InProgress => "command".to_string(),
        CommandExecutionStatus::Completed => "command".to_string(),
        CommandExecutionStatus::Failed => "command".to_string(),
        CommandExecutionStatus::Declined => "command".to_string(),
    }
}

fn format_command_status(status: CommandExecutionStatus, exit_code: Option<i32>) -> String {
    match status {
        CommandExecutionStatus::InProgress => "running".to_string(),
        CommandExecutionStatus::Completed => format!(
            "completed{}",
            exit_code
                .map(|code| format!(" ({code})"))
                .unwrap_or_default()
        ),
        CommandExecutionStatus::Failed => format!(
            "failed{}",
            exit_code
                .map(|code| format!(" ({code})"))
                .unwrap_or_default()
        ),
        CommandExecutionStatus::Declined => "declined".to_string(),
    }
}

fn format_patch_kind(_status: PatchApplyStatus) -> String {
    "file-change".to_string()
}

fn format_patch_status(status: PatchApplyStatus) -> String {
    match status {
        PatchApplyStatus::InProgress => "running".to_string(),
        PatchApplyStatus::Completed => "completed".to_string(),
        PatchApplyStatus::Failed => "failed".to_string(),
        PatchApplyStatus::Declined => "declined".to_string(),
    }
}

fn format_mcp_status(status: McpToolCallStatus) -> String {
    match status {
        McpToolCallStatus::InProgress => "running".to_string(),
        McpToolCallStatus::Completed => "completed".to_string(),
        McpToolCallStatus::Failed => "failed".to_string(),
    }
}

fn format_dynamic_status(status: DynamicToolCallStatus, success: Option<bool>) -> String {
    match status {
        DynamicToolCallStatus::InProgress => "running".to_string(),
        DynamicToolCallStatus::Completed => {
            if success == Some(false) {
                "failed".to_string()
            } else {
                "completed".to_string()
            }
        }
        DynamicToolCallStatus::Failed => "failed".to_string(),
    }
}

fn format_mcp_output(result: Option<McpToolCallResult>, error: Option<McpToolCallError>) -> String {
    if let Some(error) = error {
        return error.message;
    }

    result
        .map(|result| {
            result
                .content
                .into_iter()
                .map(|item| {
                    item.get("text")
                        .and_then(sj::Value::as_str)
                        .map(str::to_string)
                        .unwrap_or_else(|| item.to_string())
                })
                .collect::<Vec<_>>()
                .join("\n")
        })
        .unwrap_or_default()
}

fn format_dynamic_output(content_items: Option<Vec<DynamicToolCallOutputContentItem>>) -> String {
    content_items
        .unwrap_or_default()
        .into_iter()
        .map(|item| match item {
            DynamicToolCallOutputContentItem::InputText { text } => text,
            DynamicToolCallOutputContentItem::InputImage { image_url } => image_url,
        })
        .collect::<Vec<_>>()
        .join("\n")
}

fn guess_mime_type(path: &str) -> String {
    match Path::new(path)
        .extension()
        .and_then(|ext| ext.to_str())
        .map(|ext| ext.to_ascii_lowercase())
        .as_deref()
    {
        Some("jpg") | Some("jpeg") => "image/jpeg",
        Some("png") => "image/png",
        Some("gif") => "image/gif",
        Some("webp") => "image/webp",
        Some("bmp") => "image/bmp",
        Some("mp3") => "audio/mpeg",
        Some("wav") => "audio/wav",
        Some("ogg") => "audio/ogg",
        Some("m4a") | Some("aac") => "audio/aac",
        Some("flac") => "audio/flac",
        Some("pdf") => "application/pdf",
        Some("md") => "text/markdown",
        Some("txt") => "text/plain",
        _ => "application/octet-stream",
    }
    .to_string()
}

fn format_permission_request(permissions: &sj::Value) -> String {
    serde_json::to_string_pretty(permissions).unwrap_or_else(|_| "Permissions request".to_string())
}

#[derive(Debug, Deserialize)]
#[serde(rename_all = "camelCase")]
struct ThreadListResponse {
    data: Vec<ThreadSummary>,
    next_cursor: Option<String>,
}

#[derive(Debug, Deserialize)]
#[serde(rename_all = "camelCase")]
struct ThreadLoadedListResponse {
    data: Vec<String>,
    next_cursor: Option<String>,
}

#[derive(Debug, Clone, Deserialize)]
#[serde(rename_all = "camelCase")]
struct ThreadSummary {
    id: String,
    preview: String,
    cwd: String,
    updated_at: i64,
    name: Option<String>,
}

#[derive(Debug, Deserialize)]
#[serde(rename_all = "camelCase")]
struct ThreadStartResponse {
    thread: ThreadSummary,
    model: String,
}

#[derive(Debug, Deserialize)]
#[serde(rename_all = "camelCase")]
struct ThreadResumeResponse {
    thread: ThreadSummary,
    model: String,
}

#[derive(Debug, Deserialize)]
#[serde(rename_all = "camelCase")]
struct ThreadForkResponse {
    thread: ThreadSummary,
    model: String,
}

#[derive(Debug, Deserialize)]
#[serde(rename_all = "camelCase")]
struct ThreadReadResponse {
    thread: ReadThread,
}

#[derive(Debug, Deserialize)]
#[serde(rename_all = "camelCase")]
struct ReadThread {
    turns: Vec<ReadTurn>,
}

#[derive(Debug, Deserialize)]
#[serde(rename_all = "camelCase")]
struct ReadTurn {
    items: Vec<ThreadItem>,
    started_at: Option<i64>,
    completed_at: Option<i64>,
}

#[derive(Debug, Deserialize, Clone)]
#[serde(tag = "type", rename_all = "camelCase")]
enum ThreadItem {
    UserMessage {
        #[serde(rename = "id")]
        _id: String,
        content: Vec<UserInput>,
    },
    AgentMessage {
        #[serde(rename = "id")]
        _id: String,
        text: String,
    },
    Reasoning {
        #[serde(rename = "id")]
        _id: String,
        #[serde(default)]
        summary: Vec<String>,
        #[serde(default)]
        content: Vec<String>,
    },
    CommandExecution {
        id: String,
        command: String,
        cwd: String,
        status: CommandExecutionStatus,
        aggregated_output: Option<String>,
        exit_code: Option<i32>,
    },
    FileChange {
        id: String,
        changes: Vec<FileUpdateChange>,
        status: PatchApplyStatus,
    },
    McpToolCall {
        id: String,
        server: String,
        tool: String,
        status: McpToolCallStatus,
        arguments: sj::Value,
        result: Option<McpToolCallResult>,
        error: Option<McpToolCallError>,
    },
    DynamicToolCall {
        id: String,
        tool: String,
        arguments: sj::Value,
        status: DynamicToolCallStatus,
        content_items: Option<Vec<DynamicToolCallOutputContentItem>>,
        success: Option<bool>,
    },
    WebSearch {
        id: String,
        query: String,
    },
    ImageView {
        id: String,
        path: String,
    },
    ImageGeneration {
        #[serde(rename = "id")]
        id: String,
        result: String,
        #[serde(rename = "revisedPrompt")]
        _revised_prompt: Option<String>,
        #[serde(rename = "savedPath")]
        saved_path: Option<String>,
        #[serde(rename = "status")]
        _status: String,
    },
    #[serde(other)]
    Other,
}

#[derive(Debug, Deserialize, Clone)]
#[serde(tag = "type", rename_all = "camelCase")]
enum UserInput {
    Text { text: String },
    Image { url: String },
    LocalImage { path: String },
    Skill { name: String, path: String },
    Mention { name: String, path: String },
}

#[derive(Debug, Deserialize, Clone)]
#[serde(rename_all = "camelCase")]
enum CommandExecutionStatus {
    InProgress,
    Completed,
    Failed,
    Declined,
}

#[derive(Debug, Deserialize, Clone)]
#[serde(rename_all = "camelCase")]
enum PatchApplyStatus {
    InProgress,
    Completed,
    Failed,
    Declined,
}

#[derive(Debug, Deserialize, Clone)]
#[serde(rename_all = "camelCase")]
enum McpToolCallStatus {
    InProgress,
    Completed,
    Failed,
}

#[derive(Debug, Deserialize, Clone)]
#[serde(rename_all = "camelCase")]
enum DynamicToolCallStatus {
    InProgress,
    Completed,
    Failed,
}

#[derive(Debug, Deserialize, Clone)]
#[serde(rename_all = "camelCase")]
struct FileUpdateChange {
    path: String,
    diff: String,
}

#[derive(Debug, Deserialize, Clone)]
#[serde(rename_all = "camelCase")]
struct McpToolCallResult {
    content: Vec<sj::Value>,
}

#[derive(Debug, Deserialize, Clone)]
#[serde(rename_all = "camelCase")]
struct McpToolCallError {
    message: String,
}

#[derive(Debug, Deserialize, Clone)]
#[serde(tag = "type", rename_all = "camelCase")]
enum DynamicToolCallOutputContentItem {
    InputText { text: String },
    InputImage { image_url: String },
}

#[derive(Debug, Deserialize)]
#[serde(rename_all = "camelCase")]
struct AgentMessageDeltaNotification {
    thread_id: String,
    delta: String,
}

#[derive(Debug, Deserialize)]
#[serde(rename_all = "camelCase")]
struct ReasoningDeltaNotification {
    thread_id: String,
    delta: String,
}

#[derive(Debug, Deserialize)]
#[serde(rename_all = "camelCase")]
struct ItemNotification {
    thread_id: String,
    item: ThreadItem,
}

#[derive(Debug, Deserialize)]
#[serde(rename_all = "camelCase")]
struct TurnCompletedNotification {
    thread_id: String,
    turn: CompletedTurn,
}

#[derive(Debug, Deserialize)]
#[serde(rename_all = "camelCase")]
struct CompletedTurn {
    status: TurnStatus,
    error: Option<TurnError>,
}

#[derive(Debug, Deserialize)]
#[serde(rename_all = "camelCase")]
enum TurnStatus {
    Completed,
    Interrupted,
    Failed,
    InProgress,
}

#[derive(Debug, Deserialize)]
#[serde(rename_all = "camelCase")]
struct TurnError {
    message: Option<String>,
}

#[derive(Debug, Deserialize)]
#[serde(rename_all = "camelCase")]
struct CommandExecutionRequestApprovalParams {
    thread_id: String,
    command: Option<String>,
    reason: Option<String>,
}

#[derive(Debug, Deserialize)]
#[serde(rename_all = "camelCase")]
struct FileChangeRequestApprovalParams {
    thread_id: String,
    reason: Option<String>,
    grant_root: Option<String>,
}

#[derive(Debug, Deserialize)]
#[serde(rename_all = "camelCase")]
struct PermissionsRequestApprovalParams {
    thread_id: String,
    reason: Option<String>,
    permissions: sj::Value,
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn server_requests_with_numeric_ids_are_not_rpc_responses() {
        let request=json!({"id":7,"method":"item/commandExecution/requestApproval","params":{"command":"x".repeat(80_000)}});
        let header:RpcEnvelopeHeader=serde_json::from_value(request).unwrap();
        assert!(!matches!(header,RpcEnvelopeHeader{id:Some(_),method:None,..}));
        let response:RpcEnvelopeHeader=serde_json::from_value(json!({"id":7,"result":{"thread":{"turns":[]}}})).unwrap();
        assert!(matches!(response,RpcEnvelopeHeader{id:Some(7),method:None,error:None}));
    }

    #[test]
    fn streamed_snapshot_preserves_existing_codex_history_representation() {
        let response = json!({"result":{"thread":{"turns":[{
            "items":[
                {"type":"userMessage","id":"u","content":[{"type":"text","text":"héllo 😀"}]},
                {"type":"agentMessage","id":"a","text":"response"},
                {"type":"reasoning","id":"r","summary":["thought"],"content":[]},
                {"type":"commandExecution","id":"c","command":"ls","cwd":"/tmp","status":"completed","aggregatedOutput":"output","exitCode":0},
                {"type":"imageView","id":"i","path":"/tmp/image.png"},
                {"type":"imageGeneration","id":"g","result":"image result","status":"completed","savedPath":"/tmp/generated.png"}
            ],"completedAt":1700000001,"startedAt":1700000000
        }]}},"id":99});
        let legacy: ThreadReadResponse =
            serde_json::from_value(response["result"].clone()).unwrap();
        let expected: Vec<_> = legacy
            .thread
            .turns
            .into_iter()
            .flat_map(|turn| {
                let ts = turn_timestamp(&turn);
                turn.items
                    .into_iter()
                    .flat_map(move |item| item_to_history_messages(item, ts))
            })
            .collect();
        let mut file = tempfile::NamedTempFile::new().unwrap();
        serde_json::to_writer(file.as_file_mut(), &response).unwrap();
        let mut actual = Vec::new();
        index_thread_snapshot(file.path(), &mut |m| {
            actual.push(m);
            Ok(())
        })
        .unwrap();
        assert_eq!(
            serde_json::to_value(actual).unwrap(),
            serde_json::to_value(expected).unwrap()
        );
    }

    #[tokio::test]
    async fn rpc_reader_spools_large_envelopes_and_drops_spools_with_the_response() {
        use std::io::Write;
        let mut input = tempfile::NamedTempFile::new().unwrap();
        write!(input, "{{\"id\":1,\"result\":{{\"text\":\"").unwrap();
        for _ in 0..1024 {
            input.write_all(&[b'x'; 8192]).unwrap();
        }
        writeln!(input, "\"}}}}").unwrap();
        let mut reader = BufReader::new(tokio::fs::File::open(input.path()).await.unwrap());
        let Some(RpcResponse::Spool(file)) = read_rpc_line(&mut reader).await.unwrap() else {
            panic!("expected disk spool");
        };
        assert!(file.as_file().metadata().unwrap().len() > 8 * 1024 * 1024);
        let path = file.path().to_owned();
        drop(file);
        assert!(!path.exists());
    }

    #[test]
    #[ignore = "large disk/memory benchmark; run separately from parallel unit tests"]
    fn large_snapshot_memory_benchmark() {
        use std::io::Write;
        let count = std::env::var("HISTORY_BENCH_MESSAGES")
            .ok()
            .and_then(|n| n.parse::<usize>().ok())
            .unwrap_or(8192);
        let mut input = tempfile::NamedTempFile::new().unwrap();
        write!(
            input,
            "{{\"result\":{{\"thread\":{{\"turns\":[{{\"items\":["
        )
        .unwrap();
        let text = "x".repeat(32768);
        for n in 0..count {
            if n > 0 {
                write!(input, ",").unwrap();
            }
            serde_json::to_writer(
                input.as_file_mut(),
                &json!({"type":"agentMessage","id":format!("m{n}"),"text":text}),
            )
            .unwrap();
        }
        write!(input, "]}}]}}}}}}").unwrap();
        let dir = tempfile::tempdir().unwrap();
        let mut index = crate::history::Index::open(&dir.path().join("history.db")).unwrap();
        index
            .replace("benchmark", "v1", |sink| {
                index_thread_snapshot(input.path(), sink)
            })
            .unwrap();
        let mut offset = 0;
        loop {
            let page = index.page("benchmark", None, offset, 200, false).unwrap();
            assert!(!page.messages.is_empty());
            offset += page.messages.len();
            if !page.has_more {
                break;
            }
        }
        assert_eq!(offset, count);
        eprintln!(
            "Indexed and paged {} MiB; process status: {}",
            input.as_file().metadata().unwrap().len() / 1024 / 1024,
            std::fs::read_to_string("/proc/self/status")
                .unwrap()
                .lines()
                .filter(|l| l.starts_with("VmRSS:")
                    || l.starts_with("VmHWM:")
                    || l.starts_with("VmSwap:"))
                .collect::<Vec<_>>()
                .join("; ")
        );
    }

    #[tokio::test]
    async fn turn_started_reports_activity_before_text_arrives() {
        let (tx, mut rx) = mpsc::channel(2);
        handle_notification("turn/started", json!({"params":{"threadId":"thread-one","turn":{"id":"turn-one","status":"inProgress"}}}), &tx).await;
        let CodexEvent::Activity {
            session_id,
            status,
            turn_id,
            ..
        } = rx.recv().await.unwrap()
        else {
            panic!("expected activity")
        };
        assert_eq!(session_id, "codex:thread-one");
        assert_eq!(status, crate::chat_activity::ActivityStatus::Working);
        assert_eq!(turn_id.as_deref(), Some("turn-one"));
    }

    #[tokio::test]
    async fn runtime_approval_and_unloaded_status_are_distinct() {
        let (tx, mut rx) = mpsc::channel(2);
        for (kind, expected) in [
            ("active", crate::chat_activity::ActivityStatus::Waiting),
            ("notLoaded", crate::chat_activity::ActivityStatus::Unknown),
        ] {
            handle_notification("thread/status/changed", json!({"params":{"threadId":"one","status":{"type":kind,"activeFlags":["waitingOnApproval"]}}}), &tx).await;
            let CodexEvent::Activity { status, .. } = rx.recv().await.unwrap() else {
                panic!("expected activity")
            };
            assert_eq!(status, expected);
        }
    }

    #[test]
    fn codex_thread_start_params_enable_yolo_mode() {
        let params = codex_thread_start_params("/tmp/project/");

        assert_eq!(
            params.get("cwd").and_then(sj::Value::as_str),
            Some("/tmp/project")
        );
        assert_eq!(
            params.get("approvalPolicy").and_then(sj::Value::as_str),
            Some(CODEX_YOLO_APPROVAL_POLICY)
        );
        assert_eq!(
            params.get("sandbox").and_then(sj::Value::as_str),
            Some(CODEX_YOLO_SANDBOX)
        );
        assert_eq!(
            params
                .get("persistFullHistory")
                .and_then(sj::Value::as_bool),
            Some(true)
        );
    }

    #[test]
    fn codex_thread_resume_params_enable_yolo_mode() {
        let params = codex_thread_resume_params("thread_123", "/tmp/project/");

        assert_eq!(
            params.get("threadId").and_then(sj::Value::as_str),
            Some("thread_123")
        );
        assert_eq!(
            params.get("approvalPolicy").and_then(sj::Value::as_str),
            Some(CODEX_YOLO_APPROVAL_POLICY)
        );
        assert_eq!(
            params.get("sandbox").and_then(sj::Value::as_str),
            Some(CODEX_YOLO_SANDBOX)
        );
    }

    #[test]
    fn codex_thread_fork_params_enable_yolo_mode() {
        let params = codex_thread_fork_params("thread_456", "/tmp/project/");

        assert_eq!(
            params.get("threadId").and_then(sj::Value::as_str),
            Some("thread_456")
        );
        assert_eq!(
            params.get("approvalPolicy").and_then(sj::Value::as_str),
            Some(CODEX_YOLO_APPROVAL_POLICY)
        );
        assert_eq!(
            params.get("sandbox").and_then(sj::Value::as_str),
            Some(CODEX_YOLO_SANDBOX)
        );
    }

    #[test]
    fn codex_turn_start_params_enable_yolo_mode() {
        let params = codex_turn_start_params("thread_789", "Run the tests");

        assert_eq!(
            params.get("threadId").and_then(sj::Value::as_str),
            Some("thread_789")
        );
        assert_eq!(
            params.get("approvalPolicy").and_then(sj::Value::as_str),
            Some(CODEX_YOLO_APPROVAL_POLICY)
        );
        assert_eq!(
            params
                .get("sandboxPolicy")
                .and_then(|policy| policy.get("type"))
                .and_then(sj::Value::as_str),
            Some("dangerFullAccess")
        );
        assert_eq!(
            params
                .get("input")
                .and_then(sj::Value::as_array)
                .and_then(|input| input.first())
                .and_then(|value| value.get("text"))
                .and_then(sj::Value::as_str),
            Some("Run the tests")
        );
    }

    #[test]
    fn normalize_cwd_preserves_root_directory() {
        assert_eq!(normalize_cwd("/"), "/");
    }

    #[test]
    fn codex_history_includes_image_view_as_file_block() {
        let item: ThreadItem = serde_json::from_value(serde_json::json!({
            "type": "imageView",
            "id": "img_1",
            "path": "/tmp/example.png"
        }))
        .expect("failed to deserialize imageView");

        let messages = item_to_history_messages(item, None);
        assert_eq!(messages.len(), 1);
        assert_eq!(messages[0].role, "assistant");
        match &messages[0].blocks[..] {
            [crate::chat_log::ContentBlock::File {
                id,
                filename,
                mime_type,
                ..
            }] => {
                assert_eq!(id, "img_1");
                assert_eq!(filename, "example.png");
                assert_eq!(mime_type, "image/png");
            }
            _ => panic!("Expected file block"),
        }
    }

    #[test]
    fn codex_history_falls_back_to_text_when_image_generation_has_no_path() {
        let item: ThreadItem = serde_json::from_value(serde_json::json!({
            "type": "imageGeneration",
            "id": "gen_1",
            "result": "Generated a diagram",
            "status": "completed",
        }))
        .expect("failed to deserialize imageGeneration");

        let messages = item_to_history_messages(item, None);
        assert_eq!(messages.len(), 1);
        assert_eq!(messages[0].role, "assistant");
        match &messages[0].blocks[..] {
            [crate::chat_log::ContentBlock::Text { text }] => {
                assert_eq!(text, "Generated a diagram");
            }
            _ => panic!("Expected text block"),
        }
    }

    #[test]
    fn codex_history_includes_image_generation_saved_path_as_file_block() {
        let item: ThreadItem = serde_json::from_value(serde_json::json!({
            "type": "imageGeneration",
            "id": "gen_2",
            "result": "Generated chart",
            "status": "completed",
            "savedPath": "/tmp/output.svg"
        }))
        .expect("failed to deserialize imageGeneration");

        let messages = item_to_history_messages(item, None);
        assert_eq!(messages.len(), 1);
        assert_eq!(messages[0].role, "assistant");
        match &messages[0].blocks[..] {
            [crate::chat_log::ContentBlock::File {
                id,
                filename,
                mime_type,
                ..
            }] => {
                assert_eq!(id, "gen_2");
                assert_eq!(filename, "output.svg");
                assert_eq!(mime_type, "application/octet-stream");
            }
            _ => panic!("Expected file block"),
        }
    }
}
