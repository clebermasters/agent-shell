use anyhow::{bail, Context, Result};
use axum::{extract::State, http::StatusCode, Json};
use rusqlite::{params, Connection, OpenFlags, OptionalExtension};
use serde::{Deserialize, Serialize};
use std::{
    collections::HashMap,
    fs,
    io::{BufRead, BufReader},
    path::{Path, PathBuf},
    sync::{Arc, Mutex, OnceLock},
};

mod agy;

#[derive(Clone, Debug, Serialize, Deserialize, PartialEq, Eq)]
#[serde(rename_all = "camelCase")]
pub struct PaneIdentity {
    pub pane_id: String,
    pub server_pid: u32,
    pub server_start: u64,
    pub root_pid: u32,
    pub root_start: u64,
    pub agent_pid: u32,
    pub agent_start: u64,
    pub tool: String,
    pub cwd: String,
}

impl PaneIdentity {
    pub fn token(&self) -> String {
        format!(
            "{}:{}:{}:{}:{}:{}:{}",
            self.server_pid,
            self.server_start,
            self.pane_id,
            self.root_pid,
            self.root_start,
            self.agent_pid,
            self.agent_start
        )
    }
    fn pane_key(&self) -> String {
        format!("{}:{}:{}", self.server_pid, self.server_start, self.pane_id)
    }
}

#[derive(Clone, Debug, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct Conversation {
    pub id: String,
    pub tool: String,
    pub title: String,
    pub updated_at: i64,
    #[serde(skip_serializing)]
    pub path: PathBuf,
}

#[derive(Clone, Debug, Serialize, Deserialize, PartialEq, Eq)]
#[serde(rename_all = "camelCase")]
pub struct ChatBinding {
    pub binding_id: String,
    pub conversation_id: String,
    pub conversation_key: String,
    pub source: String,
    #[serde(default)]
    pub registered_at: i64,
    pub pane: PaneIdentity,
    pub transcript_path: PathBuf,
}

impl ChatBinding {
    pub fn storage_key(&self) -> &str {
        &self.conversation_key
    }
    pub fn ai_tool(&self) -> crate::chat_log::AiTool {
        match self.pane.tool.as_str() {
            "agy" => crate::chat_log::AiTool::Agy,
            "claude" => crate::chat_log::AiTool::Claude,
            "opencode" => crate::chat_log::AiTool::OpencodeBound {
                session_id: self.conversation_id.clone(),
            },
            "kiro" => crate::chat_log::AiTool::Kiro {
                cwd: self.pane.cwd.clone().into(),
                pid: self.pane.agent_pid,
                session_id: self.conversation_id.clone(),
            },
            _ => crate::chat_log::AiTool::Codex,
        }
    }
}

#[derive(Clone, Debug)]
pub struct BindingStore {
    path: PathBuf,
}

#[derive(Clone, Debug, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct BindingState {
    pub status: String,
    pub pane_token: String,
    pub tool: String,
    pub binding: Option<ChatBinding>,
    pub candidates: Vec<Conversation>,
    pub detail: String,
}

// Activity detection shares the same exact transcript once chat/registration has resolved it.
static SOURCES: OnceLock<Mutex<HashMap<u32, ChatBinding>>> = OnceLock::new();
fn remember(binding: &ChatBinding) {
    if native_tool(binding.pane.agent_pid).as_deref() != Some(binding.pane.tool.as_str()) {
        return;
    }
    let mut sources = SOURCES
        .get_or_init(Mutex::default)
        .lock()
        .unwrap_or_else(|e| e.into_inner());
    sources.retain(|_, b| process_start(b.pane.agent_pid).ok() == Some(b.pane.agent_start));
    if binding.transcript_path.as_os_str().is_empty() {
        sources.remove(&binding.pane.root_pid);
    } else {
        sources.insert(binding.pane.root_pid, binding.clone());
    }
}
pub(crate) fn registered_binding(root_pid: u32) -> Option<ChatBinding> {
    let sources = SOURCES.get_or_init(Mutex::default).lock().ok()?;
    let binding = sources.get(&root_pid)?;
    if process_start(binding.pane.agent_pid).ok()? != binding.pane.agent_start {
        return None;
    }
    Some(binding.clone())
}
pub(crate) fn registered_source(root_pid: u32) -> Option<(u32, PathBuf, String, String)> {
    let binding = registered_binding(root_pid)?;
    Some((
        binding.pane.agent_pid,
        binding.transcript_path,
        binding.pane.tool,
        binding.conversation_key,
    ))
}

