use super::{ActivityState, ActivityStatus};
use serde_json::Value;
use std::{
    fs::{self, File},
    io::{BufRead, BufReader, Seek, SeekFrom},
    path::PathBuf,
};

#[derive(Clone, Debug, PartialEq, Eq)]
struct Source {
    pid: u32,
    path: PathBuf,
    tool: String,
    conversation_key: Option<String>,
}
#[derive(Clone, Debug)]
pub(super) struct Evidence {
    pub status: ActivityStatus,
    pub detail: &'static str,
    pub changed_at: i64,
    pub started_at: Option<i64>,
    pub turn_id: Option<String>,
    pub source: &'static str,
    pub completion_reason: Option<&'static str>,
    pub conversation_key: Option<String>,
}

#[derive(Default)]
pub(super) struct Reader {
    source: Option<Source>,
    position: u64,
    evidence: Option<Evidence>,
}
impl Reader {
    pub fn refresh(mut self, root_pid: u32, discover: bool) -> (Self, Option<Evidence>) {
        if discover || self.source.is_none() || crate::chat_binding::registered_source(root_pid).map(|source| Some(source.3) != self.source.as_ref().and_then(|s| s.conversation_key.clone())).unwrap_or(false) {
            let found = discover_source(root_pid);
            if found != self.source {
                self.source = found;
                self.position = 0;
                self.evidence = None;
            }
        }
        let result = self.read();
        if result.is_err() {
            self.evidence = None;
        }
        let evidence = self.evidence.clone();
        (self, evidence)
    }
    fn read(&mut self) -> std::io::Result<()> {
        let Some(source) = &self.source else {
            return Ok(());
        };
        if !crate::process::is_alive(source.pid) {
            self.evidence = None;
            return Ok(());
        }
        let mut file = File::open(&source.path)?;
        let length = file.metadata()?.len();
        if length < self.position {
            self.position = 0;
            self.evidence = None;
        }
        if length == self.position {
            return Ok(());
        }
        // Bound initial reads and large appends. A missing lifecycle marker falls back to tmux.
        let limit = if self.position == 0 {
            8 * 1024 * 1024
        } else {
            1024 * 1024
        };
        let start = self.position.max(length.saturating_sub(limit));
        if start > self.position {
            self.evidence = None;
        }
        file.seek(SeekFrom::Start(start))?;
        let mut reader = BufReader::new(file);
        if start > self.position {
            let mut partial = String::new();
            reader.read_line(&mut partial)?;
        }
        let mut complete_position = reader.stream_position()?;
        loop {
            let mut line = String::new();
            if reader.read_line(&mut line)? == 0 {
                break;
            }
            if !line.ends_with('\n') {
                break;
            } // Re-read an incomplete append next time.
            complete_position = reader.stream_position()?;
            if let Ok(value) = serde_json::from_str::<Value>(&line) {
                if let Some(mut next) = parse(&source.tool, &value, self.evidence.as_ref()) {
                    next.conversation_key = source.conversation_key.clone();
                    self.evidence = Some(next);
                }
            }
        }
        self.position = complete_position;
        Ok(())
    }
}

// Never select the newest log by CWD: two agents may share the same directory.
fn discover_source(root_pid: u32) -> Option<Source> {
    if let Some((pid, path, tool, key)) = crate::chat_binding::registered_source(root_pid) {
        if tool == "codex" || tool == "claude" { return Some(Source { pid, path, tool, conversation_key: Some(key) }); }
    }
    let descendants = crate::chat_log::watcher::get_descendant_pids(root_pid).ok()?;
    for pid in std::iter::once(root_pid).chain(descendants) {
        let Some((tool, _)) = crate::chat_log::watcher::detect_tool_for_pid(pid) else {
            continue;
        };
        if tool != "codex" && tool != "claude" {
            continue;
        }
        let Ok(files) = crate::process::open_files(pid) else {
            continue;
        };
        let mut paths = Vec::new();
        for path in files {
            let text = path.to_string_lossy();
            if text.ends_with(".jsonl")
                && ((tool == "codex" && text.contains("/.codex/sessions/"))
                    || (tool == "claude" && text.contains("/.claude/projects/")))
            {
                paths.push(path);
            }
        }
        paths.sort();
        paths.dedup();
        if paths.len() == 1 {
            return Some(Source {
                pid,
                path: paths.remove(0),
                tool,
                conversation_key: None,
            });
        }
    }
    None
}

