//! Live provider callbacks. A request disappears with its owning transport.
pub(crate) mod claude;
pub(crate) mod codex;
use crate::websocket::BroadcastMessage;
use anyhow::{anyhow, ensure, Result};
use serde::{Deserialize, Serialize};
use serde_json::{json, Value};
use sha2::{Digest, Sha256};
use std::collections::{BTreeMap, VecDeque};
use std::sync::{Arc, LazyLock, Mutex};
use tokio::sync::{mpsc, oneshot, watch};

#[derive(Clone, Serialize, Deserialize)]
pub struct OptionItem {
    pub label: String,
    #[serde(default)]
    pub description: String,
}

#[derive(Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct Question {
    pub id: String,
    #[serde(default)]
    pub header: String,
    pub question: String,
    #[serde(default)]
    pub options: Option<Vec<OptionItem>>,
    #[serde(default)]
    pub multi_select: bool,
    #[serde(default)]
    pub is_other: bool,
    #[serde(default)]
    pub is_secret: bool,
}

#[derive(Clone, Serialize, Deserialize, Debug)]
#[serde(rename_all = "camelCase", deny_unknown_fields)]
pub struct Answer {
    #[serde(default)]
    pub selected: Vec<usize>,
    pub text: Option<String>,
}
pub type Answers = BTreeMap<String, Answer>;
pub struct Delivery {
    pub answers: BTreeMap<String, Vec<String>>,
    pub receipt: oneshot::Sender<bool>,
}
struct Pending {
    scope: String,
    questions: Vec<Question>,
    blocking: bool,
    follow_up: bool,
    reply: Option<oneshot::Sender<Delivery>>,
}
struct Receipt {
    scope: String,
    request: String,
    submission: String,
    digest: Vec<u8>,
    status: &'static str,
}
#[derive(Default)]
struct Registry {
    pending: BTreeMap<String, Pending>,
    receipts: VecDeque<Receipt>,
    turns: VecDeque<(String, String, String)>,
}
static REGISTRY: LazyLock<Mutex<Registry>> = LazyLock::new(Default::default);
static VERSION: LazyLock<watch::Sender<u64>> = LazyLock::new(|| watch::channel(0).0);
pub struct Ticket(String);
impl Drop for Ticket {
    fn drop(&mut self) {
        REGISTRY.lock().unwrap().pending.remove(&self.0);
        changed();
    }
}
fn changed() {
    VERSION.send_modify(|version| *version += 1);
}
pub fn register(
    scope: String,
    questions: Vec<Question>,
    blocking: bool,
    turn: &str,
    item: &str,
) -> Result<(Ticket, oneshot::Receiver<Delivery>)> {
    ensure!(
        !questions.is_empty() && questions.len() <= 64,
        "Invalid question count"
    );
    let mut ids = std::collections::HashSet::new();
    for q in &questions {
        ensure!(
            !q.id.is_empty() && !q.question.is_empty() && ids.insert(q.id.as_str()),
            "Invalid question"
        );
    }
    let id = uuid::Uuid::new_v4().to_string();
    let (reply, rx) = oneshot::channel();
    let mut reg = REGISTRY.lock().unwrap();
    let mut follow_up = false;
    if !turn.is_empty() {
        if let Some((_, _, first)) = reg.turns.iter().find(|(s, t, _)| s == &scope && t == turn) {
            follow_up = first != item;
        } else {
            reg.turns
                .push_back((scope.clone(), turn.into(), item.into()));
            if reg.turns.len() > 1024 {
                reg.turns.pop_front();
            }
        }
    }
    reg.pending.insert(
        id.clone(),
        Pending {
            scope,
            questions,
            blocking,
            follow_up,
            reply: Some(reply),
        },
    );
    changed();
    Ok((Ticket(id), rx))
}
fn values(questions: &[Question], answers: &Answers) -> Result<BTreeMap<String, Vec<String>>> {
    ensure!(questions.len() == answers.len(), "Answer each question");
    let mut result = BTreeMap::new();
    for q in questions {
        let a = answers
            .get(&q.id)
            .ok_or_else(|| anyhow!("Missing answer"))?;
        let options = q.options.as_deref().unwrap_or_default();
        let mut labels = Vec::new();
        let mut indices = a.selected.clone();
        indices.sort_unstable();
        indices.dedup();
        ensure!(indices.len() == a.selected.len(), "Duplicate choice");
        for i in indices {
            labels.push(
                options
                    .get(i)
                    .ok_or_else(|| anyhow!("Invalid choice"))?
                    .label
                    .clone(),
            );
        }
        if let Some(text) = &a.text {
            ensure!(
                (q.is_other || options.is_empty())
                    && !text.trim().is_empty()
                    && text.len() <= 65536,
                "Invalid custom answer"
            );
            labels.push(text.clone());
        }
        ensure!(
            !labels.is_empty() && (q.multi_select || labels.len() == 1),
            "Invalid number of selections"
        );
        result.insert(q.id.clone(), labels);
    }
    Ok(result)
}
pub(crate) fn has_blocking_question(scope: &str) -> bool {
    REGISTRY.lock().unwrap().pending.values().any(|p| p.scope == scope && p.blocking)
}