impl BindingStore {
    pub fn new(path: PathBuf) -> Result<Self> {
        let store = Self { path };
        let conn = store.connection()?;
        conn.execute_batch("CREATE TABLE IF NOT EXISTS agent_chat_bindings (pane_key TEXT PRIMARY KEY, binding_id TEXT NOT NULL UNIQUE, binding_json TEXT NOT NULL);")?;
        Ok(store)
    }
    fn connection(&self) -> Result<Connection> {
        let conn = Connection::open(&self.path)?;
        conn.busy_timeout(std::time::Duration::from_secs(5))?;
        Ok(conn)
    }
    fn current(&self, pane: &PaneIdentity) -> Result<Option<ChatBinding>> {
        let value: Option<String> = self
            .connection()?
            .query_row(
                "SELECT binding_json FROM agent_chat_bindings WHERE pane_key=?",
                [pane.pane_key()],
                |row| row.get(0),
            )
            .optional()?;
        value
            .map(|json| serde_json::from_str(&json).map_err(Into::into))
            .transpose()
    }
    pub fn by_id(&self, id: &str) -> Result<ChatBinding> {
        let json: String = self
            .connection()?
            .query_row(
                "SELECT binding_json FROM agent_chat_bindings WHERE binding_id=?",
                [id],
                |row| row.get(0),
            )
            .context("This conversation link has changed. Reconnect the chat")?;
        Ok(serde_json::from_str(&json)?)
    }
    pub fn bind(
        &self,
        pane: PaneIdentity,
        conversation: Conversation,
        source: &str,
    ) -> Result<ChatBinding> {
        self.bind_reported(
            pane,
            conversation,
            source,
            chrono::Utc::now().timestamp_millis(),
        )
    }
    pub fn bind_reported(
        &self,
        pane: PaneIdentity,
        conversation: Conversation,
        source: &str,
        observed_at: i64,
    ) -> Result<ChatBinding> {
        if pane.tool != conversation.tool {
            bail!("The selected conversation belongs to a different agent");
        }
        let old = self.current(&pane)?;
        if let Some(old) = old {
            if old.pane.token() == pane.token()
                && observed_at < old.registered_at
                && old.conversation_id != conversation.id
            {
                return Ok(old);
            }
            if old.pane.token() == pane.token() && old.conversation_id == conversation.id {
                let source = if observed_at < old.registered_at {
                    old.source.clone()
                } else {
                    source.to_owned()
                };
                let updated = ChatBinding {
                    source,
                    registered_at: observed_at.max(old.registered_at),
                    transcript_path: conversation.path,
                    pane,
                    ..old.clone()
                };
                if updated == old {
                    remember(&old);
                    return Ok(old);
                }
                return self.save(&updated);
            }
        }
        let binding = ChatBinding {
            binding_id: uuid::Uuid::new_v4().to_string(),
            conversation_key: format!("conversation:{}:{}", conversation.tool, conversation.id),
            conversation_id: conversation.id,
            source: source.to_owned(),
            pane,
            transcript_path: conversation.path,
            registered_at: observed_at,
        };
        self.save(&binding)
    }
    fn save(&self, binding: &ChatBinding) -> Result<ChatBinding> {
        let mut binding = binding.clone();
        let mut connection = self.connection()?;
        let transaction =
            connection.transaction_with_behavior(rusqlite::TransactionBehavior::Immediate)?;
        let current: Option<String> = transaction
            .query_row(
                "SELECT binding_json FROM agent_chat_bindings WHERE pane_key=?",
                [binding.pane.pane_key()],
                |row| row.get(0),
            )
            .optional()?;
        if let Some(value) = current {
            let current: ChatBinding = serde_json::from_str(&value)?;
            if current.pane.token() == binding.pane.token() {
                if current.registered_at > binding.registered_at
                    && current.conversation_id != binding.conversation_id
                {
                    return Ok(current);
                }
                if current.conversation_id == binding.conversation_id {
                    binding.binding_id = current.binding_id;
                    if current.registered_at > binding.registered_at {
                        binding.source = current.source;
                        binding.registered_at = current.registered_at;
                    }
                }
            }
        }
        {
            let mut statement = transaction
                .prepare("SELECT binding_json FROM agent_chat_bindings WHERE pane_key<>?")?;
            let records = statement
                .query_map([binding.pane.pane_key()], |row| row.get::<_, String>(0))?
                .collect::<Result<Vec<_>, _>>()?;
            for record in records {
                let existing: ChatBinding = serde_json::from_str(&record)?;
                if existing.conversation_key == binding.conversation_key
                    && process_start(existing.pane.agent_pid).ok()
                        == Some(existing.pane.agent_start)
                {
                    // A still-running Antigravity process can release a
                    // conversation and another terminal can resume it.
                    if existing.pane.tool == "agy"
                        && !exact_open_transcript(&existing.pane)?
                            .is_some_and(|active| active.id == binding.conversation_id)
                    {
                        continue;
                    }
                    bail!("This conversation is already linked to another live terminal. Start or fork a separate conversation");
                }
            }
        }
        transaction.execute("INSERT INTO agent_chat_bindings(pane_key,binding_id,binding_json) VALUES(?,?,?) ON CONFLICT(pane_key) DO UPDATE SET binding_id=excluded.binding_id,binding_json=excluded.binding_json",
            params![binding.pane.pane_key(), binding.binding_id, serde_json::to_string(&binding)?])?;
        transaction.commit()?;
        remember(&binding);
        Ok(binding)
    }
    pub fn resolve_pane(&self, pane: PaneIdentity) -> Result<BindingState> {
        self.resolve_pane_with_terminal(pane, None)
    }
    fn resolve_pane_with_terminal(
        &self,
        mut pane: PaneIdentity,
        terminal_id: Option<String>,
    ) -> Result<BindingState> {
        if pane.tool == "agy" {
            // The same TUI process can switch or close conversations. Require
            // its current presence descriptor on every lookup, including sends.
            if let Some(conversation) = exact_open_transcript(&pane)? {
                let cached = self.current(&pane)?.filter(|b| {
                    b.pane == pane
                        && b.conversation_id == conversation.id
                        && b.source == "process"
                        && b.transcript_path == conversation.path
                });
                let binding = match cached {
                    Some(binding) => {
                        remember(&binding);
                        binding
                    }
                    None => self.bind(pane.clone(), conversation, "process")?,
                };
                return Ok(bound_state(pane, binding));
            }
            if let Ok(mut sources) = SOURCES.get_or_init(Mutex::default).lock() {
                sources.remove(&pane.root_pid);
            }
            return Ok(BindingState {
                status: "required".into(),
                pane_token: pane.token(),
                tool: pane.tool,
                binding: None,
                candidates: vec![],
                detail: "Start or resume a conversation in the Antigravity terminal to link this chat".into(),
            });
        }
        if let Some(id) = terminal_id {
            // The terminal's current native ID takes precedence over cached hooks,
            // including when /new or /resume changes threads in the same TUI process.
            // Codex allocates the ID before the first turn materializes its
            // transcript. The explicit native footer also identifies that state.
            let conversation =
                conversation_by_id("codex", &pane.cwd, &id, None).unwrap_or_else(|_| {
                    Conversation {
                        id: id.clone(),
                        tool: "codex".into(),
                        title: "New Codex conversation".into(),
                        updated_at: 0,
                        path: PathBuf::new(),
                    }
                });
            if let Ok(connection) = Connection::open_with_flags(
                home()?.join(".codex/state_5.sqlite"),
                OpenFlags::SQLITE_OPEN_READ_ONLY,
            ) {
                if let Ok(cwd) =
                    connection.query_row("SELECT cwd FROM threads WHERE id=?", [&id], |r| {
                        r.get::<_, String>(0)
                    })
                {
                    if Path::new(&cwd).is_absolute() {
                        pane.cwd = cwd;
                    }
                }
            }
            let observed = self
                .current(&pane)?
                .filter(|b| {
                    b.pane.token() == pane.token()
                        && b.conversation_id == id
                        && b.source == "terminal-id"
                })
                .map(|b| b.registered_at)
                .unwrap_or_else(|| chrono::Utc::now().timestamp_millis());
            let binding =
                self.bind_reported(pane.clone(), conversation, "terminal-id", observed)?;
            return Ok(bound_state(pane, binding));
        }
        if self
            .current(&pane)?
            .is_some_and(|b| b.pane.token() == pane.token() && b.source == "terminal-id")
        {
            if let Ok(mut sources) = SOURCES.get_or_init(Mutex::default).lock() {
                sources.remove(&pane.root_pid);
            }
            return Ok(BindingState {
                status: "required".into(),
                pane_token: pane.token(),
                tool: pane.tool,
                binding: None,
                candidates: vec![],
                detail: "Show Session ID in Codex /statusline to identify this conversation".into(),
            });
        }
        if pane.tool == "kiro" {
            let id = format!(
                "terminal-{}-{}-{}",
                pane.server_start,
                pane.pane_id.trim_start_matches('%'),
                pane.agent_start
            );
            let conversation = Conversation {
                id,
                tool: pane.tool.clone(),
                title: "Terminal conversation".into(),
                updated_at: 0,
                path: "/dev/null".into(),
            };
            let binding = self.bind(pane.clone(), conversation, "terminal")?;
            return Ok(bound_state(pane, binding));
        }
        if let Some(registration) = read_sidecar(&pane) {
            if let Ok(conversation) = hook_conversation(&registration) {
                let mut reported = pane.clone();
                reported.cwd = registration.cwd;
                let binding =
                    self.bind_reported(reported, conversation, "hook", registration.observed_at)?;
                return Ok(bound_state(pane, binding));
            }
        }
        if let Some(binding) = self.current(&pane)? {
            if binding.pane.token() == pane.token() {
                if binding.transcript_path.as_os_str().is_empty()
                    || !binding.transcript_path.exists()
                {
                    if let Ok(conversation) = conversation_by_id(
                        &pane.tool,
                        &binding.pane.cwd,
                        &binding.conversation_id,
                        None,
                    ) {
                        let refreshed = self.bind(pane.clone(), conversation, &binding.source)?;
                        return Ok(bound_state(pane, refreshed));
                    }
                }
                // Hooks explicitly report conversation switches, including resume in the same process.
                // Passive/manual bindings can also be corrected by a unique open transcript.
                if binding.source != "hook" {
                    if let Some(conversation) = exact_open_transcript(&pane)? {
                        if conversation.id != binding.conversation_id {
                            let binding = self.bind(pane.clone(), conversation, "process")?;
                            return Ok(bound_state(pane, binding));
                        }
                    }
                }
                remember(&binding);
                return Ok(bound_state(pane, binding));
            }
        }
        if let Some(conversation) = exact_open_transcript(&pane)? {
            let binding = self.bind(pane.clone(), conversation, "process")?;
            return Ok(bound_state(pane, binding));
        }
        // A specific resume argument is identity evidence; directory or timestamps are not.
        if let Some(id) = explicit_session_id(pane.agent_pid, &pane.tool) {
            if let Ok(conversation) = conversation_by_id(&pane.tool, &pane.cwd, &id, None) {
                let binding = self.bind(pane.clone(), conversation, "resume")?;
                return Ok(bound_state(pane, binding));
            }
        }
        let candidates = conversation_candidates(&pane.tool, &pane.cwd).unwrap_or_default();
        Ok(BindingState {
            status: "required".into(),
            pane_token: pane.token(),
            tool: pane.tool,
            binding: None,
            candidates,
            detail: "Waiting for the agent to report its conversation".into(),
        })
    }
    pub async fn resolve(&self, session: &str, window: u32) -> Result<BindingState> {
        let pane = inspect_pane(&format!("{session}:{window}")).await?;
        self.resolve_inspected_pane(pane).await
    }
    pub async fn resolve_inspected_pane(&self, pane: PaneIdentity) -> Result<BindingState> {
        let terminal_id = if pane.tool == "codex" {
            codex_terminal_id(&pane).await?
        } else {
            None
        };
        let store = self.clone();
        tokio::task::spawn_blocking(move || store.resolve_pane_with_terminal(pane, terminal_id))
            .await?
    }
    pub async fn validate(&self, binding: &ChatBinding) -> Result<()> {
        let live = inspect_pane(&binding.pane.pane_id).await?;
        if live.token() != binding.pane.token() {
            bail!("The agent in this terminal has changed. Reconnect the chat");
        }
        // Resolve current native identity here rather than trusting the last
        // watcher tick. A resume can change conversations in the same process
        // immediately before a send, pagination request, or history clear.
        let current = self
            .resolve_inspected_pane(live)
            .await?
            .binding
            .context("This conversation is no longer linked")?;
        if current.binding_id != binding.binding_id {
            bail!("The terminal switched conversations. Reconnect the chat");
        }
        Ok(())
    }
}

#[derive(Debug, PartialEq, Eq)]
enum CodexTerminalId {
    Complete(String),
    Prefix(String),
    GoalPrefix(String),
}

fn valid_codex_uuid_prefix(id: &str) -> bool {
    id.len() <= 36
        && id.bytes().enumerate().all(|(i, b)| {
            if [8, 13, 18, 23].contains(&i) {
                b == b'-'
            } else {
                b.is_ascii_hexdigit()
            }
        })
}

/// Only read Codex's native footer below the input cursor. UUIDs in assistant
/// text, the draft, menus, or scrollback are not conversation identity.
fn parse_codex_terminal_id(screen: &str, cursor_y: usize) -> Option<CodexTerminalId> {
    let lines: Vec<_> = screen.lines().collect();
    // Codex ordinarily reserves its final row for a keyboard hint, but an
    // expanded composer can omit that hint and put the native status there.
    // Keep the established penultimate-row path, then accept the final-row
    // layout with the same cursor, separator and native-block guards.
    let penultimate = lines.len().checked_sub(2)?;
    parse_codex_footer_block(&lines, cursor_y, penultimate).or_else(|| {
        let last = lines.len() - 1;
        if !lines[last].starts_with("  ") || lines[last].trim().is_empty() {
            None
        } else {
            parse_codex_footer_block(&lines, cursor_y, last)
        }
    })
}

