use super::{register, Question, Ticket};
use anyhow::{Context, Result};
use futures::{future::BoxFuture, FutureExt, SinkExt, StreamExt};
use serde_json::{json, Value};
use std::{
    collections::HashMap,
    os::unix::fs::{FileTypeExt, MetadataExt},
    path::{Path, PathBuf},
    sync::{Arc, LazyLock, Mutex, Weak},
};
use tokio::{net::UnixStream, task::JoinHandle};
use tokio_tungstenite::tungstenite::Message;

pub type Writer = Arc<dyn Fn(Value) -> BoxFuture<'static, bool> + Send + Sync>;
struct Call {
    _ticket: Ticket,
    task: JoinHandle<()>,
    turn: String,
}
impl Drop for Call {
    fn drop(&mut self) {
        self.task.abort();
    }
}
#[derive(Default)]
pub struct Calls {
    pending: HashMap<(String, String), Call>,
}

impl Calls {
    /// True when the incoming RPC request is owned by this question adapter.
    pub fn event(
        &mut self,
        frame: &Value,
        bound: Option<(&str, &str)>,
        write: &Writer,
    ) -> Result<bool> {
        let params = &frame["params"];
        let thread = params["threadId"].as_str().unwrap_or_default();
        if bound.is_some_and(|(id, _)| id != thread) {
            return Ok(false);
        }
        let method = frame["method"].as_str().unwrap_or_default();
        match method {
            "serverRequest/resolved" => {
                self.pending
                    .remove(&(thread.into(), params["requestId"].to_string()));
            }
            "turn/completed" => {
                if let Some(turn) = params.pointer("/turn/id").and_then(Value::as_str) {
                    self.pending
                        .retain(|(t, _), c| t != thread || c.turn != turn);
                }
            }
            "item/tool/requestUserInput" => {
                let rpc = frame
                    .get("id")
                    .filter(|v| v.is_string() || v.is_number())
                    .context("Missing question callback ID")?
                    .clone();
                anyhow::ensure!(!thread.is_empty(), "Missing question thread");
                let key = (thread.to_string(), rpc.to_string());
                if self.pending.contains_key(&key) {
                    return Ok(true);
                }
                let questions: Vec<Question> = serde_json::from_value(params["questions"].clone())?;
                let scope = bound
                    .map(|(_, s)| s.to_owned())
                    .unwrap_or_else(|| format!("codex:{thread}"));
                let (ticket, answer) = register(
                    scope,
                    questions,
                    params["isBlocking"].as_bool().unwrap_or(true),
                    params["turnId"].as_str().unwrap_or_default(),
                    params["itemId"].as_str().unwrap_or_default(),
                )?;
                let write = write.clone();
                let request_id = ticket.0.clone();
                let task = tokio::spawn(async move {
                    if let Ok(delivery) = answer.await {
                        let answers: serde_json::Map<_, _> = delivery
                            .answers
                            .into_iter()
                            .map(|(id, values)| (id, json!({"answers":values})))
                            .collect();
                        let ok = write(json!({"id":rpc,"result":{"answers":answers}})).await;
                        if !ok {
                            super::REGISTRY.lock().unwrap().pending.remove(&request_id);
                            super::changed();
                        }
                        let _ = delivery.receipt.send(ok);
                    }
                });
                self.pending.insert(
                    key,
                    Call {
                        _ticket: ticket,
                        task,
                        turn: params["turnId"].as_str().unwrap_or_default().into(),
                    },
                );
                return Ok(true);
            }
            _ => {}
        }
        Ok(false)
    }
}
pub struct Peer(JoinHandle<()>);
impl Drop for Peer {
    fn drop(&mut self) {
        self.0.abort();
    }
}
static PEERS: LazyLock<Mutex<HashMap<String, Weak<Peer>>>> = LazyLock::new(Default::default);

