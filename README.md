# Project Shii — System Handling Interpretation Interface

**Shii** = **System Handling Interpretation Interface**

**Status:** Android **0.6.0** + server **0.3.3**. Miuix floating menu/panel, opacity control, drag-down menu dismiss, server-side Piper TTS with voice picker, admin web UI, Debian installer, and stable signing key so sideload updates keep data.

## What is running

| Component | Address | Notes |
|---|---|---|
| Hermes API | `127.0.0.1:8642` | Shii uses `/p/shii/v1` |
| Dedicated Shii agent | profile `shii` | Created once; own API key; model/provider shown in admin UI |
| Public Shii Gateway | `127.0.0.1:9130` | `/health`, `/api/chat`, `/stt`, `/tts`, `/api/config`, `/ws/phone`; expose only this through Cloudflare Tunnel |
| Internal Shii Gateway | `127.0.0.1:9131` | `/rpc/phone`; Hermes `phone_bridge` plugin |
| Admin web UI | `0.0.0.0:9132` on this server | Basic auth: `admin` / `SHII_ADMIN_TOKEN`; **do not** expose via Cloudflare |
| Local STT | `POST /stt` | faster-whisper `small`, CPU int8 |
| Local neural TTS | `POST /tts` | Piper voices (Indonesian + English installed) |

Admin UI on this server: `http://<server-tailscale-ip>:9132/` (Tailscale) or `http://<server-lan-ip>:9132/` (LAN). Basic auth username is `admin`; get the password locally with:

```bash
grep '^SHII_ADMIN_TOKEN=' /root/projects/project-shii/.env | cut -d= -f2-
```

Change `SHII_ADMIN_HOST` to `127.0.0.1` if you want SSH-tunnel-only access.

## Admin web UI

Served by the gateway on port `9132` with HTTP Basic auth.

Features:

- **Copy device token** — current `SHII_DEVICE_TOKEN` for the Android app.
- **Reset device token** — generates a new token, updates `.env` and the running gateway immediately; old token stops working. Update the Android app afterward.
- **Switch agent** — pick `shii`, `default`, `random-shi`, etc. Provider/model follow the chosen Hermes profile.
- **Akses publik / URL server** — set the advertised public URL (domain or local IP) for the Android app; local IP candidates are detected and can be filled with one click. Cloudflare Tunnel hostname itself remains configured in Cloudflare.
- **Switch TTS voice** — choose installed Piper voices (Indonesian `id_ID-news_tts-medium`, English `en_US-amy-medium`).
- **Test TTS** — play a test sentence directly in the browser.

Security rules:

- Admin UI has no OAuth; protect it with the admin token.
- Bind to Tailscale/LAN/loopback only. Never add `:9132` to the Cloudflare Tunnel.
- Public app routes stay on `:9130` and require `SHII_DEVICE_TOKEN`.

## Agent lifecycle

```bash
cd /root/projects/project-shii
.venv/bin/python scripts/ensure_shii_agent.py
```

Idempotent: creates `shii` once from `random-shi`, generates its own `API_SERVER_KEY`, and wires the project `.env` to `/p/shii/v1`. Existing profile is never overwritten.

Runtime switching:

```bash
GET  /api/config
POST /api/config/agent   {"profile": "shii"}
```

or Admin UI → Agent → Ganti agent.

## Voice / TTS

- Local neural TTS runs on the server with **Piper** (`piper-tts`).
- Installed voices live in `SHII_TTS_VOICES_DIR` (default `/root/.local/share/shii/piper`):
  - `id_ID-news_tts-medium` — Indonesian
  - `en_US-amy-medium` — English
- Active voice is `SHII_TTS_VOICE`; change it from Admin UI → Model suara → Simpan suara.
- Android replies use **server TTS** first (`POST /tts`, device token auth); if server TTS fails, the app falls back to Android `TextToSpeech`.
- `POST /tts` request: `{"text": "...", "language": "id"}` → `audio/wav`.