fn parse_codex_footer_block(
    lines: &[&str],
    cursor_y: usize,
    footer_end: usize,
) -> Option<CodexTerminalId> {
    // Newer TUIs wrap status fields across multiple indented rows. Read only
    // that contiguous bottom block, stopping at its blank composer separator;
    // never search the draft or assistant output for a plausible UUID.
    let mut footer_index = footer_end;
    while footer_index > cursor_y.saturating_add(2)
        && !lines.get(footer_index - 1)?.trim().is_empty()
    {
        footer_index -= 1;
    }
    if footer_index <= cursor_y.saturating_add(1) || !lines.get(footer_index - 1)?.trim().is_empty()
    {
        return None;
    }
    let footer_lines = &lines[footer_index..=footer_end];
    if footer_lines.len() > 1 && footer_lines.iter().any(|line| !line.starts_with("  ")) {
        return None;
    }
    let footer = footer_lines
        .iter()
        .map(|line| line.trim())
        .collect::<Vec<_>>()
        .join(" ");
    // Goals append a separate banner without the ordinary middle-dot separator
    // and can truncate the ID even when it is the first configured status item.
    let token = footer.split_whitespace().next()?;
    if token.len() == 36 && valid_codex_uuid_prefix(token) {
        return Some(CodexTerminalId::Complete(token.to_ascii_lowercase()));
    }
    let prefix = token.strip_suffix('…')?;
    let banner = footer.strip_prefix(token)?.trim_start();
    // A native goal banner (without the normal field separator) has a persisted
    // full thread ID in the goal database, even before the first rollout exists.
    // Corroborate it there and in the global index; do not depend on its wording
    // or a status update racing the terminal redraw.
    if banner.starts_with("Goal ")
        && (8..36).contains(&prefix.len())
        && valid_codex_uuid_prefix(prefix)
    {
        return Some(CodexTerminalId::GoalPrefix(prefix.to_ascii_lowercase()));
    }
    // Require the first three UUID groups (16 hex digits); an eight-character
    // UUIDv7 timestamp alone is weak evidence, especially for a new thread.
    if (18..36).contains(&prefix.len()) && valid_codex_uuid_prefix(prefix) {
        return Some(CodexTerminalId::Prefix(prefix.to_ascii_lowercase()));
    }
    None
}

fn codex_id_from_prefix(database: &Path, prefix: &str) -> Result<Option<String>> {
    if !(18..36).contains(&prefix.len()) || !valid_codex_uuid_prefix(prefix) {
        return Ok(None);
    }
    let connection = Connection::open_with_flags(database, OpenFlags::SQLITE_OPEN_READ_ONLY)?;
    // Match every recorded thread, including other folders and archived threads.
    // CWD, recency, and a cached pane binding must never break an ID collision.
    let mut statement = connection.prepare("SELECT id FROM threads WHERE id GLOB ? LIMIT 2")?;
    let ids = statement
        .query_map([format!("{prefix}*")], |row| row.get::<_, String>(0))?
        .collect::<Result<Vec<_>, _>>()?;
    Ok(match ids.as_slice() {
        [id] if id.len() == 36 && valid_codex_uuid_prefix(id) => Some(id.clone()),
        _ => None,
    })
}

fn codex_goal_id_from_prefix(
    database: &Path,
    goals_database: &Path,
    prefix: &str,
) -> Result<Option<String>> {
    if !(8..36).contains(&prefix.len()) || !valid_codex_uuid_prefix(prefix) {
        return Ok(None);
    }
    let goals = Connection::open_with_flags(goals_database, OpenFlags::SQLITE_OPEN_READ_ONLY)?;
    let mut statement =
        goals.prepare("SELECT thread_id FROM thread_goals WHERE thread_id GLOB ? LIMIT 2")?;
    let matches = statement
        .query_map([format!("{prefix}*")], |row| row.get::<_, String>(0))?
        .collect::<Result<Vec<_>, _>>()?;
    let [id] = matches.as_slice() else {
        return Ok(None);
    };
    if id.len() != 36 || !valid_codex_uuid_prefix(id) {
        return Ok(None);
    }
    let connection = Connection::open_with_flags(database, OpenFlags::SQLITE_OPEN_READ_ONLY)?;
    let mut statement = connection.prepare("SELECT id FROM threads WHERE id GLOB ? LIMIT 2")?;
    let ids = statement
        .query_map([format!("{prefix}*")], |row| row.get::<_, String>(0))?
        .collect::<Result<Vec<_>, _>>()?;
    // Goal state is persisted independently and can exist before a thread's
    // first rollout. Include that ID in uniqueness checks even without an index
    // row; another folder, archived thread, or goal must never break a collision.
    Ok(if ids.iter().all(|known| known == id) {
        Some(id.clone())
    } else {
        None
    })
}

pub(crate) async fn codex_terminal_id(pane: &PaneIdentity) -> Result<Option<String>> {
    let output = tokio::time::timeout(
        std::time::Duration::from_secs(2),
        tokio::process::Command::new("tmux")
            .args([
                "display-message",
                "-p",
                "-t",
                &pane.pane_id,
                "#{pid} #{pane_pid} #{cursor_y} #{pane_height}",
                ";",
                "capture-pane",
                "-p",
                "-t",
                &pane.pane_id,
            ])
            .kill_on_drop(true)
            .output(),
    )
    .await??;
    if !output.status.success() {
        return Ok(None);
    }
    let text = String::from_utf8(output.stdout)?;
    let Some((header, screen)) = text.split_once('\n') else {
        return Ok(None);
    };
    let fields: Vec<_> = header.split_whitespace().collect();
    if fields.len() != 4
        || fields[0].parse::<u32>().ok() != Some(pane.server_pid)
        || fields[1].parse::<u32>().ok() != Some(pane.root_pid)
    {
        return Ok(None);
    }
    let cursor = fields[2].parse::<usize>()?;
    let height = fields[3].parse::<usize>()?;
    // A resize between header and capture must not shift the presumed footer.
    if screen.lines().count() != height || cursor >= height {
        return Ok(None);
    }
    match parse_codex_terminal_id(screen, cursor) {
        Some(CodexTerminalId::Complete(id)) => Ok(Some(id)),
        Some(CodexTerminalId::Prefix(prefix)) => {
            let path = home()?.join(".codex/state_5.sqlite");
            tokio::task::spawn_blocking(move || codex_id_from_prefix(&path, &prefix)).await?
        }
        Some(CodexTerminalId::GoalPrefix(prefix)) => {
            let home = home()?;
            tokio::task::spawn_blocking(move || {
                codex_goal_id_from_prefix(
                    &home.join(".codex/state_5.sqlite"),
                    &home.join(".codex/goals_1.sqlite"),
                    &prefix,
                )
            })
            .await?
        }
        None => Ok(None),
    }
}

/// Resolve MCP's per-call thread ID to one foreground client, independently of
/// the shared server's inherited TMUX environment. The publisher must actually
/// own this transcript (or be that terminal's legacy in-process Codex).
pub(crate) async fn resolve_codex_publisher(
    store: &BindingStore,
    pid: u32,
    start: u64,
    id: &str,
) -> Result<ChatBinding> {
    if native_tool(pid).as_deref() != Some("codex") || process_start(pid)? != start || !valid_id(id)
    {
        bail!("The Codex publisher has changed");
    }
    let output = tokio::process::Command::new("tmux")
        .args(["list-panes", "-a", "-F", "#{pane_id}"])
        .kill_on_drop(true)
        .output()
        .await?;
    anyhow::ensure!(
        output.status.success(),
        "Unable to identify the current terminal"
    );
    let mut matches = Vec::new();
    for target in String::from_utf8(output.stdout)?.lines() {
        let Ok(pane) = inspect_pane(target).await else {
            continue;
        };
        if pane.tool != "codex" {
            continue;
        }
        let Ok(state) = store.resolve_inspected_pane(pane).await else {
            continue;
        };
        if let Some(binding) = state.binding {
            if binding.conversation_id == id {
                matches.push(binding);
            }
        }
    }
    anyhow::ensure!(
        matches.len() == 1,
        "The Codex conversation must be open in exactly one identified terminal"
    );
    let binding = matches.pop().unwrap();
    let owns_transcript = pid == binding.pane.agent_pid
        || crate::process::open_files(pid)?
            .iter()
            .any(|p| p == &binding.transcript_path);
    anyhow::ensure!(
        pid == binding.pane.agent_pid || owns_transcript,
        "Publisher does not own this conversation"
    );
    anyhow::ensure!(
        process_start(pid)? == start,
        "The Codex publisher has changed"
    );
    Ok(binding)
}

fn bound_state(pane: PaneIdentity, binding: ChatBinding) -> BindingState {
    BindingState {
        status: "bound".into(),
        pane_token: pane.token(),
        tool: pane.tool.clone(),
        binding: Some(binding),
        candidates: vec![],
        detail: "Conversation linked".into(),
    }
}

pub(crate) fn process_start(pid: u32) -> Result<u64> {
    crate::process::generation(pid)
}

