# SoniaLink

**Phone bridge for your Muse agent.**

SoniaLink lets your Muse agent use your Android phone — open apps, tap, type, read the screen, take screenshots, handle notifications, files, camera, calls and more — from any network. No ADB, no USB cable, no same-Wi-Fi requirement.

> SoniaLink is an open-source community project. It is **not** an official Muse app.

## How it works

```
Your Muse agent  ──E2E ciphertext──▶  Relay (sees nothing readable)  ──E2E ciphertext──▶  SoniaLink on your phone
```

- **End-to-end encrypted.** Every command and response is sealed with AES-256-GCM. The relay and the network only ever see ciphertext, code hashes and routing metadata.
- **One-time pairing.** The app shows a 6-digit code (5-minute life, 5 tries). Pairing exchanges ECDH P-256 keys and hands your agent a bridge token over the encrypted channel. After that, the relay just keeps the connection.
- **Always connected.** The phone holds a WebSocket to the relay and reconnects automatically (watchdog included) on Wi-Fi or mobile data.
- **You stay in control.** Turn the Accessibility service OFF and all access stops instantly. Banking and payment apps are blocked in code. The bridge can never unlock your phone.

## Quick start

### 1. Install the app (Android 11+)

Open this repository in Android Studio and Run ▶, or install a release APK if one is published. Then in the app's **Setup** tab turn everything ON:

- Accessibility service (SoniaLink Bridge)
- Notification access
- Battery: Unrestricted
- Modify system settings
- All-files access
- Grant phone permissions

### 2. Connect your Muse agent

Send your Muse agent this link and say: **"Follow these instructions. When you are ready, ask me for the 6-digit code."**

**https://gist.github.com/SohaibKhaliq/e4455ab32c5037eaf4a1433b81ebd51f**

The gist contains clean agent instructions plus the reference client. Your agent prepares itself, asks you for the code from **Pairing → Start pairing**, pairs over end-to-end encryption, and introduces itself with its name and picture. Nothing else is needed from you.

### 3. Relay

The app connects through its built-in relay at `wss://relay.zentacode.com/ws` automatically — there is no relay switch or URL field in the app. The relay only forwards end-to-end encrypted traffic.

## Configure with your Muse agent

You need: the SoniaLink app on your phone (Setup all ON), and your Muse agent with Node.js 18+ available.

1. **Send your agent the gist link** and say: "Follow these instructions. When you are ready, ask me for the 6-digit code." — https://gist.github.com/SohaibKhaliq/e4455ab32c5037eaf4a1433b81ebd51f
2. **Pair.** Your agent prepares itself from the gist (instructions + reference client), then asks for the code. In the app: **Pairing → Start pairing**. Send the 6-digit code to your agent in chat; it pairs over end-to-end encryption (ECDH P-256 → HKDF-SHA256 → AES-256-GCM) and introduces itself with its name and picture. The app header and the on-screen cursor then show your agent's name and picture.
3. **Use it.** Ask your agent to do things on your phone ("open WhatsApp and read my last message"). Commands travel E2E-encrypted through the relay from any network.

The same instructions and client also live in this repo under [`agent/`](agent/) for reference.

### Switch to a different agent

In the app: **Pairing → Disconnect agent**. This wipes the pairing keys, tokens and agent profile on the phone, and the relay stops routing the old agent immediately. Then **Start pairing** again and give the new code to the new agent. One phone pairs with one agent at a time.

### Relay choice

The app connects to its built-in relay (`wss://relay.zentacode.com/ws`) automatically — there is no relay switch or URL field in the app. Self-hosters can point the app at their own relay by changing `DEFAULT_URL` in `RelayClient.kt` and setting `SONIALINK_RELAY=https://your-relay` for the client.

## Safety controls in the app

- **Pause agent** (Home): instantly refuses every agent command (HTTP 423) while keeping the pairing intact.
- **Agent permissions** (Setup): per-capability switches for SMS, Calls, Files, Camera & mic, Notifications — off means the bridge refuses those commands (HTTP 403).
- **Blocked apps** (Setup): a Settings-style list of your installed apps with toggles. **Banking and payment apps are always blocked by default** — detected by package and app name, for any country or region — and cannot be unblocked.
- **Connection notification**: while an agent is connected, a persistent notification shows which agent is connected, with a Pause/Resume action. It can be turned off in Setup.
- **Agent identity**: the app header and the on-screen cursor show the connected agent's own name and round profile picture — never a generic placeholder.
- **Appearance**: light, dark, or system-default theme in the app's icon palette.
- **Stats**: commands today, data today, and last-command latency on the Home screen.

## What your agent can do

UI automation (tree, find, tap, long-press, swipe, drag, pinch, type, global keys, screenshots with an on-screen agent cursor), apps (list/launch), notifications (list/dismiss/reply), files, camera photo/video, audio recording, TTS, clipboard, volume/brightness/flashlight, contacts, calendar, SMS, calls, alarms, location — the full phone, within Android's rules.

## Honest limits

- No lock-screen PIN/pattern bypass; `FLAG_SECURE` screens may be unreadable.
- No root-level features; silent APK installs/permission grants need Shizuku/device-owner/root.
- No real-time voice inside SIM calls (Android blocks call-audio access for apps).
- Requires Android 11 or newer (screenshots use the API 30+ Accessibility API).

## Repository layout

- `app/` — Android app module (Kotlin, minSdk 30); open this repository root in Android Studio
- `agent/` — instruction set + reference client for Muse agents

## License

MIT. Use it, fork it, improve it.
