#!/usr/bin/env python3
"""Create the first-run .env for a fresh Shii server installation."""

from __future__ import annotations

import os
import secrets
import sys
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
ENV = ROOT / ".env"
EXAMPLE = ROOT / ".env.example"


def main() -> int:
    if ENV.exists():
        print("Keeping existing .env")
        return 0
    if not EXAMPLE.exists():
        print("Missing .env.example", file=sys.stderr)
        return 1
    text = EXAMPLE.read_text(encoding="utf-8")
    replacements = {
        "SHII_DEVICE_TOKEN=replace-with-long-random-device-token": f"SHII_DEVICE_TOKEN={secrets.token_urlsafe(32)}",
        "SHII_INTERNAL_TOKEN=replace-with-long-random-internal-token": f"SHII_INTERNAL_TOKEN={secrets.token_urlsafe(32)}",
        "SHII_ADMIN_TOKEN=replace-with-admin-token": f"SHII_ADMIN_TOKEN={secrets.token_urlsafe(32)}",
    }
    for old, new in replacements.items():
        text = text.replace(old, new)
    ENV.write_text(text, encoding="utf-8")
    os.chmod(ENV, 0o600)
    print("Created .env (mode 600)")
    for key in ("SHII_DEVICE_TOKEN", "SHII_INTERNAL_TOKEN", "SHII_ADMIN_TOKEN"):
        for line in text.splitlines():
            if line.startswith(key + "="):
                # print only the admin token so the installer can show the login password
                if key == "SHII_ADMIN_TOKEN":
                    print(f"{key}={line.split('=', 1)[1]}")
                break
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
