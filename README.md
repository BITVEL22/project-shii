# Project Shii — Phase 0 + Android 0.1.1

**Shii** = **System Handling Interpretation Interface**

**Status:** Phase 0 local complete, `/stt` live, Android 0.1.1 debug APK built. Cloudflare tunnel hostname `shii.example.com` is live in tunnel-only mode.

## What is running

| Component | Address | Notes |
|---|---|---|
| Hermes API server | `127.0.0.1:8642` | OpenAI-compatible; random-shi route `/p/random-shi/v1` |
| Shii Gateway public listener | `127.0.0.1:9130` | `/health`, `/api/chat`, `/stt`, `/ws/phone`; expose this through Cloudflare Tunnel |
| Shii Gateway internal listener | `127.0.0.1:9131` | `/rpc/phone`; loopback only; used by Hermes plugin |
| Local STT | `127.0.0.1:9130/stt` | faster-whisper `small`, CPU int8, bilingual auto-detect |
| Hermes plugin | `phone_bridge` | Enabled for `random-shi`; currently registers `phone_get_state` |

Managed services:

```bash
systemctl --user status hermes-gateway
systemctl --user status shii-gateway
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
│   ├── phone_hub.py
│   ├── app.py
│   └── run.py
└── scripts/
    ├── fake_phone.py
    ├── smoke_test.py
    └── plugin_smoke_test.py

/root/.hermes/profiles/random-shi/plugins/phone_bridge/
├── plugin.yaml
└── __init__.py
```

## Authentication

- Android → Shii public listener: `Authorization: Bearer <SHII_DEVICE_TOKEN>`.
- Cloudflare edge: Cloudflare Access **Service Auth** policy + service token. Android sends `CF-Access-Client-Id` and `CF-Access-Client-Secret` on HTTPS/WSS.
- Shii internal listener: `X-Shii-Internal-Token`; only the Hermes plugin uses it.
- Hermes API: profile `random-shi` key in `/root/.hermes/profiles/random-shi/.env`; Shii Gateway holds it; the phone never sees it.

## Cloudflare setup

Cloudflare Access is **optional**. The gateway has its own device-token auth and fails closed without it. If Access is unavailable, use the tunnel-only path.

### Option A — Cloudflare Access (strongest edge auth)

1. Cloudflare Zero Trust → Networks → Tunnels → the existing tunnel → **Public Hostname**.
2. Add:
   - Subdomain: `shii`
   - Domain: `rushbite.xyz`
   - Service: `http://127.0.0.1:9130`
3. Zero Trust → Access → Applications → Add application → Self-hosted:
   - Application domain: `shii.example.com`
   - Policy: **Service Auth** (service token only)
   - Create a service token; store client id/secret in the Android app.
4. Do **not** route `127.0.0.1:9131` or `127.0.0.1:8642` through Cloudflare.

### Option B — Tunnel only, no Access (when Zero Trust billing is unavailable)

Only add the **Public Hostname** in the tunnel (same hostname and `http://127.0.0.1:9130` target). Skip Access.

The gateway still requires:

```text
Authorization: Bearer <SHII_DEVICE_TOKEN>
```

for `/health`, `/api/chat`, and `/ws/phone`. Without the token every protected route returns `401` (WebSocket closes with `4401`). The token is a 256-bit random secret stored in the Android Keystore; never put it in a URL or query string.

Tradeoff: TLS terminates at Cloudflare, so Cloudflare can technically see traffic; this path protects against random internet callers, not against Cloudflare itself. Use Access when available, or add app-level E2EE later for stronger privacy.

Verify from a WARP-connected phone/device (Access variant):

```bash
curl -H "Authorization: Bearer $SHII_DEVICE_TOKEN" \
     -H "CF-Access-Client-Id: $CF_ACCESS_CLIENT_ID" \
     -H "CF-Access-Client-Secret: $CF_ACCESS_CLIENT_SECRET" \
     https://shii.example.com/health
```

Tunnel-only variant is the same without the two `CF-Access-*` headers.

The Cloudflare dashboard step cannot be done from the server because cloudflared is running in token mode (dashboard-managed tunnel).

## Local speech-to-text

`POST /stt` expects multipart form data:

- `audio`: WAV, WebM, M4A, MP3, OGG, FLAC, or Opus file (max 25 MB, max 60 s by default)
- `language`: `auto`, `id`, or `en`

Response:

```json
{"ok": true, "text": "...", "language": "en", "language_probability": 0.96, "duration": 11.0}
```

First request loads the faster-whisper `small` model into memory (about 1.2–1.5 GB RSS). Warm requests are much faster. Model cache: `/root/.cache/huggingface/whisper`.

