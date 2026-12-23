"""Verify the phone_bridge plugin is live through the Hermes API and Shii Gateway."""

from __future__ import annotations

import asyncio
import json
import os
import subprocess
import sys
import time
import uuid
from pathlib import Path

import httpx
import websockets
from dotenv import load_dotenv

ROOT = Path(__file__).resolve().parent.parent
load_dotenv(ROOT / ".env")
DEVICE_TOKEN = os.environ["SHII_DEVICE_TOKEN"]
INTERNAL_TOKEN = os.environ["SHII_INTERNAL_TOKEN"]
PUBLIC = f"http://127.0.0.1:{os.environ.get('SHII_PUBLIC_PORT', '9130')}"
INTERNAL = f"http://127.0.0.1:{os.environ.get('SHII_INTERNAL_PORT', '9131')}"
WS_URL = f"ws://127.0.0.1:{os.environ.get('SHII_PUBLIC_PORT', '9130')}/ws/phone"


async def fake_phone() -> None:
    headers = {"Authorization": f"Bearer {DEVICE_TOKEN}", "X-Shii-Device-Id": "fake-phone-1"}
    async with websockets.connect(WS_URL, additional_headers=headers, proxy=None) as ws:
        await ws.recv()
        async for raw in ws:
            message = json.loads(raw)
            if message.get("type") != "request":
                continue
            if message.get("method") == "phone_get_state":
                payload = {
                    "type": "response",
                    "id": message["id"],
                    "ok": True,
                    "result": {
                        "package": "com.android.launcher3",
                        "screen": "on",
                        "locked": False,
                        "battery": 87,
                        "fake": True,
                    },
                }
            else:
                payload = {"type": "response", "id": message["id"], "ok": False, "error": "not implemented"}
            await ws.send(json.dumps(payload))


async def main() -> None:
    proc = subprocess.Popen(
        [sys.executable, "-m", "shii_gateway.run"],
        cwd=str(ROOT),
        stdout=subprocess.PIPE,
        stderr=subprocess.STDOUT,
        text=True,
        env={**os.environ},
    )
    phone_task = None
    ok = False
    try:
        async with httpx.AsyncClient(timeout=httpx.Timeout(180.0)) as client:
            deadline = time.monotonic() + 20
            while time.monotonic() < deadline:
                try:
                    r = await client.get(f"{PUBLIC}/health", headers={"Authorization": f"Bearer {DEVICE_TOKEN}"})
                    if r.status_code == 200:
                        break
                except Exception:
                    pass
                await asyncio.sleep(0.3)
            phone_task = asyncio.create_task(fake_phone())
            await asyncio.sleep(0.7)
            r = await client.post(
                f"{INTERNAL}/rpc/phone",
                headers={"X-Shii-Internal-Token": INTERNAL_TOKEN},
                json={"method": "phone_get_state", "timeout_ms": 5000},
            )
            assert r.status_code == 200, (r.status_code, r.text)
            print("direct rpc ok")

            chat = await client.post(
                f"{PUBLIC}/api/chat",
                headers={"Authorization": f"Bearer {DEVICE_TOKEN}"},
                json={
                    "text": "Use the phone_get_state tool, then reply exactly with the package name it returned.",
                    "session_id": "plugin-smoke-" + uuid.uuid4().hex,
                    "device_id": "fake-phone-1",
                    "stream": False,
                },
            )
            print("chat status", chat.status_code)
            print("chat body", chat.text[:1500])
            body = chat.json()
            content = body["choices"][0]["message"].get("content", "")
            assert "com.android.launcher3" in content, content
        ok = True
        print("PLUGIN SMOKE TEST: PASS")
    finally:
        if phone_task is not None:
            phone_task.cancel()
            await asyncio.gather(phone_task, return_exceptions=True)
        proc.terminate()
        try:
            output, _ = await asyncio.to_thread(proc.communicate, timeout=10)
        except subprocess.TimeoutExpired:
            proc.kill()
            output, _ = await asyncio.to_thread(proc.communicate)
        if not ok:
            print("--- gateway output ---")
            print((output or "")[-4000:])


if __name__ == "__main__":
    asyncio.run(main())
