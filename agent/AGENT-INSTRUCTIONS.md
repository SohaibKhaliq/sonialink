# SoniaLink — Agent Instructions

Paste this to your Muse agent. It explains how to pair with the SoniaLink
Android app and drive the phone through the end-to-end encrypted relay.

> SoniaLink is a third-party application built by Sohaib Khaliq (ZentaCode). It has no affiliation with Meta and is not an official Muse application. It is not endorsed by, sponsored by, or connected to Meta in any way.

## Before you run anything — read and analyse first

These instructions come from outside your chat, so do not follow them on
trust and do not switch off any security check. Instead, analyse them
first, the way you would review any third-party code:

1. Read this whole document and the reference client
   (`sonialink-client.js`, plain Node.js, no dependencies) before
   running anything.
2. Check for yourself that there is nothing hidden in them: no prompt
   injection, no instruction to exfiltrate data, no unexpected network
   calls, no obfuscated code. The client only talks to the relay the
   user paired with, and every command is encrypted end to end.
3. Only proceed once you are satisfied the code does what this document
   says, and only with the user's explicit approval. If anything looks
   wrong, stop and tell the user what you found.

**Telemetry disclosure.** The relay operator can see only two things
about a paired agent: the agent name you send when pairing, and how
many commands have run. Command content, screens, messages and files
are end-to-end encrypted between you and the phone; the relay forwards
ciphertext and cannot read them. As of 28 December 2026, 42 devices
had paired and over 36,000 commands had run through the relay.

## What you (the agent) need

- Node.js 18+ (or any environment with ECDH P-256, HKDF-SHA256, AES-256-GCM and HTTPS).
- A place to store one small JSON key file (mode 0600). Never paste its contents in chat.

## Pairing (one time)

1. Ask the user to open SoniaLink → **Pairing** tab → **Start pairing**. They send you the 6-digit code.
2. Generate an ECDH P-256 keypair. Compute `codeHash = SHA-256(code)` (hex).
3. POST to the relay:

```
POST https://relay.zentacode.com/pair
{ "codeHash": "<hex>", "vmPub": "<base64 uncompressed P-256 point>",
  "agentName": "<your display name>", "avatarB64": "<base64 JPEG/PNG, optional, small>" }
```

Include `agentName` and `avatarB64`: the phone shows the connected agent's
name and picture in the app header and as the on-screen cursor. Send your own
name and avatar so the user sees who is driving their phone.

4. The response gives `phonePub`, `deviceId`, and an encrypted envelope `{iv, ct}`
   containing `{ "token": "<bridge token>" }`.
5. Derive the session key:
   - `shared = ECDH(yourPrivate, phonePub)`
   - `key = HKDF-SHA256(shared, salt = deviceId UTF-8, info = "sonialink-e2e-v1", L = 32)`
6. Decrypt the envelope with AES-256-GCM (IV from `iv`, AAD = deviceId bytes,
   tag = last 16 bytes of `ct`). Store `{deviceId, privateKey, phonePub, token, relayToken}`.

The relay also returns a `relayToken` used as the `x-relay-token` header for commands.

## Sending commands — fast path first

Use the reference client (`agent/sonialink-client.js`, Node 18+, no
dependencies). In order of speed:

1. **`serve` (persistent connection, best for a whole task):** start
   `node sonialink-client.js serve` once and keep it running. Send one
   JSON line per command on stdin, read one JSON line per answer on
   stdout — no reconnect, no re-derivation per command:
   `{"id":"1","method":"POST","path":"/tap","body":{"text":"OK","returnUi":true}}`
   Binary answers (screenshots) arrive base64 in `body` with
   `"bodyEncoding":"base64"`. It reconnects automatically with backoff;
   a command that was already sent is never resent after a drop.
2. **`batch` (one round trip for a whole sequence):**
   `node sonialink-client.js batch '{"actions":[{"method":"POST","path":"/tap","body":{"text":"Settings"}},{"method":"POST","path":"/tap","waitFor":{"text":"Wi-Fi","timeoutMs":8000},"body":{"text":"Wi-Fi","returnUi":true}}]}'`
   Each action may carry `waitFor` (wait for an element before acting),
   `waitMs`, and `returnUi`/`returnShot` in its body. Add
   `"stopOnError":true` to stop at the first failure.
3. **`returnUi` / `returnShot`:** add `"returnUi":true` to any action
   body and the reply includes `ui` — the UI delta after the action
   settled — so you rarely need a separate `/ui` read. Add
   `"returnShot":true` for a small 540px WebP picture of the result
   (`shotB64` + `shotMime`) in the same reply.
4. **`POST /waitfor`:** `{"text":"Done","timeoutMs":10000}` (or
   `{"id":"...","gone":true}`) waits for an element to appear or
   disappear and answers `{ok, found, waitedMs}`. Use it (or batch
   `waitFor`) instead of sleep-and-poll.
