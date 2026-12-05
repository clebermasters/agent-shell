#!/usr/bin/env python3
"""Exercise real CLI question callbacks against a synthetic model on loopback."""

import argparse
import json
import os
import queue
import shlex
import shutil
import subprocess
import sys
import tempfile
import threading
import time
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path


def question(identifier, title, prompt, choices):
    return {
        "id": identifier,
        "header": title,
        "question": prompt,
        "options": [
            {"label": label, "description": description}
            for label, description in choices
        ],
    }


BATCHES = [
    [
        question(
            "layout",
            "Layout",
            "Which layout should open?",
            [("Chat", "Open a single chat."), ("Split", "Open two panes.")],
        ),
        question(
            "theme",
            "Theme",
            "Which theme should it use?",
            [("Light", "Use a light background."), ("Dark", "Use a dark background.")],
        ),
    ],
    [
        question(
            "side",
            "Position",
            "Where should the chat appear?",
            [("Left", "Use the left pane."), ("Right", "Use the right pane.")],
        ),
    ],
]
CHOICES = [["Split", "Dark"], ["Left"]]


class ModelFixture(BaseHTTPRequestHandler):
    def log_message(self, *_):
        pass

    def do_POST(self):
        path = self.path.partition("?")[0]
        if path not in ("/v1/messages", "/v1/responses"):
            self.send_error(404)
            return
        data = self.rfile.read(int(self.headers["Content-Length"]))
        if self.headers.get("Content-Encoding") == "zstd":
            data = subprocess.check_output(["zstd", "-qdc"], input=data)
        request = json.loads(data)
        claude = path.endswith("/messages")
        if claude:
            results = [
                block
                for message in request["messages"]
                if isinstance(message.get("content"), list)
                for block in message["content"]
                if block.get("type") == "tool_result"
            ]
        else:
            results = [
                item
                for item in request["input"]
                if item.get("type") == "function_call_output"
            ]
        if results:
            self.server.results.append(results[-1])
        index = len(self.server.results)
        batch = BATCHES[index] if index < self.server.batch_count else None
        self.send_response(200)
        self.send_header("Content-Type", "text/event-stream")
        self.end_headers()
        if claude:
            self.anthropic(request["model"], index, batch)
        else:
            self.openai(index, batch)

    def emit(self, event, **payload):
        data = json.dumps({"type": event, **payload})
        self.wfile.write(f"event: {event}\ndata: {data}\n\n".encode())

    def anthropic(self, model, index, batch):
        self.emit(
            "message_start",
            message={
                "id": f"msg_{index}",
                "type": "message",
                "role": "assistant",
                "model": model,
                "content": [],
                "stop_reason": None,
                "stop_sequence": None,
                "usage": {"input_tokens": 10, "output_tokens": 0},
            },
        )
        if batch:
            questions = [{k: v for k, v in q.items() if k != "id"} for q in batch]
            for item in questions:
                item["multiSelect"] = False
            block = {
                "type": "tool_use",
                "id": f"toolu_{index}",
                "name": "AskUserQuestion",
                "input": {},
            }
            delta = {
                "type": "input_json_delta",
                "partial_json": json.dumps({"questions": questions}),
            }
        else:
            block = {"type": "text", "text": ""}
            delta = {"type": "text_delta", "text": "Preferences received."}
        self.emit("content_block_start", index=0, content_block=block)
        self.emit("content_block_delta", index=0, delta=delta)
        self.emit("content_block_stop", index=0)
        self.emit(
            "message_delta",
            delta={
                "stop_reason": "tool_use" if batch else "end_turn",
                "stop_sequence": None,
            },
            usage={"output_tokens": 10},
        )
        self.emit("message_stop")

    def openai(self, index, batch):
        response = {
            "id": f"resp_{index}",
            "object": "response",
            "status": "in_progress",
            "output": [],
        }
        self.emit("response.created", response=response)
        if batch:
            item = {
                "type": "function_call",
                "id": f"fc_{index}",
                "call_id": f"call_{index}",
                "name": "request_user_input",
                "arguments": json.dumps({"questions": batch}),
            }
            start = {**item, "arguments": ""}
        else:
            item = {
                "type": "message",
                "role": "assistant",
                "id": f"msg_{index}",
                "status": "completed",
                "content": [
                    {
                        "type": "output_text",
                        "text": "Preferences received.",
                        "annotations": [],
                    }
                ],
            }
            start = {**item, "content": []}
        self.emit("response.output_item.added", output_index=0, item=start)
        self.emit("response.output_item.done", output_index=0, item=item)
        self.emit(
            "response.completed",
            response={
                **response,
                "status": "completed",
                "output": [item],
                "usage": {"input_tokens": 10, "output_tokens": 10, "total_tokens": 20},
            },
        )


