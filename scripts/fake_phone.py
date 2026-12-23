"""Development-only fake phone for Phase 0 smoke testing."""

from __future__ import annotations

import argparse
import asyncio
import json
import os
from pathlib import Path

from dotenv import load_dotenv
import websockets

ROOT = Path(__file__).resolve().parent.parent
load_dotenv(ROOT / ".env")


async def run(device_id: str) -> None:
    token = os.environ["SHII_DEVICE_TOKEN"]
    port = os.environ.get("SHII_PUBLIC_PORT", "9130")
    uri = f"ws://127.0.0.1:{port}/ws/phone"
    headers = {
        "Authorization": f"Bearer {token}",
        "X-Shii-Device-Id": device_id,
    }
    async with websockets.connect(uri, additional_headers=headers, proxy=None) as websocket:
        hello = json.loads(await websocket.recv())
        print("fake-phone:", hello)
        async for raw in websocket:
            message = json.loads(raw)
            if message.get("type") != "request":
                print("fake-phone: event", message)
                continue
            method = message.get("method")
            if method == "phone_ping":
                payload = {"type": "response", "id": message.get("id"), "ok": True, "result": {"pong": True}}
            elif method == "phone_get_state":
                payload = {
                    "type": "response",
                    "id": message.get("id"),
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
                payload = {
                    "type": "response",
                    "id": message.get("id"),
                    "ok": False,
                    "error": f"fake phone does not implement {method}",
                }
            await websocket.send(json.dumps(payload))


def main() -> None:
    parser = argparse.ArgumentParser()
    parser.add_argument("--device-id", default="fake-phone-1")
    args = parser.parse_args()
    asyncio.run(run(args.device_id))


if __name__ == "__main__":
    main()
