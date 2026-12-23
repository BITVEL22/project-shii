"""Phone WebSocket hub and loopback RPC bridge."""

from __future__ import annotations

import asyncio
import json
import logging
import time
import uuid
from dataclasses import dataclass, field
from typing import Any, Optional

logger = logging.getLogger("shii.phone")


class PhoneOfflineError(RuntimeError):
    """No phone is connected."""


class PhoneRPCError(RuntimeError):
    """The phone returned an error for an RPC."""


class PhoneTimeoutError(TimeoutError):
    """The phone did not answer in time."""


@dataclass
class PhoneConnection:
    device_id: str
    websocket: Any
    connected_at: float = field(default_factory=time.time)
    pending: dict[str, asyncio.Future] = field(default_factory=dict)
    _send_lock: asyncio.Lock = field(default_factory=asyncio.Lock)
    last_seen: float = field(default_factory=time.time)

    async def send_json(self, payload: dict[str, Any]) -> None:
        async with self._send_lock:
            await self.websocket.send_text(json.dumps(payload, ensure_ascii=False))

    async def request(self, method: str, params: dict[str, Any], timeout: float) -> Any:
        request_id = uuid.uuid4().hex
        loop = asyncio.get_running_loop()
        future: asyncio.Future = loop.create_future()
        self.pending[request_id] = future
        try:
            await self.send_json(
                {
                    "type": "request",
                    "id": request_id,
                    "method": method,
                    "params": params or {},
                }
            )
            try:
                return await asyncio.wait_for(future, timeout=timeout)
            except asyncio.TimeoutError as exc:
                raise PhoneTimeoutError(f"Phone RPC timed out: {method}") from exc
        finally:
            self.pending.pop(request_id, None)

    async def handle_text(self, raw: str) -> None:
        self.last_seen = time.time()
        try:
            message = json.loads(raw)
        except json.JSONDecodeError:
            logger.warning("Ignoring non-JSON phone message on %s", self.device_id)
            return
        if not isinstance(message, dict):
            logger.warning("Ignoring non-object phone message on %s", self.device_id)
            return

        msg_type = message.get("type")
        if msg_type == "response":
            request_id = message.get("id")
            future = self.pending.pop(request_id, None)
            if future is None or future.done():
                logger.debug("Late/unknown phone response id=%r", request_id)
                return
            if message.get("ok", False):
                future.set_result(message.get("result"))
            else:
                future.set_exception(PhoneRPCError(str(message.get("error") or "phone RPC failed")))
            return

        if msg_type == "ping":
            await self.send_json({"type": "pong", "ts": time.time()})
            return

        if msg_type == "event":
            logger.info("Phone event from %s: %s", self.device_id, message.get("event"))
            return

        logger.debug("Ignoring phone message type=%r", msg_type)

    def fail_pending(self, exc: Exception) -> None:
        for future in list(self.pending.values()):
            if not future.done():
                future.set_exception(exc)
        self.pending.clear()


class PhoneHub:
    """One live phone connection per device id, shared by both listeners."""

    def __init__(self) -> None:
        self._connections: dict[str, PhoneConnection] = {}
        self._lock = asyncio.Lock()

    async def register(self, device_id: str, websocket: Any) -> PhoneConnection:
        connection = PhoneConnection(device_id=device_id, websocket=websocket)
        async with self._lock:
            old = self._connections.get(device_id)
            self._connections[device_id] = connection
        if old is not None:
            old.fail_pending(PhoneOfflineError(f"Replaced by a new connection: {device_id}"))
            try:
                await old.websocket.close(code=4000, reason="replaced")
            except Exception:
                pass
        return connection

    async def unregister(self, device_id: str, connection: PhoneConnection) -> None:
        async with self._lock:
            if self._connections.get(device_id) is connection:
                self._connections.pop(device_id, None)
        connection.fail_pending(PhoneOfflineError(f"Phone disconnected: {device_id}"))

    def connected_devices(self) -> list[dict[str, Any]]:
        return [
            {
                "device_id": device_id,
                "connected_at": connection.connected_at,
                "last_seen": connection.last_seen,
            }
            for device_id, connection in self._connections.items()
        ]

    def get(self, device_id: Optional[str] = None) -> PhoneConnection:
        if device_id:
            connection = self._connections.get(device_id)
            if connection is None:
                raise PhoneOfflineError(f"Phone is not connected: {device_id}")
            return connection
        if not self._connections:
            raise PhoneOfflineError("No phone is connected")
        if len(self._connections) > 1:
            raise PhoneOfflineError("Multiple phones connected; specify device_id")
        return next(iter(self._connections.values()))

    async def rpc(
        self,
        method: str,
        params: Optional[dict[str, Any]] = None,
        *,
        device_id: Optional[str] = None,
        timeout: float = 45.0,
    ) -> Any:
        connection = self.get(device_id)
        return await connection.request(method, params or {}, timeout)
