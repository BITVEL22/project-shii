"""Bearer-token helpers for Shii Gateway."""

from __future__ import annotations

import secrets
from typing import Optional


def _bearer(authorization: Optional[str]) -> str:
    if not authorization:
        return ""
    parts = authorization.split(None, 1)
    if len(parts) != 2 or parts[0].lower() != "bearer":
        return ""
    return parts[1].strip()


def is_valid_device_token(authorization: Optional[str], expected: str) -> bool:
    supplied = _bearer(authorization)
    return bool(supplied) and secrets.compare_digest(supplied, expected)


def is_valid_internal_token(header: Optional[str], expected: str) -> bool:
    supplied = (header or "").strip()
    return bool(supplied) and secrets.compare_digest(supplied, expected)