fn timestamp(value: &Value) -> Option<i64> {
    value
        .as_i64()
        .and_then(|epoch| {
            // Codex lifecycle started_at uses epoch seconds; the WebSocket contract uses milliseconds.
            // Accept millisecond epochs too for compatibility with other log formats.
            if epoch <= 0 {
                None
            } else if epoch < 100_000_000_000 {
                epoch.checked_mul(1000)
            } else {
                Some(epoch)
            }
        })
        .or_else(|| {
            chrono::DateTime::parse_from_rfc3339(value.as_str()?)
                .ok()
                .map(|v| v.timestamp_millis())
        })
}

fn parse(tool: &str, value: &Value, previous: Option<&Evidence>) -> Option<Evidence> {
    let changed_at = timestamp(value.get("timestamp")?)?;
    if tool == "codex" {
        if value.get("type")?.as_str()? != "event_msg" {
            return None;
        }
        let payload = value.get("payload")?;
        let kind = payload.get("type")?.as_str()?;
        let status = match kind {
            "task_started" => ActivityStatus::Working,
            "task_complete" | "turn_aborted" => ActivityStatus::Idle,
            _ => return None,
        };
        let turn_id = payload
            .get("turn_id")
            .and_then(Value::as_str)
            .map(str::to_owned);
        // A late completion from an older turn must not end the active turn.
        if kind != "task_started" {
            if let Some(old) = previous {
                if old.status == ActivityStatus::Working
                    && old.turn_id.is_some()
                    && turn_id != old.turn_id
                {
                    return None;
                }
            }
        }
        return Some(Evidence {
            conversation_key: None,
            status,
            detail: match kind {
                "task_started" => "Agent is working",
                "turn_aborted" => "Agent turn interrupted",
                _ => "Agent turn ended",
            },
            changed_at,
            started_at: if status == ActivityStatus::Working {
                Some(
                    payload
                        .get("started_at")
                        .and_then(timestamp)
                        .unwrap_or(changed_at),
                )
            } else {
                None
            },
            turn_id,
            source: "codex-log",
            completion_reason: match kind {
                "task_complete" => Some("completed"),
                "turn_aborted" => Some("interrupted"),
                _ => None,
            },
        });
    }
    if tool == "claude" && value.get("isSidechain") != Some(&Value::Bool(true)) {
        let kind = value.get("type")?.as_str()?;
        let completed = kind == "system"
            && value.get("subtype").and_then(Value::as_str) == Some("turn_duration");
        // Claude also writes local slash commands and their output as user messages.
        let is_input = kind == "user"
            && value.get("rowSource").and_then(Value::as_str) != Some("local")
            && value.get("isMeta") != Some(&Value::Bool(true))
            && value.get("isCompactSummary") != Some(&Value::Bool(true))
            && value.get("isVisibleInTranscriptOnly") != Some(&Value::Bool(true))
            && value.pointer("/message/content").is_some_and(|content| {
                content.is_string()
                    || content.as_array().is_some_and(|blocks| {
                        blocks
                            .iter()
                            .any(|block| block.get("type").and_then(Value::as_str) == Some("text"))
                    })
            });
        if completed || is_input {
            return Some(Evidence {
                conversation_key: None,
                status: if completed {
                    ActivityStatus::Idle
                } else {
                    ActivityStatus::Working
                },
                detail: if completed {
                    "Agent turn ended"
                } else {
                    "Agent is working"
                },
                changed_at,
                started_at: if is_input { Some(changed_at) } else { None },
                turn_id: if completed {
                    previous.and_then(|p| p.turn_id.clone())
                } else {
                    value
                        .get("promptId")
                        .or_else(|| value.get("uuid"))
                        .and_then(Value::as_str)
                        .map(str::to_owned)
                },
                source: "claude-log",
                completion_reason: if completed { Some("completed") } else { None },
            });
        }
    }
    None
}

