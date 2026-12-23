"""FastAPI apps for Project Shii Gateway.

Public listener :9130 is the only one Cloudflare Tunnel should reach.
Internal listener :9131 is loopback-only and used by the Hermes phone_bridge plugin.
Both apps share one PhoneHub instance in this process.
"""

from __future__ import annotations

import logging
import os
import uuid
from typing import Any, Optional

import httpx
from fastapi import (
    FastAPI,
    File,
    Form,
    Header,
    HTTPException,
    Query,
    Response,
    UploadFile,
    WebSocket,
    WebSocketDisconnect,
)
from fastapi.responses import JSONResponse, StreamingResponse
from pydantic import BaseModel, Field

from . import __version__
from .auth import is_valid_device_token, is_valid_internal_token
from .backend import BackendManager
from .config import load_settings
from .phone_hub import (
    PhoneHub,
    PhoneOfflineError,
    PhoneRPCError,
    PhoneTimeoutError,
)
from .stt import transcribe_bytes

logger = logging.getLogger("shii.gateway")
settings = load_settings()
hub = PhoneHub()
backend = BackendManager()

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


def _require_device(authorization: Optional[str]) -> None:
    if not is_valid_device_token(authorization, settings.device_token):
        raise HTTPException(status_code=401, detail="invalid device token")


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


@public_app.websocket("/ws/phone")
async def phone_socket(websocket: WebSocket) -> None:
    auth = websocket.headers.get("authorization")
    if not is_valid_device_token(auth, settings.device_token):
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
