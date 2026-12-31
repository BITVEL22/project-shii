"""FastAPI apps for Project Shii Gateway.

Public listener :9130 is the only one Cloudflare Tunnel should reach.
Internal listener :9131 is loopback-only and used by the Hermes phone_bridge plugin.
Both apps share one PhoneHub instance in this process.
"""

from __future__ import annotations

import base64
import asyncio
import logging
import os
import secrets
import subprocess
import uuid
from pathlib import Path
from typing import Any, Optional

import httpx
from fastapi import (
    FastAPI,
    File,
    Form,
    Header,
    HTTPException,
    Query,
    Request,
    Response,
    UploadFile,
    WebSocket,
    WebSocketDisconnect,
)
from fastapi.responses import HTMLResponse, JSONResponse, StreamingResponse
from pydantic import BaseModel, Field

from . import __version__
from .auth import is_valid_device_token, is_valid_internal_token
from .backend import BackendManager, persona_info, plugins_info, set_persona, set_plugin, usage_info
from .config import ROOT, load_settings
from .envfile import set_env_var
from .phone_hub import (
    PhoneHub,
    PhoneOfflineError,
    PhoneRPCError,
    PhoneTimeoutError,
)
from .stt import transcribe_bytes
from .tts import TtsManager
from .vision import ask_vision

logger = logging.getLogger("shii.gateway")
settings = load_settings()
hub = PhoneHub()
backend = BackendManager()
tts = TtsManager()
device_token = settings.device_token
public_url = settings.public_url
vision_model = settings.vision_model

public_app = FastAPI(
    title="Project Shii Gateway (public)",
    version=__version__,
    docs_url=None,
    redoc_url=None,
    openapi_url=None,
)
internal_app = FastAPI(
    title="Project Shii Gateway (internal)",
    version=__version__,
    docs_url=None,
    redoc_url=None,
    openapi_url=None,
)
admin_app = FastAPI(
    title="Project Shii Admin",
    version=__version__,
    docs_url=None,
    redoc_url=None,
    openapi_url=None,
)


class ChatRequest(BaseModel):
    text: str = Field(min_length=1, max_length=16000)
    session_id: Optional[str] = Field(default=None, max_length=200)
    device_id: Optional[str] = Field(default=None, max_length=200)
    language: str = Field(default="auto", max_length=16)
    stream: bool = True


class PhoneRPCRequest(BaseModel):
    method: str = Field(min_length=1, max_length=200)
    params: dict[str, Any] = Field(default_factory=dict)
    device_id: Optional[str] = Field(default=None, max_length=200)
    timeout_ms: int = Field(default=45000, ge=100, le=600000)


class AgentSwitchRequest(BaseModel):
    profile: str = Field(min_length=1, max_length=64)


class PersonaRequest(BaseModel):
    name: str = Field(min_length=1, max_length=32)
    prompt: str = Field(min_length=1, max_length=6000)


class PluginToggleRequest(BaseModel):
    name: str = Field(min_length=1, max_length=128)
    enabled: bool = True


class VisionModelRequest(BaseModel):
    model: str = Field(min_length=1, max_length=128)


class TtsRequest(BaseModel):
    text: str = Field(min_length=1, max_length=4000)
    language: str = Field(default="auto", max_length=16)


class TtsVoiceRequest(BaseModel):
    voice: str = Field(min_length=1, max_length=128)


class TtsTestRequest(BaseModel):
    text: str = Field(min_length=1, max_length=4000)
    voice: Optional[str] = Field(default=None, max_length=128)


class PublicUrlRequest(BaseModel):
    url: str = Field(min_length=1, max_length=500)


class VisionRequest(BaseModel):
    image_base64: str = Field(min_length=16, max_length=12_000_000)
    prompt: str = Field(default="Jelaskan apa yang terlihat di layar ini.", max_length=4000)
    mime_type: str = Field(default="image/jpeg", max_length=64)


def _local_addresses() -> list[str]:
    try:
        raw = subprocess.check_output(["hostname", "-I"], text=True, timeout=2).strip()
        items = [item for item in raw.split() if item and not item.startswith("127.")]
        return items
    except Exception:
        return []


def _require_device(authorization: Optional[str] = Header(default=None)) -> None:
    if not is_valid_device_token(authorization, device_token):
        raise HTTPException(status_code=401, detail="invalid device token")


