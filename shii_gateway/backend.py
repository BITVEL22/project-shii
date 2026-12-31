"""Runtime Hermes backend/agent selection for Shii Gateway."""

from __future__ import annotations

import os
from dataclasses import dataclass
from pathlib import Path
from typing import Any, Optional

import httpx
import yaml

HERMES_ROOT = Path("/root/.hermes")
PROFILES_DIR = HERMES_ROOT / "profiles"
PROJECT_ENV = Path("/root/projects/project-shii/.env")
API_ORIGIN = "http://127.0.0.1:8642"


def _read_env(path: Path) -> dict[str, str]:
    values: dict[str, str] = {}
    try:
        for line in path.read_text(encoding="utf-8").splitlines():
            line = line.strip()
            if not line or line.startswith("#") or "=" not in line:
                continue
            key, value = line.split("=", 1)
            values[key.strip()] = value.strip()
    except OSError:
        pass
    return values


def _write_env_var(path: Path, key: str, value: str) -> None:
    lines = path.read_text(encoding="utf-8").splitlines() if path.exists() else []
    updated = []
    found = False
    for line in lines:
        if line.startswith(key + "="):
            updated.append(f"{key}={value}")
            found = True
        else:
            updated.append(line)
    if not found:
        updated.append(f"{key}={value}")
    path.write_text("\n".join(updated) + "\n", encoding="utf-8")
    os.chmod(path, 0o600)


def _profile_paths(profile: str) -> tuple[Path, Path]:
    if profile == "default":
        return HERMES_ROOT / "config.yaml", HERMES_ROOT / ".env"
    home = PROFILES_DIR / profile
    return home / "config.yaml", home / ".env"


def profile_info(profile: str) -> dict[str, Any]:
    if profile != "default" and not (PROFILES_DIR / profile).is_dir():
        raise ValueError(f"Unknown profile: {profile}")
    config_path, env_path = _profile_paths(profile)
    model = None
    provider = None
    provider_name = None
    try:
        config = yaml.safe_load(config_path.read_text(encoding="utf-8")) or {}
        model_cfg = config.get("model") or {}
        model = str(model_cfg.get("default") or "").strip() or None
        provider = str(model_cfg.get("provider") or "").strip() or None
        if provider:
            providers = config.get("providers") or {}
            if isinstance(providers, dict) and isinstance(providers.get(provider), dict):
                provider_name = providers[provider].get("name") or provider
            else:
                for item in config.get("custom_providers") or []:
                    if isinstance(item, dict) and item.get("name") == provider:
                        provider_name = provider
                        break
    except (OSError, yaml.YAMLError):
        pass
    env = _read_env(env_path)
    key = env.get("API_SERVER_KEY", "").strip()
    return {
        "profile": profile,
        "model": model,
        "provider": provider,
        "provider_name": provider_name or provider,
        "has_key": len(key) >= 16,
        "config_path": str(config_path),
        # key is deliberately not returned by the public snapshot
    }


@dataclass
class BackendState:
    profile: str
    model_alias: str
    api_base: str
    api_key: str
    model: Optional[str]
    provider: Optional[str]

    @property
    def chat_url(self) -> str:
        return self.api_base.rstrip("/") + "/chat/completions"

    def public(self) -> dict[str, Any]:
        return {
            "profile": self.profile,
            "model_alias": self.model_alias,
            "model": self.model,
            "provider": self.provider,
            "api_base": self.api_base,
        }


