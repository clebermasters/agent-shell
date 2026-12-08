#!/usr/bin/env python3
"""End-to-end question delivery via a private WebMux, tmux and synthetic model."""

import argparse
import asyncio
import json
import os
from pathlib import Path
import secrets
import shlex
import socket
import subprocess
import tempfile
import threading
import uuid
import websockets
from probe_agent_questions import (
    BATCHES,
    CHOICES,
    ModelFixture,
    ThreadingHTTPServer,
    fixture_cli,
)

ROOT = Path(__file__).resolve().parent.parent


def port():
    with socket.socket() as sock:
        sock.bind(("127.0.0.1", 0))
        return sock.getsockname()[1]


async def event(ws, predicate, timeout=20):
    seen = []
    async with asyncio.timeout(timeout):
        while True:
            value = json.loads(await ws.recv())
            seen.append(value.get("type", value.get("method", "")))
            if predicate(value):
                return value
            if value.get("type") == "error":
                raise AssertionError(value.get("message"))


async def send(ws, **data):
    await ws.send(json.dumps(data))


async def submit_groups(ws, watch, scope, model, connection, keyboard=None):
    for index, batch in enumerate(BATCHES):
        snap = await event(
            ws,
            lambda v: (
                v.get("type") == "agent-input-snapshot"
                and v.get("scope") == scope
                and any(
                    r["questions"][0]["question"] == batch[0]["question"]
                    for r in v["requests"]
                )
            ),
        )
        req = next(
            r
            for r in snap["requests"]
            if r["questions"][0]["question"] == batch[0]["question"]
        )
        assert req["followUp"] == (index > 0), req
        if scope.startswith("binding:"):
            await event(ws, lambda v: v.get("type") == "chat-activity"
                        and v["state"]["status"] == "waiting" and v["state"]["source"] == "agent-input")
        if index == 0:
            await ws.close()
            ws = await websockets.connect(connection, max_size=16 * 1024 * 1024)
            await send(ws, **watch)
            replay = await event(
                ws,
                lambda v: v.get("type") == "agent-input-snapshot" and v.get("requests"),
            )
            assert replay["requests"][0]["requestId"] == req["requestId"]
        answers = {
            q["id"]: {
                "selected": [
                    next(i for i, o in enumerate(q["options"]) if o["label"] == a)
                ]
            }
            for q, a in zip(req["questions"], CHOICES[index])
        }
        ticket = str(uuid.uuid4())
        payload = {
            "type": "submit-agent-input",
            "scope": scope,
            "requestId": req["requestId"],
            "submissionId": ticket,
            "answers": answers,
        }
        if keyboard and index == 0:
            for marker, keys in [
                (batch[0]["question"], ["Down", "Enter"]),
                (batch[1]["question"], ["Down", "Enter"]),
                ("Review your answers", ["Enter"]),
            ]:
                for _ in range(100):
                    if marker in keyboard("capture-pane", "-p", "-t", "fixture"):
                        break
                    await asyncio.sleep(0.05)
                else:
                    raise AssertionError("Missing native question")
                keyboard("send-keys", "-t", "fixture", *keys)
            await event(
                ws,
                lambda v: (
                    v.get("type") == "agent-input-snapshot"
                    and all(
                        r["requestId"] != req["requestId"]
                        for r in v.get("requests", [])
                    )
                ),
            )
            await send(ws, **payload)
            stale = await event(ws, lambda v: v.get("submissionId") == ticket)
            assert stale["status"] == "rejected", stale
            # Query the live snapshot again in case the follow-up preceded the rejection.
            await send(ws, type="get-agent-input", scope=scope)
            print(
                "Terminal answer closed the phone card and rejected the stale submission.",
                flush=True,
            )
            continue
        await send(ws, **payload)
        receipt = await event(ws, lambda v: v.get("submissionId") == ticket)
        assert receipt["status"] in ("sending", "submitted"), receipt
        print("Submitted", [q["question"] for q in req["questions"]], flush=True)
    await ws.close()
    await verify_results(model)


async def verify_results(model):
    for _ in range(80):
        if len(model.results) == len(BATCHES):
            break
        await asyncio.sleep(0.1)
    assert len(model.results) == len(BATCHES), model.results
    for index, result in enumerate(model.results):
        if result["type"] == "function_call_output":
            assert json.loads(result["output"])["answers"] == {
                q["id"]: {"answers": [a]}
                for q, a in zip(BATCHES[index], CHOICES[index])
            }
        else:
            assert not result.get("is_error") and all(
                f'"{q["question"]}"="{a}"' in result["content"]
                for q, a in zip(BATCHES[index], CHOICES[index])
            )