def _require_admin(request: Request) -> None:
    if not settings.admin_token:
        raise HTTPException(status_code=503, detail="SHII_ADMIN_TOKEN is not configured")
    raw = request.headers.get("authorization", "")
    if not raw.lower().startswith("basic "):
        raise HTTPException(status_code=401, detail="admin login required", headers={"WWW-Authenticate": 'Basic realm="Shii Admin"'})
    try:
        decoded = base64.b64decode(raw.split(None, 1)[1]).decode("utf-8")
        _, supplied = decoded.split(":", 1)
    except Exception:
        supplied = ""
    if not secrets.compare_digest(supplied, settings.admin_token):
        raise HTTPException(status_code=401, detail="invalid admin token", headers={"WWW-Authenticate": 'Basic realm="Shii Admin"'})


def _require_internal(token: Optional[str]) -> None:
    if not is_valid_internal_token(token, settings.internal_token):
        raise HTTPException(status_code=401, detail="invalid internal token")


def _hermes_headers(session_id: str, device_id: str, stream: bool) -> dict[str, str]:
    headers = {
        "Authorization": f"Bearer {backend.api_key}",
        "Content-Type": "application/json",
        "X-Hermes-Session-Id": session_id,
        "X-Hermes-Session-Key": f"shii-phone-{device_id}"[:256],
    }
    if stream:
        headers["Accept"] = "text/event-stream"
    return headers


@public_app.get("/health")
async def public_health(authorization: Optional[str] = Header(default=None)) -> dict[str, Any]:
    _require_device(authorization)
    phones = hub.connected_devices()
    current = backend.current()
    return {
        "status": "ok",
        "service": "shii-gateway",
        "version": __version__,
        "hermes_profile": current.profile,
        "hermes_model": current.model_alias,
        "hermes_model_id": current.model,
        "hermes_provider": current.provider,
        "stt_model": os.environ.get("SHII_STT_MODEL", "small"),
        "vision_model": vision_model if settings.vision_enabled else None,
        "phone_connected": len(phones),
        "phones": phones,
    }


@public_app.get("/api/config")
async def get_config(authorization: Optional[str] = Header(default=None)) -> dict[str, Any]:
    _require_device(authorization)
    return backend.snapshot()


@public_app.post("/api/config/agent")
async def set_agent(
    req: AgentSwitchRequest,
    authorization: Optional[str] = Header(default=None),
) -> dict[str, Any]:
    _require_device(authorization)
    try:
        snapshot = await backend.switch(req.profile)
    except ValueError as exc:
        raise HTTPException(status_code=400, detail=str(exc)) from exc
    except Exception as exc:  # noqa: BLE001
        raise HTTPException(status_code=502, detail=f"agent switch failed: {exc}") from exc
    return {"ok": True, **snapshot}


@public_app.post("/api/chat")
async def chat(
    req: ChatRequest,
    authorization: Optional[str] = Header(default=None),
    x_shii_device_id: Optional[str] = Header(default=None),
) -> Response:
    _require_device(authorization)
    device_id = (req.device_id or x_shii_device_id or "android-phone-1").strip()[:120]
    session_id = (req.session_id or uuid.uuid4().hex).strip()[:200]
    if not session_id:
        session_id = uuid.uuid4().hex

    payload = {
        "model": backend.model_alias,
        "messages": [{"role": "user", "content": req.text}],
        "stream": req.stream,
    }
    headers = _hermes_headers(session_id, device_id, req.stream)
    timeout = httpx.Timeout(connect=10.0, read=None if req.stream else 300.0, write=30.0, pool=10.0)

    if req.stream:
        client = httpx.AsyncClient(timeout=timeout)
        try:
            request = client.build_request("POST", backend.chat_url, json=payload, headers=headers)
            upstream = await client.send(request, stream=True)
        except httpx.HTTPError as exc:
            await client.aclose()
            raise HTTPException(status_code=502, detail=f"hermes api unreachable: {exc}") from exc

        if upstream.status_code >= 400:
            body = await upstream.aread()
            status = upstream.status_code
            media_type = upstream.headers.get("content-type", "application/json")
            await upstream.aclose()
            await client.aclose()
            return Response(content=body, status_code=status, media_type=media_type)

        async def generate():
            try:
                async for chunk in upstream.aiter_raw():
                    if chunk:
                        yield chunk
            finally:
                await upstream.aclose()
                await client.aclose()

        return StreamingResponse(
            generate(),
            media_type=upstream.headers.get("content-type", "text/event-stream"),
            headers={
                "Cache-Control": "no-cache",
                "X-Accel-Buffering": "no",
                "X-Shii-Session-Id": session_id,
            },
        )

    try:
        async with httpx.AsyncClient(timeout=timeout) as client:
            upstream = await client.post(backend.chat_url, json=payload, headers=headers)
    except httpx.HTTPError as exc:
        raise HTTPException(status_code=502, detail=f"hermes api unreachable: {exc}") from exc

    return Response(
        content=upstream.content,
        status_code=upstream.status_code,
        media_type=upstream.headers.get("content-type", "application/json"),
        headers={"X-Shii-Session-Id": session_id},
    )


