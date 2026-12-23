# Project Shii — Technical Specification v0.1

**Status:** Phase 0 local implementation complete (see `README.md`); Cloudflare hostname/Access policy pending
**Date:** 2026-12-23  
**Owner:** Licia  
**Server:** Toshiba Portege Z30-C — i7-6600U, 16 GB RAM, 2C/4T, Linux, Hermes gateway active  
**Phone:** Infinix GT 30 Pro (X6873), Android 16 / XOS, 8 GB RAM, 256 GB storage  
**Name:** Project Shii — *System Handling Interpretation Interface*  
**Wake word:** “Hello Shii” (later also test “Hi Shii” and “Halo Shii”)

---

## 1. Goal

Build a personal Android assistant with a Google Assistant-like interaction model:

- Voice input and spoken replies, free/local where possible.
- Tap the floating “eye” to speak, type, or ask about the screen.
- Open apps and deep links on the phone.
- Light UI automation: open a WhatsApp chat by contact name, read visible messages, send a message.
- Later: screen understanding, region search (“Circle to Search” equivalent), safe shopping flows, laptop control.

The assistant is **Project Shii**, powered by the existing Hermes gateway on the laptop server. The Android app is the face, ears, eyes, and hands; Hermes is the brain and memory.

## 2. Hard decisions

1. **Hermes stays on the server.** Do not run Hermes in Termux on Android for this project.
2. **Custom Android app** in Kotlin + Jetpack Compose. Do not fork the official Hermes Mobile app and do not reverse-engineer Google Assistant.
3. **No root** for the main build. Use Android’s Assistant role, overlay permission, AccessibilityService, and MediaProjection/Accessibility screenshot APIs.
4. **Phone does not use Tailscale for Shii.** Cloudflare WARP and Tailscale are both Android `VpnService`s and cannot be active together. Use a Cloudflare Tunnel + Cloudflare Access service token + outbound WebSocket from the phone. Keep Tailscale for laptop/admin access.
5. **Voice is local/free:** server-side faster-whisper for STT, Android TTS first, optional Piper later. No paid voice API.
6. **Human confirmation before payment.** Agent may prepare an order, but must stop before paying.

## 3. Architecture

```text
┌──────────── ANDROID: Shii app ─────────────┐
│ Eye overlay + assistant bottom sheet       │
│ Default assistant / VoiceInteractionService│
│ Voice: record, TTS, optional KWS           │
│ AccessibilityService: UI tree + gestures   │
│ Screenshot + region crop                   │
│ Outbound WebSocket client                  │
└──────────────────────┬─────────────────────┘
                       │ WSS over HTTPS
                       │ Cloudflare Tunnel + Access service token
                       ▼
┌──────────── SERVER: Shii Gateway ──────────┐
│ Public listener :9130                      │
│  /ws/phone, /api/chat, /stt, /vision       │
│ Internal listener :9131                    │
│  /rpc/phone — only Hermes plugin calls     │
│ Auth, rate limit, logs, session mapping    │
└──────────┬──────────────────────┬──────────┘
           │                      │
           ▼                      ▼
┌────────────────────┐   ┌─────────────────────┐
│ Hermes API :8642   │   │ Vision model         │
│ Hermes gateway     │   │ via 9router / NVIDIA │
│ memory + skills    │   │ minimax m3.1 flash   │
└─────────┬──────────┘   └─────────────────────┘
          │
          ▼
┌────────────────────┐
│ Hermes plugin      │
│ phone_bridge       │──── calls :9131/rpc/phone
└────────────────────┘
```

### Why a Shii Gateway?

- Phone only makes **outbound** connections, so no inbound port is opened on the phone or server.
- Hermes API key stays on the server; the phone only holds a Shii device token + Cloudflare service token.
- The gateway gives one stable contract for chat, voice, vision, and phone RPC.
- If Tailscale is used later for laptop nodes, it does not affect the phone path.

