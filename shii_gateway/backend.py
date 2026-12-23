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