class BackendManager:
    def __init__(self) -> None:
        self.profile = os.environ.get("HERMES_PROFILE", "shii").strip() or "shii"
        self.api_base = os.environ.get(
            "HERMES_API_BASE", f"{API_ORIGIN}/p/{self.profile}/v1"
        ).strip().rstrip("/")
        self.model_alias = os.environ.get("HERMES_MODEL", self.profile).strip() or self.profile
        self.api_key = os.environ.get("HERMES_API_KEY", "").strip()

    @property
    def chat_url(self) -> str:
        return self.api_base.rstrip("/") + "/chat/completions"

    def current(self) -> BackendState:
        info = profile_info(self.profile)
        return BackendState(
            profile=self.profile,
            model_alias=self.model_alias,
            api_base=self.api_base,
            api_key=self.api_key,
            model=info.get("model"),
            provider=info.get("provider_name") or info.get("provider"),
        )

    def profiles(self) -> list[dict[str, Any]]:
        names = {"default"}
        if PROFILES_DIR.is_dir():
            names.update(p.name for p in PROFILES_DIR.iterdir() if p.is_dir())
        items = []
        for name in sorted(names):
            try:
                info = profile_info(name)
            except Exception:
                continue
            info.pop("config_path", None)
            items.append(info)
        return items

    def snapshot(self) -> dict[str, Any]:
        state = self.current()
        return {
            **state.public(),
            "profiles": self.profiles(),
        }

    async def switch(self, profile: str) -> dict[str, Any]:
        profile = profile.strip()
        if not profile:
            raise ValueError("profile is required")
        info = profile_info(profile)
        _, env_path = _profile_paths(profile)
        env = _read_env(env_path)
        key = env.get("API_SERVER_KEY", "").strip()
        if len(key) < 16:
            raise ValueError(f"Profile '{profile}' has no usable API_SERVER_KEY")
        base = f"{API_ORIGIN}/p/{profile}/v1"
        async with httpx.AsyncClient(timeout=15.0) as client:
            response = await client.get(
                base + "/models",
                headers={"Authorization": f"Bearer {key}"},
            )
        if response.status_code != 200:
            raise ValueError(f"Profile '{profile}' is not served by Hermes API ({response.status_code})")
        try:
            data = response.json().get("data") or []
            alias = str(data[0].get("id") or profile)
        except Exception as exc:
            raise ValueError(f"Unexpected /models response for '{profile}'") from exc

        self.profile = profile
        self.api_base = base
        self.model_alias = alias
        self.api_key = key
        _write_env_var(PROJECT_ENV, "HERMES_PROFILE", profile)
        _write_env_var(PROJECT_ENV, "HERMES_API_BASE", base)
        _write_env_var(PROJECT_ENV, "HERMES_MODEL", alias)
        _write_env_var(PROJECT_ENV, "HERMES_API_KEY", key)
        return self.snapshot()


# ---------------------------------------------------------------------------
# Advanced Hermes agent settings: persona, plugins, token usage
# ---------------------------------------------------------------------------

import json
import re
import shutil
import sqlite3
import subprocess
from datetime import datetime, timedelta
from zoneinfo import ZoneInfo

HERMES_CLI = shutil.which("hermes") or "/root/.local/bin/hermes"
LOCAL_TZ = ZoneInfo("Asia/Makassar")


def _profile_home(profile: str) -> Path:
    return HERMES_ROOT if profile == "default" else PROFILES_DIR / profile


def _run_hermes_cli(profile: str, args: list[str], timeout: int = 45) -> subprocess.CompletedProcess:
    env = os.environ.copy()
    env["HERMES_HOME"] = str(_profile_home(profile))
    env.pop("HERMES_PROFILE", None)
    return subprocess.run(
        [HERMES_CLI, *args],
        env=env,
        capture_output=True,
        text=True,
        timeout=timeout,
    )


def _load_config(profile: str) -> dict[str, Any]:
    config_path, _ = _profile_paths(profile)
    try:
        data = yaml.safe_load(config_path.read_text(encoding="utf-8")) or {}
        return data if isinstance(data, dict) else {}
    except (OSError, yaml.YAMLError):
        return {}