@public_app.post("/stt")
async def speech_to_text(
    audio: UploadFile = File(...),
    language: str = Form(default="auto"),
    authorization: Optional[str] = Header(default=None),
) -> dict[str, Any]:
    _require_device(authorization)
    data = await audio.read()
    max_bytes = 25 * 1024 * 1024
    if not data:
        raise HTTPException(status_code=400, detail="empty audio upload")
    if len(data) > max_bytes:
        raise HTTPException(status_code=413, detail="audio upload exceeds 25 MB")
    filename = audio.filename or "audio.wav"
    suffix = "." + filename.rsplit(".", 1)[-1].lower() if "." in filename else ".wav"
    if suffix not in {".wav", ".webm", ".m4a", ".mp3", ".ogg", ".flac", ".opus"}:
        suffix = ".wav"
    lang = language.strip().lower()
    if lang not in {"id", "en"}:
        lang = None
    try:
        result = await transcribe_bytes(data, language=lang, suffix=suffix)
    except ValueError as exc:
        raise HTTPException(status_code=400, detail=str(exc)) from exc
    except Exception as exc:  # noqa: BLE001
        logger.exception("STT failed")
        raise HTTPException(status_code=503, detail=f"STT unavailable: {exc}") from exc
    return {"ok": True, **result}


@public_app.post("/tts")
async def text_to_speech(
    req: TtsRequest,
    authorization: Optional[str] = Header(default=None),
) -> Response:
    _require_device(authorization)
    try:
        audio = await asyncio.to_thread(tts.synthesize, req.text)
    except ValueError as exc:
        raise HTTPException(status_code=400, detail=str(exc)) from exc
    except Exception as exc:  # noqa: BLE001
        logger.exception("TTS failed")
        raise HTTPException(status_code=503, detail=f"TTS unavailable: {exc}") from exc
    return Response(
        content=audio,
        media_type="audio/wav",
        headers={"Cache-Control": "no-store"},
    )


@public_app.post("/vision")
async def vision(
    req: VisionRequest,
    authorization: Optional[str] = Header(default=None),
) -> dict[str, Any]:
    _require_device(authorization)
    if not settings.vision_enabled:
        raise HTTPException(status_code=503, detail="vision is disabled")
    if not settings.vision_api_key:
        raise HTTPException(status_code=503, detail="SHII_VISION_API_KEY is not configured")
    try:
        result = await ask_vision(
            image_base64=req.image_base64,
            prompt=req.prompt.strip() or "Jelaskan apa yang terlihat di layar ini.",
            mime_type=req.mime_type.strip() or "image/jpeg",
            api_base=settings.vision_api_base,
            api_key=settings.vision_api_key,
            model=vision_model,
        )
    except ValueError as exc:
        raise HTTPException(status_code=400, detail=str(exc)) from exc
    except Exception as exc:  # noqa: BLE001
        logger.exception("Vision failed")
        raise HTTPException(status_code=502, detail=f"vision failed: {exc}") from exc
    return {"ok": True, **result}


@public_app.websocket("/ws/phone")
async def phone_socket(websocket: WebSocket) -> None:
    auth = websocket.headers.get("authorization")
    if not is_valid_device_token(auth, device_token):
        await websocket.close(code=4401)
        return

    device_id = (
        websocket.headers.get("x-shii-device-id")
        or websocket.query_params.get("device_id")
        or "android-phone-1"
    ).strip()[:120]
    await websocket.accept()
    connection = await hub.register(device_id, websocket)
    logger.info("Phone connected: %s", device_id)
    await connection.send_json(
        {
            "type": "hello",
            "device_id": device_id,
            "server": "shii-gateway",
            "version": __version__,
            "protocol": 1,
        }
    )
    try:
        while True:
            raw = await websocket.receive_text()
            await connection.handle_text(raw)
    except WebSocketDisconnect:
        logger.info("Phone disconnected: %s", device_id)
    except Exception:
        logger.exception("Phone socket error: %s", device_id)
    finally:
        await hub.unregister(device_id, connection)