## 4. Networking and authentication

### WARP + Tailscale conflict

Android permits only one active `VpnService`; Cloudflare WARP and Tailscale cannot both be active as VPNs. Split-tunneling WARP does not solve this. Therefore:

- **Phone → Shii Gateway:** Cloudflare Tunnel hostname, e.g. `shii.<domain>` → `http://127.0.0.1:9130`.
- **Access control:** Cloudflare Access application with a **Service Auth** policy and a service token. The Android app sends `CF-Access-Client-Id` and `CF-Access-Client-Secret` headers over HTTPS/WSS.
- **App auth:** separate long-lived device token, stored in Android Keystore; sent as `Authorization: Bearer <token>`. Rotatable.
- **Internal RPC:** Shii Gateway listens on `127.0.0.1:9131` for the Hermes plugin only. Cloudflare Tunnel points only to `:9130`, never to `:9131`.
- **No public port** is opened on the router. Cloudflared remains an outbound tunnel.
- **Tailscale** stays for laptop/desktop administration and later laptop node control. It is not required for the phone.

### Optional alternative

If Tailscale is mandatory for the phone, run a Tailscale exit node on the server with Cloudflare WARP as its internet egress. The phone would use Tailscale only. This is more complex, adds latency, and is not recommended for v1.

## 5. Voice stack

### STT

- **faster-whisper** on the server, multilingual model.
- Start with `base` or `small`, `int8`, CPU. Benchmark on the i7-6600U before deciding.
- Server constraints observed: 4 threads, 15 GB RAM total with about 3–4 GB available, no swap. Do **not** load a large local LLM. Use `base` if `small` causes memory pressure.
- App records 16 kHz mono audio, encodes WAV/Opus, uploads to `POST /stt`.
- Response: `{ "text": "...", "language": "id|en", "confidence": ... }`.
- Language auto-detect; user may force `id` or `en` in settings.
- Fallback: Android `SpeechRecognizer` when server STT is unreachable.

### TTS

- **Android `TextToSpeech`** first: free, on-device/OS engine, supports `id-ID` and `en-US` if voices installed.
- Choose voice by reply language.
- Optional later: **Piper** on the server for consistent voice; check Indonesian voice availability and quality.
- No ElevenLabs/OpenAI TTS in v1.

### Wake word “Hello Shii”

- Use **sherpa-onnx keyword spotting** on Android, English Gigaspeech model, with custom keywords:
  - `HELLO SHII`
  - `HI SHII`
  - optionally `HALO SHII` (test pronunciation; may need tuning or custom model).
- KWS runs locally; audio is not sent to the server until wake word fires.
- Android 16/XOS may keep the microphone privacy indicator visible and may kill background microphone services. This is expected; do not hide it.
- **v1 UX:** tap the eye or use the default-assistant gesture.  
- **v2:** foreground-service KWS, tested only while screen on/charging first; then test always-on with battery exemption.
- A true Google Assistant-level always-on hotword may require the system Assistant role / `HotwordDetectionService` and is OEM-dependent. Treat it as an experiment, not a v1 guarantee.

## 6. Android app

Suggested package: `dev.projectshii.assistant` (can change).

### Modules

| Module | Responsibility |
|---|---|
| `AssistantActivity` / `ShiiSession` | Bottom sheet, text input, chat transcript, suggestion chips, result cards |
| `EyeOverlayService` | Floating semi-transparent eye; drag; tap; long-press menu; foreground notification |
| `ShiiVoiceInteractionService` | Default assistant role integration; launches assistant session on assist gesture |
| `ShiiAccessibilityService` | UI tree snapshot, click by text/id, set text, gestures, global actions |
| `ScreenAccessManager` | Single gate for screen reads; drives eye state; logs reads |
| `ShiiWebSocketClient` | Outbound WSS to Shii Gateway; reconnect, heartbeat, RPC |
| `ShiiChatClient` | Streaming chat with Hermes; parse tool progress |
| `VoiceController` | AudioRecord, VAD, upload to `/stt`, TTS playback |
| `KwsController` | Optional sherpa-onnx wake-word listener |
| `VisionController` | Screenshot/region crop/upload to `/vision` |
| `PolicyEngine` | App allowlist, confirmation rules, auto-send allowlist |
| `SecretStore` | Keystore-backed tokens |

