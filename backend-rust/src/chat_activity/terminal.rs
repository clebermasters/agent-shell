use super::ActivityStatus;
use std::hash::{Hash, Hasher};
pub(super) struct Signal {
    pub status: ActivityStatus,
    pub detail: &'static str,
    pub elapsed_ms: Option<i64>,
}
fn signal(status: ActivityStatus, detail: &'static str) -> Signal {
    Signal {
        status,
        detail,
        elapsed_ms: None,
    }
}

fn is_failure_line(line: &str) -> bool {
    let lower = line.trim().to_ascii_lowercase();
    [
        "• stream failed",
        "• conversation failed",
        "• task failed",
        "• reconnect failed",
        "• reconnecting",
        "■ stream disconnected",
    ]
    .iter()
    .any(|prefix| lower.starts_with(prefix))
}

/// A failure timer is a UI refresh, rather than new agent output. Preserve the error text.
pub(super) fn activity_fingerprint(text: &str) -> u64 {
    let mut hasher = std::collections::hash_map::DefaultHasher::new();
    let line_count = text.lines().count();
    for (index, line) in text.lines().enumerate() {
        let trimmed = line.trim_end();
        let meaningful =
            if index + 12 >= line_count && is_failure_line(trimmed) && trimmed.ends_with(')') {
                trimmed
                    .rfind('(')
                    .and_then(|start| {
                        let timer = &trimmed[start + 1..trimmed.len() - 1];
                        let tokens: Vec<_> = timer.split_whitespace().collect();
                        let duration_only = !tokens.is_empty()
                            && tokens.iter().all(|token| {
                                token.len() > 1
                                    && matches!(token.as_bytes().last(), Some(b'h' | b'm' | b's'))
                                    && token[..token.len() - 1]
                                        .bytes()
                                        .all(|byte| byte.is_ascii_digit())
                            });
                        duration_only.then_some(trimmed[..start].trim_end())
                    })
                    .unwrap_or(line)
            } else {
                line
            };
        meaningful.hash(&mut hasher);
    }
    hasher.finish()
}

pub(crate) fn codex_question_form(screen: &str) -> Option<&str> {
    let (body, footer) = screen.trim_end().rsplit_once('\n')?;
    let footer = footer.trim().to_ascii_lowercase();
    if !footer.contains("enter to submit answer") || !footer.contains("esc to interrupt") {
        return None;
    }
    let start = body.rmatch_indices("Question ").find_map(|(index, _)| {
        let line = body[index..].lines().next()?;
        let (count, _) = line.strip_prefix("Question ")?.split_once(" (")?;
        let (current, total) = count.split_once('/')?;
        (current.parse::<usize>().is_ok() && total.parse::<usize>().is_ok() && line.ends_with("unanswered)")).then_some(index)
    })?;
    Some(&body[start..])
}

fn claude_question_form(screen: &str) -> bool {
    if !screen.contains("Type something") && !screen.contains("Review your answers") {
        return false;
    }
    // Claude wraps its navigation hints across rows when Android narrows the pane.
    let mut tail: Vec<_> = screen.trim_end().lines().rev().take(6).map(str::trim).collect();
    tail.reverse();
    let footer = tail.join(" ").to_ascii_lowercase();
    footer.ends_with("↑/↓ to navigate · enter to select · esc to cancel")
        || footer.rsplit_once("enter to select").is_some_and(|(_, hints)| {
            hints.contains("to navigate") && hints.ends_with("esc to cancel")
        })
}

