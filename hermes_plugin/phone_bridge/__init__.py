"""Project Shii phone bridge plugin for Hermes.

The gateway talks to the local Shii Gateway over loopback RPC. The phone itself
keeps an outbound WebSocket, so no inbound port is needed on Android.
"""

from __future__ import annotations

import json
import os
import urllib.error
import urllib.request
from pathlib import Path

_PROJECT_ENV = Path("/root/projects/project-shii/.env")


def _read_project_env() -> dict[str, str]:
    values: dict[str, str] = {}
    try:
        for line in _PROJECT_ENV.read_text(encoding="utf-8").splitlines():
            line = line.strip()
            if not line or line.startswith("#") or "=" not in line:
                continue
            key, value = line.split("=", 1)
            values[key.strip()] = value.strip()
    except OSError:
        pass
    return values


def _setting(name: str, default: str = "") -> str:
    value = os.environ.get(name, "").strip()
    if value:
        return value
    return _read_project_env().get(name, default).strip()


def _rpc(method: str, params: dict | None = None, timeout_ms: int = 45000) -> dict:
    base = _setting("SHII_INTERNAL_URL", "http://127.0.0.1:9131").rstrip("/")
    token = _setting("SHII_INTERNAL_TOKEN")
    if not token:
        return {"ok": False, "error": "SHII_INTERNAL_TOKEN is not configured", "code": "not_configured"}
    payload = json.dumps(
        {"method": method, "params": params or {}, "timeout_ms": int(timeout_ms)}
    ).encode("utf-8")
    request = urllib.request.Request(
        base + "/rpc/phone",
        data=payload,
        headers={
            "Content-Type": "application/json",
            "X-Shii-Internal-Token": token,
        },
        method="POST",
    )
    try:
        with urllib.request.urlopen(request, timeout=max(5.0, timeout_ms / 1000.0 + 10.0)) as response:
            body = json.loads(response.read().decode("utf-8"))
            return body if isinstance(body, dict) else {"ok": False, "error": "invalid RPC response"}
    except urllib.error.HTTPError as exc:
        try:
            body = json.loads(exc.read().decode("utf-8"))
        except Exception:
            body = {"ok": False, "error": f"Shii Gateway HTTP {exc.code}"}
        return body if isinstance(body, dict) else {"ok": False, "error": f"Shii Gateway HTTP {exc.code}"}
    except Exception as exc:  # noqa: BLE001
        return {"ok": False, "error": f"Shii Gateway unreachable: {exc}", "code": "unreachable"}


def _handle_get_state(params: dict, **kwargs) -> str:
    del params, kwargs
    return json.dumps(_rpc("phone_get_state", {}, timeout_ms=15000), ensure_ascii=False)


def register(ctx) -> None:
    schema = {
        "name": "phone_get_state",
        "description": (
            "Get the current state of the user's Android phone through Project Shii: "
            "foreground package, screen on/off, locked state, and battery. "
            "Use when the user asks what is on or happening on their phone."
        ),
        "parameters": {
            "type": "object",
            "properties": {},
            "additionalProperties": False,
        },
    }
    ctx.register_tool(
        name="phone_get_state",
        toolset="phone_bridge",
        schema=schema,
        handler=_handle_get_state,
    )