def fixture_cli(provider, root, base_url):
    binary = shutil.which(provider)
    if not binary:
        raise RuntimeError(f"Install {provider} to run this probe")
    if "/mise/" in binary and shutil.which("mise"):
        binary = subprocess.check_output(["mise", "which", provider], text=True).strip()
    # CLI credentials and all per-user settings belong to the temporary fixture.
    env = {
        "HOME": str(root),
        "PATH": os.defpath,
        "LANG": "C.UTF-8",
        "TERM": "xterm-256color",
    }
    if provider == "claude":
        env.update(
            ANTHROPIC_API_KEY="local-fixture",
            ANTHROPIC_BASE_URL=base_url,
            CLAUDE_CONFIG_DIR=str(root / "claude"),
            CLAUDE_CODE_DISABLE_NONESSENTIAL_TRAFFIC="1",
            DISABLE_AUTOUPDATER="1",
        )
        args = [
            "-p",
            "--model",
            "sonnet",
            "--verbose",
            "--input-format",
            "stream-json",
            "--output-format",
            "stream-json",
            "--permission-prompt-tool",
            "stdio",
            "--tools",
            "AskUserQuestion",
            "--strict-mcp-config",
            "--setting-sources",
            "",
            "--no-session-persistence",
        ]
    else:
        home = root / "codex"
        home.mkdir()
        env.update(CODEX_HOME=str(home), FIXTURE_API_KEY="local-fixture")
        (home / "config.toml").write_text(
            'model="gpt-5.4"\nmodel_provider="fixture"\nsandbox_mode="read-only"\n'
            '[model_providers.fixture]\nname="Fixture"\n'
            f'base_url="{base_url}/v1"\nwire_api="responses"\n'
            'env_key="FIXTURE_API_KEY"\nsupports_websockets=false\n'
        )
        args = ["app-server", "--listen", "stdio://"]
    return binary, args, env