## Server installer (Debian/Linux)

From a checkout:

```bash
./install.sh
```

The installer:

1. Installs `python3`, `python3-venv`, `python3-pip`, `curl`, `ffmpeg` if needed (root + apt-get).
2. Creates `.venv` and installs `requirements.txt`.
3. Creates a first-run `.env` with random device/internal/admin tokens if missing.
4. Downloads the Indonesian and English Piper voices if missing.
5. Runs `scripts/ensure_shii_agent.py` and installs the `phone_bridge` plugin into profile `shii`.
6. Installs and starts the user systemd unit `shii-gateway.service`, with `loginctl enable-linger` when available.

After install: open the admin UI, copy the device token (or reset it), and enter it in the Android app.

### Monorepo or separate server repo?

Current recommendation: **keep one monorepo for now**. Server and Android are versioned together, share the protocol, and the installer is small. Split the server into its own repo later if the server needs public releases/independent update cadence. The client README can then link to the server repo's installer.

## Android app 0.6.0

Changes in 0.6.0:

- **Freehand Circle-to-Search lasso.** The screen picker now lets you draw any freehand shape (circle, box, squiggle) like a paint app; the drawn area is punched out of the dim layer and its bounding box is cropped for vision. Tap = whole screen, Batal = cancel.
- **Shii agent persona forces web search.** `display.personality=shii` sets a persona prompt in `agent.personalities.shii` that requires `web_search` before answering real-world facts (releases, news, prices, people, products) and forbids calling something fake without verification. Verified in agent logs: the question about POU 3D triggered DDGS `web_search` before the answer.
- **Admin web UI 2.0 (Miuix dark theme).** Tabs: Ringkasan, Penggunaan, Agent, Plugin, Server & Suara. New token usage dashboard with 7/14/30-day input/output chart, model breakdown, persona editor, vision model setting, and Hermes plugin toggles — all backed by new admin endpoints (`/api/persona`, `/api/plugins`, `/api/usage`, `/api/vision/model`).

Changes in 0.5.1:

- Screenshot capture waits 140 ms after hiding the selection overlay so the dim overlay is not included in the captured image.

Changes in 0.5.0:

- **Screen viewing + Circle-to-Search.** Floating menu now has a magnifier/scan button **Cari di layar**. Tap the eye → Cari di layar → drag an area (or tap for the whole screen) → Shii captures it through the AccessibilityService, opens the chat panel with the image attached, and answers via the new server `/vision` endpoint (default model `gemini/gemini-3-flash-preview`). Follow-up questions keep the same image; closing the panel clears it.
- **Screen Access** setting: Pengaturan → Akses layar shows status and opens Android Accessibility settings. Shii only asks for the screenshot permission (`canTakeScreenshot`), no automatic window-content reading.
- Eye visual now reflects state: closed eyelid while idle, open eye while capturing/asking about the screen.
- Added `POST /vision` (device token) with base64 JPEG + prompt, configurable with `SHII_VISION_*` env vars. Tested against the local 9router vision model.
- Fixed a latent bug where `completeProgress()` cleared all pending main-thread posts (could skip deferred window removals).

Changes in 0.4.2:

- **Turning the eye off now works everywhere.** Middle X in the floating menu turns the eye off (closes panel/menu, removes all overlay windows, clears the notification, stops the service with `START_NOT_STICKY`); dragging the menu down (now also starting from a button) still shows the X target and dismisses on release. In-app button toggles **Tampilkan Mata / Matikan Mata**, and the foreground notification has a **Matikan** action.
- **Keyboard no longer covers the chat.** The activity now uses `adjustNothing` with `WindowInsets.systemBars.union(WindowInsets.ime)` padding, so the whole column (messages, input, Kirim, Bicara) sits above the IME without the old double-resize gap.
- Dismiss target is always fully opaque, independent of the floating opacity setting.

Changes in 0.4.1:

