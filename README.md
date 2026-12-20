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

## Copy-paste: configure your Muse agent

Copy everything inside the block below and paste it into your Muse agent's chat. Then open the SoniaLink app → **Pairing → Start pairing** and send your agent the 6-digit code. It will pair, introduce itself with its name and picture, and be able to use your phone.

````text
You are going to connect to my Android phone through SoniaLink, an end-to-end encrypted phone bridge. Follow these instructions exactly.

WHAT SONIALINK IS
- An Android app (Accessibility-based) that lets you use my phone: UI tree, taps, typing, screenshots, apps, notifications, files, camera, calls, SMS, and more.
- Transport: my phone holds a WebSocket to a relay (default https://relay.zentacode.com). You send HTTPS requests to the relay; everything is sealed with AES-256-GCM end-to-end. The relay sees only ciphertext and hashes.

SETUP
1. Save the Node.js client at the end of this block as sonialink-client.js (Node 18+, no dependencies).
2. I will send you a 6-digit pairing code from the app (Pairing tab). Run:
   node sonialink-client.js pair <CODE> "<your agent name>" <avatar.jpg>
   Use your own display name and a small avatar image of yourself (JPEG/PNG). The phone shows your name and picture in the app header and as the on-screen cursor, so I can see who is driving my phone. If you have no avatar file, omit it and send your profile later with the profile command.
3. Pairing stores keys in sonialink-key.json (mode 0600). Never paste its contents in chat.

CRYPTO (implemented in the client; do not reinvent)
- ECDH P-256 keypair; codeHash = SHA-256(code) hex.
- POST /pair {codeHash, vmPub (base64 uncompressed point), agentName, avatarB64} -> returns {token (relay token), deviceId, phonePub, iv, ct}.
- Session key = HKDF-SHA256(ECDH(shared), salt = deviceId UTF-8, info = "sonialink-e2e-v1", L = 32).
- Decrypt {iv, ct} with AES-256-GCM (AAD = deviceId bytes, tag = last 16 bytes of ct) to get {token} (bridge token).
- Commands: POST /cmd with header x-relay-token, body = AES-256-GCM envelope of {token, method, path, query:{}, body:{}}. query and body MUST be JSON objects, not strings. Response envelope decrypts to {status, mime, bodyB64}.

USING THE PHONE
- Health:        node sonialink-client.js cmd GET /health
- Read screen:   node sonialink-client.js cmd GET /ui
- Screenshot:    node sonialink-client.js screenshot out.jpg
- Tap:           node sonialink-client.js cmd POST /tap '{"text":"Settings"}'  (or {"x":540,"y":1200} or {"id":"..."})
- Type:          node sonialink-client.js cmd POST /type '{"text":"hello"}'
- Keys:          node sonialink-client.js cmd POST /key '{"key":"BACK"}'  (BACK, HOME, RECENTS, NOTIFICATIONS, ...)
- Open app:      node sonialink-client.js cmd POST /launch '{"package":"com.whatsapp"}'
- Scroll/swipe:  POST /scroll {"direction":"down"}, POST /swipe {"x1":..,"y1":..,"x2":..,"y2":..}
- Notifications: GET /notifications; Files: /files list/read/write; Camera: /camera photo; more routes exist (apps, contacts, calendar, sms, call, alarm, volume, brightness, flashlight, clipboard, location).
- Update your profile anytime: node sonialink-client.js profile "<name>" avatar.jpg

RULES
- Banking/payment apps are blocked in the app. The bridge cannot unlock the phone.
- If commands return "phone offline", wait and retry — the phone reconnects automatically. If Accessibility is off, the app tells me to turn it on; you cannot bypass that.
- Confirm with me before sending messages, paying, or deleting anything.
- I can disconnect you anytime from the app (Pairing -> Disconnect agent); after that, pairing must be redone with a fresh code.

CLIENT CODE (save as sonialink-client.js)
// SoniaLink reference client for Muse agents (Node.js 18+, no dependencies).
//
// Usage:
//   node sonialink-client.js pair <6-digit-code> [agentName] [avatar.jpg]
//   node sonialink-client.js cmd GET /health
//   node sonialink-client.js cmd POST /tap '{"text":"Settings"}'
//   node sonialink-client.js screenshot out.jpg
//   node sonialink-client.js profile <agentName> [avatar.jpg]
//
// Keys are stored in ./sonialink-key.json (mode 0600). Never paste its
// contents in chat. Set SONIALINK_RELAY to use your own relay.

const crypto = require("crypto");
const fs = require("fs");

const RELAY = (process.env.SONIALINK_RELAY || "https://relay.zentacode.com").replace(/\/$/, "");
const KEYFILE = process.env.SONIALINK_KEYFILE || "sonialink-key.json";

function loadKey() {
  return JSON.parse(fs.readFileSync(KEYFILE, "utf8"));
}
function sessionKey(k) {
  const e = crypto.createECDH("prime256v1");
  e.setPrivateKey(Buffer.from(k.privateKey, "base64"));
  const shared = e.computeSecret(Buffer.from(k.phonePub, "base64"));
  return Buffer.from(crypto.hkdfSync(
    "sha256", shared, Buffer.from(k.deviceId), Buffer.from("sonialink-e2e-v1"), 32));
}
function enc(key, deviceId, obj) {
  const iv = crypto.randomBytes(12);
  const c = crypto.createCipheriv("aes-256-gcm", key, iv);
  c.setAAD(Buffer.from(deviceId));
  const ct = Buffer.concat([c.update(JSON.stringify(obj), "utf8"), c.final(), c.getAuthTag()]);
  return { iv: iv.toString("base64"), ct: ct.toString("base64") };
}
function dec(key, deviceId, env) {
  const raw = Buffer.from(env.ct, "base64");
  const d = crypto.createDecipheriv("aes-256-gcm", key, Buffer.from(env.iv, "base64"));
  d.setAAD(Buffer.from(deviceId));
  d.setAuthTag(raw.subarray(raw.length - 16));
  return JSON.parse(Buffer.concat([d.update(raw.subarray(0, raw.length - 16)), d.final()]).toString());
}
async function post(path, body, headers = {}) {
  const r = await fetch(RELAY + path, {
    method: "POST",
    headers: { "content-type": "application/json", ...headers },
    body: JSON.stringify(body),
  });
  return r.json();
}

async function pair(code, agentName, avatarPath) {
  const e = crypto.createECDH("prime256v1");
  e.generateKeys();
  const codeHash = crypto.createHash("sha256").update(code).digest("hex");
  const body = { codeHash, vmPub: e.getPublicKey().toString("base64") };
  if (agentName) body.agentName = agentName;
  if (avatarPath) body.avatarB64 = fs.readFileSync(avatarPath).toString("base64");
  const r = await post("/pair", body);
  if (!r.ok) throw new Error("pairing failed: " + JSON.stringify(r));
  const k = {
    deviceId: r.deviceId,
    privateKey: e.getPrivateKey().toString("base64"),
    phonePub: r.phonePub,
    relayToken: r.token,
  };
  const inner = dec(sessionKey(k), k.deviceId, { iv: r.iv, ct: r.ct });
  k.token = inner.token;
  fs.writeFileSync(KEYFILE, JSON.stringify(k), { mode: 0o600 });
  console.log("paired with device", k.deviceId);
}

async function cmd(method, path, body = {}) {
  const k = loadKey();
  const key = sessionKey(k);
  const env = enc(key, k.deviceId, { token: k.token, method, path, query: {}, body });
  const r = await post("/cmd", env, { "x-relay-token": k.relayToken });
  if (!r.ok || !r.ct) throw new Error("relay error: " + JSON.stringify(r));
  const inner = dec(key, k.deviceId, r);
  return Buffer.from(inner.bodyB64, "base64");
}

(async () => {
  const [op, a, b, c] = process.argv.slice(2);
  if (op === "pair") await pair(a, b, c);
  else if (op === "cmd") console.log((await cmd(a, b, c ? JSON.parse(c) : {})).toString());
  else if (op === "screenshot") fs.writeFileSync(a || "screenshot.jpg", await cmd("GET", "/screenshot"));
  else if (op === "profile") {
    const body = { name: a || "" };
    if (b) body.avatarB64 = fs.readFileSync(b).toString("base64");
    console.log((await cmd("POST", "/agent-profile", body)).toString());
  } else console.log("usage: pair|cmd|screenshot|profile — see header comment");
})().catch((e) => { console.error(e.message); process.exit(1); });

````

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