### Important permissions / declarations

- `RECORD_AUDIO`
- `SYSTEM_ALERT_WINDOW` (overlay)
- `BIND_ACCESSIBILITY_SERVICE` (declared service; user enables)
- `BIND_VOICE_INTERACTION` + `ROLE_ASSISTANT`
- `FOREGROUND_SERVICE`, `FOREGROUND_SERVICE_MICROPHONE`, `FOREGROUND_SERVICE_MEDIA_PROJECTION`
- `POST_NOTIFICATIONS`
- `QUERY_ALL_PACKAGES` or targeted `<queries>` for app launch
- `INTERNET`
- MediaProjection user consent if used

### Eye states

- **Closed:** idle; no UI tree reads, no screenshot.
- **Open:** Hermes is actively reading UI or screen.
- **Pulse / listening:** optional; recording.
- Tap: open assistant sheet (voice/keyboard/screen).
- Long press: quick menu (toggle screen monitoring, settings, stop).
- All reads must go through `ScreenAccessManager`; if the gate is off, services must not inspect content.

### Accessibility notes

- AccessibilityService can read the UI tree and perform clicks/gestures without root.
- Some apps use `FLAG_SECURE` or custom-drawn surfaces; screenshots may be blocked or UI tree sparse.
- User has disabled `FLAG_SECURE` on the phone. This increases screenshot coverage but also weakens banking/password-manager protection. Keep those apps outside the allowlist.
- Android may show its own screen-cast/privacy indicators; they cannot be hidden.

## 7. Shii Gateway API contracts

### Public endpoints (Cloudflare Tunnel → 127.0.0.1:9130)

- `GET /health` — authenticated health check.
- `POST /api/chat` — body `{ "session_id": "...", "text": "...", "language": "auto|id|en" }`; returns SSE stream. Proxies to Hermes API server `/v1/chat/completions` with `stream: true`; forwards `hermes.tool.progress` events.
- `POST /stt` — multipart audio; returns text + language.
- `POST /vision` — JSON `{ "image_base64": "...", "prompt": "...", "model": "..." }`; calls vision model through 9router/NVIDIA; returns text.
- `GET /ws/phone` — WebSocket for Android RPC.

### Internal endpoint (loopback only)

- `POST /rpc/phone` — body `{ "device_id": "...", "method": "...", "params": {...}, "timeout_ms": 15000 }`. Forwards over the phone WebSocket and waits for the matching response.

### WebSocket message shape

```json
{ "type": "request", "id": "r1", "method": "ui_snapshot", "params": { "include_screenshot": false } }
{ "type": "response", "id": "r1", "ok": true, "result": { "package": "com.whatsapp", "nodes": [] } }
{ "type": "event", "event": "eye_state", "data": { "state": "open" } }
```

### Phone RPC methods

| Method | Purpose |
|---|---|
| `get_state` | Foreground app/package, screen size, locked/unlocked, battery, network |
| `open_app` | Launch app by package or known alias |
| `open_url` | Open URL via Intent |
| `youtube_search` | Open YouTube search results for a query |
| `ui_snapshot` | Return simplified accessibility tree; optional screenshot |
| `ui_click` | Click by text, view id, node index, or coordinates |
| `ui_type` | Set text in focused field; fallback to accessibility action |
| `gesture` | Tap, swipe, long-press, drag via Accessibility `dispatchGesture` |
| `global_action` | Back, Home, Recents, Notifications |
| `screenshot` | Screenshot or crop; subject to permission and secure-window rules |
| `whatsapp_open_chat` | Open WhatsApp search, find contact, open chat |
| `whatsapp_read` | Read visible messages in current chat |
| `whatsapp_send` | Type and send a message (or return draft if confirmation required) |

