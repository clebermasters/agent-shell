#!/usr/bin/env python3
"""Check automatic layout discovery and dictation using the isolated agentshell-ui-poc emulator.

Build a -PuiPoc=true debug APK in a scratch checkout with WhisperService.WHISPER_URL
set to http://127.0.0.1:40202/v1/audio/transcriptions. The fixture accepts actual
recordings from the emulator and returns deterministic text without an API key.
"""
import argparse
import asyncio
import json
import shlex
import threading
import zipfile
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path

import websockets
from test_android_chat_split import Fixture, PORT, SESSION, SplitAndroid, verify_apk

PACKAGE = "com.agentshell.debug"
SPEECH_PORT = 40202


async def run(args):
    verify_apk(args.apk)
    with zipfile.ZipFile(args.apk) as apk:
        fixture_url = f"http://127.0.0.1:{SPEECH_PORT}/v1/audio/transcriptions".encode()
        assert any(fixture_url in apk.read(name) for name in apk.namelist() if name.endswith(".dex")), \
            "Use the debug APK built with the loopback transcription fixture"
    args.output.mkdir(parents=True, exist_ok=True)
    ui = SplitAndroid(args.serial, args.output)
    assert args.serial.startswith("emulator-")
    assert (await ui.adb("emu", "avd", "name")).decode().splitlines()[0] == "agentshell-ui-poc"
    fixture = Fixture()
    received = []
    allow_reply = threading.Event()
    allow_reply.set()

    class Speech(BaseHTTPRequestHandler):
        def log_message(self, *_):
            pass

        def do_POST(self):
            body = self.rfile.read(int(self.headers["Content-Length"]))
            assert self.path == "/v1/audio/transcriptions" and b"ftyp" in body and b'name="file"' in body
            received.append(len(body))
            replies = ["terminal line\ncontinued", "chat draft", "late text", "inline terminal", "browser split terminal"]
            assert allow_reply.wait(timeout=45)
            result = json.dumps({"text": replies[len(received) - 1]}).encode()
            self.send_response(200)
            self.send_header("Content-Type", "application/json")
            self.send_header("Content-Length", str(len(result)))
            self.end_headers()
            self.wfile.write(result)

    async def start():
        await ui.adb("shell", "am", "start", "-n", PACKAGE + "/com.agentshell.MainActivity")
        await ui.find("Split Screen")
        await ui.click("Split Screen")

    async def record(pane):
        await ui.click(f"Dictate in {pane}")
        await ui.find(f"Stop dictation in {pane}")
        await ui.click(f"Stop dictation in {pane}")

    async def terminal_received(text):
        async with asyncio.timeout(15):
            while not any(e.get("type") == "input" and e.get("data") == text for e in fixture.events):
                await asyncio.sleep(.15)

    with ThreadingHTTPServer(("127.0.0.1", SPEECH_PORT), Speech) as speech:
        server = threading.Thread(target=speech.serve_forever, daemon=True)
        server.start()
        async with websockets.serve(fixture.handle, "127.0.0.1", PORT):
            try:
                for port in (PORT, SPEECH_PORT):
                    await ui.adb("reverse", f"tcp:{port}", f"tcp:{port}")
                await ui.adb("install", "-r", str(args.apk))
                await ui.adb("shell", "pm", "clear", PACKAGE)
                for perm in ["POST_NOTIFICATIONS", "RECORD_AUDIO"]:
                    await ui.adb("shell", "pm", "grant", PACKAGE, f"android.permission.{perm}")
                await start()
                await ui.find("Create New Layout")
                await ui.find("No saved layouts yet")
                await ui.adb("shell", "am", "force-stop", PACKAGE)
                sql = ("INSERT INTO panel_layouts VALUES ('pair','Terminal and chat',2,1,1,2),"
                       "('empty','Another layout',2,1,1,1);"
                       "INSERT INTO panels (id,layoutId,position,panelType,sessionName,windowIndex,isAcp) VALUES "
                       f"('t','pair',0,'TERMINAL','{SESSION}',1,0),('c','pair',1,'CHAT','{SESSION}',1,0),"
                       "('e','empty',0,'TERMINAL','',0,0),('f','empty',1,'TERMINAL','',0,0);")
                await ui.adb("shell", shlex.join(["run-as", PACKAGE, "sqlite3", "databases/agentshell_db", sql]))
                await start()
                top = ui.bounds(await ui.find("Terminal and chat"))
                other = ui.bounds(await ui.find("Another layout"))
                assert top[1] < other[1]
                await ui.click("Terminal and chat")
                await ui.find("Dictate in chat")
                await ui.find("Dictate in terminal")
                await record("terminal")
                await terminal_received("terminal line continued")
                await record("chat")
                await ui.find("chat draft")
                assert not any(e.get("type") in ("send-bound-chat-message", "send-chat-message", "acp-send-prompt")
                               or e.get("data") == "chat draft" for e in fixture.events)
                print("Two saved layouts appeared on entry. Dictation reached the terminal and the chat draft.", flush=True)

                allow_reply.clear()
                await record("terminal")
                async with asyncio.timeout(15):
                    while len(received) != 3:
                        await asyncio.sleep(.15)
                await ui.click("More")
                await ui.click("Layouts")
                await ui.click("Another layout")
                await ui.find("Assign Session")
                allow_reply.set()
                await ui.click("Back")
                await ui.click("Split Screen")
                await ui.find("Another layout")
                await ui.click("Terminal and chat")
                await ui.find("chat draft")
                assert not any("late text" in e.get("data", "") for e in fixture.events)
                print("Switching layouts preserved the draft and dropped a late terminal transcript.", flush=True)

                await ui.click("Back")
                await ui.open_chat(window=1)
                await ui.click("Split chat and terminal")
                await ui.find("Voice input")
                await record("terminal")
                await terminal_received("inline terminal")
                await ui.click("Chat options")
                await ui.click("Open terminal")
                await ui.click("Split screen")
                await ui.click("Split with Web Browser")
                await ui.find("Resize terminal and browser")
                await record("terminal")
                await terminal_received("browser split terminal")
                print("Dictation also typed into the inline terminal and the terminal paired with Web Browser.", flush=True)
            except Exception:
                await ui.screenshot("layout-dictation-failure")
                raise
            finally:
                allow_reply.set()
                await ui.adb("shell", "am", "force-stop", PACKAGE)
                for port in (PORT, SPEECH_PORT):
                    await ui.adb("reverse", "--remove", f"tcp:{port}")
                speech.shutdown()
                server.join()


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--serial", default="emulator-5560")
    parser.add_argument("--apk", type=Path, required=True)
    parser.add_argument("--output", type=Path, required=True)
    asyncio.run(run(parser.parse_args()))