// Restrict recognition to the active footer; transcript text is not a runtime status.
pub(super) fn classify(text: &str, command: &str) -> Signal {
    // Antigravity may pad the screen with blank lines below its inline UI.
    let text = if command == "agy" { text.trim_end() } else { text };
    let lines: Vec<_> = text.lines().rev().take(12).map(str::trim).collect();
    for line in &lines {
        if is_failure_line(line) {
            return signal(
                ActivityStatus::Failed,
                "Agent encountered a connection or task error",
            );
        }
    }
    let clarification = match command {
        "claude" => claude_question_form(text),
        "codex" | "node" => codex_question_form(text).is_some(),
        _ => false,
    };
    if clarification {
        return signal(ActivityStatus::Waiting, "Question open in terminal");
    }
    let question = lines.iter().any(|line| {
        let lower = line.to_ascii_lowercase();
        lower.contains("do you want to proceed?")
            || lower.contains("allow this command?")
            || lower.contains("approve this")
            || lower.contains("permission required")
            || lower.contains("would you like to run")
            || lower.contains("do you want to make this edit")
    });
    let choices = lines.iter().any(|line| {
        line.trim_start_matches(|c: char| c == '›' || c == '❯' || c.is_whitespace())
            .starts_with("1.")
            || line.contains("enter to confirm")
            || line.contains("Allow once")
    });
    if question && choices {
        return signal(ActivityStatus::Waiting, "Waiting for your approval");
    }
    for line in &lines {
        let lower = line.to_ascii_lowercase();
        let interrupt = lower.contains("esc to interrupt") || lower.contains("esc interrupt");
        let status_prefix = line.starts_with('•')
            || line.starts_with('✻')
            || line.starts_with('✽')
            || line.starts_with('✢')
            || line.starts_with('✶')
            || line.starts_with('✳')
            || line.starts_with('⠋')
            || line.starts_with('⠙')
            || line.starts_with('⠹')
            || line.starts_with('⠸')
            || line.starts_with('⠼')
            || line.starts_with('⠴')
            || line.starts_with('⠦')
            || line.starts_with('⠧')
            || line.starts_with('⠇')
            || line.starts_with('⠏');
        if interrupt && status_prefix {
            let mut result = signal(ActivityStatus::Working, "Agent is working");
            result.elapsed_ms = line.split_once('(').and_then(|(_, rest)| elapsed_ms(rest));
            return result;
        }
    }
    // The prompt alone is insufficient: Codex displays it during active turns too.
    let codex_prompt = lines.iter().any(|line| line.starts_with('›'));
    let codex_footer = lines
        .iter()
        .any(|line| line.contains("context left") || line.contains("? for shortcuts"));
    let claude_prompt = command == "claude" && lines.iter().any(|line| line.starts_with('❯'));
    let agy_prompt = command == "agy"
        && lines.first().is_some_and(|line| line.starts_with("? for shortcuts"))
        && lines.iter().any(|line| *line == ">");
    if (codex_prompt && codex_footer && matches!(command, "codex" | "node"))
        || (claude_prompt && codex_footer)
        || agy_prompt
    {
        return signal(ActivityStatus::Idle, "Ready for a message");
    }
    signal(ActivityStatus::Unknown, "Agent status is not available")
}