def run_claude_terminal(root, base_url, server, use_keyboard):
    binary, _, env = fixture_cli("claude", root, base_url)
    project = root / "project"
    config = Path(env["CLAUDE_CONFIG_DIR"])
    config.mkdir()
    (config / ".claude.json").write_text(
        json.dumps(
            {
                "hasCompletedOnboarding": True,
                "projects": {str(project): {"hasTrustDialogAccepted": True}},
                "customApiKeyResponses": {"approved": ["local-fixture"]},
            }
        )
    )
    hook = root / "hook.py"
    hook.write_text(
        "import json, pathlib, sys, time\n"
        "root = pathlib.Path(__file__).parent\n"
        "event = json.load(sys.stdin)\n"
        "(root / 'request.tmp').write_text(json.dumps(event))\n"
        "(root / 'request.tmp').rename(root / 'request')\n"
        "for _ in range(400):\n"
        "    if (root / 'answer').exists():\n"
        "        answers = json.loads((root / 'answer').read_text())\n"
        "        decision = {'behavior': 'allow', 'updatedInput': {**event['tool_input'], 'answers': answers}}\n"
        "        print(json.dumps({'hookSpecificOutput': {'hookEventName': 'PermissionRequest', 'decision': decision}}))\n"
        "        break\n"
        "    time.sleep(0.05)\n"
    )
    settings = {
        "hooks": {
            "PermissionRequest": [
                {
                    "matcher": "AskUserQuestion",
                    "hooks": [
                        {
                            "type": "command",
                            "command": shlex.join([sys.executable, str(hook)]),
                            "timeout": 30,
                        }
                    ],
                }
            ]
        }
    }
    command = [
        shutil.which("env"),
        "-i",
        *(f"{k}={v}" for k, v in env.items()),
        binary,
        "--model",
        "sonnet",
        "--strict-mcp-config",
        "--tools",
        "AskUserQuestion",
        "--setting-sources",
        "",
        "--settings",
        json.dumps(settings),
        "Ask about my layout.",
    ]
    tmux = ["tmux", "-S", str(root / "tmux.sock")]
    subprocess.run(
        [
            *tmux,
            "-f",
            "/dev/null",
            "new-session",
            "-d",
            "-s",
            "probe",
            "-x",
            "100",
            "-y",
            "32",
            "-c",
            str(project),
            *command,
        ],
        check=True,
    )
    step = 0
    try:
        deadline = time.monotonic() + 18
        while time.monotonic() < deadline:
            screen = subprocess.check_output(
                [*tmux, "capture-pane", "-p", "-t", "probe"], text=True
            )
            if server.results and "Preferences received." in screen:
                assert step == (3 if use_keyboard else 1)
                return 1
            batch = BATCHES[0]
            if (
                step == 0
                and (root / "request").exists()
                and batch[0]["question"] in screen
                and "Type something" in screen
            ):
                event = json.loads((root / "request").read_text())
                assert (
                    event["tool_name"] == "AskUserQuestion"
                    and event["hook_event_name"] == "PermissionRequest"
                )
                assert [q["question"] for q in event["tool_input"]["questions"]] == [
                    q["question"] for q in batch
                ]
                print("Native Claude form and host question are open together.")
                if use_keyboard:
                    subprocess.run(
                        [*tmux, "send-keys", "-t", "probe", "Down", "Enter"], check=True
                    )
                else:
                    answers = {q["question"]: a for q, a in zip(batch, CHOICES[0])}
                    (root / "answer.tmp").write_text(json.dumps(answers))
                    (root / "answer.tmp").rename(root / "answer")
                step = 1
            elif (
                use_keyboard
                and step == 1
                and batch[1]["question"] in screen
                and "Type something" in screen
            ):
                subprocess.run(
                    [*tmux, "send-keys", "-t", "probe", "Down", "Enter"], check=True
                )
                step = 2
            elif (
                use_keyboard
                and step == 2
                and "Review your answers" in screen
                and "Submit answers" in screen
            ):
                subprocess.run([*tmux, "send-keys", "-t", "probe", "Enter"], check=True)
                step = 3
            time.sleep(0.05)
        raise TimeoutError(
            "The fixture Claude terminal did not finish the question form"
        )
    finally:
        subprocess.run([*tmux, "kill-server"], check=False)


def send(process, message):
    process.stdin.write(json.dumps(message) + "\n")
    process.stdin.flush()