fn owned_socket(path: &Path) -> bool {
    path.is_absolute()
        && std::fs::metadata(path)
            .is_ok_and(|m| m.file_type().is_socket() && m.uid() == unsafe { libc::geteuid() })
}
fn socket_for(pid: u32) -> Option<PathBuf> {
    let argv = crate::process::argv(pid).ok()?;
    let mut args = argv.iter().skip(1);
    while let Some(arg) = args.next() {
        if arg == "--remote" || arg.starts_with("--remote=") {
            let url = arg
                .strip_prefix("--remote=")
                .or_else(|| args.next().map(String::as_str))?;
            let path = PathBuf::from(url.strip_prefix("unix://")?);
            return owned_socket(&path).then_some(path);
        }
    }
    let home = std::env::var_os("CODEX_HOME")
        .map(PathBuf::from)
        .or_else(|| dirs::home_dir().map(|h| h.join(".codex")))?;
    let record: Value =
        serde_json::from_slice(&std::fs::read(home.join("app-server-daemon/daemon.pid")).ok()?)
            .ok()?;
    let daemon: u32 = record["pid"].as_u64()?.try_into().ok()?;
    if !crate::process::argv(daemon)
        .ok()?
        .iter()
        .any(|a| a == "--managed-daemon")
    {
        return None;
    }
    let fd = std::fs::read_dir(format!("/proc/{daemon}/fd")).ok()?;
    let inodes: std::collections::HashSet<_> = fd
        .flatten()
        .filter_map(|e| {
            std::fs::read_link(e.path())
                .ok()?
                .to_str()?
                .strip_prefix("socket:[")?
                .strip_suffix(']')
                .map(str::to_owned)
        })
        .collect();
    let sockets = std::fs::read_to_string("/proc/net/unix").ok()?;
    let mut candidates = std::collections::HashSet::new();
    candidates.extend(sockets.lines().filter_map(|line| {
        let f: Vec<_> = line.split_whitespace().collect();
        (f.len() == 8 && inodes.contains(f[6]) && owned_socket(Path::new(f[7])))
            .then(|| PathBuf::from(f[7]))
    }));
    if candidates.len() != 1 {
        return None;
    }
    let path = candidates.into_iter().next()?;
    // A standalone TUI can coexist with the managed daemon. Require an
    // established socket from this TUI process to the selected daemon.
    let links = std::process::Command::new("ss")
        .args(["-xnpH"])
        .output()
        .ok()?;
    let text = std::str::from_utf8(&links.stdout).ok()?;
    let owner = format!("pid={pid},");
    let peers: std::collections::HashSet<_> = text
        .lines()
        .filter(|line| line.contains(&owner))
        .filter_map(|line| {
            let f: Vec<_> = line.split_whitespace().collect();
            f.get(7).copied()
        })
        .collect();
    let daemon_owner = format!("pid={daemon},");
    text.lines()
        .any(|line| {
            let f: Vec<_> = line.split_whitespace().collect();
            f.len() >= 8
                && line.contains(&daemon_owner)
                && f[4] == path.to_str().unwrap_or("")
                && peers.contains(f[5])
        })
        .then_some(path)
}
type Socket = tokio_tungstenite::WebSocketStream<UnixStream>;

async fn rpc(ws: &mut Socket, method: &str, params: Value) -> Result<Value> {
    let id = uuid::Uuid::new_v4().to_string();
    ws.send(Message::Text(
        json!({"id":id,"method":method,"params":params})
            .to_string()
            .into(),
    ))
    .await?;
    tokio::time::timeout(std::time::Duration::from_secs(4), async {
        while let Some(frame) = ws.next().await {
            let frame = frame?;
            if !frame.is_text() {
                continue;
            }
            let value: Value = serde_json::from_str(frame.to_text()?)?;
            if value["id"] == id && value.get("method").is_none() {
                return value
                    .get("result")
                    .cloned()
                    .context("Codex refused question lookup");
            }
        }
        anyhow::bail!("Codex disconnected")
    })
    .await?
}
async fn connect(path: &Path) -> Result<Socket> {
    let socket = UnixStream::connect(path).await?;
    let (mut ws, _) = tokio_tungstenite::client_async("ws://localhost/", socket).await?;
    rpc(&mut ws,"initialize",json!({"clientInfo":{"name":"webmux_questions","version":"1"},"capabilities":{"experimentalApi":true}})).await?;
    ws.send(Message::Text(
        json!({"method":"initialized"}).to_string().into(),
    ))
    .await?;
    Ok(ws)
}

