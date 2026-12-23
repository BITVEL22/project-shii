"""Local faster-whisper STT service for Project Shii."""

from __future__ import annotations

import asyncio
import os
import tempfile
import threading
from pathlib import Path
from typing import Any, Optional

_MODEL = None
_MODEL_LOCK = threading.Lock()
_TRANSCRIBE_LOCK = threading.Lock()


def _settings() -> dict[str, Any]:
    return {
        "model": os.environ.get("SHII_STT_MODEL", "small").strip(),
        "device": os.environ.get("SHII_STT_DEVICE", "cpu").strip(),
        "compute_type": os.environ.get("SHII_STT_COMPUTE_TYPE", "int8").strip(),
        "cpu_threads": int(os.environ.get("SHII_STT_CPU_THREADS", "4")),
        "download_root": os.environ.get(
            "SHII_STT_DOWNLOAD_ROOT", "/root/.cache/huggingface/whisper"
        ).strip(),
        "max_seconds": float(os.environ.get("SHII_STT_MAX_SECONDS", "60")),
    }


def _load_model():
    global _MODEL
    if _MODEL is not None:
        return _MODEL
    with _MODEL_LOCK:
        if _MODEL is not None:
            return _MODEL
        from faster_whisper import WhisperModel

        cfg = _settings()
        Path(cfg["download_root"]).mkdir(parents=True, exist_ok=True)
        _MODEL = WhisperModel(
            cfg["model"],
            device=cfg["device"],
            compute_type=cfg["compute_type"],
            cpu_threads=cfg["cpu_threads"],
            download_root=cfg["download_root"],
        )
        return _MODEL


def transcribe_file(path: str, language: Optional[str] = None) -> dict[str, Any]:
    cfg = _settings()
    model = _load_model()
    with _TRANSCRIBE_LOCK:
        segments, info = model.transcribe(
            path,
            language=language if language in {"id", "en"} else None,
            vad_filter=True,
            beam_size=1,
            condition_on_previous_text=False,
        )
        parts = [segment.text.strip() for segment in segments if segment.text.strip()]
        text = " ".join(parts).strip()
    duration = float(getattr(info, "duration", 0.0) or 0.0)
    if duration > cfg["max_seconds"]:
        raise ValueError(f"Audio too long ({duration:.1f}s > {cfg['max_seconds']:.0f}s)")
    return {
        "text": text,
        "language": getattr(info, "language", None),
        "language_probability": round(float(getattr(info, "language_probability", 0.0) or 0.0), 3),
        "duration": round(duration, 2),
    }


async def transcribe_bytes(data: bytes, language: Optional[str] = None, suffix: str = ".wav") -> dict[str, Any]:
    """Run faster-whisper in a worker thread so the gateway event loop stays responsive."""
    if not data:
        raise ValueError("Empty audio upload")

    def _run() -> dict[str, Any]:
        tmp = tempfile.NamedTemporaryFile(prefix="shii_stt_", suffix=suffix, delete=False)
        try:
            tmp.write(data)
            tmp.close()
            return transcribe_file(tmp.name, language=language)
        finally:
            try:
                os.unlink(tmp.name)
            except OSError:
                pass

    return await asyncio.to_thread(_run)