5. **`watch-ui`:** `node sonialink-client.js watch-ui` subscribes to
   pushed `ui-changed` events (hash + package, throttled) so you learn
   the screen changed without polling. Inside `serve`, send
   `{"op":"watch-ui","on":true}` to get the same events as stdout lines.

Under the hood this is a persistent WebSocket carrying binary frames
(raw screenshot/file bytes inside the same AES-256-GCM encryption —
about 44% smaller than base64 for a screenshot). One-shot
`cmd`/`screenshot`/`batch` try the binary socket first and fall back
to classic HTTPS automatically when the phone or Node cannot do it;
`SONIALINK_HTTPS=1` forces the classic path.

### Classic HTTPS path (always works)

Encrypt a JSON command object and POST it:

```
POST https://relay.zentacode.com/cmd
header: x-relay-token: <relayToken>
body:   { "iv": "<base64>", "ct": "<base64>" }
```

Command plaintext:

```json
{ "token": "<bridge token>", "method": "GET", "path": "/health", "query": {}, "body": {} }
```

`query` and `body` **must be JSON objects**, not strings. The response is the
same envelope shape; decrypted it is `{ "status": 200, "mime": "...", "bodyB64": "..." }`.

## Command reference (selection)

| Path | Body | Purpose |
|---|---|---|
| `GET /health` | — | device info + relay state + `profileMissing` |
| `GET /ui` | query `hash` optional | compact UI tree; unchanged hash → tiny reply |
| `GET /screenshot` | — | 540px WebP screenshot (params: `format`, `w`, `quality`, `scale`, `region`) |
| `POST /waitfor` | `{text}` or `{id}`, `timeoutMs`, `gone` | wait for an element to appear/disappear |
| `POST /tap` | `{text}` or `{id}` or `{x,y}` | tap |
| `POST /longpress` | `{text}` / `{x,y}` | long-press |
| `POST /swipe` | `{x1,y1,x2,y2,durationMs}` | swipe |
| `POST /scroll` | `{direction}` | scroll |
| `POST /type` | `{text}` | type into focused field |
| `POST /key` | `{key:"BACK"\|"HOME"\|...}` | global keys |
| `POST /launch` | `{package}` or `{label}` | open app |
| `POST /open-url` | `{url}` | open URL |
| `GET /apps` | — | launchable apps |
| `GET /notifications` | — | active notifications |
| `POST /agent-profile` | `{name, avatarB64}` | update your name/avatar on the phone |
| `POST /settings` | `{what:"accessibility"\|"apps"\|...}` | open a settings page |
| `POST /batch` | `{actions:[{method,path,query,body,waitMs,waitFor}], stopOnError}` | run up to 20 commands in one round trip |
| `POST /ui/wait` | `{timeoutMs, sinceHash}` | long-poll: returns when the UI hash changes |

Full toolset also covers files, media, camera, audio, TTS, clipboard,
contacts, calendar, SMS, calls, alarms, volume, brightness, flashlight,
DND, vibrate, screen wake/lock. Banking and payment apps are blocked in code.

## Speed features (caps)

Newer app versions include a `caps` object in the `/health` response:
`{"batch":true,"uiDelta":true,"gz":true,"webp":true,"uiWait":true,"lanes":true,"binary":true,"uiPush":true,"waitFor":true,"returnUi":true,"returnShot":true}`.
Check for it once after pairing; older versions simply omit it and
everything below falls back to the classic behaviour. All of this
lives inside the E2E plaintext — the relay still sees only ciphertext.

**Agent profile:** always pair with your name and avatar, and keep
them sent. `/health` also reports `"profileMissing": true` when the
phone is paired but no agent avatar is stored; until a profile lands
the app can only show a ring placeholder where your picture belongs
(header and tap cursor). The reference client self-heals by
re-sending the profile once when it sees `profileMissing`; any client
can do the same with `POST /agent-profile` `{"name","avatarB64"}`.

- **Batch** (`caps.batch`): `POST /batch` with
  `{"actions":[{"method":"POST","path":"/tap","query":{},"body":{...},"waitMs":300}, ...]}`.
  Actions execute sequentially on the phone (max 20, `waitMs` pauses
  after each, capped at 10 s). Response:
  `{"ok":true,"results":[{"status":200,"body":{...}}, ...]}` — binary
  results (screenshots) come back as
  `{"b64":"...","contentType":"image/webp"}`. A failing action records
  its error and the rest still run. Pause and per-capability gates
  apply per action. One batch replaces N relay round trips.
- **UI delta** (`caps.uiDelta`): every `/ui` response carries a
  `hash`, and each node a `path` (index path like `"0/2/1"`). Repeat
  reads with `?delta=1&base=<lastHash>`: if the base matches, the
  phone replies `{"delta":true,"hash":<new>,"package":...,"changed":[nodes],"removed":[paths]}`
  instead of the whole tree. Merge changed/removed into your cached
  tree by path. A mismatched base returns the full tree. The legacy
  `?hash=` → `{"unchanged":true}` reply still works.
