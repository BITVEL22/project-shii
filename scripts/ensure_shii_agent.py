#!/usr/bin/env python3
"""Create the dedicated Shii Hermes agent exactly once.

Safe to run repeatedly: if the `shii` profile already exists, this is a no-op.
The profile is cloned from `random-shi` the first time, then gets its own
API key and is wired into the Shii Gateway project environment.
"""

from __future__ import annotations

import os
import secrets
import shutil
import subprocess
import sys
from pathlib import Path

HOME = Path("/root/.hermes")
PROFILE = HOME / "profiles" / "shii"
PROJECT_ENV = Path("/root/projects/project-shii/.env")


def read_env(path: Path) -> dict[str, str]:
    values: dict[str, str] = {}
    if not path.exists():
        return values
    for line in path.read_text(encoding="utf-8").splitlines():
        if not line or line.startswith("#") or "=" not in line:
            continue
        key, value = line.split("=", 1)
        values[key.strip()] = value.strip()
    return values


def set_env(path: Path, key: str, value: str) -> None:
    lines = path.read_text(encoding="utf-8").splitlines() if path.exists() else []
    out: list[str] = []
    found = False
    for line in lines:
        if line.startswith(key + "="):
            out.append(f"{key}={value}")
            found = True
        else:
            out.append(line)
    if not found:
        out.append(f"{key}={value}")
    path.write_text("\n".join(out) + "\n", encoding="utf-8")
    os.chmod(path, 0o600)


def main() -> int:
    if PROFILE.is_dir():
        # Existing profile: never overwrite it. Only repair a missing/placeholder
        # HERMES_API_KEY in the project .env (useful after a fresh clone).
        shii_env = PROFILE / ".env"
        project_env = PROJECT_ENV
        if shii_env.exists():
            key = read_env(shii_env).get("API_SERVER_KEY", "").strip()
            current = read_env(project_env) if project_env.exists() else {}
            placeholder = not current.get("HERMES_API_KEY") or current.get("HERMES_API_KEY", "").startswith("replace-")
            if key and placeholder:
                set_env(project_env, "HERMES_PROFILE", "shii")
                set_env(project_env, "HERMES_API_BASE", "http://127.0.0.1:8642/p/shii/v1")
                set_env(project_env, "HERMES_MODEL", "shii")
                set_env(project_env, "HERMES_API_KEY", key)
                print("Shii agent already exists — repaired project .env key for shii.")
            else:
                print("Shii agent already exists — keeping it (one-time creation).")
        else:
            print("Shii agent already exists — keeping it (one-time creation).")
        return 0

    if not shutil.which("hermes"):
        print("hermes CLI not found in PATH", file=sys.stderr)
        return 1

    subprocess.run(
        [
            "hermes",
            "profile",
            "create",
            "shii",
            "--clone-from",
            "random-shi",
            "--no-alias",
            "--description",
            "Project Shii — dedicated Android/phone assistant agent",
        ],
        check=True,
    )

    shii_env = PROFILE / ".env"
    project_env = PROJECT_ENV
    key = secrets.token_urlsafe(32)
    set_env(shii_env, "API_SERVER_KEY", key)
    set_env(project_env, "HERMES_PROFILE", "shii")
    set_env(project_env, "HERMES_API_BASE", "http://127.0.0.1:8642/p/shii/v1")
    set_env(project_env, "HERMES_MODEL", "shii")
    set_env(project_env, "HERMES_API_KEY", key)
    print("Created dedicated `shii` Hermes agent and wired Shii Gateway to it.")
    print("Restart Shii Gateway: systemctl --user restart shii-gateway")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