async def android_answers(serial, apk, root, model, saved_layout):
    from test_android_chat_split import SplitAndroid, verify_apk

    ui = SplitAndroid(serial, root)
    assert serial.startswith("emulator-")
    assert (await ui.adb("emu", "avd", "name")).decode().splitlines()[
        0
    ] == "agentshell-questions"
    await asyncio.to_thread(verify_apk, apk)
    await ui.adb("reverse", "tcp:40199", "tcp:40199")
    try:
        await ui.adb("install", "-r", str(apk))
        await ui.adb("shell", "pm", "clear", "com.agentshell.debug")
        await ui.adb(
            "shell",
            "pm",
            "grant",
            "com.agentshell.debug",
            "android.permission.POST_NOTIFICATIONS",
        )
        await ui.adb(
            "shell",
            "am",
            "start",
            "-n",
            "com.agentshell.debug/com.agentshell.MainActivity",
        )
        await ui.find("fixture")
        await ui.find("Waiting for your answer")
        await ui.click("Chat")
        button = "Waiting for your answer · 2 questions"
        await ui.find("Question 1 of 2")
        await ui.adb("shell", "input", "keyevent", "KEYCODE_BACK")
        await ui.find(button)
        await ui.click(button)
        await ui.click("Split")
        await ui.click("Next")
        await ui.find("Question 2 of 2")
        await ui.click("Dark")
        await ui.click("Review")
        await ui.find("Review answers")
        await ui.click("Back")
        await ui.click("Back")
        await ui.click("Next")
        await ui.click("Review")
        await ui.click("Submit answers")
        # Exercise the follow-up with the embedded terminal split open.
        if saved_layout:
            await ui.adb("shell", "am", "force-stop", "com.agentshell.debug")
            sql = (
                "INSERT INTO panel_layouts VALUES ('questions','Question workspace',2,1,1,2);"
                "INSERT INTO panels (id,layoutId,position,panelType,sessionName,windowIndex,isAcp) VALUES "
                "('qt','questions',0,'TERMINAL','fixture',0,0),('qc','questions',1,'CHAT','fixture',0,0);"
            )
            await ui.adb(
                "shell",
                shlex.join(
                    [
                        "run-as",
                        "com.agentshell.debug",
                        "sqlite3",
                        "databases/agentshell_db",
                        sql,
                    ]
                ),
            )
            await ui.adb(
                "shell",
                "am",
                "start",
                "-n",
                "com.agentshell.debug/com.agentshell.MainActivity",
            )
            await ui.find("Split Screen")
            await ui.click("Split Screen")
            await ui.find("Question workspace")
            await ui.click("Question workspace")
        else:
            await ui.find("Follow-up · Question 1 of 1")
            await ui.adb("shell", "input", "keyevent", "KEYCODE_BACK")
            await ui.click("Split chat and terminal")
        if not any(n.get("text") == "Left" for n in (await ui.root()).iter("node")):
            await ui.click("Waiting for your answer · 1 question")
        await ui.click("Left")
        await ui.click("Review")
        await ui.click("Submit answers")
        await verify_results(model)
        print(
            "Android selected and submitted both groups in full and split Chat.",
            flush=True,
        )
    except Exception:
        print(
            "Android screen",
            [
                (n.get("text") or n.get("content-desc"))
                for n in (await ui.root()).iter("node")
                if n.get("text") or n.get("content-desc")
            ],
        )
        raise
    finally:
        await ui.adb("reverse", "--remove", "tcp:40199")