Test with the bundled JFK fixture (not committed):

```bash
curl -sS http://127.0.0.1:9130/stt \
  -H "Authorization: Bearer $SHII_DEVICE_TOKEN" \
  -F "language=auto" \
  -F "audio=@tests/audio/jfk.flac"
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

`smoke_test.py` verifies both listeners, fake-phone WebSocket RPC, non-streaming chat, and streaming chat against Hermes.

`plugin_smoke_test.py` verifies `phone_get_state` through the Hermes plugin and API.

## Android app 0.1.1

Source: `android/`

Built debug APK: `dist/shii-0.1.1-debug.apk` (not committed; build artifact).

Features in this shell:

- Kotlin + Jetpack Compose, package `dev.projectshii.assistant`, label **Shii**
- Material 3 theme (`Theme.Material3.DayNight.NoActionBar`) and Material 3 Compose components
- Settings: server URL (default `https://shii.example.com`) + device token stored in SharedPreferences
- Text chat through `POST /api/chat` (non-streaming in 0.1.x)
- Voice recording via `MediaRecorder` → `POST /stt` → text → chat
- Android `TextToSpeech` reply, language selected from STT result (`id` / `en`)
- Floating eye overlay via `SYSTEM_ALERT_WINDOW` + foreground service
- Eye is **draggable**; position is persisted
- Tap eye: opens a **Material 3 floating assistant panel** over the current app (text + voice)
- Long-press eye: opens the full Shii app
- Floating panel uses Material 3 `MaterialCardView`, `TextInputLayout`, and `MaterialButton`
- Runtime microphone permission request
- No root required

Known limits of 0.1.1:

- Chat is non-streaming; tool progress UI comes later.
- Overlay eye is always-open visually; the `ScreenAccessManager` open/closed gate arrives with Accessibility in Phase 2.
- No AccessibilityService, WhatsApp/YouTube automation, or wake word yet.
- No `VoiceInteractionService` default-assistant role yet.
- Token must be entered manually on first launch; it is not embedded in the APK.
- Debug APK only; no release signing yet.

### Build

```bash
cd android
export ANDROID_HOME=/opt/android-sdk
export JAVA_HOME=/usr/lib/jvm/java-17-openjdk-amd64
./gradlew assembleDebug
```

Output:

```text
android/app/build/outputs/apk/debug/app-debug.apk
```

### Install

```bash
adb install -r dist/shii-0.1.1-debug.apk
```

First launch: **Pengaturan** → Server URL → Device token (`SHII_DEVICE_TOKEN` from server `.env`).

## Customization (current)

Server settings live in `/root/projects/project-shii/.env` (mode 600):

| Variable | What it controls |
|---|---|
| `HERMES_API_BASE` | Hermes API base; currently `http://127.0.0.1:8642/p/random-shi/v1` |
| `HERMES_API_KEY` | Shii Gateway → Hermes API key; must match `API_SERVER_KEY` in the `random-shi` profile `.env` |
| `HERMES_MODEL` | Hermes model alias sent to the API; currently `random-shi` |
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
# See the underlying Hermes model for the random-shi profile
hermes -p random-shi config get model

# Change the Hermes model/profile provider interactively
hermes -p random-shi model

# See Shii Gateway health (shows model alias + STT model)
curl -H "Authorization: Bearer $SHII_DEVICE_TOKEN" \
     https://shii.example.com/health

# Restart Shii Gateway after .env changes
systemctl --user restart shii-gateway
```

Notes:

- `HERMES_MODEL` is the alias exposed by the Hermes API (`random-shi`). The actual model is configured in the Hermes profile; Shii keeps working when you change the profile model.
- Rotating `SHII_DEVICE_TOKEN`: update `.env`, restart Shii Gateway, then update the token in Shii Settings.
- Rotating `SHII_INTERNAL_TOKEN`: update the project `.env` and the `random-shi` profile `.env`, restart Shii Gateway and the Hermes gateway.
- Android currently exposes only **Server URL** and **Device token** in Settings. Model picker, voice picker, theme picker, and wake-word settings are not implemented yet.
- The app label/icon are in `android/app/src/main/res/values/strings.xml` and `drawable/ic_shii_eye.xml`; the Material 3 palette is in `themes.xml` and `MainActivity.kt`.

## Current limitations

- Android 0.1.1 shell exists; no AccessibilityService, WhatsApp/YouTube automation, vision, or wake word yet.
- `/stt` is live; `/vision` is Phase 3.
- `phone_bridge` only registers `phone_get_state`; UI automation tools arrive in Phase 2.
- Cloudflare hostname `shii.example.com` is live; local Tailscale/router DNS may lag behind Cloudflare DNS for a few minutes.