fn native_tool(pid: u32) -> Option<String> {
    crate::process::agent_tool(pid)
}

fn native_tool_name(name: &str) -> Option<String> {
    match name.trim() {
        "agy" => Some("agy".into()),
        "codex" => Some("codex".into()),
        "claude" => Some("claude".into()),
        "opencode" => Some("opencode".into()),
        "kiro-cli" | "kiro-cli-chat" => Some("kiro".into()),
        _ => None,
    }
}

fn foreground_agent(
    root_pid: u32,
    pids: &[u32],
    mut inspect: impl FnMut(u32) -> Result<crate::process::ProcessInfo>,
) -> Result<(crate::process::ProcessInfo, String)> {
    let mut agents = Vec::new();
    for pid in pids {
        let Ok(info) = inspect(*pid) else { continue };
        let Some(tool) = native_tool_name(&info.name) else {
            continue;
        };
        if !info.has_tty || info.process_group <= 0 || info.process_group != info.foreground_group {
            continue;
        }
        let mut parent = info.pid;
        let mut depth = 0;
        while parent != root_pid && depth < 32 {
            let Ok(ancestor) = inspect(parent) else { break };
            if ancestor.parent_pid == parent || ancestor.parent_pid == 0 {
                break;
            }
            parent = ancestor.parent_pid;
            depth += 1;
        }
        if parent == root_pid {
            agents.push((depth, info, tool));
        }
    }
    agents.sort_by_key(|entry| entry.0);
    let first = agents
        .first()
        .context("No supported foreground agent is running in this terminal")?;
    anyhow::ensure!(
        agents.iter().filter(|entry| entry.0 == first.0).count() == 1,
        "More than one foreground agent was found; terminal identity is ambiguous"
    );
    let (_, info, tool) = agents.remove(0);
    Ok((info, tool))
}

pub async fn locate_pane(target: &str) -> Result<String> {
    let output = tokio::time::timeout(
        std::time::Duration::from_secs(5),
        tokio::process::Command::new("tmux")
            .args(["display-message", "-p", "-t", target, "#{pane_id}"])
            .kill_on_drop(true)
            .output(),
    )
    .await
    .context("Terminal lookup timed out")??;
    if !output.status.success() {
        bail!("This terminal no longer exists");
    }
    let pane = String::from_utf8(output.stdout)?.trim().to_owned();
    if !pane.starts_with('%') || pane.len() < 2 || !pane[1..].chars().all(|c| c.is_ascii_digit()) {
        bail!("Unable to identify this terminal");
    }
    Ok(pane)
}

pub async fn inspect_pane(target: &str) -> Result<PaneIdentity> {
    let output = tokio::process::Command::new("tmux")
        .args([
            "display-message",
            "-p",
            "-t",
            target,
            "#{pane_id}\t#{pid}\t#{pane_pid}\t#{pane_current_path}",
        ])
        .kill_on_drop(true)
        .output()
        .await?;
    if !output.status.success() {
        bail!("This terminal no longer exists");
    }
    let line = String::from_utf8(output.stdout)?;
    let parts: Vec<_> = line.trim_end().split('\t').collect();
    if parts.len() != 4 {
        bail!("Unable to identify this terminal");
    }
    let pane_id = parts[0].to_owned();
    let server_pid = parts[1].parse()?;
    let root_pid = parts[2].parse()?;
    let initial_cwd = parts[3].to_owned();
    tokio::task::spawn_blocking(move || {
        let server_start = process_start(server_pid)?;
        let root_start = process_start(root_pid)?;
        let pids = crate::chat_log::watcher::get_descendant_pids(root_pid)?;
        let (agent, tool) = foreground_agent(root_pid, &pids, |pid| {
            let mut info = crate::process::snapshot(pid)?;
            if native_tool_name(&info.name).is_none() {
                if let Some(tool) = crate::process::agent_tool(pid).filter(|tool| matches!(tool.as_str(), "claude" | "codex")) {
                    info.name = tool;
                }
            }
            Ok(info)
        })?;
        let agent_pid = agent.pid;
        let mut cwd = initial_cwd;
        for pair in agent.argv.windows(2) {
            if matches!(pair[0].as_str(), "-C" | "--cd" | "--cwd") {
                cwd = pair[1].to_owned();
            }
        }
        anyhow::ensure!(
            process_start(server_pid)? == server_start
                && process_start(root_pid)? == root_start
                && process_start(agent_pid)? == agent.generation,
            "The terminal process changed while its identity was checked"
        );
        Ok(PaneIdentity {
            pane_id,
            server_pid,
            server_start,
            root_pid,
            root_start,
            agent_pid,
            agent_start: agent.generation,
            tool,
            cwd,
        })
    })
    .await?
}

fn explicit_session_id(pid: u32, tool: &str) -> Option<String> {
    let words = crate::process::argv(pid).ok()?;
    for pair in words.windows(2) {
        if (tool == "codex" && pair[0] == "resume")
            || (tool == "claude" && matches!(pair[0].as_str(), "--resume" | "-r" | "--session-id"))
            || (tool == "opencode" && matches!(pair[0].as_str(), "--session" | "-s"))
        {
            if valid_id(&pair[1]) {
                return Some(pair[1].to_owned());
            }
        }
    }
    None
}
fn valid_id(id: &str) -> bool {
    id.len() >= 8
        && id.len() <= 200
        && id
            .chars()
            .all(|c| c.is_ascii_alphanumeric() || matches!(c, '-' | '_'))
}
fn home() -> Result<PathBuf> {
    dirs::home_dir().context("Agent home directory is unavailable")
}

pub fn conversation_candidates(tool: &str, cwd: &str) -> Result<Vec<Conversation>> {
    let home = home()?;
    let mut result = match tool {
        // Antigravity's presence descriptor identifies the active transcript.
        "agy" => vec![],
        "codex" => {
            let path = home.join(".codex/state_5.sqlite");
            let conn = Connection::open_with_flags(path, OpenFlags::SQLITE_OPEN_READ_ONLY)?;
            let mut stmt = conn.prepare("SELECT id,COALESCE(title,''),updated_at,rollout_path FROM threads WHERE cwd=? ORDER BY updated_at DESC LIMIT 100")?;
            let values = stmt
                .query_map([cwd], |row| {
                    Ok(Conversation {
                        id: row.get(0)?,
                        title: row.get(1)?,
                        updated_at: row.get::<_, i64>(2)? * 1000,
                        path: row.get::<_, String>(3)?.into(),
                        tool: "codex".into(),
                    })
                })?
                .collect::<Result<Vec<_>, _>>()?;
            values
        }
        "claude" => {
            let directory = home
                .join(".claude/projects")
                .join(cwd.replace(['/', '_'], "-"));
            let mut list = Vec::new();
            for entry in fs::read_dir(directory)?.flatten() {
                let path = entry.path();
                if path.extension().and_then(|v| v.to_str()) != Some("jsonl") {
                    continue;
                }
                let id = path
                    .file_stem()
                    .and_then(|v| v.to_str())
                    .unwrap_or("")
                    .to_owned();
                if !valid_id(&id) {
                    continue;
                }
                let updated = entry
                    .metadata()?
                    .modified()?
                    .duration_since(std::time::UNIX_EPOCH)?
                    .as_millis() as i64;
                list.push(Conversation {
                    title: format!("Claude conversation {}", &id[..8]),
                    id,
                    updated_at: updated,
                    path,
                    tool: "claude".into(),
                });
            }
            list
        }
        "opencode" => {
            let conn = Connection::open_with_flags(
                home.join(".local/share/opencode/opencode.db"),
                OpenFlags::SQLITE_OPEN_READ_ONLY,
            )?;
            let mut stmt = conn.prepare("SELECT id,COALESCE(title,''),time_updated FROM session WHERE directory=? AND parent_id IS NULL ORDER BY time_updated DESC LIMIT 100")?;
            let values = stmt
                .query_map([cwd], |row| {
                    Ok(Conversation {
                        id: row.get(0)?,
                        title: row.get(1)?,
                        updated_at: row.get(2)?,
                        tool: "opencode".into(),
                        path: home.join(".local/share/opencode/opencode.db"),
                    })
                })?
                .collect::<Result<Vec<_>, _>>()?;
            values
        }
        _ => bail!("This agent does not provide supported conversation identity"),
    };
    result.sort_by(|a, b| b.updated_at.cmp(&a.updated_at));
    result.truncate(100);
    Ok(result)
}