def persona_info(profile: str) -> dict[str, Any]:
    config = _load_config(profile)
    display = config.get("display") or {}
    agent = config.get("agent") or {}
    personalities = agent.get("personalities") or {}
    if not isinstance(personalities, dict):
        personalities = {}
    active = str(display.get("personality") or "").strip() or "none"
    raw = personalities.get(active, "")
    if isinstance(raw, dict):
        prompt = str(raw.get("system_prompt") or "").strip()
    else:
        prompt = str(raw or "").strip()
    return {
        "profile": profile,
        "name": active,
        "prompt": prompt,
        "personalities": sorted(str(k) for k in personalities.keys()) or ["shii"],
    }


def set_persona(profile: str, name: str, prompt: str) -> dict[str, Any]:
    clean_name = name.strip().lower()
    if not re.fullmatch(r"[a-z0-9][a-z0-9_-]{0,31}", clean_name):
        raise ValueError("Nama persona hanya boleh huruf kecil, angka, - dan _ (maks 32)")
    clean_prompt = prompt.strip()
    if not clean_prompt:
        raise ValueError("Prompt persona tidak boleh kosong")
    if len(clean_prompt) > 6000:
        raise ValueError("Prompt persona terlalu panjang (maks 6000 karakter)")
    first = _run_hermes_cli(profile, ["config", "set", f"agent.personalities.{clean_name}", clean_prompt])
    if first.returncode != 0:
        raise RuntimeError((first.stderr or first.stdout or "gagal menyimpan persona").strip()[-300:])
    second = _run_hermes_cli(profile, ["config", "set", "display.personality", clean_name])
    if second.returncode != 0:
        raise RuntimeError((second.stderr or second.stdout or "gagal mengaktifkan persona").strip()[-300:])
    return persona_info(profile)


def plugins_info(profile: str) -> list[dict[str, Any]]:
    result = _run_hermes_cli(profile, ["plugins", "list", "--json"], timeout=60)
    if result.returncode != 0:
        raise RuntimeError((result.stderr or result.stdout or "gagal membaca plugin").strip()[-300:])
    try:
        raw = json.loads(result.stdout or "[]")
    except json.JSONDecodeError as exc:
        raise RuntimeError("output plugin list tidak valid") from exc
    items: list[dict[str, Any]] = []
    for item in raw if isinstance(raw, list) else []:
        if not isinstance(item, dict):
            continue
        name = str(item.get("name") or "").strip()
        if not name:
            continue
        items.append(
            {
                "name": name,
                "enabled": str(item.get("status") or "").lower() == "enabled",
                "status": str(item.get("status") or ""),
                "version": item.get("version"),
                "description": item.get("description") or "",
                "source": item.get("source") or "",
            }
        )
    return items


def set_plugin(profile: str, name: str, enabled: bool) -> list[dict[str, Any]]:
    clean_name = name.strip()
    if not clean_name or clean_name.startswith("-"):
        raise ValueError("Nama plugin tidak valid")
    current = plugins_info(profile)
    known = {p["name"] for p in current}
    if clean_name not in known:
        raise ValueError(f"Plugin tidak ditemukan: {clean_name}")
    sub = "enable" if enabled else "disable"
    args = ["plugins", sub]
    if enabled:
        args.append("--no-allow-tool-override")
    args.append(clean_name)
    result = _run_hermes_cli(profile, args, timeout=60)
    if result.returncode != 0:
        raise RuntimeError((result.stderr or result.stdout or "gagal mengubah plugin").strip()[-300:])
    return plugins_info(profile)


