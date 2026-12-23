"""Phase 0 end-to-end smoke test: both listeners, fake phone RPC, and Hermes chat."""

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
PUBLIC_PORT = os.environ.get("SHII_PUBLIC_PORT", "9130")
INTERNAL_PORT = os.environ.get("SHII_INTERNAL_PORT", "9131")
PUBLIC = f"http://127.0.0.1:{PUBLIC_PORT}"
INTERNAL = f"http://127.0.0.1:{INTERNAL_PORT}"
WS_URL = f"ws://127.0.0.1:{PUBLIC_PORT}/ws/phone"


async def fake_phone(stop: asyncio.Event) -> None:
    headers = {"Authorization": f"Bearer {DEVICE_TOKEN}", "X-Shii-Device-Id": "fake-phone-1"}
    async with websockets.connect(WS_URL, additional_headers=headers, proxy=None) as ws:
        hello = json.loads(await ws.recv())
        assert hello.get("type") == "hello", hello
        async for raw in ws:
            if stop.is_set():
                break
            message = json.loads(raw)
            if message.get("type") != "request":
                continue
            method = message.get("method")
            if method == "phone_get_state":
                result = {
                    "package": "com.android.launcher3",
                    "screen": "on",
                    "locked": False,
                    "battery": 87,
                    "fake": True,
                }
                payload = {"type": "response", "id": message["id"], "ok": True, "result": result}
            else:
                payload = {
                    "type": "response",
                    "id": message["id"],
                    "ok": False,
                    "error": f"fake phone does not implement {method}",
                }
            await ws.send(json.dumps(payload))


async def wait_for_health(client: httpx.AsyncClient, timeout: float = 20.0) -> dict:
    deadline = time.monotonic() + timeout
    last_error = None
    while time.monotonic() < deadline:
        try:
            response = await client.get(
                f"{PUBLIC}/health",
                headers={"Authorization": f"Bearer {DEVICE_TOKEN}"},
                timeout=2.0,
            )
            if response.status_code == 200:
                return response.json()
        except Exception as exc:  # noqa: BLE001
            last_error = exc
        await asyncio.sleep(0.3)
    raise RuntimeError(f"gateway did not become healthy: {last_error}")


async def main() -> None:
    proc = subprocess.Popen(
        [sys.executable, "-m", "shii_gateway.run"],
        cwd=str(ROOT),
        stdout=subprocess.PIPE,
        stderr=subprocess.STDOUT,
        text=True,
        env={**os.environ},
    )
    stop = asyncio.Event()
    phone_task = None
    ok = False
    try:
        async with httpx.AsyncClient(timeout=httpx.Timeout(120.0)) as client:
            health = await wait_for_health(client)
            print("health:", health)
            phone_task = asyncio.create_task(fake_phone(stop))
            await asyncio.sleep(0.7)

            health = await wait_for_health(client)
            assert health["phone_connected"] == 1, health
            print("phone connected:", health["phones"])

            rpc = await client.post(
                f"{INTERNAL}/rpc/phone",
                headers={"X-Shii-Internal-Token": INTERNAL_TOKEN},
                json={"method": "phone_get_state", "params": {}, "timeout_ms": 5000},
            )
            assert rpc.status_code == 200, (rpc.status_code, rpc.text)
            rpc_body = rpc.json()
            assert rpc_body["ok"] and rpc_body["result"]["package"] == "com.android.launcher3", rpc_body
            print("phone RPC:", rpc_body["result"])

            session_id = "smoke-" + uuid.uuid4().hex
            chat = await client.post(
                f"{PUBLIC}/api/chat",
                headers={"Authorization": f"Bearer {DEVICE_TOKEN}"},
                json={
                    "text": "Reply with exactly: SHII_GATEWAY_OK",
                    "session_id": session_id,
                    "device_id": "fake-phone-1",
                    "stream": False,
                },
            )
            assert chat.status_code == 200, (chat.status_code, chat.text[:500])
            chat_body = chat.json()
            content = chat_body["choices"][0]["message"].get("content", "")
            assert "SHII_GATEWAY_OK" in content, chat_body
            print("chat non-stream:", content.strip())

            session_id = "smoke-" + uuid.uuid4().hex
            chunks = []
            async with client.stream(
                "POST",
                f"{PUBLIC}/api/chat",
                headers={"Authorization": f"Bearer {DEVICE_TOKEN}"},
                json={
                    "text": "Reply with exactly: SHII_STREAM_OK",
                    "session_id": session_id,
                    "device_id": "fake-phone-1",
                    "stream": True,
                },
            ) as response:
                assert response.status_code == 200, response.status_code
                async for chunk in response.aiter_text():
                    chunks.append(chunk)
            stream_text = "".join(chunks)
            assert "SHII_STREAM_OK" in stream_text, stream_text[:1000]
            print("chat stream: ok")

        ok = True
        print("PHASE 0 SMOKE TEST: PASS")
    finally:
        stop.set()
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
