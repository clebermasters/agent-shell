#!/usr/bin/env python3
"""Register session identity and forward live Claude questions to the local user socket."""
import argparse
import json
import os
from pathlib import Path
import subprocess
import socket
import sys
import tempfile
import time
import urllib.request
from urllib.parse import urlsplit
from process_identity import process_info as native_process_info


def process_info(pid):
    value = native_process_info(pid)
    return value['parentPid'], value['generation'], value['name']


def owner(tool):
    pid = os.getppid()
    for _ in range(32):
        parent, start, name = process_info(pid)
        if name == tool:
            return pid, start
        if parent <= 1:
            return None
        pid = parent
    return None


def metadata(event, tool, pane, pid, start):
    if event.get("hook_event_name") != "SessionStart" or not event.get("session_id"):
        return None
    return {
        "paneId": pane, "agentPid": pid, "agentStart": start,
        "tool": tool, "sessionId": event["session_id"],
        "cwd": event.get("cwd", ""), "transcriptPath": event.get("transcript_path"),
        "observedAt": time.time_ns() // 1_000_000,
    }


def save_record(payload, directory):
    directory.mkdir(parents=True, exist_ok=True, mode=0o700)
    if directory.is_symlink():
        raise ValueError("Binding directory cannot be a symlink")
    pane = payload["paneId"].removeprefix("%")
    if not pane.isdigit():
        raise ValueError("Invalid pane identifier")
    name = str(payload["serverPid"]) + "-" + str(payload["serverStart"]) + "-" + pane
    fd, temporary = tempfile.mkstemp(prefix=".binding-", dir=directory)
    try:
        with os.fdopen(fd, "w") as output:
            json.dump(payload, output)
        os.replace(temporary, directory / (name + ".json"))
    finally:
        Path(temporary).unlink(missing_ok=True)


def handle_question(event, pane, identity):
    if event.get("tool_name") != "AskUserQuestion" or not event.get("prompt_id"):
        return
    native_input = event.get("tool_input", {})
    questions = native_input.get("questions")
    if not isinstance(questions, list) or not questions:
        return
    config = json.loads((Path.home() / ".config/agentshell/chat-binding-hook.json").read_text())
    port = urlsplit(config["url"]).port or 4010
    server = int(subprocess.check_output(["tmux", "display-message", "-p", "-t", pane, "#{pid}"],
                                         text=True, timeout=1))
    closed = event["hook_event_name"] != "PermissionRequest"
    payload = {"paneId": pane, "serverPid": server, "serverStart": process_info(server)[1],
               "agentPid": identity[0], "agentStart": identity[1], "sessionId": event["session_id"],
               "promptId": event["prompt_id"], "questions": questions, "closed": closed}
    path = Path.home() / ".local/state/agentshell/questions" / f"{port}.sock"
    with socket.socket(socket.AF_UNIX, socket.SOCK_STREAM) as stream:
        stream.settimeout(1)
        stream.connect(str(path))
        stream.sendall(json.dumps(payload).encode() + b"\n")
        if closed:
            return
        stream.settimeout(3598)
        with stream.makefile("rb") as reader:
            line = reader.readline(512 * 1024)
        if not line:
            return
        answers = json.loads(line)["answers"]
        if set(answers) != {q["question"] for q in questions}:
            return
        print(json.dumps({"hookSpecificOutput": {"hookEventName": "PermissionRequest", "decision": {
            "behavior": "allow", "updatedInput": {**native_input, "answers": answers}}}}), flush=True)
        stream.sendall(b"+")


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--tool", choices=["codex", "claude"], required=True)
    args = parser.parse_args()
    pane = os.environ.get("TMUX_PANE")
    if not pane:
        return
    event = json.loads(sys.stdin.read(512 * 1024))
    identity = owner(args.tool)
    if identity is None:
        return
    if args.tool == "claude" and event.get("hook_event_name") in ("PermissionRequest", "PostToolUse", "PostToolUseFailure"):
        handle_question(event, pane, identity)
        return
    payload = metadata(event, args.tool, pane, *identity)
    if payload is None:
        return
    server = int(subprocess.check_output(["tmux", "display-message", "-p", "-t", pane, "#{pid}"], text=True, timeout=1).strip())
    payload["serverPid"] = server
    payload["serverStart"] = process_info(server)[1]
    # Persist before HTTP: startup/resume still identifies the conversation while backend is offline.
    save_record(payload, Path.home() / ".local/state/agentshell/bindings")
    config = Path.home() / ".config/agentshell/chat-binding-hook.json"
    if not config.exists():
        return
    settings = json.loads(config.read_text())
    request = urllib.request.Request(settings["url"].rstrip("/") + "/api/chat/bind",
        data=json.dumps(payload).encode(), headers={"Content-Type": "application/json", "X-Auth-Token": settings["token"]}, method="POST")
    with urllib.request.urlopen(request, timeout=1) as response:
        response.read(1024)


if __name__ == "__main__":
    try:
        main()
    except Exception:
        # Optional UI integration must never block startup or inject error text into agent context.
        pass
