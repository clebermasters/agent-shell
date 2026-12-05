use super::{register, Question};
use crate::chat_binding::{inspect_pane, BindingStore};
use anyhow::{ensure, Context, Result};
use serde_json::{json, Value};
use std::{
    collections::{HashMap, HashSet},
    fs::{self, OpenOptions},
    os::unix::{
        fs::{DirBuilderExt, MetadataExt, OpenOptionsExt},
        io::AsRawFd,
    },
    sync::{Arc, Mutex},
    time::Duration,
};
use tokio::{
    io::{AsyncBufReadExt, AsyncReadExt, AsyncWriteExt, BufReader},
    net::{UnixListener, UnixStream},
};
use tokio_util::sync::CancellationToken;

type Leases = Arc<Mutex<HashMap<(String, String, String), CancellationToken>>>;

pub fn listen(port: u16, bindings: BindingStore) {
    let result = (|| -> Result<_> {
        let dir = dirs::home_dir()
            .context("No user home")?
            .join(".local/state/agentshell/questions");
        fs::DirBuilder::new()
            .recursive(true)
            .mode(0o700)
            .create(&dir)?;
        let meta = fs::symlink_metadata(&dir)?;
        ensure!(
            meta.is_dir() && meta.uid() == unsafe { libc::geteuid() } && meta.mode() & 0o077 == 0,
            "Question socket directory must be private"
        );
        let lock = OpenOptions::new()
            .write(true)
            .create(true)
            .truncate(false)
            .mode(0o600)
            .open(dir.join(format!("{port}.lock")))?;
        ensure!(
            unsafe { libc::flock(lock.as_raw_fd(), libc::LOCK_EX | libc::LOCK_NB) } == 0,
            "Question socket already in use"
        );
        let path = dir.join(format!("{port}.sock"));
        if path.exists() {
            fs::remove_file(&path)?;
        }
        Ok((UnixListener::bind(path)?, lock))
    })();
    let (listener, lock) = match result {
        Ok(v) => v,
        Err(e) => {
            tracing::warn!("Claude question hook unavailable: {e}");
            return;
        }
    };
    tokio::spawn(async move {
        let _lock = lock;
        let leases = Leases::default();
        while let Ok((stream, _)) = listener.accept().await {
            let bindings = bindings.clone();
            let leases = leases.clone();
            tokio::spawn(async move {
                let _ = handle(stream, bindings, leases).await;
            });
        }
    });
}
async fn handle(stream: UnixStream, bindings: BindingStore, leases: Leases) -> Result<()> {
    ensure!(
        stream.peer_cred()?.uid() == unsafe { libc::geteuid() },
        "Wrong local user"
    );
    let (r, mut writer) = stream.into_split();
    let mut reader = BufReader::new(r);
    let mut line = String::new();
    tokio::time::timeout(
        Duration::from_secs(3),
        (&mut reader).take(512 * 1024).read_line(&mut line),
    )
    .await??;
    ensure!(line.ends_with('\n'), "Incomplete question");
    let event: Value = serde_json::from_str(&line)?;
    let pane = inspect_pane(event["paneId"].as_str().context("Missing pane")?).await?;
    ensure!(
        pane.tool == "claude"
            && Some(u64::from(pane.agent_pid)) == event["agentPid"].as_u64()
            && Some(pane.agent_start) == event["agentStart"].as_u64()
            && Some(u64::from(pane.server_pid)) == event["serverPid"].as_u64()
            && Some(pane.server_start) == event["serverStart"].as_u64(),
        "Agent changed"
    );
    let binding = bindings
        .resolve_inspected_pane(pane)
        .await?
        .binding
        .context("Conversation unavailable")?;
    ensure!(
        Some(binding.conversation_id.as_str()) == event["sessionId"].as_str(),
        "Conversation changed"
    );
    let prompt = event["promptId"]
        .as_str()
        .context("Missing Claude prompt")?
        .to_string();
    let native = event["questions"]
        .as_array()
        .context("Missing Claude questions")?;
    let key = (
        binding.binding_id.clone(),
        prompt,
        serde_json::to_string(native)?,
    );
    if event["closed"] == true {
        if let Some(lease) = leases.lock().unwrap().remove(&key) {
            lease.cancel();
        }
        return Ok(());
    }
    let mut texts = HashSet::new();
    let mut questions = Vec::new();
    for (i, v) in native.iter().enumerate() {
        let mut q = v.clone();
        q["id"] = format!("q{i}").into();
        q["isOther"] = true.into();
        let q: Question = serde_json::from_value(q)?;
        ensure!(
            texts.insert(q.question.clone()),
            "Ambiguous Claude question texts"
        );
        questions.push(q);
    }
    let lease = CancellationToken::new();
    let (ticket, rx) = {
        let mut leases = leases.lock().unwrap();
        ensure!(!leases.contains_key(&key), "Duplicate Claude question");
        let request = register(
            format!("binding:{}", binding.binding_id),
            questions,
            true,
            &key.1,
            &uuid::Uuid::new_v4().to_string(),
        )?;
        leases.insert(key.clone(), lease.clone());
        request
    };
    let mut extra = [0; 1];
    let answer = tokio::select! {
        biased;
        _ = lease.cancelled() => None,
        _ = reader.read(&mut extra) => None,
        _ = tokio::time::sleep(Duration::from_secs(3595)) => None,
        answer = rx => answer.ok(),
    };
    if let Some(answer) = answer {
        let mapped: serde_json::Map<_, _> = native
            .iter()
            .enumerate()
            .map(|(index, question)| {
                let choices = &answer.answers[&format!("q{index}")];
                let value = if question["multiSelect"] == true {
                    json!(choices)
                } else {
                    json!(choices[0])
                };
                (question["question"].as_str().unwrap().to_owned(), value)
            })
            .collect();
        let line = json!({"answers":mapped}).to_string() + "\n";
        let written = writer.write_all(line.as_bytes()).await.is_ok();
        // The helper acknowledges after flushing the answer into Claude's hook stdout.
        let accepted = written
            && matches!(
                tokio::time::timeout(Duration::from_secs(2), reader.read_u8()).await,
                Ok(Ok(b'+'))
            );
        let _ = answer.receipt.send(accepted);
    }
    drop(ticket);
    let mut leases = leases.lock().unwrap();
    if !lease.is_cancelled() {
        leases.remove(&key);
    }
    Ok(())
}
