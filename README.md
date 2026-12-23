# Project Shii — System Handling Interpretation Interface

**Shii** = **System Handling Interpretation Interface**

**Status:** Phase 0 + local STT live; Android **0.2.0** with **Miuix** UI, draggable floating eye + floating assistant panel, progress ring, and switchable Hermes agent. Cloudflare tunnel `shii.example.com` is live in tunnel-only mode.

## What is running

| Component | Address | Notes |
|---|---|---|
| Hermes API server | `127.0.0.1:8642` | OpenAI-compatible; Shii uses `/p/shii/v1` |
| Dedicated Shii Hermes profile | profile `shii` | One-time clone of `random-shi`; own `API_SERVER_KEY`; model `tokenplan/deepseek-v4.1-flash-1214-censored` (appverse) |
| Shii Gateway public listener | `127.0.0.1:9130` | `/health`, `/api/chat`, `/stt`, `/api/config`, `/api/config/agent`, `/ws/phone` |
| Shii Gateway internal listener | `127.0.0.1:9131` | `/rpc/phone`; loopback only; Hermes `phone_bridge` plugin |
| Local STT | `POST /stt` | faster-whisper `small`, CPU int8, Indonesian/English auto-detect |
| Hermes plugin | `phone_bridge` | Enabled for `shii`; registers `phone_get_state` |

Managed services:

```bash
systemctl --user status hermes-gateway
systemctl --user status shii-gateway
```

## Agent lifecycle and switching

The `shii` profile is created **once** by:

```bash
cd /root/projects/project-shii
.venv/bin/python scripts/ensure_shii_agent.py
```

The script is idempotent: if `/root/.hermes/profiles/shii` already exists it does nothing. On first run it:

1. Runs `hermes profile create shii --clone-from random-shi --no-alias`.
2. Generates a unique `API_SERVER_KEY` for `shii`.
3. Updates Shii Gateway `.env` to use `/p/shii/v1` and model alias `shii`.

Runtime agent switching does not require restarting Hermes:

```bash
GET  /api/config
POST /api/config/agent   {"profile": "default"}   # or shii, random-shi
```

`GET /api/config` returns the active profile, provider/model, and the list of profiles with API keys. In the Android app: **Pengaturan → Agent profile → Simpan**. The provider follows the selected Hermes profile, so switching between profiles with different providers (for example `default` on `9router-tunnel` and `shii` on `appverse`) switches the effective provider too.

CLI for model/provider inside one profile:

```bash
hermes -p shii config get model
hermes -p shii model
```

## Files

```text
/root/projects/project-shii/
├── .env                    # secrets; mode 600
├── SPEC.md
├── requirements.txt
├── shii_gateway/
│   ├── config.py
│   ├── auth.py
│   ├── backend.py          # runtime profile/model switch state
│   ├── phone_hub.py
│   ├── app.py
│   ├── stt.py
│   └── run.py
├── scripts/
│   ├── ensure_shii_agent.py
│   ├── fake_phone.py
│   ├── smoke_test.py
│   └── plugin_smoke_test.py
├── android/                # Kotlin + Compose + Miuix 0.9.4
└── .github/workflows/android.yml

/root/.hermes/profiles/shii/plugins/phone_bridge/
├── plugin.yaml
└── __init__.py
```

## Authentication

- Android → Shii public listener: `Authorization: Bearer <SHII_DEVICE_TOKEN>`.
- Shii internal listener: `X-Shii-Internal-Token`; only the Hermes plugin uses it.
- Hermes API: each profile has its own `API_SERVER_KEY`; Shii Gateway holds the active profile key; the phone never sees it.
- Cloudflare Access is optional in tunnel-only mode; the gateway's own device token still gates every protected route.

Never commit `.env` or any key. The repo is private: `https://github.com/BITVEL22/project-shii`.

## Cloudflare setup

### Option A — Cloudflare Access (strongest edge auth)