def run_callbacks(process, root, provider, reject):
    claude = provider == "claude"
    prompt = "Ask me about my layout preferences."
    inbox = queue.Queue()

    def read():
        for line in process.stdout:
            inbox.put(line)
        inbox.put(None)

    threading.Thread(target=read, daemon=True).start()
    if claude:
        send(process, {"type": "user", "message": {"role": "user", "content": prompt}})
    else:
        send(
            process,
            {
                "id": 1,
                "method": "initialize",
                "params": {
                    "clientInfo": {"name": "webmux_question_probe", "version": "1"},
                    "capabilities": {"experimentalApi": True},
                },
            },
        )
    seen = 0
    deadline = time.monotonic() + 40
    while time.monotonic() < deadline:
        line = inbox.get(timeout=max(0.1, deadline - time.monotonic()))
        if line is None:
            raise RuntimeError("CLI exited before completing the turn")
        event = json.loads(line)
        if "error" in event:
            raise RuntimeError(event["error"])
        method = event.get("method") or event.get("type")
        if method is None and event.get("id") == 1:
            send(process, {"method": "initialized"})
            send(
                process,
                {
                    "id": 2,
                    "method": "thread/start",
                    "params": {"cwd": str(root / "project")},
                },
            )
        elif method is None and event.get("id") == 2:
            send(
                process,
                {
                    "id": 3,
                    "method": "turn/start",
                    "params": {
                        "threadId": event["result"]["thread"]["id"],
                        "input": [{"type": "text", "text": prompt}],
                        "collaborationMode": {
                            "mode": "plan",
                            "settings": {"model": "gpt-5.4"},
                        },
                    },
                },
            )
        elif method in ("control_request", "item/tool/requestUserInput"):
            if claude:
                req = event["request"]
                assert (req["subtype"], req["tool_name"]) == (
                    "can_use_tool",
                    "AskUserQuestion",
                )
                payload = req["input"]
            else:
                payload = event["params"]
                assert payload["isBlocking"]
            questions = payload["questions"]
            assert [q["question"] for q in questions] == [
                q["question"] for q in BATCHES[seen]
            ]
            assert all(
                q["options"] == expected["options"]
                for q, expected in zip(questions, BATCHES[seen])
            )
            pairs = list(zip(questions, CHOICES[seen]))
            print(
                f"Request {seen + 1}: " + " / ".join(q["question"] for q in questions)
            )
            seen += 1
            if claude:
                answers = {q["question"]: a for q, a in pairs}
                send(
                    process,
                    {
                        "type": "control_response",
                        "response": {
                            "subtype": "success",
                            "request_id": event["request_id"],
                            "response": {
                                "behavior": "allow",
                                "updatedInput": {**payload, "answers": answers},
                            },
                        },
                    },
                )
            elif reject:
                send(
                    process,
                    {
                        "id": event["id"],
                        "error": {
                            "code": -32601,
                            "message": "unsupported Codex app-server request: item/tool/requestUserInput",
                        },
                    },
                )
            else:
                answers = {q["id"]: {"answers": [a]} for q, a in pairs}
                send(process, {"id": event["id"], "result": {"answers": answers}})
        elif method == "thread/status/changed":
            print("Codex status", event["params"]["status"])
        elif method in ("result", "turn/completed"):
            if claude:
                assert not event.get("is_error")
            else:
                assert event["params"]["turn"]["status"] == "completed"
            return seen
    raise TimeoutError("CLI did not complete the turn")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("provider", choices=["claude", "codex"])
    parser.add_argument(
        "--reject",
        action="store_true",
        help="Replay WebMux's unsupported Codex request response",
    )
    parser.add_argument(
        "--terminal",
        choices=["hook", "keyboard"],
        help="Open an isolated Claude terminal and answer through the chosen surface",
    )
    args = parser.parse_args()
    if args.reject and args.provider != "codex":
        parser.error("--reject applies to Codex")
    if args.terminal and args.provider != "claude":
        parser.error("--terminal applies to Claude Code")
    with tempfile.TemporaryDirectory(prefix="webmux-questions-") as temp:
        root = Path(temp)
        (root / "project").mkdir()
        with (
            ThreadingHTTPServer(("127.0.0.1", 0), ModelFixture) as server,
            tempfile.TemporaryFile(mode="w+") as errors,
        ):
            server.results = []
            server.batch_count = 1 if args.reject or args.terminal else len(BATCHES)
            threading.Thread(target=server.serve_forever, daemon=True).start()
            base_url = f"http://127.0.0.1:{server.server_port}"
            process = None
            try:
                if args.terminal:
                    seen = run_claude_terminal(
                        root, base_url, server, args.terminal == "keyboard"
                    )
                else:
                    binary, cli_args, env = fixture_cli(args.provider, root, base_url)
                    process = subprocess.Popen(
                        [binary, *cli_args],
                        cwd=root / "project",
                        env=env,
                        stdin=subprocess.PIPE,
                        stdout=subprocess.PIPE,
                        stderr=errors,
                        text=True,
                    )
                    seen = run_callbacks(process, root, args.provider, args.reject)
            except Exception:
                errors.seek(0)
                print(errors.read()[-2000:])
                raise
            finally:
                if process:
                    process.terminate()
                    try:
                        process.wait(timeout=3)
                    except subprocess.TimeoutExpired:
                        process.kill()
                        process.wait()
                server.shutdown()
            assert seen == len(server.results) == server.batch_count
            for index, result in enumerate(server.results):
                if args.provider == "claude":
                    assert not result.get("is_error")
                    for q, choice in zip(BATCHES[index], CHOICES[index]):
                        assert f'"{q["question"]}"="{choice}"' in result["content"], (
                            result
                        )
                else:
                    expected = (
                        {}
                        if args.reject
                        else {
                            q["id"]: {"answers": [a]}
                            for q, a in zip(BATCHES[index], CHOICES[index])
                        }
                    )
                    assert json.loads(result["output"])["answers"] == expected, result
            if args.reject:
                print("Verified empty model-facing answers.")
            elif args.terminal:
                print(
                    "Verified both choices in the model-facing result and continuation in the same terminal."
                )
            else:
                print(
                    "Verified both choices and the separate follow-up in the model-facing results."
                )


if __name__ == "__main__":
    main()