pub fn snapshot(scope: &str) -> Value {
    let reg = REGISTRY.lock().unwrap();
    let requests: Vec<_> = reg.pending.iter().filter(|(_,p)|p.scope==scope).map(|(id,p)|
        json!({"requestId":id,"questions":p.questions,"isBlocking":p.blocking,"followUp":p.follow_up,"sending":p.reply.is_none()})
    ).collect();
    static SEQUENCE: std::sync::atomic::AtomicU64 = std::sync::atomic::AtomicU64::new(0);
    let sequence = SEQUENCE.fetch_add(1, std::sync::atomic::Ordering::Relaxed);
    json!({"type":"agent-input-snapshot","scope":scope,"requests":requests,"sequence":sequence})
}
pub async fn stream(scope: String, tx: mpsc::Sender<BroadcastMessage>) {
    let mut version = VERSION.subscribe();
    let mut previous = Value::Null;
    let period = std::time::Duration::from_secs(8);
    let mut refresh = tokio::time::interval_at(tokio::time::Instant::now() + period, period);
    refresh.set_missed_tick_behavior(tokio::time::MissedTickBehavior::Skip);
    loop {
        version.borrow_and_update();
        let value = snapshot(&scope);
        if value["requests"] != previous["requests"] {
            if tx
                .send(BroadcastMessage::Text(Arc::new(value.to_string())))
                .await
                .is_err()
            {
                break;
            }
            previous = value;
        }
        tokio::select! {
            result=version.changed() => if result.is_err() {break;},
            // A newly composed direct-chat UI can join the Android message flow
            // after the socket's initial snapshot. Also reconcile an empty inbox.
            _=refresh.tick() => previous=Value::Null,
        }
    }
}

pub fn submit(
    scope: &str,
    request: &str,
    submission: &str,
    answers: Answers,
) -> Result<&'static str> {
    ensure!(
        uuid::Uuid::parse_str(submission).is_ok(),
        "Invalid submission ID"
    );
    let digest = Sha256::digest(serde_json::to_vec(&answers)?).to_vec();
    let mut reg = REGISTRY.lock().unwrap();
    if let Some(r) = reg
        .receipts
        .iter()
        .find(|r| r.scope == scope && r.submission == submission)
    {
        ensure!(
            r.request == request && r.digest == digest,
            "Submission ID already used"
        );
        return Ok(r.status);
    }
    let p = reg
        .pending
        .get_mut(request)
        .filter(|p| p.scope == scope)
        .ok_or_else(|| anyhow!("This question has closed"))?;
    let answers = values(&p.questions, &answers)?;
    let reply = p
        .reply
        .take()
        .ok_or_else(|| anyhow!("Already being submitted"))?;
    let (receipt, rx) = oneshot::channel();
    reply
        .send(Delivery { answers, receipt })
        .map_err(|_| anyhow!("Agent disconnected"))?;
    reg.receipts.push_back(Receipt {
        scope: scope.into(),
        request: request.into(),
        submission: submission.into(),
        digest,
        status: "sending",
    });
    while reg.receipts.len() > 1024 {
        reg.receipts.pop_front();
    }
    let scope = scope.to_owned();
    let submission = submission.to_owned();
    tokio::spawn(async move {
        let status = if matches!(
            tokio::time::timeout(std::time::Duration::from_secs(10), rx).await,
            Ok(Ok(true))
        ) {
            "submitted"
        } else {
            "unknown"
        };
        if let Some(r) = REGISTRY
            .lock()
            .unwrap()
            .receipts
            .iter_mut()
            .find(|r| r.scope == scope && r.submission == submission)
        {
            r.status = status;
        }
        changed();
    });
    changed();
    Ok("sending")
}
pub fn receipt(scope: &str, submission: &str, request: &str) -> &'static str {
    REGISTRY
        .lock()
        .unwrap()
        .receipts
        .iter()
        .find(|r| r.scope == scope && r.submission == submission && r.request == request)
        .map_or("unknown", |r| r.status)
}

#[cfg(test)]
mod tests {
    use super::*;
    #[tokio::test]
    async fn binding_validation_single_delivery_and_disconnect() {
        let scope = uuid::Uuid::new_v4().to_string();
        let question: Question = serde_json::from_value(
            json!({"id":"layout","question":"Pick a layout","multiSelect":true,
            "options":[{"label":"Chat"},{"label":"Terminal"}]}),
        )
        .unwrap();
        let (ticket, rx) = register(scope.clone(), vec![question], true, "turn", "item").unwrap();
        let submission = uuid::Uuid::new_v4().to_string();
        let answers: Answers =
            serde_json::from_value(json!({"layout":{"selected":[1,0]}})).unwrap();
        assert!(submit("other", &ticket.0, &submission, answers.clone()).is_err());
        let invalid = serde_json::from_value(json!({"layout":{"selected":[1,1]}})).unwrap();
        assert!(submit(&scope, &ticket.0, &submission, invalid).is_err());
        assert_eq!(
            submit(&scope, &ticket.0, &submission, answers.clone()).unwrap(),
            "sending"
        );
        assert_eq!(
            submit(&scope, &ticket.0, &submission, answers.clone()).unwrap(),
            "sending"
        );
        assert!(submit(
            &scope,
            &ticket.0,
            &uuid::Uuid::new_v4().to_string(),
            answers.clone()
        )
        .is_err());
        let changed = serde_json::from_value(json!({"layout":{"selected":[1]}})).unwrap();
        assert!(submit(&scope, &ticket.0, &submission, changed).is_err());
        let delivery = rx.await.unwrap();
        assert_eq!(delivery.answers["layout"], ["Chat", "Terminal"]);
        drop(delivery);
        tokio::task::yield_now().await;
        assert_eq!(receipt(&scope, &submission, &ticket.0), "unknown");
        let id = ticket.0.clone();
        drop(ticket);
        assert!(snapshot(&scope)["requests"].as_array().unwrap().is_empty());
        assert!(submit(&scope, &id, &uuid::Uuid::new_v4().to_string(), answers).is_err());
    }
}