/// A question dialog can hide the thread ID footer. Bind this one operation to
/// one live callback on the verified daemon that matches this pane.
async fn waiting_thread(ws: &mut Socket, path: &Path, form: &str) -> Result<String> {
    let mut waiting = Vec::new();
    let mut cursor = Value::Null;
    loop {
        let page = rpc(
            ws,
            "thread/loaded/list",
            json!({"limit":100,"cursor":cursor}),
        )
        .await?;
        for id in page["data"].as_array().context("Missing loaded threads")? {
            let thread = rpc(
                ws,
                "thread/read",
                json!({"threadId":id,"includeTurns":false}),
            )
            .await?;
            if thread
                .pointer("/thread/status/activeFlags")
                .and_then(Value::as_array)
                .is_some_and(|flags| flags.iter().any(|f| f == "waitingOnUserInput"))
            {
                waiting.push(id.as_str().context("Invalid thread ID")?.to_owned());
            }
        }
        cursor = page["nextCursor"].clone();
        if cursor.is_null() {
            break;
        }
    }
    if waiting.len() == 1 {
        return Ok(waiting.remove(0));
    }
    let mut matched = None;
    for thread in waiting {
        let mut observer = connect(path).await?;
        subscribe(&mut observer, &thread).await?;
        // Resuming a loaded thread replays the outstanding callback. A missing
        // replay is ambiguous, so leave the native prompt in control.
        let questions = tokio::time::timeout(std::time::Duration::from_secs(3), async {
            while let Some(frame) = observer.next().await {
                let frame = frame?;
                if frame.is_text() {
                    let v: Value = serde_json::from_str(frame.to_text()?)?;
                    if v["method"] == "item/tool/requestUserInput"
                        && v["params"]["threadId"] == thread
                    {
                        return Ok(v["params"]["questions"].clone());
                    }
                }
            }
            anyhow::bail!("Codex disconnected")
        })
        .await??;
        if matches_form(form, &questions) {
            anyhow::ensure!(
                matched.is_none(),
                "Identical question in two Codex terminals"
            );
            matched = Some(thread);
        }
    }
    matched.context("Could not uniquely identify this Codex question")
}
async fn modal(pane: &crate::chat_binding::PaneIdentity) -> Result<String> {
    let capture = tokio::process::Command::new("tmux")
        .args([
            "display-message",
            "-p",
            "-t",
            &pane.pane_id,
            "#{pid} #{pane_pid} #{pane_in_mode}",
            ";",
            "capture-pane",
            "-p",
            "-t",
            &pane.pane_id,
        ])
        .kill_on_drop(true)
        .output()
        .await?;
    let capture = String::from_utf8(capture.stdout)?;
    let (header, screen) = capture.split_once('\n').context("No active pane")?;
    anyhow::ensure!(
        header == format!("{} {} 0", pane.server_pid, pane.root_pid),
        "Pane changed"
    );
    let form =
        crate::chat_activity::codex_question_form(screen).context("No active Codex question")?;
    Ok(form.split_whitespace().collect::<Vec<_>>().join(" "))
}
fn matches_form(form: &str, questions: &Value) -> bool {
    questions.as_array().is_some_and(|batch| {
        batch.iter().any(|q| {
            let Some(prompt) = q["question"].as_str() else {
                return false;
            };
            let prompt = prompt.split_whitespace().collect::<Vec<_>>().join(" ");
            let first_option = q["options"]
                .as_array()
                .and_then(|opts| opts.first())
                .and_then(|opt| opt["label"].as_str());
            !prompt.is_empty()
                && form.contains(&prompt)
                && first_option.is_none_or(|label| {
                    let label = label.split_whitespace().collect::<Vec<_>>().join(" ");
                    form.contains(&format!("1. {label}"))
                })
        })
    })
}
pub fn peer(pane: crate::chat_binding::PaneIdentity) -> Arc<Peer> {
    let key = pane.token();
    let mut peers = PEERS.lock().unwrap();
    peers.retain(|_, p| p.strong_count() > 0);
    if let Some(p) = peers.get(&key).and_then(Weak::upgrade) {
        return p;
    }
    let peer = Arc::new_cyclic(|weak: &Weak<Peer>| {
        let weak = weak.clone();
        Peer(tokio::spawn(async move {
            loop {
                if modal(&pane).await.is_ok() {
                    if let Some(path) = socket_for(pane.agent_pid) {
                        let Some(_active_form) = weak.upgrade() else {
                            return;
                        };
                        let _ = observe(&path, &pane).await;
                    }
                }
                tokio::time::sleep(std::time::Duration::from_secs(1)).await;
            }
        }))
    });
    peers.insert(key, Arc::downgrade(&peer));
    peer
}
async fn subscribe(ws: &mut Socket, thread: &str) -> Result<()> {
    // A replay may arrive before thread/resume returns. Keep reading events now.
    ws.send(Message::Text(
        json!({"id":"watch","method":"thread/resume","params":{"threadId":thread}})
            .to_string()
            .into(),
    ))
    .await?;
    Ok(())
}
async fn observe(path: &Path, pane: &crate::chat_binding::PaneIdentity) -> Result<()> {
    let mut ws = connect(path).await?;
    let thread = waiting_thread(&mut ws, path, &modal(pane).await?).await?;
    subscribe(&mut ws, &thread).await?;
    let (sink, mut stream) = ws.split();
    let sink = Arc::new(tokio::sync::Mutex::new(sink));
    let scope = format!("pane:{}", pane.token());
    let mut calls = Calls::default();
    let mut interval = tokio::time::interval(std::time::Duration::from_secs(1));
    loop {
        let frame = tokio::select! {
            _=interval.tick()=>{modal(pane).await?;continue;},
            frame=stream.next()=>frame.context("Codex disconnected")??,
        };
        if frame.is_close() {
            break;
        }
        if !frame.is_text() {
            continue;
        }
        let value: Value = serde_json::from_str(frame.to_text()?)?;
        if value.get("error").is_some() && value.get("method").is_none() {
            break;
        }
        if value["method"] == "serverRequest/resolved"
            && value["params"]["threadId"] == thread
            && calls.pending.contains_key(&(thread.clone(), value["params"]["requestId"].to_string()))
        {
            break;
        }
        if value["method"] != "item/tool/requestUserInput" || value["params"]["threadId"] != thread
        {
            continue;
        }
        let questions = value["params"]["questions"].clone();
        if !matches_form(&modal(pane).await?, &questions) {
            break;
        }
        let pane = pane.clone();
        let thread_id = thread.clone();
        let path = path.to_owned();
        let sink = sink.clone();
        let write: Writer = Arc::new(move |frame| {
            let pane = pane.clone();
            let thread = thread_id.clone();
            let path = path.clone();
            let sink = sink.clone();
            let questions = questions.clone();
            async move {
                let check = async {
                    let live = crate::chat_binding::inspect_pane(&pane.pane_id).await?;
                    anyhow::ensure!(
                        live.token() == pane.token()
                            && socket_for(live.agent_pid).as_ref() == Some(&path),
                        "Pane changed"
                    );
                    anyhow::ensure!(
                        waiting_thread(&mut connect(&path).await?, &path, &modal(&pane).await?)
                            .await?
                            == thread
                            && matches_form(&modal(&pane).await?, &questions),
                        "Question changed"
                    );
                    sink.lock()
                        .await
                        .send(Message::Text(frame.to_string().into()))
                        .await?;
                    Ok::<_, anyhow::Error>(())
                }
                .await;
                check.is_ok()
            }
            .boxed()
        });
        calls.event(&value, Some((&thread, &scope)), &write)?;
    }
    Ok(())
}
