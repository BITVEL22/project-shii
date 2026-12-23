#!/usr/bin/env bash
# Install/refresh the source-controlled phone_bridge plugin into the Hermes profile.
set -euo pipefail
ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
PROFILE="${1:-random-shi}"
DEST="${HERMES_HOME:-$HOME/.hermes}/profiles/${PROFILE}/plugins/phone_bridge"
mkdir -p "$DEST"
cp -a "$ROOT/hermes_plugin/phone_bridge/." "$DEST/"
hermes -p "$PROFILE" plugins enable phone-bridge
