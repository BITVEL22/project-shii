"""Local neural TTS using Piper voices."""

from __future__ import annotations

import io
import json
import os
import re
import threading
import wave
from pathlib import Path
from typing import Any, Optional

from .config import ROOT
from .envfile import set_env_var

VOICE_ID_RE = re.compile(r"^[A-Za-z0-9._-]+$")


class TtsManager:
    def __init__(self) -> None:
        self.voices_dir = Path(
            os.environ.get("SHII_TTS_VOICES_DIR", "/root/.local/share/shii/piper")
        )
        self.voice = os.environ.get("SHII_TTS_VOICE", "id_ID-news_tts-medium").strip()
        self.enabled = os.environ.get("SHII_TTS_ENABLED", "true").strip().lower() in {
            "1", "true", "yes", "on"
        }
        self._loaded_id: Optional[str] = None
        self._loaded_voice = None
        self._lock = threading.Lock()

    def list_voices(self) -> list[dict[str, Any]]:
        if not self.voices_dir.is_dir():
            return []
        found: list[dict[str, Any]] = []
        for onnx in sorted(self.voices_dir.glob("*.onnx")):
            meta_path = onnx.with_suffix(".onnx.json")
            if not meta_path.exists():
                continue
            meta: dict[str, Any] = {}
            try:
                meta = json.loads(meta_path.read_text(encoding="utf-8"))
            except Exception:
                pass
            language = meta.get("language") or {}
            found.append(
                {
                    "id": onnx.stem,
                    "language_code": language.get("code") or "",
                    "language_name": language.get("name_english") or language.get("code") or "",
                    "dataset": meta.get("dataset") or "",
                    "quality": onnx.stem.rsplit("-", 1)[-1] if "-" in onnx.stem else "",
                    "size_bytes": onnx.stat().st_size,
                }
            )
        return found

    def _voice_path(self, voice_id: Optional[str] = None) -> Path:
        voice_id = (voice_id or self.voice or "").strip()
        if not VOICE_ID_RE.match(voice_id):
            raise ValueError("invalid voice id")
        path = self.voices_dir / f"{voice_id}.onnx"
        if not path.exists():
            voices = self.list_voices()
            if not voices:
                raise ValueError("no TTS voices installed")
            path = self.voices_dir / f"{voices[0]['id']}.onnx"
        return path

    def _load(self, voice_id: Optional[str] = None):
        path = self._voice_path(voice_id)
        selected = path.stem
        if self._loaded_voice is not None and self._loaded_id == selected:
            return self._loaded_voice
        from piper import PiperVoice

        voice = PiperVoice.load(str(path))
        self._loaded_voice = voice
        self._loaded_id = selected
        return voice

    def synthesize(self, text: str, voice_id: Optional[str] = None) -> bytes:
        if not self.enabled:
            raise ValueError("TTS is disabled")
        clean = " ".join(text.split()).strip()
        if not clean:
            raise ValueError("text is empty")
        if len(clean) > 4000:
            clean = clean[:4000]
        with self._lock:
            voice = self._load(voice_id)
            buffer = io.BytesIO()
            with wave.open(buffer, "wb") as wav:
                wav.setnchannels(1)
                wav.setsampwidth(2)
                wav.setframerate(voice.config.sample_rate)
                voice.synthesize_wav(clean, wav)
            return buffer.getvalue()

    def set_voice(self, voice_id: str) -> str:
        voice_id = voice_id.strip()
        if not VOICE_ID_RE.match(voice_id):
            raise ValueError("invalid voice id")
        if not (self.voices_dir / f"{voice_id}.onnx").exists():
            raise ValueError(f"voice not installed: {voice_id}")
        self.voice = voice_id
        self._loaded_id = None
        self._loaded_voice = None
        os.environ["SHII_TTS_VOICE"] = voice_id
        set_env_var(ROOT / ".env", "SHII_TTS_VOICE", voice_id)
        return voice_id

    def snapshot(self) -> dict[str, Any]:
        return {
            "enabled": self.enabled,
            "voice": self.voice,
            "voices_dir": str(self.voices_dir),
            "voices": self.list_voices(),
        }