## 8. Hermes integration

### Hermes API server

Currently the API server is not enabled. Phase 0 requires:

- `.env`:
  - `API_SERVER_ENABLED=true`
  - `API_SERVER_KEY=<random-secret>`
- Restart gateway; verify `127.0.0.1:8642` is listening.
- Keep API server on loopback; Shii Gateway is the only caller.
- Do not expose port 8642 through Cloudflared directly.

### Hermes plugin `phone_bridge`

Register tools that call Shii Gateway `:9131/rpc/phone`:

- `phone_get_state`
- `phone_open_app`
- `phone_open_url`
- `phone_youtube_search`
- `phone_ui_snapshot`
- `phone_ui_click`
- `phone_ui_type`
- `phone_gesture`
- `phone_screenshot`
- `phone_whatsapp_open_chat`
- `phone_whatsapp_read`
- `phone_whatsapp_send`

Add skills:

- `android-youtube`: search, select result, open channel/video with fallbacks.
- `android-whatsapp`: open chat, verify contact title, read visible messages, send with policy.
- `android-shopping`: cart/address preparation; stop before payment.

### Chat flow

1. App sends text to `POST /api/chat`.
2. Shii Gateway calls Hermes `/v1/chat/completions` with `stream: true`, session header, server-held API key.
3. Hermes returns text and `hermes.tool.progress` events.
4. Tool calls go to `phone_bridge` → `:9131` → phone WebSocket.
5. Phone executes and returns result; Hermes continues until final answer.
6. App speaks final answer and shows a result card.

## 9. Vision and region search

- Primary model: `minimax m3.1 flash` through 9router/NVIDIA free API. Verify vision capabilities in 9router before wiring.
- Keep vision separate from Hermes’s main model; the main chat model may not be multimodal.
- Flow:
  1. User taps eye → “Lihat layar” or “Cari di layar”.
  2. App captures screenshot or asks user to drag a region.
  3. App sends base64 image + prompt to `POST /vision`.
  4. Shii Gateway calls the vision model; returns description/answer.
  5. App shows result + optionally sends the description to Hermes for follow-up.
- If screenshots are blocked or UI tree is enough, prefer the accessibility tree; cheaper and more private.
- Flag: region search is a feature inspired by Circle to Search; do not copy Google branding/assets.

## 10. WhatsApp automation

### v1 flow

- `whatsapp_open_chat(name)`:
  1. Launch WhatsApp (`com.whatsapp`).
  2. Open search.
  3. Type contact name.
  4. Wait for results.
  5. If exactly one clear match, open it; if ambiguous, return candidates and ask user.
  6. Verify chat title matches requested contact before any send.
- `whatsapp_read`:
  - Dump visible message nodes; return sender/text/preview.
  - Scrolling to older messages only when requested.
  - Incoming vs outgoing direction may require layout heuristics; do not claim full history accuracy in v1.
- `whatsapp_send`:
  - Default: draft + **confirmation step** (app shows recipient and message; user confirms).
  - If the user explicitly says “langsung dikirim”, Shii asks once: “Apakah dikirim sekarang?” and sends after the user agrees.
  - Optional allowlist for trusted contacts with auto-send.
  - Never auto-send to a contact that was not explicitly resolved and verified.
  - No bulk messaging, spam, or unsolicited messages.
- If WhatsApp is locked/needs unlock, stop and ask user.

### Alternative / later

Hermes already has a WhatsApp gateway (Baileys). For structured send/read and history, a dedicated bridge could be more reliable than UI automation, but it is an unofficial API and carries ban/privacy risk. Keep v1 UI-based; evaluate a hybrid later.