async def run(
    binary,
    provider,
    root,
    model,
    serial=None,
    apk=None,
    keyboard=False,
    saved_layout=False,
):
    http, https = (40199 if serial else port()), port()
    token = "isolated-ui-poc-only" if serial else secrets.token_hex(16)
    connection = f"ws://127.0.0.1:{http}/ws?token={token}"
    bin_dir = root / "bin"
    project = root / "project"
    storage = root / "storage"
    for path in (bin_dir, project, storage):
        path.mkdir()
    native = "codex" if provider == "codex-terminal" else provider
    cli, _, env = fixture_cli(native, root, f"http://127.0.0.1:{model.server_port}")
    (bin_dir / native).symlink_to(cli)
    env.update(
        PATH=f"{bin_dir}:/usr/local/bin:/usr/bin:/bin",
        AGENTSHELL_HTTP_PORT=str(http),
        AGENTSHELL_HTTPS_PORT=str(https),
        AUTH_TOKEN=token,
        RUST_LOG="warn",
    )
    tmux = ["tmux", "-S", str(root / "tmux.sock")]

    def tm(*args):
        return subprocess.check_output([*tmux, *args], text=True, env=env)

    tm(
        "-f",
        "/dev/null",
        "new-session",
        "-d",
        "-s",
        "fixture",
        "-c",
        str(project),
        "-x",
        "100",
        "-y",
        "32",
        "sleep 180",
    )
    tm("set-option", "-t", "fixture", "remain-on-exit", "on")
    env["TMUX"] = tm(
        "display-message", "-p", "-t", "fixture", "#{socket_path},#{pid},0"
    ).strip()
    with (storage / "backend.log").open("w") as log:
        proc = subprocess.Popen([binary], cwd=storage, env=env, stdout=log, stderr=log)
        daemon = agent = None
        try:
            for _ in range(100):
                assert proc.poll() is None
                try:
                    with socket.create_connection(("127.0.0.1", http), timeout=0.1):
                        break
                except OSError:
                    await asyncio.sleep(0.1)
            async with websockets.connect(connection, max_size=16 * 1024 * 1024) as ws:
                if provider == "codex":
                    await send(
                        ws, type="acp-create-session", cwd=str(project), backend="codex"
                    )
                    scope = (
                        await event(
                            ws, lambda v: v.get("type") == "acp-session-created"
                        )
                    )["sessionId"]
                    watch = {"type": "watch-acp-chat-log", "sessionId": scope}
                    await send(ws, **watch)
                    await send(
                        ws,
                        type="acp-send-prompt",
                        sessionId=scope,
                        message="Ask about the layout.",
                    )
                elif provider == "codex-terminal":
                    endpoint = root / "codex.sock"
                    daemon = subprocess.Popen(
                        [cli, "app-server", "--listen", "unix://" + str(endpoint)],
                        cwd=project,
                        env=env,
                        stdout=log,
                        stderr=log,
                    )
                    for _ in range(100):
                        if endpoint.exists():
                            break
                        await asyncio.sleep(0.05)
                    agent = await websockets.unix_connect(str(endpoint))

                    async def rpc(number, method, **params):
                        await send(agent, id=number, method=method, params=params)
                        m = await event(
                            agent, lambda v: v.get("id") == number and "method" not in v
                        )
                        assert "result" in m, m
                        return m["result"]

                    await rpc(
                        1,
                        "initialize",
                        clientInfo={"name": "fixture", "version": "1"},
                        capabilities={"experimentalApi": True},
                    )
                    await send(agent, method="initialized")
                    thread = (await rpc(2, "thread/start", cwd=str(project)))["thread"][
                        "id"
                    ]
                    await rpc(
                        3,
                        "turn/start",
                        threadId=thread,
                        input=[{"type": "text", "text": "Ask about layout."}],
                        collaborationMode={
                            "mode": "plan",
                            "settings": {"model": "gpt-5.4"},
                        },
                    )
                    await event(
                        agent, lambda v: v.get("method") == "item/tool/requestUserInput"
                    )
                    tm(
                        "respawn-pane",
                        "-k",
                        "-t",
                        "fixture",
                        shlex.join(
                            [
                                cli,
                                "--remote",
                                "unix://" + str(endpoint),
                                "--cd",
                                str(project),
                                "resume",
                                thread,
                            ]
                        ),
                    )
                    for _ in range(100):
                        screen = tm("capture-pane", "-p", "-t", "fixture")
                        if "trust" in screen.lower() and "continue" in screen.lower():
                            tm("send-keys", "-t", "fixture", "Enter")
                        if "Which layout should open?" in screen:
                            break
                        await asyncio.sleep(0.1)
                    watch = {
                        "type": "watch-chat-log",
                        "sessionName": "fixture",
                        "windowIndex": 0,
                    }
                    await send(ws, **watch)
                    scope = (
                        await event(
                            ws,
                            lambda v: (
                                v.get("type") == "chat-binding"
                                and v.get("questionScope")
                            ),
                        )
                    )["questionScope"]
                else:
                    config = root / ".claude"
                    config.mkdir()
                    env["CLAUDE_CONFIG_DIR"] = str(config)
                    (config / ".claude.json").write_text(
                        json.dumps(
                            {
                                "hasCompletedOnboarding": True,
                                "projects": {
                                    str(project): {"hasTrustDialogAccepted": True}
                                },
                                "customApiKeyResponses": {
                                    "approved": ["local-fixture"]
                                },
                            }
                        )
                    )
                    subprocess.run(
                        [
                            "python3",
                            str(ROOT / "scripts/install-chat-binding-hooks.py"),
                            "--script",
                            str(ROOT / "scripts/chat-binding-hook.py"),
                            "--user-home",
                            str(root),
                            "--url",
                            f"http://127.0.0.1:{http}",
                        ],
                        env=env,
                        check=True,
                        stdout=subprocess.DEVNULL,
                    )
                    # Give the terminal the same home and tmux identity as the isolated backend.
                    command = [
                        "env",
                        *(f"{k}={v}" for k, v in env.items() if k != "TMUX"),
                        cli,
                        "--model",
                        "sonnet",
                        "--strict-mcp-config",
                        "--tools",
                        "AskUserQuestion",
                        "--setting-sources",
                        "user",
                        "Ask about the layout.",
                    ]
                    tm("respawn-pane", "-k", "-t", "fixture", shlex.join(command))
                    watch = {
                        "type": "watch-chat-log",
                        "sessionName": "fixture",
                        "windowIndex": 0,
                    }
                    await send(ws, **watch)
                    binding = await event(
                        ws,
                        lambda v: (
                            v.get("type") == "chat-binding" and v.get("questionScope")
                        ),
                    )
                    scope = binding["questionScope"]
                if serial:
                    await android_answers(serial, apk, root, model, saved_layout)
                else:
                    await submit_groups(
                        ws, watch, scope, model, connection, tm if keyboard else None
                    )
        except Exception:
            print((storage / "backend.log").read_text()[-2400:])
            if provider != "codex":
                print(tm("capture-pane", "-p", "-t", "fixture")[-1800:])
            raise
        finally:
            if agent:
                await agent.close()
            if daemon:
                daemon.terminate()
                try:
                    daemon.wait(timeout=2)
                except subprocess.TimeoutExpired:
                    daemon.kill()
                    daemon.wait()
            proc.terminate()
            try:
                proc.wait(timeout=3)
            except subprocess.TimeoutExpired:
                proc.kill()
                proc.wait()
            subprocess.run([*tmux, "kill-server"], env=env, check=False)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("provider", choices=["claude", "codex", "codex-terminal"])
    parser.add_argument(
        "--binary",
        type=Path,
        default=ROOT / "backend-rust/target/release/agentshell-backend",
    )
    parser.add_argument(
        "--android-serial",
        help="Owned agentshell-questions AVD for the Claude tap-through",
    )
    parser.add_argument("--apk", type=Path, help="Debug APK built with -PuiPoc=true")
    parser.add_argument(
        "--keyboard-first",
        action="store_true",
        help="Answer the first Claude batch on its native terminal",
    )
    parser.add_argument(
        "--saved-layout",
        action="store_true",
        help="Use a saved split-layout chat panel for the Android follow-up",
    )
    args = parser.parse_args()
    if args.keyboard_first and (args.provider != "claude" or args.android_serial):
        parser.error("--keyboard-first uses the Claude terminal fixture")
    if args.android_serial and (args.provider != "claude" or not args.apk):
        parser.error("Android tap-through requires claude and a fixture --apk")
    with (
        tempfile.TemporaryDirectory(prefix="wmq-", dir="/tmp") as tmp,
        ThreadingHTTPServer(("127.0.0.1", 0), ModelFixture) as model,
    ):
        model.batch_count = len(BATCHES)
        model.results = []
        threading.Thread(target=model.serve_forever, daemon=True).start()
        try:
            asyncio.run(
                run(
                    args.binary.resolve(),
                    args.provider,
                    Path(tmp),
                    model,
                    args.android_serial,
                    args.apk,
                    args.keyboard_first,
                    args.saved_layout,
                )
            )
        finally:
            model.shutdown()
        print(
            "Verified model-facing answers, follow-up and reconnect for", args.provider
        )


if __name__ == "__main__":
    main()