@internal_app.get("/health")
async def internal_health(x_shii_internal_token: Optional[str] = Header(default=None)) -> dict[str, Any]:
    _require_internal(x_shii_internal_token)
    return {
        "status": "ok",
        "service": "shii-gateway-internal",
        "version": __version__,
        "phones": hub.connected_devices(),
    }


@internal_app.post("/rpc/phone")
async def phone_rpc(
    req: PhoneRPCRequest,
    x_shii_internal_token: Optional[str] = Header(default=None),
) -> JSONResponse:
    _require_internal(x_shii_internal_token)
    try:
        result = await hub.rpc(
            req.method,
            req.params,
            device_id=req.device_id,
            timeout=req.timeout_ms / 1000.0,
        )
    except PhoneOfflineError as exc:
        return JSONResponse(status_code=503, content={"ok": False, "error": str(exc), "code": "phone_offline"})
    except PhoneTimeoutError as exc:
        return JSONResponse(status_code=504, content={"ok": False, "error": str(exc), "code": "phone_timeout"})
    except PhoneRPCError as exc:
        return JSONResponse(status_code=502, content={"ok": False, "error": str(exc), "code": "phone_error"})
    return JSONResponse(content={"ok": True, "result": result})


# ---------------------------------------------------------------------------
# Admin web UI (bind to loopback or Tailscale; never route through Cloudflare)
# ---------------------------------------------------------------------------


@admin_app.get("/", response_class=HTMLResponse)
async def admin_index(request: Request) -> HTMLResponse:
    _require_admin(request)
    html = (Path(__file__).with_name("admin_ui.html")).read_text(encoding="utf-8")
    return HTMLResponse(content=html)


@admin_app.get("/api/status")
async def admin_status(request: Request) -> dict[str, Any]:
    _require_admin(request)
    current = backend.current()
    return {
        "ok": True,
        "version": __version__,
        "profile": current.profile,
        "model": current.model,
        "provider": current.provider,
        "provider_name": current.provider,
        "model_alias": current.model_alias,
        "stt_model": os.environ.get("SHII_STT_MODEL", "small"),
        "device_token": device_token,
        "public_url": public_url,
        "public_listen": f"{settings.public_host}:{settings.public_port}",
        "local_addresses": _local_addresses(),
        "phone_connected": len(hub.connected_devices()),
        "profiles": backend.profiles(),
        "tts": tts.snapshot(),
        "vision": {
            "enabled": settings.vision_enabled,
            "model": vision_model,
            "api_base": settings.vision_api_base,
        },
    }


@admin_app.post("/api/device-token/reset")
async def admin_reset_device_token(request: Request) -> dict[str, Any]:
    _require_admin(request)
    global device_token
    new_token = secrets.token_urlsafe(32)
    device_token = new_token
    set_env_var(ROOT / ".env", "SHII_DEVICE_TOKEN", new_token)
    logger.info("Device token rotated via admin UI")
    return {"ok": True, "device_token": new_token}


@admin_app.post("/api/agent")
async def admin_switch_agent(req: AgentSwitchRequest, request: Request) -> dict[str, Any]:
    _require_admin(request)
    try:
        snapshot = await backend.switch(req.profile)
    except ValueError as exc:
        raise HTTPException(status_code=400, detail=str(exc)) from exc
    except Exception as exc:  # noqa: BLE001
        raise HTTPException(status_code=502, detail=f"agent switch failed: {exc}") from exc
    return {"ok": True, **snapshot}


@admin_app.post("/api/public-url")
async def admin_set_public_url(req: PublicUrlRequest, request: Request) -> dict[str, Any]:
    _require_admin(request)
    url = req.url.strip().rstrip("/")
    if not (url.startswith("https://") or url.startswith("http://")) or len(url) > 500:
        raise HTTPException(status_code=400, detail="URL harus diawali http:// atau https://")
    global public_url
    public_url = url
    set_env_var(ROOT / ".env", "SHII_PUBLIC_URL", url)
    logger.info("Public URL updated via admin UI")
    return {"ok": True, "public_url": public_url}