- **Floating UI close crash fixed.** Compose click handlers (menu Tutup, panel Tutup, voice/keyboard transitions, drag-to-dismiss) no longer add/remove overlay windows inside the pointer-event callback. Window changes are posted to the main looper, `removeView` is guarded, views are hidden before detached, and the keyboard panel waits for the IME to detach before its window is removed — the force close path on XOS/Android 16.
- `onDestroy` now removes any pending overlay windows explicitly, so no window is leaked during teardown.

Changes in 0.4.0:

- **Stable signing key.** Every earlier build used a fresh ephemeral debug key (each CI run and each local build produced a different certificate), which is why Android rejected updates with “App not installed as package conflicts with an existing package”. The repo now ships a public sideload signing key (`android/shii-signing.jks`) used by both local and CI builds, so future APKs install over the previous one and keep Settings (server URL, device token, opacity, agent profile).
- **One-time migration:** builds up to 0.3.4 were signed with other keys, so installing 0.4.0 over them requires a single uninstall first. After that, updates are `adb install -r` / tap-to-install without losing data.
- CI now builds `assembleRelease` and publishes `shii-<version>.apk` signed with that key.

Fixes in 0.3.4:

- Tapping the eye while the keyboard panel is open now closes the panel safely instead of removing the focused ComposeView and immediately opening a new overlay (the XOS/Android 16 force-close path).
- Added **Pengaturan → Tentang developer** with version, **BITVEL22**, GitHub profile link, and repository link.
- Default server URL in the public source is the placeholder `https://shii.example.com`; the app now detects that placeholder, opens Settings, rejects placeholder URLs, and reports “Server URL belum diatur” instead of a raw DNS error. Configure the real deployment URL in Settings.

### Updating the app

APKs from 0.4.0 onward share one signing certificate, so updating keeps app data:

```bash
adb install -r shii-0.4.1.apk
```

Or copy the APK to the phone and tap it; Android will offer **Update** instead of refusing the install.

Signing certificate SHA-256 (verify with `apksigner verify --print-certs`):

```text
d53fb2931ab1666fdb3be78a4e17bd4e82df55fdb2eea1a3a091842970b27874
```

`android/shii-signing.jks` is a **public** sideload key (documented password `shii-public-key`), not a secret: anyone can build a compatible APK, which is fine for a self-hosted open-source app and is what makes reproducible updates possible. Do not use it for a Play Store upload; replace it with a private keystore if you ever need a private signing identity.

Features:

- Main app: Kotlin + Jetpack Compose, Kotlin Compose plugin 2.5.0, AGP 9.5.3, Gradle 9.9.4, compileSdk 37.
- **Miuix 0.9.4** design system for the main app and for the **floating menu + floating panel** (`MiuixTheme`, `Card`, `Button`, `TextField`, `TextButton`, `Text`, `Slider`).
- The eye ball itself is a small custom Canvas view using the same Shii/Miuix palette.
- Settings: Server URL, Device token, Agent profile, provider/model info, **floating UI opacity slider** (25%–100%).
- Floating eye:
  - draggable, position persisted
  - tap toggles the **Miuix option menu**
  - long-press opens the full app
  - shows a progress ring (`10/35/55/100/99%`)
- Miuix floating option menu (vertical, animated slide from the eye):
  - top: **Bicara** — single-color speaking-person vector icon (monochrome Miuix tint)
  - middle: **Tutup** — X icon
  - bottom: **Ketik** — keyboard icon
  - menu is draggable; drag down past the threshold → an **X dismiss target** appears; release to remove the eye from the screen. Dragging the eye ball itself only repositions it (no accidental dismiss).
- Miuix floating chat panel: text input, send, voice, reply, close, status.
- Opacity setting applies live to eye, menu, panel, and dismiss target.
- Keyboard gap fix: removed duplicate `imePadding()`; activity uses `adjustResize`; send button is centered against the input row.
- Text chat, voice recording → STT, server TTS reply with Android TTS fallback.
- No root required.