pub fn conversation_by_id(
    tool: &str,
    cwd: &str,
    id: &str,
    supplied_path: Option<&Path>,
) -> Result<Conversation> {
    if !valid_id(id) {
        bail!("Invalid conversation identifier");
    }
    let home = home()?;
    if tool == "agy" {
        bail!("Resume the conversation in the Antigravity terminal to link it");
    }
    if tool == "codex" && home.join(".codex/state_5.sqlite").exists() {
        let conn = Connection::open_with_flags(
            home.join(".codex/state_5.sqlite"),
            OpenFlags::SQLITE_OPEN_READ_ONLY,
        )?;
        let found = conn
            .query_row(
                "SELECT id,COALESCE(title,''),updated_at,rollout_path FROM threads WHERE id=?",
                [id],
                |row| {
                    Ok(Conversation {
                        id: row.get(0)?,
                        title: row.get(1)?,
                        updated_at: row.get::<_, i64>(2)? * 1000,
                        path: row.get::<_, String>(3)?.into(),
                        tool: tool.to_owned(),
                    })
                },
            )
            .optional()?;
        if let Some(found) = found {
            return Ok(found);
        }
    }
    if tool == "opencode" {
        let path = home.join(".local/share/opencode/opencode.db");
        let connection = Connection::open_with_flags(&path, OpenFlags::SQLITE_OPEN_READ_ONLY)?;
        return connection.query_row("SELECT id,COALESCE(title,''),time_updated FROM session WHERE id=? AND parent_id IS NULL", [id], |row| {
            Ok(Conversation { id: row.get(0)?, title: row.get(1)?, updated_at: row.get(2)?, tool: tool.to_owned(), path: path.clone() })
        }).context("This OpenCode conversation was not found");
    }
    if tool == "claude" && supplied_path.is_none() {
        let path = home
            .join(".claude/projects")
            .join(cwd.replace(['/', '_'], "-"))
            .join(format!("{id}.jsonl"));
        if path.exists() {
            return conversation_by_id(tool, cwd, id, Some(&path));
        }
    }
    if let Some(path) = supplied_path {
        let allowed = match tool {
            "codex" => home.join(".codex/sessions"),
            "claude" => home.join(".claude/projects"),
            _ => bail!("This agent requires a database conversation"),
        };
        if !path.starts_with(&allowed)
            || path
                .components()
                .any(|c| c == std::path::Component::ParentDir)
            || path.extension().and_then(|v| v.to_str()) != Some("jsonl")
        {
            bail!("Invalid conversation transcript path");
        }
        let name = path.file_name().and_then(|v| v.to_str()).unwrap_or("");
        if !name.contains(id) {
            bail!("The transcript does not match this conversation");
        }
        if path.exists() {
            let canonical = fs::canonicalize(path)?;
            if !canonical.starts_with(fs::canonicalize(&allowed)?)
                || !canonical
                    .file_name()
                    .and_then(|s| s.to_str())
                    .unwrap_or("")
                    .contains(id)
            {
                bail!("The transcript resolves outside this conversation’s storage");
            }
        }
        return Ok(Conversation {
            id: id.to_owned(),
            tool: tool.to_owned(),
            title: format!("{} conversation {}", tool, &id[..8]),
            updated_at: chrono::Utc::now().timestamp_millis(),
            path: path.to_owned(),
        });
    }
    conversation_candidates(tool, cwd)?
        .into_iter()
        .find(|c| c.id == id)
        .context("This conversation was not found. Refresh the list")
}