pub(super) fn apply(state: &mut ActivityState, native: &Evidence) {
    if matches!(
        state.status,
        ActivityStatus::Failed | ActivityStatus::Waiting
    ) {
        return;
    }
    if state.status == ActivityStatus::Working
        && native.status == ActivityStatus::Idle
        && native.changed_at < state.started_at.unwrap_or(state.observed_at) - 1000
    {
        return;
    }
    state.status = native.status;
    state.detail = native.detail.into();
    state.started_at = native.started_at;
    state.turn_id = native.turn_id.clone();
    state.source = native.source.into();
    state.confidence = "reported".into();
    state.finished_at = native.completion_reason.map(|_| native.changed_at);
    state.completion_reason = native.completion_reason.map(str::to_owned);
    state.quiet_at = None;
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn epoch_seconds_milliseconds_and_iso_timestamps_agree() {
        let millis = 1_791_471_112_000i64;
        assert_eq!(timestamp(&serde_json::json!(1_791_471_112)), Some(millis));
        assert_eq!(timestamp(&serde_json::json!(millis)), Some(millis));
        assert_eq!(
            timestamp(&serde_json::json!("2026-10-08T14:51:52Z")),
            Some(millis)
        );
    }

    #[test]
    fn codex_numeric_started_at_produces_a_real_elapsed_duration() {
        let event = serde_json::json!({"timestamp":"2026-10-08T14:51:52.281Z","type":"event_msg","payload":{"type":"task_started","turn_id":"one","started_at":1_791_471_112}});
        let evidence = parse("codex", &event, None).unwrap();
        let mut state = ActivityState::unknown("Checking");
        state.observed_at = evidence.changed_at + 60_000;
        apply(&mut state, &evidence);
        assert_eq!(state.observed_at - state.started_at.unwrap(), 60_281);
    }
    fn codex(kind: &str, id: &str) -> Value {
        serde_json::json!({"timestamp":"2026-10-08T13:00:00Z","type":"event_msg","payload":{"type":kind,"turn_id":id}})
    }
    #[test]
    fn codex_start_completion_and_cancellation_are_explicit() {
        let start = parse("codex", &codex("task_started", "one"), None).unwrap();
        assert_eq!(start.status, ActivityStatus::Working);
        assert_eq!(
            parse("codex", &codex("task_complete", "one"), Some(&start))
                .unwrap()
                .status,
            ActivityStatus::Idle
        );
        assert_eq!(
            parse("codex", &codex("turn_aborted", "one"), Some(&start))
                .unwrap()
                .detail,
            "Agent turn interrupted"
        );
    }

    #[test]
    fn confirmed_completion_has_stable_identity_timestamp_and_reason() {
        let start = parse("codex", &codex("task_started", "one"), None).unwrap();
        let done = parse("codex", &codex("task_complete", "one"), Some(&start)).unwrap();
        let mut state = ActivityState::unknown("Checking");
        apply(&mut state, &done);
        assert_eq!(state.finished_at, Some(done.changed_at));
        assert_eq!(state.completion_reason.as_deref(), Some("completed"));
        assert_eq!(state.turn_id.as_deref(), Some("one"));
        assert_eq!(state.quiet_at, None);
    }
    #[test]
    fn another_turn_cannot_finish_current_work() {
        let start = parse("codex", &codex("task_started", "one"), None).unwrap();
        assert!(parse("codex", &codex("task_complete", "two"), Some(&start)).is_none());
    }
    #[test]
    fn claude_tool_results_and_compaction_do_not_start_turns() {
        for extra in [
            serde_json::json!({"message":{"content":[{"type":"tool_result"}]}}),
            serde_json::json!({"isCompactSummary":true,"message":{"content":"summary"}}),
        ] {
            let mut v = serde_json::json!({"type":"user","timestamp":"2026-10-08T13:00:00Z"});
            for (key, value) in extra.as_object().unwrap() {
                v[key] = value.clone();
            }
            assert!(parse("claude", &v, None).is_none());
        }
    }
    #[test]
    fn claude_duration_is_completion_but_tool_use_is_not() {
        let v = serde_json::json!({"type":"system","subtype":"turn_duration","timestamp":"2026-10-08T13:00:00Z"});
        assert_eq!(
            parse("claude", &v, None).unwrap().status,
            ActivityStatus::Idle
        );
        assert!(parse("claude", &serde_json::json!({"type":"assistant","timestamp":"2026-10-08T13:00:00Z","message":{"stop_reason":"tool_use"}}), None).is_none());
    }
    #[test]
    fn claude_local_command_does_not_start_or_replace_a_turn() {
        use serde_json::json;
        let user = |prompt: &str, content: &str| json!({
            "type":"user","timestamp":"2026-12-07T15:46:19.174Z",
            "promptId":prompt,"message":{"role":"user","content":content}
        });
        let mut real = user("original", "Please explain /mcp");
        real["timestamp"] = json!("2026-12-07T15:18:31.660Z");
        let working = parse("claude", &real, None).unwrap();
        assert_eq!(working.status, ActivityStatus::Working);
        let done = json!({"type":"system","subtype":"turn_duration","timestamp":"2026-12-07T15:20:36.939Z"});
        let idle = parse("claude", &done, Some(&working)).unwrap();
        for content in [
            "<command-name>/mcp</command-name>\n<command-message>mcp</command-message>",
            "<local-command-stdout>Connected</local-command-stdout>",
        ] {
            let mut command = user("local", content);
            command["rowSource"] = json!("local");
            for prior in [None, Some(&working), Some(&idle)] {
                assert!(parse("claude", &command, prior).is_none());
            }
        }
        let next = parse("claude", &user("next", "Continue"), Some(&idle)).unwrap();
        assert_eq!(next.status, ActivityStatus::Working);
        assert_eq!(next.turn_id.as_deref(), Some("next"));
    }
    #[test]
    fn partial_json_is_not_consumed_and_log_truncation_resets_state() {
        let file = tempfile::NamedTempFile::new().unwrap();
        let mut reader = Reader {
            source: Some(Source {
                pid: std::process::id(),
                path: file.path().into(),
                tool: "codex".into(),
                conversation_key: None,
            }),
            ..Reader::default()
        };
        fs::write(file.path(), "{\"timestamp\":").unwrap();
        reader.read().unwrap();
        assert_eq!(reader.position, 0);
        fs::write(file.path(), format!("{}\n", codex("task_started", "one"))).unwrap();
        reader.read().unwrap();
        assert!(reader.evidence.is_some());
        fs::write(file.path(), "\n").unwrap();
        reader.read().unwrap();
        assert!(reader.evidence.is_none());
    }
    #[test]
    fn a_silent_native_turn_stays_working() {
        let evidence = parse("codex", &codex("task_started", "one"), None).unwrap();
        let mut state = ActivityState::unknown("No output");
        state.observed_at = evidence.changed_at + 600_000;
        apply(&mut state, &evidence);
        assert_eq!(state.status, ActivityStatus::Working);
    }
    #[test]
    fn fast_turn_between_polls_still_has_a_completion_snapshot() {
        let file = tempfile::NamedTempFile::new().unwrap();
        fs::write(
            file.path(),
            format!(
                "{}\n{}\n",
                codex("task_started", "one"),
                codex("task_complete", "one")
            ),
        )
        .unwrap();
        let mut reader = Reader {
            source: Some(Source {
                pid: std::process::id(),
                path: file.path().into(),
                tool: "codex".into(),
                conversation_key: None,
            }),
            ..Reader::default()
        };
        reader.read().unwrap();
        assert_eq!(reader.evidence.unwrap().status, ActivityStatus::Idle);
    }

    #[test]
    fn cold_start_recovers_a_long_running_turn_before_the_last_megabyte() {
        let file = tempfile::NamedTempFile::new().unwrap();
        let noise =
            serde_json::json!({"type":"unrelated","padding":"x".repeat(16 * 1024)}).to_string();
        fs::write(
            file.path(),
            format!(
                "{}\n{}",
                codex("task_started", "long-turn"),
                format!("{noise}\n").repeat(80)
            ),
        )
        .unwrap();
        let mut reader = Reader {
            source: Some(Source {
                pid: std::process::id(),
                path: file.path().into(),
                tool: "codex".into(),
                conversation_key: None,
            }),
            ..Reader::default()
        };
        reader.read().unwrap();
        assert_eq!(reader.evidence.unwrap().status, ActivityStatus::Working);
    }
    #[test]
    fn permission_and_failure_footer_override_incomplete_native_turns() {
        let evidence = parse("codex", &codex("task_started", "one"), None).unwrap();
        for status in [ActivityStatus::Waiting, ActivityStatus::Failed] {
            let mut state = ActivityState::unknown("Status");
            state.status = status;
            apply(&mut state, &evidence);
            assert_eq!(state.status, status);
        }
    }
}