def usage_info(profile: str, days: int = 14) -> dict[str, Any]:
    db_path = _profile_home(profile) / "state.db"
    empty = {
        "days": [],
        "totals": {"input_tokens": 0, "output_tokens": 0, "cache_read_tokens": 0,
                   "reasoning_tokens": 0, "total_tokens": 0, "api_calls": 0, "sessions": 0, "cost_usd": 0.0},
        "models": [],
        "updated_at": datetime.now(LOCAL_TZ).isoformat(timespec="seconds"),
    }
    if not db_path.exists():
        return empty
    today = datetime.now(LOCAL_TZ).date()
    start = today - timedelta(days=days - 1)
    buckets: dict[str, dict[str, float]] = {
        (start + timedelta(days=i)).isoformat(): {
            "input_tokens": 0, "output_tokens": 0, "cache_read_tokens": 0,
            "reasoning_tokens": 0, "api_calls": 0, "cost_usd": 0.0,
        }
        for i in range(days)
    }
    models: dict[str, dict[str, float]] = {}
    sessions: set[str] = set()
    totals = {"input_tokens": 0, "output_tokens": 0, "cache_read_tokens": 0,
              "reasoning_tokens": 0, "api_calls": 0, "cost_usd": 0.0}
    try:
        con = sqlite3.connect(f"file:{db_path}?mode=ro", uri=True, timeout=5)
        rows = con.execute(
            "SELECT session_id, model, api_call_count, input_tokens, output_tokens, "
            "cache_read_tokens, reasoning_tokens, estimated_cost_usd, actual_cost_usd, last_seen "
            "FROM session_model_usage"
        ).fetchall()
        con.close()
    except sqlite3.Error:
        return empty
    for session_id, model, calls, inp, out, cache, reasoning, est_cost, act_cost, last_seen in rows:
        if last_seen is None:
            continue
        try:
            ts = datetime.fromtimestamp(float(last_seen), LOCAL_TZ)
        except (ValueError, OSError, OverflowError):
            continue
        if ts.date() < start:
            continue
        day_key = ts.date().isoformat()
        cost = float(act_cost or 0.0) or float(est_cost or 0.0) or 0.0
        calls = int(calls or 0)
        inp = int(inp or 0)
        out = int(out or 0)
        cache = int(cache or 0)
        reasoning = int(reasoning or 0)
        bucket = buckets.get(day_key)
        if bucket is not None:
            bucket["input_tokens"] += inp
            bucket["output_tokens"] += out
            bucket["cache_read_tokens"] += cache
            bucket["reasoning_tokens"] += reasoning
            bucket["api_calls"] += calls
            bucket["cost_usd"] += cost
        mkey = str(model or "unknown")
        entry = models.setdefault(mkey, {"model": mkey, "input_tokens": 0, "output_tokens": 0,
                                         "reasoning_tokens": 0, "api_calls": 0, "cost_usd": 0.0})
        entry["input_tokens"] += inp
        entry["output_tokens"] += out
        entry["reasoning_tokens"] += reasoning
        entry["api_calls"] += calls
        entry["cost_usd"] += cost
        totals["input_tokens"] += inp
        totals["output_tokens"] += out
        totals["cache_read_tokens"] += cache
        totals["reasoning_tokens"] += reasoning
        totals["api_calls"] += calls
        totals["cost_usd"] += cost
        if session_id:
            sessions.add(str(session_id))
    day_list = []
    for date_key in sorted(buckets.keys()):
        b = buckets[date_key]
        day_list.append(
            {
                "date": date_key,
                "input_tokens": int(b["input_tokens"]),
                "output_tokens": int(b["output_tokens"]),
                "cache_read_tokens": int(b["cache_read_tokens"]),
                "reasoning_tokens": int(b["reasoning_tokens"]),
                "total_tokens": int(b["input_tokens"] + b["output_tokens"]),
                "api_calls": int(b["api_calls"]),
                "cost_usd": round(b["cost_usd"], 4),
            }
        )
    totals["sessions"] = len(sessions)
    totals["total_tokens"] = totals["input_tokens"] + totals["output_tokens"]
    totals["cost_usd"] = round(totals["cost_usd"], 4)
    model_list = sorted(models.values(), key=lambda m: m["input_tokens"] + m["output_tokens"], reverse=True)
    return {
        "days": day_list,
        "totals": totals,
        "models": [
            {**m, "total_tokens": m["input_tokens"] + m["output_tokens"], "cost_usd": round(m["cost_usd"], 4)}
            for m in model_list
        ],
        "updated_at": datetime.now(LOCAL_TZ).isoformat(timespec="seconds"),
        "timezone": "Asia/Makassar",
    }