## 11. Shopping safety

- Agent may search, add to cart, and fill address.
- Stop before “Buat Pesanan” / “Place Order” / payment.
- User confirms in app; no stored CVV; no auto-pay in v1.
- Merchant allowlist and max-price limit.
- Check merchant terms; some sites prohibit automation.

## 12. Security and privacy

- No root for production.
- Screen access is gated by eye state and logged locally.
- Package allowlist for automation; exclude banking, password managers, OTP screens.
- Disabling `FLAG_SECURE` is a deliberate tradeoff; keep sensitive apps out of automation.
- Tokens in Android Keystore; no tokens in logs or prompts.
- Cloudflare sees TLS metadata; app-level device auth protects control. Optional later: app-level E2EE for sensitive RPC.
- Confirm external side effects: send message, purchase, delete, call, post.
- Redact message content from logs; keep chat memory policy explicit.
- Rate-limit Shii Gateway; lock out repeated failed auth.
- Keep Cloudflare Access service token scoped to the Shii hostname only.

## 13. Phases and acceptance

### Phase 0 — Foundation
- Enable Hermes API server on loopback; verify `/v1/chat/completions`.
- Add Cloudflare Tunnel hostname `shii.<domain>` → `127.0.0.1:9130` with Access service token.
- Create Shii Gateway skeleton with `/health`, `/ws/phone`, `/api/chat`.
- Create Hermes plugin `phone_bridge` skeleton.
- Acceptance: phone test client can connect over WARP, authenticate, chat through Hermes.

### Phase 1 — Assistant shell
- Android app: eye overlay, assistant sheet, text chat, TTS, default assistant role.
- Server STT endpoint; app voice recording + upload; bilingual auto-detect.
- Acceptance: tap eye → speak Indonesian/English → Hermes answers → TTS speaks.

### Phase 2 — Phone bridge and light automation
- AccessibilityService snapshot/click/type/gesture.
- intents/open app/open URL/YouTube search.
- WhatsApp open chat, read visible messages, draft/send with confirmation.
- Acceptance: “Buka YouTube dan cari …”, “Buka chat X lalu kirim …”, “Lihat pesan dari X” work under controlled conditions.

### Phase 3 — Wake word and vision
- sherpa-onnx KWS “Hello Shii”.
- Screenshot + vision endpoint + region search.
- Acceptance: wake word triggers local only; eye shows state; vision result appears.

### Phase 4 — Safe shopping and laptop
- Shopping skill with cart + confirmation gate.
- Laptop Hermes Desktop/computer_use node.

## 14. Server constraints and cautions

- CPU: i7-6600U, 2 cores / 4 threads; no NVIDIA GPU.
- RAM: ~15 GB total, only ~3–4 GB currently available; **no swap**.
- Disk: 51 GB total, 11 GB free at inspection.
- Use `base` faster-whisper first; measure latency and memory. Do not run local LLM.
- Clean Docker/CasaOS/log caches before adding STT dependencies.
- Keep Hermes gateway and Shii Gateway as separate services; avoid blocking the gateway event loop with CPU-heavy STT.
- If faster-whisper competes with Hermes for RAM, move STT to a small separate service with CPU limits or use Android-side STT fallback.

## 15. Open decisions before coding

1. Build order: Phase 1 (assistant shell/voice/eye) first, or Phase 2 (phone bridge) first? Recommended: Phase 0 → Phase 1 → Phase 2.
2. WhatsApp send policy: default confirmation, or auto-send for allowlisted contacts?
3. Cloudflare Access service token: approved? (Required for the WARP-compatible path.)
4. Package name and app label: `dev.projectshii.assistant` / “Shii”?
5. Wake word scope: “Hello Shii” only, or also “Hi Shii” / “Halo Shii” tested from day one?
6. Vision model ID in 9router/NVIDIA: exact model name to use for `/vision`.
