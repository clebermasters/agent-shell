#!/usr/bin/env python3
"""Verify session-list taps with an unread completion and during a disconnect."""
import argparse
import asyncio
import json
from pathlib import Path
from tempfile import TemporaryDirectory
import time

import websockets

from test_android_chat_split import Fixture, PORT, SESSION, SplitAndroid, verify_apk


async def tap_in_row(ui, label, *, enabled=True):
    # Use physical coordinates so a disabled button accidentally passing its tap
    # to the parent card also fails the test.
    deadline = time.monotonic() + 15
    while time.monotonic() < deadline:
        root = await ui.root()
        cards = [node for node in root.iter("node") if node.get("long-clickable") == "true"
                 and any(child.get("text") == SESSION for child in node.iter("node"))]
        if cards:
            for control in cards[0]:
                if not any(node.get("text") == label for node in control.iter("node")):
                    continue
                if (control.get("enabled") == "true") == enabled:
                    left, top, right, bottom = ui.bounds(control)
                    await ui.adb("shell", "input", "tap", str((left + right) // 2), str((top + bottom) // 2))
                    return
        await asyncio.sleep(.25)
    raise AssertionError(f"Missing {label!r} in {SESSION!r} with enabled={enabled}")


async def run(ui, apk):
    assert ui.serial.startswith("emulator-")
    assert (await ui.adb("emu", "avd", "name")).decode().splitlines()[0] == "agentshell-ui-poc"
    verify_apk(apk)
    await ui.adb("install", "-r", str(apk.resolve()))
    await ui.adb("shell", "pm", "clear", "com.agentshell.debug")
    await ui.adb("shell", "pm", "grant", "com.agentshell.debug", "android.permission.POST_NOTIFICATIONS")
    await ui.adb("reverse", f"tcp:{PORT}", f"tcp:{PORT}")
    fixture = Fixture()
    async with websockets.serve(fixture.handle, "127.0.0.1", PORT, close_timeout=1):
        await ui.adb("shell", "am", "start", "-n", "com.agentshell.debug/com.agentshell.MainActivity")
        await ui.find("Term")
        now = int(time.time() * 1000)
        completion = dict(type="chat-activity", sessionName=SESSION, windowIndex=1,
                          state=dict(status="idle", completionReason="completed", finishedAt=now,
                                     observedAt=now, observerId="session-tap", sequence=1))
        await asyncio.gather(*(ws.send(json.dumps(completion)) for ws in tuple(fixture.clients)))
        await ui.find("Finished")
        await tap_in_row(ui, "Term")
        await ui.find("Switch to Chat")
        assert any(e.get("type") == "attach-session" and e.get("sessionName") == SESSION
                   and e.get("windowIndex") == 0 for e in fixture.events)

        await ui.adb("shell", "input", "keyevent", "KEYCODE_BACK")
        await tap_in_row(ui, SESSION)
        reply = f"FIXTURE_4: A readable chat message in {SESSION}, window 1."
        await ui.find(reply)
        await ui.adb("shell", "input", "keyevent", "KEYCODE_BACK")
        await ui.find("Term")

    await tap_in_row(ui, "Term", enabled=False)
    await ui.find("Term")
    await ui.open_chat(SESSION, window=1)
    await ui.find(reply)
    print("Term opened the active terminal, the row opened the unread window, "
          "and offline Term left the list open while Chat opened cached history.")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--apk", type=Path, required=True)
    parser.add_argument("--serial", required=True)
    args = parser.parse_args()
    with TemporaryDirectory() as directory:
        asyncio.run(run(SplitAndroid(args.serial, Path(directory)), args.apk))