fn elapsed_ms(text: &str) -> Option<i64> {
    let mut digits = String::new();
    let mut seconds = 0i64;
    let mut found = false;
    for c in text.chars() {
        if c.is_ascii_digit() {
            digits.push(c);
        } else if matches!(c, 'h' | 'm' | 's') && !digits.is_empty() {
            let n = digits.parse::<i64>().ok()?;
            digits.clear();
            found = true;
            seconds = seconds.checked_add(n.checked_mul(match c {
                'h' => 3600,
                'm' => 60,
                _ => 1,
            })?)?;
        } else if !c.is_whitespace() {
            break;
        }
    }
    if found {
        seconds.checked_mul(1000)
    } else {
        None
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn only_the_live_question_footer_marks_a_terminal_question() {
        let codex = "Question 1/1 (1 unanswered)\nWhich layout?\n1. Split\nEnter to submit answer · Esc to interrupt";
        assert_eq!(classify(codex, "codex").detail, "Question open in terminal");
        assert!(codex_question_form(&format!("{codex}\n› new prompt")).is_none());
        assert!(codex_question_form("Which layout?\n1. Split\nEnter to submit answer · Esc to interrupt").is_none());
        let claude = "Which layout?\n1. Split\n2. Type something.\nEnter to select · Tab to navigate · Esc to cancel";
        assert_eq!(classify(claude, "claude").detail, "Question open in terminal");
        assert_ne!(classify(&format!("{claude}\nReady"), "claude").detail, "Question open in terminal");
        assert_ne!(classify("Allow this command?\n1. Allow once\nEnter to select · Tab to navigate · Esc to cancel", "claude").detail, "Question open in terminal");
    }
    #[test]
    fn claude_questions_remain_visible_in_a_narrow_phone_split() {
        let screen = "4. Type something.\n5. Chat about this\n ↑ 8 more lines\nEnter to select · Tab/Arrow keys to navigate ·\nEsc to cancel";
        assert_eq!(classify(screen, "claude").detail, "Question open in terminal");
        assert_ne!(classify(&format!("{screen}\n❯"), "claude").detail, "Question open in terminal");
    }
    #[test]
    fn claude_single_question_navigation_before_enter() {
        let screen = "Ask · Access path\nWhich path?\n❯ 1. First\n2. Type something else\n↑/↓ to navigate · Enter to select · Esc to cancel";
        assert_eq!(classify(screen, "claude").detail, "Question open in terminal");
        assert_eq!(classify(&screen.replace("· Enter", "·\nEnter"), "claude").status, ActivityStatus::Waiting);
        assert_ne!(classify(&format!("{screen}\n❯"), "claude").status, ActivityStatus::Waiting);
    }
    #[test]
    fn idle_agy_uses_its_visible_prompt_and_footer() {
        let screen = format!("───\n>\n───\n? for shortcuts    auto · Gemini · medium{}", "\n".repeat(30));
        assert_eq!(classify(&screen, "agy").status, ActivityStatus::Idle);
        assert_eq!(classify(&screen, "bash").status, ActivityStatus::Unknown);
        assert_eq!(classify(">\n───\nGenerating", "agy").status, ActivityStatus::Unknown);
    }
    #[test]
    fn codex_timer_is_working_and_has_elapsed_time() {
        let s = classify(
            "• Working (2m 14s • esc to interrupt)\n\n› new prompt\n  94% context left",
            "node",
        );
        assert_eq!(s.status, ActivityStatus::Working);
        assert_eq!(s.elapsed_ms, Some(134000));
    }
    #[test]
    fn failure_timer_is_not_working() {
        assert_eq!(
            classify(
                "• Stream failed — awaiting feedback (10h 46m 04s)\n›\ncontext left",
                "node"
            )
            .status,
            ActivityStatus::Failed
        );
    }

    #[test]
    fn reconnect_failure_takes_precedence_over_an_idle_prompt() {
        assert_eq!(
            classify(
                "• Reconnect failed — waiting for feedback (13h 58m 50s)\n›\n? for shortcuts",
                "node"
            )
            .status,
            ActivityStatus::Failed
        );
    }

    #[test]
    fn failure_timer_ticks_do_not_change_the_activity_fingerprint() {
        assert_eq!(
            activity_fingerprint(
                "response\n• Reconnect failed — waiting for feedback (13h 58m 49s)"
            ),
            activity_fingerprint(
                "response\n• Reconnect failed — waiting for feedback (13h 58m 50s)"
            )
        );
    }

    #[test]
    fn real_output_and_error_changes_remain_activity() {
        let previous = "response\n• Reconnect failed — waiting for feedback (13h 58m 49s)";
        assert_ne!(
            activity_fingerprint(previous),
            activity_fingerprint(
                "new response\n• Reconnect failed — waiting for feedback (13h 58m 50s)"
            )
        );
        assert_ne!(
            activity_fingerprint(previous),
            activity_fingerprint("response\n• Reconnect failed — a different error (13h 58m 50s)")
        );
        assert_ne!(
            activity_fingerprint("• Working (1s • esc to interrupt)"),
            activity_fingerprint("• Working (2s • esc to interrupt)")
        );
    }

    #[test]
    fn transcript_timers_and_error_codes_are_not_discarded() {
        assert_ne!(
            activity_fingerprint(&format!(
                "• Reconnect failed (1s)\n{}",
                "output\n".repeat(20)
            )),
            activity_fingerprint(&format!(
                "• Reconnect failed (2s)\n{}",
                "output\n".repeat(20)
            ))
        );
        assert_ne!(
            activity_fingerprint("• Stream failed (HTTP 429)"),
            activity_fingerprint("• Stream failed (HTTP 500)")
        );
    }
    #[test]
    fn permission_choices_take_precedence_over_spinner() {
        assert_eq!(
            classify(
                "Do you want to proceed?\n1. Yes\n2. No\n• Working (2s • esc to interrupt)",
                "codex"
            )
            .status,
            ActivityStatus::Waiting
        );
    }
    #[test]
    fn idle_codex_requires_prompt_and_footer() {
        assert_eq!(
            classify("Worked for 5m 4s\n›\n? for shortcuts", "node").status,
            ActivityStatus::Idle
        );
        assert_eq!(
            classify("Worked for 5m 4s", "node").status,
            ActivityStatus::Unknown
        );
    }
    #[test]
    fn transcript_statuses_outside_footer_are_ignored() {
        let transcript = format!(
            "• Working (2s • esc to interrupt)\n{}",
            "output\n".repeat(20)
        );
        assert_eq!(
            classify(&transcript, "node").status,
            ActivityStatus::Unknown
        );
    }
    #[test]
    fn unknown_tools_remain_unknown() {
        assert_eq!(
            classify("connecting...", "new-agent").status,
            ActivityStatus::Unknown
        );
    }
    #[test]
    fn claude_spinner_is_working() {
        assert_eq!(
            classify("✻ Cogitating… (esc to interrupt · 1m 2s)", "claude").status,
            ActivityStatus::Working
        );
    }
}