1. Cloudflare Zero Trust → Networks → Tunnels → existing tunnel → **Public Hostname**.
2. Add subdomain `shii`, domain `rushbite.xyz`, service `http://127.0.0.1:9130`.
3. Add a Self-hosted Access application for `shii.example.com` with a **Service Auth** policy.
4. Do **not** route `127.0.0.1:9131` or `127.0.0.1:8642` through Cloudflare.

### Option B — Tunnel only, no Access (current)

Add only the Public Hostname pointing to `http://127.0.0.1:9130`. Every protected route still requires:

```text
Authorization: Bearer <SHII_DEVICE_TOKEN>
```

TLS terminates at Cloudflare in this mode. Use Access when available for stronger edge auth.

Verify from a WARP-connected phone:

```bash
curl -H "Authorization: Bearer $SHII_DEVICE_TOKEN" \
     https://shii.example.com/health
```

## Local speech-to-text

`POST /stt` expects multipart form data:

- `audio`: WAV, WebM, M4A, MP3, OGG, FLAC, or Opus (max 25 MB, max 60 s by default)
- `language`: `auto`, `id`, or `en`

Response:

```json
{"ok": true, "text": "...", "language": "en", "language_probability": 0.96, "duration": 11.0}
```

First request loads the faster-whisper `small` model into memory (~1.2–1.5 GB RSS). Warm requests are much faster. Cache: `/root/.cache/huggingface/whisper`.

## Android app 0.2.0

Source: `android/`

Local build artifact: `dist/shii-0.2.0-debug.apk` (not committed). GitHub Actions uploads the APK as an artifact on every push that touches `android/`, and attaches it to a GitHub Release when a `v*` tag is pushed.

### Features

- Kotlin + Jetpack Compose; package `dev.projectshii.assistant`; label **Shii**
- **Miuix 0.9.4** Compose design system (`ThemeController`, `MiuixTheme`, Miuix `Button`, `Card`, `TextField`, `TextButton`, `Text`) for the main app
- Settings: Server URL, Device token (masked), and **Agent profile**; shows active provider/model
- Text chat through `POST /api/chat` (non-streaming in 0.2.x)
- Voice recording via `MediaRecorder` → `POST /stt` → text → chat
- Android `TextToSpeech` reply, language selected from STT result (`id` / `en`)
- Floating eye overlay via `SYSTEM_ALERT_WINDOW` + foreground service
- Eye is **draggable**; position persists
- **Tap eye:** toggles a floating assistant panel over the current app (text + voice)
- **Long-press eye:** opens the full Shii app
- Floating panel uses native Android Views (not Material Views) to avoid the previous Material-in-overlay crash; styled with Shii/Miuix palette
- Eye turns into a **progress ring with percentage** while a panel request is running:
  - `10%` recording
  - `35%` transcribing
  - `55%` waiting for Hermes
  - `100%` completed, then returns to eye
  - `99%` error/stuck indicator
- Runtime microphone permission request
- No root required

### Known limits of 0.2.0

- Progress is **stage progress** (record → STT → chat → done); per-action/task progress (for example YouTube open/search steps) will hook in when the action engine exists.
- Chat is non-streaming in the app; streaming exists on the gateway/HTTP side.
- Android app does not yet connect to `/ws/phone`; only `scripts/fake_phone.py` exercises the phone bridge.
- No AccessibilityService, WhatsApp/YouTube automation, or wake word yet.
- No `VoiceInteractionService` default-assistant role yet.
- Eye is always-open visually; the open/closed ScreenAccessManager gate arrives with Accessibility.
- Token must be entered manually on first launch; it is not embedded in the APK.
- Debug APK only; no release signing yet.

### Build locally

Requirements: JDK 17, Android SDK platform `android-37.0`, build-tools `37.0.0`, Gradle wrapper 9.9.4 (AGP 9.5.3, Kotlin Compose plugin 2.5.0, Miuix 0.9.4).