@admin_app.post("/api/tts/voice")
async def admin_set_tts_voice(req: TtsVoiceRequest, request: Request) -> dict[str, Any]:
    _require_admin(request)
    try:
        voice = tts.set_voice(req.voice)
    except ValueError as exc:
        raise HTTPException(status_code=400, detail=str(exc)) from exc
    return {"ok": True, "voice": voice, "tts": tts.snapshot()}


@admin_app.post("/api/tts/test")
async def admin_test_tts(req: TtsTestRequest, request: Request) -> Response:
    _require_admin(request)
    try:
        audio = await asyncio.to_thread(tts.synthesize, req.text, req.voice)
    except ValueError as exc:
        raise HTTPException(status_code=400, detail=str(exc)) from exc
    except Exception as exc:  # noqa: BLE001
        logger.exception("Admin TTS test failed")
        raise HTTPException(status_code=503, detail=f"TTS unavailable: {exc}") from exc
    return Response(content=audio, media_type="audio/wav", headers={"Cache-Control": "no-store"})


@admin_app.get("/api/persona")
async def admin_persona(request: Request) -> dict[str, Any]:
    _require_admin(request)
    try:
        info = await asyncio.to_thread(persona_info, backend.profile)
    except Exception as exc:  # noqa: BLE001
        raise HTTPException(status_code=502, detail=f"persona read failed: {exc}") from exc
    return {"ok": True, **info}


@admin_app.post("/api/persona")
async def admin_set_persona(req: PersonaRequest, request: Request) -> dict[str, Any]:
    _require_admin(request)
    try:
        info = await asyncio.to_thread(set_persona, backend.profile, req.name, req.prompt)
    except ValueError as exc:
        raise HTTPException(status_code=400, detail=str(exc)) from exc
    except Exception as exc:  # noqa: BLE001
        logger.exception("Set persona failed")
        raise HTTPException(status_code=502, detail=f"persona save failed: {exc}") from exc
    logger.info("Persona updated via admin UI: %s", req.name)
    return {"ok": True, **info}


@admin_app.get("/api/plugins")
async def admin_plugins(request: Request) -> dict[str, Any]:
    _require_admin(request)
    try:
        items = await asyncio.to_thread(plugins_info, backend.profile)
    except Exception as exc:  # noqa: BLE001
        raise HTTPException(status_code=502, detail=f"plugin list failed: {exc}") from exc
    return {"ok": True, "profile": backend.profile, "plugins": items}


@admin_app.post("/api/plugins")
async def admin_toggle_plugin(req: PluginToggleRequest, request: Request) -> dict[str, Any]:
    _require_admin(request)
    try:
        items = await asyncio.to_thread(set_plugin, backend.profile, req.name, req.enabled)
    except ValueError as exc:
        raise HTTPException(status_code=400, detail=str(exc)) from exc
    except Exception as exc:  # noqa: BLE001
        logger.exception("Plugin toggle failed")
        raise HTTPException(status_code=502, detail=f"plugin toggle failed: {exc}") from exc
    logger.info("Plugin %s set enabled=%s via admin UI", req.name, req.enabled)
    return {"ok": True, "profile": backend.profile, "plugins": items}


@admin_app.get("/api/usage")
async def admin_usage(
    request: Request,
    days: int = Query(default=14, ge=1, le=90),
) -> dict[str, Any]:
    _require_admin(request)
    try:
        data = await asyncio.to_thread(usage_info, backend.profile, days)
    except Exception as exc:  # noqa: BLE001
        raise HTTPException(status_code=502, detail=f"usage read failed: {exc}") from exc
    return {"ok": True, "profile": backend.profile, **data}


@admin_app.post("/api/vision/model")
async def admin_set_vision_model(req: VisionModelRequest, request: Request) -> dict[str, Any]:
    _require_admin(request)
    model = req.model.strip()
    if not model or len(model) > 128:
        raise HTTPException(status_code=400, detail="model tidak valid")
    vision_model = model
    set_env_var(ROOT / ".env", "SHII_VISION_MODEL", model)
    logger.info("Vision model updated via admin UI: %s", model)
    return {"ok": True, "vision": {"enabled": settings.vision_enabled, "model": vision_model,
                                   "api_base": settings.vision_api_base}}
