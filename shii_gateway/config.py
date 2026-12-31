"""Environment-backed settings for the Shii Gateway."""

from __future__ import annotations

import os
from dataclasses import dataclass
from pathlib import Path

from dotenv import load_dotenv

ROOT = Path(__file__).resolve().parent.parent
load_dotenv(ROOT / ".env")


@dataclass(frozen=True)
class Settings:
    hermes_api_base: str
    hermes_api_key: str
    hermes_model: str
    public_host: str
    public_port: int
    internal_host: str
    internal_port: int
    device_token: str
    internal_token: str
    phone_rpc_timeout_seconds: float
    admin_host: str = "127.0.0.1"
    admin_port: int = 9132
    admin_token: str = ""
    tts_enabled: bool = True
    tts_voice: str = "id_ID-news_tts-medium"
    tts_voices_dir: str = "/root/.local/share/shii/piper"
    public_url: str = "https://shii.example.com"
    vision_enabled: bool = True
    vision_api_base: str = "http://127.0.0.1:20128/v1"
    vision_api_key: str = ""
    vision_model: str = "gemini/gemini-3-flash-preview"

    @property
    def chat_url(self) -> str:
        return self.hermes_api_base.rstrip("/") + "/chat/completions"


def _required(name: str) -> str:
    value = os.environ.get(name, "").strip()
    if not value:
        raise RuntimeError(f"Missing required setting: {name}")
    return value


def _bool(name: str, default: bool = False) -> bool:
    raw = os.environ.get(name)
    if raw is None:
        return default
    return raw.strip().lower() in {"1", "true", "yes", "on"}


def load_settings() -> Settings:
    return Settings(
        hermes_api_base=_required("HERMES_API_BASE"),
        hermes_api_key=_required("HERMES_API_KEY"),
        hermes_model=os.environ.get("HERMES_MODEL", "random-shi").strip(),
        public_host=os.environ.get("SHII_PUBLIC_HOST", "127.0.0.1").strip(),
        public_port=int(os.environ.get("SHII_PUBLIC_PORT", "9130")),
        internal_host=os.environ.get("SHII_INTERNAL_HOST", "127.0.0.1").strip(),
        internal_port=int(os.environ.get("SHII_INTERNAL_PORT", "9131")),
        device_token=_required("SHII_DEVICE_TOKEN"),
        internal_token=_required("SHII_INTERNAL_TOKEN"),
        phone_rpc_timeout_seconds=float(os.environ.get("SHII_PHONE_RPC_TIMEOUT_SECONDS", "45")),
        admin_host=os.environ.get("SHII_ADMIN_HOST", "127.0.0.1").strip(),
        admin_port=int(os.environ.get("SHII_ADMIN_PORT", "9132")),
        admin_token=os.environ.get("SHII_ADMIN_TOKEN", "").strip(),
        tts_enabled=_bool("SHII_TTS_ENABLED", True),
        tts_voice=os.environ.get("SHII_TTS_VOICE", "id_ID-news_tts-medium").strip(),
        tts_voices_dir=os.environ.get("SHII_TTS_VOICES_DIR", "/root/.local/share/shii/piper").strip(),
        public_url=os.environ.get("SHII_PUBLIC_URL", "https://shii.example.com").strip(),
        vision_enabled=_bool("SHII_VISION_ENABLED", True),
        vision_api_base=os.environ.get("SHII_VISION_API_BASE", "http://127.0.0.1:20128/v1").strip(),
        vision_api_key=os.environ.get("SHII_VISION_API_KEY", "").strip(),
        vision_model=os.environ.get("SHII_VISION_MODEL", "gemini/gemini-3-flash-preview").strip(),
    )
