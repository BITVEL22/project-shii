#!/usr/bin/env bash
# Project Shii server installer for Debian/Linux (user systemd).
# Run from a checkout:  ./install.sh
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
cd "$ROOT"

echo "== Project Shii server install =="
echo "Install directory: $ROOT"

if [ "$(id -u)" -eq 0 ] && command -v apt-get >/dev/null 2>&1; then
  echo "-- Installing system packages (python3-venv, ffmpeg, curl) --"
  apt-get update -qq
  DEBIAN_FRONTEND=noninteractive apt-get install -y -qq \
    python3 python3-venv python3-pip curl ffmpeg ca-certificates >/dev/null
fi

command -v python3 >/dev/null || { echo "python3 is required" >&2; exit 1; }
command -v curl >/dev/null || { echo "curl is required" >&2; exit 1; }

if [ ! -x "$ROOT/.venv/bin/python" ]; then
  echo "-- Creating Python virtualenv --"
  python3 -m venv "$ROOT/.venv"
fi

echo "-- Installing Python dependencies --"
"$ROOT/.venv/bin/python" -m pip install --quiet --upgrade pip
"$ROOT/.venv/bin/python" -m pip install --quiet -r "$ROOT/requirements.txt"

if [ ! -f "$ROOT/.env" ]; then
  echo "-- Creating first-run .env --"
  "$ROOT/.venv/bin/python" "$ROOT/scripts/bootstrap_env.py"
fi
chmod 600 "$ROOT/.env"

VOICES_DIR="$("$ROOT/.venv/bin/python" - <<'PY'
from pathlib import Path
vals = dict(
    line.split('=', 1)
    for line in Path('.env').read_text().splitlines()
    if '=' in line and not line.startswith('#')
)
print(vals.get('SHII_TTS_VOICES_DIR') or '/root/.local/share/shii/piper')
PY
)"
mkdir -p "$VOICES_DIR"
for pair in \
  'id/id_ID/news_tts/medium/id_ID-news_tts-medium' \
  'en/en_US/amy/medium/en_US-amy-medium'; do
  base="$(basename "$pair")"
  for ext in onnx onnx.json; do
    dest="$VOICES_DIR/${base}.${ext}"
    if [ ! -f "$dest" ]; then
      echo "-- Downloading voice ${base}.${ext} --"
      url="https://huggingface.co/rhasspy/piper-voices/resolve/main/${pair}.${ext}"
      curl -fsSL --retry 2 --max-time 300 -o "$dest" "$url"
    fi
  done
done

if command -v hermes >/dev/null 2>&1; then
  echo "-- Ensuring one-time Shii Hermes agent --"
  "$ROOT/.venv/bin/python" "$ROOT/scripts/ensure_shii_agent.py" || true
  echo "-- Installing phone_bridge plugin into shii profile --"
  bash "$ROOT/scripts/install_plugin.sh" shii || true
else
  echo "WARN: hermes CLI not found; install Hermes Agent first, then run:"
  echo "      .venv/bin/python scripts/ensure_shii_agent.py"
  echo "      bash scripts/install_plugin.sh shii"
fi

if command -v systemctl >/dev/null 2>&1 && systemctl --user show-environment >/dev/null 2>&1; then
  UNIT_DIR="$HOME/.config/systemd/user"
  mkdir -p "$UNIT_DIR"
  sed "s#/root/projects/project-shii#${ROOT}#g" \
    "$ROOT/deploy/shii-gateway.service" > "$UNIT_DIR/shii-gateway.service"
  systemctl --user daemon-reload
  systemctl --user enable --now shii-gateway
  if command -v loginctl >/dev/null 2>&1; then
    loginctl enable-linger "$(id -un)" >/dev/null 2>&1 || true
  fi
  echo "-- shii-gateway service started --"
else
  echo "WARN: user systemd not available; start manually:"
  echo "      .venv/bin/python -m shii_gateway.run"
fi

"$ROOT/.venv/bin/python" - <<'PY'
from pathlib import Path
vals = dict(
    line.split('=', 1)
    for line in Path('.env').read_text().splitlines()
    if '=' in line and not line.startswith('#')
)
print("")
print("Shii server is ready.")
print("Admin UI : http://<server-tailscale-ip>:%s/  (Basic auth: admin / SHII_ADMIN_TOKEN)" % vals.get('SHII_ADMIN_PORT', '9132'))
print("Admin token is in .env as SHII_ADMIN_TOKEN")
print("Public   : tunnel only -> http://127.0.0.1:%s" % vals.get('SHII_PUBLIC_PORT', '9130'))
print("Next     : install APK, enter Server URL and Device token from the admin UI.")
PY