```bash
cd android
export ANDROID_HOME=/opt/android-sdk
export JAVA_HOME=/usr/lib/jvm/java-17-openjdk-amd64
./gradlew --no-daemon assembleDebug
```

Output:

```text
android/app/build/outputs/apk/debug/app-debug.apk
```

### Install

```bash
adb install -r dist/shii-0.2.0-debug.apk
```

First launch: **Pengaturan** → Server URL → Device token (`SHII_DEVICE_TOKEN` from server `.env`).

## GitHub Actions

> **Current blocker:** the local `gh` token has scopes `repo`, `read:org`, `gist` but **not `workflow`**, so GitHub rejects pushing `.github/workflows/android.yml` (`refusing to allow an OAuth App to create or update workflow ... without workflow scope`). The workflow file is ready on the local branch `ci-workflow`. After granting scope with `gh auth refresh -h github.com -s workflow` (device-code approval), push/restore the workflow. Until then, `dist/shii-0.2.0-debug.apk` is the local build artifact.

Workflow: `.github/workflows/android.yml` (on branch `ci-workflow`)

- Triggers on pushes touching `android/**` or the workflow, `workflow_dispatch`, and `v*` tags.
- Installs JDK 17, Android platform 37, build-tools 37.
- Runs `./gradlew --no-daemon assembleDebug`.
- Uploads `shii-debug-apk` artifact.
- On `v*` tags, creates/updates a GitHub Release and attaches the debug APK.

Local release flow once the workflow is pushed:

```bash
cd /root/projects/project-shii
git tag v0.2.0
git push origin main --tags
gh run list --workflow android.yml --limit 5
```

## Customization

Server settings live in `/root/projects/project-shii/.env` (mode 600):

| Variable | What it controls |
|---|---|
| `HERMES_PROFILE` | Active Hermes profile; default `shii` |
| `HERMES_API_BASE` | Hermes API base; currently `http://127.0.0.1:8642/p/shii/v1` |
| `HERMES_API_KEY` | Key for the active profile; must match that profile's `API_SERVER_KEY` |
| `HERMES_MODEL` | Model alias sent to the API; `shii` for the Shii profile |
| `SHII_PUBLIC_HOST` / `SHII_PUBLIC_PORT` | Public listener; keep loopback `9130` |
| `SHII_INTERNAL_HOST` / `SHII_INTERNAL_PORT` | Internal listener; keep loopback `9131` |
| `SHII_DEVICE_TOKEN` | Token entered in the Android app |
| `SHII_INTERNAL_TOKEN` | Token used by the Hermes `phone_bridge` plugin |
| `SHII_STT_MODEL` | faster-whisper model: `base`, `small`, etc. |
| `SHII_STT_DEVICE` / `SHII_STT_COMPUTE_TYPE` | STT device/quantization; default `cpu` / `int8` |
| `SHII_STT_CPU_THREADS` | CPU threads for STT |
| `SHII_STT_MAX_SECONDS` | Max audio duration |

Useful commands:

```bash
# Health (shows active profile, model, provider, STT model)
curl -H "Authorization: Bearer $SHII_DEVICE_TOKEN" \
     http://127.0.0.1:9130/health

# Config + available profiles
curl -H "Authorization: Bearer $SHII_DEVICE_TOKEN" \
     http://127.0.0.1:9130/api/config

# Switch agent at runtime
curl -X POST http://127.0.0.1:9130/api/config/agent \
  -H "Authorization: Bearer $SHII_DEVICE_TOKEN" \
  -H "Content-Type: application/json" \
  -d '{"profile":"shii"}'
```

## Smoke tests

Stop the systemd service first if it is running on the same ports:

```bash
systemctl --user stop shii-gateway
cd /root/projects/project-shii
.venv/bin/python scripts/smoke_test.py
.venv/bin/python scripts/plugin_smoke_test.py
systemctl --user start shii-gateway
```