Known limits of 0.6.0:

- Floating Miuix UI has been compiled and APK-built, but not yet tested on the physical phone. Please report if the overlay panel/IME behaves differently on XOS 16.
- Progress is stage progress (record → STT → chat → done); per-action task progress (YouTube steps) arrives with the action engine.
- Android does not yet connect to `/ws/phone`; screen capture uses the AccessibilityService directly, not the phone bridge yet.
- AccessibilityService currently only takes screenshots (no UI automation / WhatsApp / YouTube yet); wake word not implemented.
- Release APK is signed with the public sideload key; not published to Google Play.

### Build locally

```bash
cd android
export ANDROID_HOME=/opt/android-sdk
export JAVA_HOME=/usr/lib/jvm/java-17-openjdk-amd64
./gradlew --no-daemon assembleRelease
```

Output: `android/app/build/outputs/apk/release/app-release.apk` (signed with `android/shii-signing.jks`). `assembleDebug` uses the same key, so debug and release installs are interchangeable.

Install:

```bash
adb install -r android/app/build/outputs/apk/release/app-release.apk
```

## GitHub Actions

Workflow: `.github/workflows/android.yml`

- Builds on every push to `main`, `v*` tags, and `workflow_dispatch`.
- Installs JDK 17 + Android platform 37/build-tools 37 using the runner's preinstalled Android SDK.
- Runs `./gradlew --no-daemon assembleRelease`.
- Uploads `shii-release-apk` artifact.
- On `v*` tags: copies the APK to `shii-<version>.apk` and attaches it to a GitHub Release.

```bash
gh workflow run android.yml --repo BITVEL22/project-shii
gh run list --workflow android.yml --limit 5
```

## Customization

`/root/projects/project-shii/.env` (mode 600):

| Variable | Controls |
|---|---|
| `HERMES_PROFILE` | Active Hermes profile (`shii`) |
| `HERMES_API_BASE` | `http://127.0.0.1:8642/p/shii/v1` |
| `HERMES_API_KEY` | Key for active profile |
| `HERMES_MODEL` | Model alias (`shii`) |
| `SHII_PUBLIC_PORT` | Public app listener; keep loopback `9130` |
| `SHII_INTERNAL_PORT` | Internal listener; keep loopback `9131` |
| `SHII_ADMIN_HOST` / `SHII_ADMIN_PORT` | Admin UI; `0.0.0.0:9132` on this server |
| `SHII_ADMIN_TOKEN` | Admin Basic-auth password |
| `SHII_PUBLIC_URL` | Advertised URL domain/local IP shown in admin UI for Android Server URL |
| `SHII_DEVICE_TOKEN` | Token entered in Android app; can be reset from admin UI |
| `SHII_INTERNAL_TOKEN` | Plugin ↔ gateway token |
| `SHII_STT_MODEL` | faster-whisper model |
| `SHII_TTS_ENABLED` | Enable local Piper TTS |
| `SHII_TTS_VOICE` | Active Piper voice ID |
| `SHII_TTS_VOICES_DIR` | Folder with `*.onnx` + `*.onnx.json` voices |

## Smoke tests

```bash
systemctl --user stop shii-gateway
cd /root/projects/project-shii
.venv/bin/python scripts/smoke_test.py
systemctl --user start shii-gateway
```

## License

Project Shii is licensed under the **Apache License 2.0**. See [`LICENSE`](LICENSE) and [`NOTICE`](NOTICE).

Apache 2.0 was chosen over MIT because it is permissive and open-source, includes an explicit patent grant, and is safe for a project that may later integrate third-party Android/Compose components.

## Public repository hygiene

- Secrets live only in `.env` (gitignored); never commit `.env`.
- The public source uses placeholder hostnames such as `shii.example.com`; real domains and server IPs belong in local deployment configuration only.
- Use `shii.example.com` in docs/examples; configure the real domain in the Android app and in your private server environment.
