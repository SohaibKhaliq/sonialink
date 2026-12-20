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

### 2. Give your agent the instruction set

Paste [`agent/AGENT-INSTRUCTIONS.md`](agent/AGENT-INSTRUCTIONS.md) to your Muse agent and say: **"Pair with my phone."** The app's **Pairing** tab will show a code — send it to your agent in chat. Done.

### 3. Relay

The app connects through a relay at `wss://relay.zentacode.com/ws` (configurable in **Setup → Relay**). The relay only forwards end-to-end encrypted traffic.

## Configure with your Muse agent

You need: the SoniaLink app on your phone (Setup all ON), and your Muse agent with Node.js 18+ available.

1. **Give your agent the instructions.** Paste [`agent/AGENT-INSTRUCTIONS.md`](agent/AGENT-INSTRUCTIONS.md) into your Muse agent's chat. It contains the full protocol: pairing, E2E crypto (ECDH P-256 → HKDF-SHA256 → AES-256-GCM), the command format, and safety rules.
2. **Give your agent the client.** [`agent/sonialink-client.js`](agent/sonialink-client.js) is a dependency-free Node.js reference client your agent can copy and run:
   - `node sonialink-client.js pair <code> "<agent name>" avatar.jpg` — pairs and stores keys in `sonialink-key.json` (mode 0600).
   - `node sonialink-client.js cmd GET /health` — sends an encrypted command.
   - `node sonialink-client.js screenshot out.jpg` — saves a phone screenshot.
   - `node sonialink-client.js profile "<agent name>" avatar.jpg` — updates the name/picture shown in the app.
3. **Pair.** In the app: **Pairing → Start pairing**. Send the 6-digit code to your agent in chat; it runs the `pair` command with its name and avatar. The app header and the on-screen cursor then show your agent's name and picture.
4. **Use it.** Ask your agent to do things on your phone ("open WhatsApp and read my last message"). Commands travel E2E-encrypted through the relay from any network.

### Switch to a different agent

In the app: **Pairing → Disconnect agent**. This wipes the pairing keys, tokens and agent profile on the phone, and the relay stops routing the old agent immediately. Then **Start pairing** again and give the new code to the new agent. One phone pairs with one agent at a time.

### Relay choice

The app defaults to `wss://relay.zentacode.com/ws`. If you run your own relay, set its `wss://…/ws` URL in the app under **Setup → Relay**, and set `SONIALINK_RELAY=https://your-relay` for the client.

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