pub(crate) fn exact_open_transcript(pane: &PaneIdentity) -> Result<Option<Conversation>> {
    if pane.tool == "opencode" {
        return Ok(None);
    }
    if process_start(pane.agent_pid).ok() != Some(pane.agent_start) {
        return Ok(None);
    }
    let paths = match crate::process::open_files(pane.agent_pid) {
        Ok(paths) => paths,
        Err(_) => return Ok(None),
    };
    if pane.tool == "agy" {
        let conversation = agy::from_open_files(&home()?.join(".gemini/antigravity-cli"), &paths)?;
        return Ok(conversation
            .filter(|_| process_start(pane.agent_pid).ok() == Some(pane.agent_start)));
    }
    let mut candidates = Vec::new();
    for path in paths {
        let text = path.to_string_lossy();
        if text.contains("/subagents/") {
            continue;
        }
        if !text.ends_with(".jsonl")
            || !(text.contains("/.codex/sessions/") || text.contains("/.claude/projects/"))
        {
            continue;
        }
        let id = if pane.tool == "codex" {
            let first = BufReader::new(fs::File::open(&path)?)
                .lines()
                .next()
                .transpose()?
                .unwrap_or_default();
            let value: serde_json::Value = serde_json::from_str(&first)?;
            if value.pointer("/payload/source/subagent").is_some()
                || value.pointer("/payload/source").and_then(|v| v.as_str()) == Some("subagent")
            {
                continue;
            }
            value
                .pointer("/payload/id")
                .and_then(|v| v.as_str())
                .unwrap_or("")
                .to_owned()
        } else {
            path.file_stem()
                .and_then(|v| v.to_str())
                .unwrap_or("")
                .to_owned()
        };
        if valid_id(&id) {
            candidates.push(Conversation {
                id,
                tool: pane.tool.clone(),
                title: "Active conversation".into(),
                updated_at: 0,
                path,
            });
        }
    }
    candidates.sort_by(|a, b| a.id.cmp(&b.id));
    candidates.dedup_by(|a, b| a.id == b.id);
    if process_start(pane.agent_pid).ok() != Some(pane.agent_start) {
        return Ok(None);
    }
    Ok(if candidates.len() == 1 {
        candidates.pop()
    } else {
        None
    })
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct HookRegistration {
    pub pane_id: String,
    pub agent_pid: u32,
    pub agent_start: u64,
    pub tool: String,
    pub session_id: String,
    pub cwd: String,
    pub transcript_path: Option<PathBuf>,
    #[serde(default)]
    pub server_pid: Option<u32>,
    #[serde(default)]
    pub server_start: Option<u64>,
    #[serde(default)]
    pub observed_at: i64,
}

fn hook_conversation(payload: &HookRegistration) -> Result<Conversation> {
    match conversation_by_id(
        &payload.tool,
        &payload.cwd,
        &payload.session_id,
        payload.transcript_path.as_deref(),
    ) {
        Ok(conversation) => Ok(conversation),
        Err(_)
            if payload.tool == "codex"
                && payload.transcript_path.is_none()
                && valid_id(&payload.session_id) =>
        {
            Ok(Conversation {
                id: payload.session_id.clone(),
                tool: payload.tool.clone(),
                title: "New conversation".into(),
                updated_at: 0,
                path: PathBuf::new(),
            })
        }
        Err(error) => Err(error),
    }
}

fn read_sidecar(pane: &PaneIdentity) -> Option<HookRegistration> {
    use std::os::unix::fs::MetadataExt;
    let directory = home().ok()?.join(".local/state/agentshell/bindings");
    let path = directory.join(format!(
        "{}-{}-{}.json",
        pane.server_pid,
        pane.server_start,
        pane.pane_id.trim_start_matches('%')
    ));
    let metadata = fs::symlink_metadata(&path).ok()?;
    if !metadata.is_file()
        || metadata.uid() != unsafe { libc::geteuid() }
        || metadata.mode() & 0o077 != 0
        || metadata.len() > 64 * 1024
    {
        return None;
    }
    let value: HookRegistration = serde_json::from_slice(&fs::read(path).ok()?).ok()?;
    if value.agent_pid != pane.agent_pid
        || value.agent_start != pane.agent_start
        || value.tool != pane.tool
        || value.server_pid != Some(pane.server_pid)
        || value.server_start != Some(pane.server_start)
    {
        return None;
    }
    Some(value)
}

pub async fn register_hook(
    State(state): State<Arc<crate::AppState>>,
    Json(payload): Json<HookRegistration>,
) -> Result<Json<serde_json::Value>, (StatusCode, String)> {
    async {
        let mut pane = inspect_pane(&payload.pane_id).await?;
        if pane.agent_pid != payload.agent_pid
            || pane.agent_start != payload.agent_start
            || pane.tool != payload.tool
        {
            bail!("The registration does not belong to the current foreground agent");
        }
        if payload.server_pid.is_some_and(|pid| pid != pane.server_pid)
            || payload
                .server_start
                .is_some_and(|start| start != pane.server_start)
        {
            bail!("The registration belongs to a different TMUX server");
        }
        if !Path::new(&payload.cwd).is_absolute() {
            bail!("The agent working directory must be absolute");
        }
        pane.cwd = payload.cwd.clone();
        let store = state.chat_event_store.bindings.clone();
        tokio::task::spawn_blocking(move || {
            let conversation = hook_conversation(&payload)?;
            store.bind_reported(
                pane,
                conversation,
                "hook",
                if payload.observed_at > 0 {
                    payload.observed_at
                } else {
                    chrono::Utc::now().timestamp_millis()
                },
            )
        })
        .await??;
        Ok::<_, anyhow::Error>(Json(serde_json::json!({"ok":true})))
    }
    .await
    .map_err(|error| (StatusCode::BAD_REQUEST, error.to_string()))
}

#[cfg(test)]
mod tests {
    use super::*;

    fn process_fixture(
        pid: u32,
        parent: u32,
        name: &str,
        group: i32,
        foreground: i32,
        tty: bool,
    ) -> crate::process::ProcessInfo {
        crate::process::ProcessInfo {
            pid,
            parent_pid: parent,
            process_group: group,
            foreground_group: foreground,
            has_tty: tty,
            name: name.into(),
            argv: vec![name.into()],
            cwd: Some(PathBuf::from("/same/project")),
            generation: 1_791_234_567_123_000 + pid as u64,
            started_at_epoch_ms: Some(1_791_234_567_123),
        }
    }

    #[test]
    fn native_agent_selection_preserves_foreground_and_ancestor_proofs_on_every_platform() {
        let processes = HashMap::from([
            (10, process_fixture(10, 1, "zsh", 10, 20, true)),
            (20, process_fixture(20, 10, "codex", 20, 20, true)),
            (21, process_fixture(21, 20, "claude", 20, 20, true)),
            (30, process_fixture(30, 10, "claude", 30, 20, true)),
            (40, process_fixture(40, 10, "codex", 40, 40, false)),
            (50, process_fixture(50, 99, "codex", 50, 50, true)),
        ]);
        let (agent, tool) = foreground_agent(10, &[10, 20, 21, 30, 40, 50], |pid| {
            processes
                .get(&pid)
                .cloned()
                .context("Process is unavailable")
        })
        .unwrap();
        assert_eq!((agent.pid, tool.as_str()), (20, "codex"));
        assert_eq!(agent.generation, 1_791_234_567_123_020);
    }

    #[test]
    fn ambiguous_foreground_agents_and_uninspectable_parents_fail_closed() {
        let processes = HashMap::from([
            (10, process_fixture(10, 1, "zsh", 10, 20, true)),
            (20, process_fixture(20, 10, "codex", 20, 20, true)),
            (30, process_fixture(30, 10, "claude", 20, 20, true)),
        ]);
        assert!(foreground_agent(10, &[20, 30], |pid| processes
            .get(&pid)
            .cloned()
            .context("Process unavailable"))
        .is_err());
        assert!(foreground_agent(10, &[20], |_| anyhow::bail!("Permission denied")).is_err());
        let mut detached = processes[&20].clone();
        detached.parent_pid = 99;
        assert!(foreground_agent(10, &[20], |pid| {
            if pid == 20 {
                Ok(detached.clone())
            } else {
                anyhow::bail!("Parent exited")
            }
        })
        .is_err());
    }

    #[test]
    fn process_parent_cycles_cannot_become_foreground_identity() {
        let mut cyclic = process_fixture(20, 21, "codex", 20, 20, true);
        assert!(foreground_agent(10, &[20], |_| Ok(cyclic.clone())).is_err());
        cyclic.parent_pid = 20;
        assert!(foreground_agent(10, &[20], |_| Ok(cyclic.clone())).is_err());
    }

    fn pane(id: &str) -> PaneIdentity {
        PaneIdentity {
            pane_id: id.into(),
            server_pid: 1,
            server_start: 1,
            root_pid: 900_001,
            root_start: 1,
            agent_pid: 900_001,
            agent_start: 1,
            tool: "codex".into(),
            cwd: "/same/project".into(),
        }
    }
    fn conversation(id: &str) -> Conversation {
        Conversation {
            id: id.into(),
            tool: "codex".into(),
            title: id.into(),
            updated_at: 0,
            path: format!("/logs/{id}.jsonl").into(),
        }
    }
    fn store(directory: &tempfile::TempDir) -> BindingStore {
        BindingStore::new(directory.path().join("bindings.db")).unwrap()
    }

    #[test]
    fn bundled_sqlite_includes_concurrent_close_deadlock_fix() {
        // 3.51.0/3.51.1 could deadlock unixClose against unixLock and freeze
        // every SQLite user in the daemon. 3.51.3 also fixes the WAL-reset bug.
        assert!(rusqlite::version_number() >= 3_051_003);
    }

    #[tokio::test(flavor = "current_thread")]
    async fn binding_resolution_does_not_block_connection_handling_on_database_contention() {
        let directory = tempfile::tempdir().unwrap();
        let store = store(&directory);
        let transcript = directory.path().join("conversation-A.jsonl");
        fs::write(&transcript, "").unwrap();
        let mut selected = conversation("conversation-A");
        selected.path = transcript;
        store.bind(pane("%1"), selected, "manual").unwrap();
        let locker = Connection::open(&store.path).unwrap();
        locker.execute_batch("BEGIN EXCLUSIVE").unwrap();
        let lookup = tokio::spawn(async move { store.resolve_inspected_pane(pane("%1")).await });
        // A timer must run on the sole runtime worker while SQLite is waiting.
        // The locker eventually releases independently, so a regression fails
        // without leaving the test process permanently blocked.
        let release = std::thread::spawn(move || {
            std::thread::sleep(std::time::Duration::from_millis(500));
            locker.execute_batch("ROLLBACK").unwrap();
        });
        let start = std::time::Instant::now();
        tokio::time::sleep(std::time::Duration::from_millis(20)).await;
        assert!(start.elapsed() < std::time::Duration::from_millis(300));
        assert_eq!(lookup.await.unwrap().unwrap().status, "bound");
        release.join().unwrap();
    }

    #[test]
    fn independent_conversations_in_one_directory_keep_distinct_links_and_storage() {
        let directory = tempfile::tempdir().unwrap();
        let store = store(&directory);
        let first = store
            .bind(pane("%1"), conversation("conversation-A"), "manual")
            .unwrap();
        let second = store
            .bind(pane("%2"), conversation("conversation-B"), "manual")
            .unwrap();
        assert_ne!(first.binding_id, second.binding_id);
        assert_ne!(first.storage_key(), second.storage_key());
        assert_eq!(
            store.current(&pane("%1")).unwrap().unwrap().conversation_id,
            "conversation-A"
        );
        assert_eq!(
            store.current(&pane("%2")).unwrap().unwrap().conversation_id,
            "conversation-B"
        );
    }

    #[test]
    fn agy_does_not_reuse_a_cached_binding_without_live_presence() {
        let dir = tempfile::tempdir().unwrap();
        let store = store(&dir);
        let mut pane = pane("%3");
        pane.tool = "agy".into();
        let mut stale = conversation("stale-identifier");
        stale.tool = "agy".into();
        store.bind(pane.clone(), stale, "process").unwrap();
        let state = store.resolve_pane(pane).unwrap();
        assert_eq!(state.status, "required");
        assert!(state.binding.is_none());
        assert!(state.candidates.is_empty());
    }

    #[test]
    fn restart_restores_the_same_link_for_the_same_process_generation() {
        let directory = tempfile::tempdir().unwrap();
        let original = store(&directory)
            .bind(pane("%1"), conversation("conversation-A"), "hook")
            .unwrap();
        let restored = store(&directory).current(&pane("%1")).unwrap().unwrap();
        assert_eq!(original, restored);
    }

    #[test]
    fn resume_changes_identity_without_reusing_previous_lease_or_history() {
        let directory = tempfile::tempdir().unwrap();
        let store = store(&directory);
        let first = store
            .bind(pane("%1"), conversation("conversation-A"), "hook")
            .unwrap();
        let next = store
            .bind(
                pane("%1"),
                conversation("older-resumed-conversation"),
                "hook",
            )
            .unwrap();
        assert_ne!(first.binding_id, next.binding_id);
        assert_ne!(first.storage_key(), next.storage_key());
        assert!(store.by_id(&first.binding_id).is_err());
    }

    #[test]
    fn reused_pid_and_pane_ids_do_not_restore_a_stale_lease() {
        let directory = tempfile::tempdir().unwrap();
        let store = store(&directory);
        let first = store
            .bind(pane("%1"), conversation("conversation-A"), "manual")
            .unwrap();
        let mut restarted = pane("%1");
        restarted.agent_start += 1;
        let next = store
            .bind(restarted, conversation("conversation-A"), "hook")
            .unwrap();
        assert_ne!(first.binding_id, next.binding_id);
        assert_eq!(first.storage_key(), next.storage_key());
        assert!(store.by_id(&first.binding_id).is_err());
    }

    #[test]
    fn delayed_startup_hook_cannot_overwrite_a_newer_resume_or_manual_choice() {
        let directory = tempfile::tempdir().unwrap();
        let store = store(&directory);
        let original = store
            .bind_reported(pane("%1"), conversation("conversation-A"), "hook", 100)
            .unwrap();
        let resumed = store
            .bind_reported(pane("%1"), conversation("conversation-B"), "manual", 200)
            .unwrap();
        let delayed = store
            .bind_reported(pane("%1"), conversation("conversation-A"), "hook", 150)
            .unwrap();
        assert_eq!(delayed.binding_id, resumed.binding_id);
        assert_eq!(delayed.conversation_id, "conversation-B");
        assert!(store.by_id(&original.binding_id).is_err());
    }

    #[test]
    fn concurrent_watchers_share_one_lease_and_older_registration_cannot_win() {
        let directory = tempfile::tempdir().unwrap();
        let store = store(&directory);
        let mut threads = Vec::new();
        for _ in 0..8 {
            let store = store.clone();
            threads.push(std::thread::spawn(move || {
                store
                    .bind_reported(pane("%1"), conversation("conversation-A"), "hook", 100)
                    .unwrap()
                    .binding_id
            }));
        }
        let ids = threads
            .into_iter()
            .map(|t| t.join().unwrap())
            .collect::<Vec<_>>();
        assert!(ids.iter().all(|id| id == &ids[0]));
        let mut threads = Vec::new();
        for index in 0..8 {
            let store = store.clone();
            threads.push(std::thread::spawn(move || {
                store
                    .bind_reported(
                        pane("%1"),
                        conversation(if index % 2 == 0 {
                            "conversation-B"
                        } else {
                            "conversation-A"
                        }),
                        "hook",
                        if index % 2 == 0 { 300 } else { 200 },
                    )
                    .unwrap()
            }));
        }
        for thread in threads {
            thread.join().unwrap();
        }
        assert_eq!(
            store.current(&pane("%1")).unwrap().unwrap().conversation_id,
            "conversation-B"
        );
    }

    #[test]
    fn one_live_conversation_cannot_be_accidentally_linked_to_two_terminal_writers() {
        let directory = tempfile::tempdir().unwrap();
        let store = store(&directory);
        let mut first_pane = pane("%1");
        first_pane.agent_pid = std::process::id();
        first_pane.agent_start = process_start(std::process::id()).unwrap();
        store
            .bind(first_pane, conversation("conversation-A"), "manual")
            .unwrap();
        assert!(store
            .bind(pane("%2"), conversation("conversation-A"), "manual")
            .is_err());
    }

    #[test]
    fn cached_directory_match_without_identity_evidence_requires_selection() {
        let directory = tempfile::tempdir().unwrap();
        let store = store(&directory);
        let unlinked = store.resolve_pane(pane("%1")).unwrap();
        assert_eq!(unlinked.status, "required");
        assert!(unlinked.binding.is_none());
    }

    #[test]
    fn ids_cannot_be_paths_or_command_fragments() {
        for id in ["../../private", "abc;command", "a/b/session", "short"] {
            assert!(!valid_id(id));
        }
        assert!(valid_id("01a11981-6ad0-7300-94d2-c653ae4a0973"));
    }

    #[test]
    fn codex_identity_is_only_the_full_native_footer_below_the_cursor() {
        let id = "01a11981-6ad0-7300-94d2-c653ae4a0973";
        assert_eq!(parse_codex_terminal_id(&format!("Agent output\n› draft\n\n  {id} · model · folder\n  ← for agents · ? for shortcuts\n"), 1), Some(CodexTerminalId::Complete(id.into())));
        assert_eq!(
            parse_codex_terminal_id(&format!("Agent output\n› draft\n\n  {id}\n\n"), 1),
            Some(CodexTerminalId::Complete(id.into()))
        );
        for screen in [
            format!("  {id}\n› draft\n\nmodel · folder\n? for shortcuts"),
            format!("› draft\n  {id}\nmodel\n? for shortcuts"),
            format!("› {id}\n\nmodel\n? for shortcuts"),
            "› draft\n\n  01a11981-6ad0-7300-94d2…\n? for shortcuts".into(),
            format!("› draft\n\nSession ID: {id}\nEnter to select"),
        ] {
            assert!(parse_codex_terminal_id(&screen, 1).is_none(), "{screen}");
        }
    }

    #[test]
    fn codex_identity_survives_the_scrollback_shortcuts_hint() {
        let id = "01a1278e-30c6-7af3-bcc6-8641b02f261a";
        let screen = format!(
            "  ↓ Back to bottom · esc\n\n› Ask Codex to do anything\n\n  {id} · model · folder\n  enter/esc latest · ? shortcuts\n"
        );
        assert_eq!(
            parse_codex_terminal_id(&screen, 2),
            Some(CodexTerminalId::Complete(id.into()))
        );
        // The same hint cannot turn a draft or assistant-text UUID into identity.
        assert!(parse_codex_terminal_id(&screen, 4).is_none());
        for screen in [
            format!("  {id}\n› draft\n\nmodel · folder\nenter/esc latest · ? shortcuts"),
            format!("› {id}\n\nmodel\nenter/esc latest · ? shortcuts"),
            "› draft\n\n  01a1278e-30c6-7af3-bcc6…\nenter/esc latest · ? shortcuts".into(),
        ] {
            assert!(parse_codex_terminal_id(&screen, 1).is_none(), "{screen}");
        }
    }

    #[test]
    fn codex_identity_does_not_depend_on_bottom_key_hints() {
        let id = "01a1278e-30c6-7af3-bcc6-8641b02f261a";
        for hint in [
            "? for shortcuts",
            "enter/esc latest · ? shortcuts",
            "esc latest",
            "tab queue message",
            "esc to interrupt",
            "",
        ] {
            let screen = format!("Agent output\n› draft\n\n  {id} · model\n  {hint}\n");
            assert_eq!(
                parse_codex_terminal_id(&screen, 1),
                Some(CodexTerminalId::Complete(id.into())),
                "{hint}"
            );
        }
        // A UUID above the footer is not identity, even beside a plausible hint.
        assert!(parse_codex_terminal_id(
            &format!("› draft\n\n  {id}\n? for shortcuts\nother footer\n"),
            0
        )
        .is_none());
    }

    #[test]
    fn codex_identity_survives_a_wrapped_native_status_line() {
        let id = "01a1d84f-0a09-7ee2-bbe2-bb4620d6c3a0";
        for hint in [
            "← for agents       Goal achieved (20m)",
            "Goal stalled (/goal resume)",
            "esc latest",
            "",
        ] {
            let screen = format!(
                "Agent output\n\n» Ask Codex to do anything\n\n  {id} ·\n  GPT-6.1-Sol ultra · ~ · Context 59%\n  left · Main [default]\n  {hint}\n"
            );
            assert_eq!(
                parse_codex_terminal_id(&screen, 2),
                Some(CodexTerminalId::Complete(id.into())),
                "{hint}"
            );
            // A UUID in the composer cannot identify a conversation.
            assert!(parse_codex_terminal_id(&screen, 4).is_none());
        }
        // Never search above the native status block, through its blank
        // separator, or through output/menu rows with a different indentation.
        for screen in [
            format!("» draft\n\n  {id} ·\n\n  model · folder\n  hint\n"),
            format!("» draft\n\n  {id}\nEnter to select\n  hint\n"),
            format!("  {id}\n» draft\n\n  model · folder\n  context · branch\n  hint\n"),
            format!("» draft\n\n  model · {id}\n  context · branch\n  hint\n"),
        ] {
            assert!(parse_codex_terminal_id(&screen, 0).is_none(), "{screen}");
        }
    }

    #[test]
    fn codex_identity_survives_a_native_status_on_the_last_viewport_row() {
        // Sanitized geometry captured from KrebsBot: 122 columns, 51 rows,
        // cursor on row 48, a blank composer separator on row 49, then the
        // native status on row 50. Codex omitted its bottom keyboard hint.
        let id = "01a11981-6ad0-7300-94d2-c653ae4a0973";
        let mut lines = vec!["history".to_string(); 51];
        lines[47] = "› existing draft".into();
        lines[48] = "  continuation".into();
        lines[49] = String::new();
        lines[50] = format!("  {id} · model · folder · Context 66% left");
        let screen = lines.join("\n") + "\n";
        assert_eq!(
            parse_codex_terminal_id(&screen, 48),
            Some(CodexTerminalId::Complete(id.into()))
        );
    }

    #[test]
    fn codex_native_status_keeps_identity_with_or_without_its_hint_row() {
        let id = "01a11981-6ad0-7300-94d2-c653ae4a0973";
        for status in [
            format!("  {id}"),
            format!("  {id} · model · folder"),
            format!("  {id} ·\n  model · folder\n  Context 66% left"),
        ] {
            for hint in ["", "\n", "\n  ← for agents · ? for shortcuts"] {
                let screen = format!("History\n› draft\n\n{status}{hint}\n");
                assert_eq!(
                    parse_codex_terminal_id(&screen, 1),
                    Some(CodexTerminalId::Complete(id.into())),
                    "{screen}"
                );
            }
        }
    }

    #[test]
    fn codex_last_row_status_preserves_explicit_prefix_rules() {
        for (status, expected) in [
            (
                "01a11981-6ad0-7300-94d2… · model",
                CodexTerminalId::Prefix("01a11981-6ad0-7300-94d2".into()),
            ),
            (
                "01a11981-6ad0-7300-94d2… Goal achieved",
                CodexTerminalId::GoalPrefix("01a11981-6ad0-7300-94d2".into()),
            ),
        ] {
            assert_eq!(
                parse_codex_terminal_id(&format!("History\n› draft\n\n  {status}\n"), 1),
                Some(expected)
            );
        }
        assert!(parse_codex_terminal_id("History\n› draft\n\n  01a11981… · model\n", 1).is_none());
    }

    #[test]
    fn codex_last_row_does_not_promote_drafts_output_or_menus_to_identity() {
        let id = "01a11981-6ad0-7300-94d2-c653ae4a0973";
        for (screen, cursor) in [
            (format!("History\n› draft\n\n{id}\n"), 1),
            (format!("History\n› draft\n\n  {id}\n"), 3),
            (format!("History\n› draft\n  {id}\n"), 1),
            (
                format!("  {id}\n› draft\n\n  model\n  Context 66% left\n"),
                1,
            ),
            (format!("History\n› draft\n\nSession ID:\n  {id}\n"), 1),
            (format!("History\n› draft\n\n  model · {id}\n"), 1),
            (
                format!("History\n› draft\n\n  {id} ·\nEnter to select\n  model\n"),
                1,
            ),
        ] {
            assert!(
                parse_codex_terminal_id(&screen, cursor).is_none(),
                "{screen}"
            );
        }
    }

    #[test]
    fn last_row_native_conversation_switch_replaces_the_old_lease_in_the_same_process() {
        let directory = tempfile::tempdir().unwrap();
        let store = store(&directory);
        let identity = pane("%1");
        let first_id = "01a11981-6ad0-7300-94d2-c653ae4a0973";
        let next_id = "01a11982-6ad0-7300-94d2-c653ae4a0973";
        let resolve = |id: &str| {
            let screen = format!("History\n› draft\n\n  {id} · model\n");
            let Some(CodexTerminalId::Complete(id)) = parse_codex_terminal_id(&screen, 1) else {
                panic!("native last-row identity was not recognized");
            };
            store
                .resolve_pane_with_terminal(identity.clone(), Some(id))
                .unwrap()
                .binding
                .unwrap()
        };
        let first = resolve(first_id);
        assert_eq!(resolve(first_id).binding_id, first.binding_id);
        let next = resolve(next_id);
        assert_ne!(first.binding_id, next.binding_id);
        assert_eq!(next.conversation_id, next_id);
        assert!(store.by_id(&first.binding_id).is_err());
        let hidden = store.resolve_pane_with_terminal(identity, None).unwrap();
        assert_eq!(hidden.status, "required");
        assert!(hidden.binding.is_none());
    }

    #[test]
    fn codex_goal_banner_keeps_the_complete_native_identity() {
        let id = "01a1289e-5db8-76c1-a826-d4835b6537d9";
        let screen = format!("Agent output\n› draft\n\n  {id} Goal achieved (2h 41m)\n  ← for agents · ? for shortcuts\n");
        assert_eq!(
            parse_codex_terminal_id(&screen, 1),
            Some(CodexTerminalId::Complete(id.into()))
        );
    }

    #[test]
    fn codex_goal_footer_reports_truncation_instead_of_losing_identity() {
        let prefix = "01a1289e-5db8-76c1-";
        for banner in [
            "Goal achieved (2h 41m)",
            "Goal paused",
            "Goal budget reached",
            "",
        ] {
            let screen = format!(
                "Agent output\n› draft\n\n  {prefix}… {banner}\n  ← for agents · ? for shortcuts\n"
            );
            assert_eq!(
                parse_codex_terminal_id(&screen, 1),
                Some(if banner.starts_with("Goal ") {
                    CodexTerminalId::GoalPrefix(prefix.into())
                } else {
                    CodexTerminalId::Prefix(prefix.into())
                })
            );
        }
        for screen in [
            format!("  {prefix}…\n› draft\n\nmodel · folder\n? for shortcuts\n"),
            format!("› {prefix}…\n\nmodel · folder\n? for shortcuts\n"),
            format!("Agent output\n› draft\n\nSession ID: {prefix}…\nEnter to select\n"),
            format!("Agent output\n› draft\n\n  {prefix}\n? for shortcuts\n"),
            "Agent output\n› draft\n\n  01a1289… Goal achieved\n? for shortcuts\n".into(),
            "Agent output\n› draft\n\n  01a1289e_bad8-76c1-… Goal achieved\n? for shortcuts\n"
                .into(),
        ] {
            assert!(parse_codex_terminal_id(&screen, 1).is_none(), "{screen}");
        }
    }

    fn codex_index(directory: &tempfile::TempDir, threads: &[(&str, &str, bool)]) -> PathBuf {
        let path = directory.path().join("codex-index.sqlite");
        let connection = Connection::open(&path).unwrap();
        connection
            .execute_batch("CREATE TABLE threads(id TEXT PRIMARY KEY, cwd TEXT, archived INTEGER)")
            .unwrap();
        for (id, cwd, archived) in threads {
            connection
                .execute(
                    "INSERT INTO threads VALUES(?,?,?)",
                    params![id, cwd, archived],
                )
                .unwrap();
        }
        path
    }

    #[test]
    fn codex_truncated_identity_distinguishes_two_conversations_in_the_same_folder() {
        let directory = tempfile::tempdir().unwrap();
        let first = "01a1289e-5db8-76c1-a826-d4835b6537d9";
        let second = "01a0da32-841e-7100-9e6e-a200cbd74290";
        let path = codex_index(
            &directory,
            &[
                (first, "/same/project", false),
                (second, "/same/project", false),
            ],
        );
        assert_eq!(
            codex_id_from_prefix(&path, &first[..19]).unwrap(),
            Some(first.into())
        );
        assert_eq!(
            codex_id_from_prefix(&path, &second[..19]).unwrap(),
            Some(second.into())
        );
        // Reopening the database must not depend on an in-memory registration.
        assert_eq!(
            codex_id_from_prefix(&path, &first[..19]).unwrap(),
            Some(first.into())
        );
        assert!(codex_id_from_prefix(&path, "01a1289e-5db8-76c0-")
            .unwrap()
            .is_none());
        assert!(codex_id_from_prefix(&path, "01a1289e").unwrap().is_none());
    }

    #[test]
    fn codex_truncated_identity_rejects_collisions_across_folders_and_archived_threads() {
        let directory = tempfile::tempdir().unwrap();
        let first = "01a1289e-5db8-76c1-a826-d4835b6537d9";
        let second = "01a1289e-5db8-76c1-b826-d4835b6537d9";
        let path = codex_index(
            &directory,
            &[
                (first, "/first/project", false),
                (second, "/other/project", true),
            ],
        );
        assert!(codex_id_from_prefix(&path, &first[..19]).unwrap().is_none());
        // A longer native prefix can disambiguate them; a directory cannot.
        assert_eq!(
            codex_id_from_prefix(&path, &first[..20]).unwrap(),
            Some(first.into())
        );
    }

    #[test]
    fn codex_paused_goal_requires_matching_persisted_goal_identity() {
        let id = "01a12d3c-09b3-7f41-b4ce-d4835b6537d9";
        let prefix = &id[..14];
        let screen = format!(
            "Agent output\n› draft\n\n  {prefix}… Goal paused (/goal resume)\n  ? for shortcuts\n"
        );
        assert_eq!(
            parse_codex_terminal_id(&screen, 1),
            Some(CodexTerminalId::GoalPrefix(prefix.into()))
        );
        assert!(parse_codex_terminal_id(
            &screen.replace("Goal paused (/goal resume)", "model · folder"),
            1
        )
        .is_none());
        let directory = tempfile::tempdir().unwrap();
        let path = codex_index(&directory, &[(id, "/same/project", false)]);
        let goals_path = directory.path().join("goals.sqlite");
        let goals = Connection::open(&goals_path).unwrap();
        goals
            .execute_batch("CREATE TABLE thread_goals(thread_id TEXT PRIMARY KEY,status TEXT)")
            .unwrap();
        assert!(codex_goal_id_from_prefix(&path, &goals_path, prefix)
            .unwrap()
            .is_none());
        goals
            .execute("INSERT INTO thread_goals VALUES(?, 'paused')", [id])
            .unwrap();
        assert_eq!(
            codex_goal_id_from_prefix(&path, &goals_path, prefix).unwrap(),
            Some(id.into())
        );
        goals
            .execute("UPDATE thread_goals SET status='complete'", [])
            .unwrap();
        assert_eq!(
            codex_goal_id_from_prefix(&path, &goals_path, prefix).unwrap(),
            Some(id.into())
        );
        assert_eq!(
            codex_goal_id_from_prefix(&path, &goals_path, &id[..8]).unwrap(),
            Some(id.into())
        );
    }

    #[test]
    fn codex_short_goal_prefix_cannot_choose_between_thread_or_goal_collisions() {
        let first = "01a12d3c-09b3-7f41-b4ce-d4835b6537d9";
        let second = "01a12d3c-09b3-7a41-b4ce-d4835b6537d9";
        let prefix = &first[..14];
        let directory = tempfile::tempdir().unwrap();
        let path = codex_index(
            &directory,
            &[
                (first, "/same/project", false),
                (second, "/other/project", true),
            ],
        );
        let goals_path = directory.path().join("goals.sqlite");
        let goals = Connection::open(&goals_path).unwrap();
        goals
            .execute_batch("CREATE TABLE thread_goals(thread_id TEXT PRIMARY KEY,status TEXT)")
            .unwrap();
        goals
            .execute("INSERT INTO thread_goals VALUES(?, 'paused')", [first])
            .unwrap();
        assert!(codex_goal_id_from_prefix(&path, &goals_path, prefix)
            .unwrap()
            .is_none());
        Connection::open(&path)
            .unwrap()
            .execute("DELETE FROM threads", [])
            .unwrap();
        // A new goal without its first transcript can still be identified.
        assert_eq!(
            codex_goal_id_from_prefix(&path, &goals_path, prefix).unwrap(),
            Some(first.into())
        );
        goals
            .execute("INSERT INTO thread_goals VALUES(?, 'complete')", [second])
            .unwrap();
        // A different goal status cannot be used to break a UUID collision.
        assert!(codex_goal_id_from_prefix(&path, &goals_path, prefix)
            .unwrap()
            .is_none());
    }

    #[test]
    fn hiding_terminal_identity_does_not_reuse_a_cached_conversation() {
        let directory = tempfile::tempdir().unwrap();
        let store = store(&directory);
        let identity = pane("%1");
        store
            .bind(
                identity.clone(),
                conversation("conversation-A"),
                "terminal-id",
            )
            .unwrap();
        let state = store.resolve_pane_with_terminal(identity, None).unwrap();
        assert_eq!(state.status, "required");
        assert!(state.binding.is_none());
    }
}