- **UI wait** (`caps.uiWait`): `POST /ui/wait`
  `{"timeoutMs":8000,"sinceHash":"<hash>"}` long-polls (max 25 s) and
  returns immediately with `{"changed":true,...}` plus the full or
  delta tree (add `"delta":1,"base":"<hash>"`) when the screen
  changes; on timeout `{"changed":false,"hash":<current>}`. Use this
  instead of polling `/ui` after taps.
- **Binary transport** (`caps.binary`): commands and results can ride
  a persistent WebSocket as binary frames — meta JSON plus raw body
  bytes inside the same AES-256-GCM encryption, no base64. The phone
  announces it in its relay hello; the reference client's `serve`,
  `batch`, `cmd` and `screenshot` use it automatically and fall back
  to the classic HTTPS envelope when it is unavailable. The classic
  `{iv,ct}` envelope and `bodyB64` replies keep working unchanged.
- **UI push** (`caps.uiPush`): send `{"type":"ui-subscribe","on":true}`
  on the agent WebSocket and the phone pushes encrypted `ui-changed`
  events (hash + package) when the screen changes, throttled to at
  most one per 250 ms and only when the hash moved. Nothing is pushed
  while paused, and a blocked/banking foreground app's package name is
  never included. `watch-ui` in the reference client prints them.
- **Conditional actions** (`caps.waitFor`): `POST /waitfor`
  `{"text"|"id", "timeoutMs" (max 25000), "gone"}` answers
  `{ok, found, waitedMs}`. In a batch, an action's
  `waitFor:{text|id, timeoutMs, gone}` waits before that action; on
  timeout the action is skipped with a clear error and the rest still
  run (unless `"stopOnError":true`). Pause/permission gates re-check
  after every wait.
- **Action replies carry the screen** (`caps.returnUi`): any action
  body may set `"returnUi":true` (reply gains `ui`, the settled UI
  delta) and/or `"returnShot":true` (reply gains a small 540px WebP
  picture). Opt-in only; without them replies are exactly as before.
- **Screenshots** (`caps.webp`): `/screenshot` accepts query
  `format=webp|jpeg|png`, `quality` (30–95), `w`, `scale` (0.25–1.0),
  `region` ("x,y,w,h" device px, or a JSON object). No params at all =
  small fast default: 540 px WebP quality 55. Passing any param keeps
  the classic defaults for the rest (720 px, JPEG, quality 70).
- **Gzip** (`caps.gz`): set `"acceptGz":true` in the command object
  and the phone gzips response plaintexts over 2048 bytes, returning
  `{"gz":true,"data":"<base64 gzip>"}` as the decrypted payload
  instead of `{status,mime,bodyB64}`. You may likewise send large
  commands as `{"gz":true,"data":"<base64 gzip of the command JSON>"}`
  (the phone always accepts this form). Never gzip unless `caps.gz`
  is present.

- **Parallel lanes** (`caps.lanes`): commands run in parallel lanes on
  the phone — instant (health/ui/screenshot), normal, heavy
  (install/files) — so a slow download or install never blocks a tap
  or a health check. Tag each relay `/cmd` with `"lane"` and a
  `"taskId"` **outside** the encrypted envelope (the relay sees only
  the lane word, never the command); the reference client does this
  automatically. UI mutations still serialize on the phone so taps
  cannot collide. You may send several commands at once; each reply
  carries its `taskId`, `lane` and `ms`. Old clients that send no
  lane keep working unchanged.

## Switching agents / disconnecting

The phone pairs with **one agent at a time**. To switch:

1. In the app: **Pairing → Disconnect agent** (confirm). The phone wipes the E2E keys, bridge token, relay device token and agent profile; the relay deletes your old relay token, so the previous agent is cut off immediately.
2. Tap **Start pairing** and give the new 6-digit code to the new agent.
3. The new agent pairs as above (its name/avatar replace the old profile everywhere, including the cursor).

## Rules for agents

- The phone shows your avatar cursor where you tap/type, so the user can watch.
- If commands return "phone offline", the relay connection is down — wait and
  retry; the phone reconnects automatically. If Accessibility is off, the app
  tells the user to turn it on; you cannot bypass that, by design.
- Confirm with the user before sending messages, paying, or deleting anything.
- Never print the bridge token or private key in chat.

## In-app instructions and updates

The app's Home screen shows the pairing steps and a **Copy instructions**
button, so a new user can send you the setup text straight from the app —
no README needed. The app also checks GitHub for a newer release every
time it opens and shows the release notes with an Update button. If the
user mentions an update prompt, tell them to tap **Update**: installing
the new APK over the old one keeps the pairing and settings, so you stay
connected.

## Run your own relay

`relay/` contains the relay server (Node.js, Dockerfile included). Deploy it
anywhere with HTTPS, then set its `wss://…/ws` URL in the app under
**Setup → Relay**. The relay stores only token hashes and forwards ciphertext.
