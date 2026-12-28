# SoniaLink — Phone Bridge for Your Muse Agent

**Let your Muse AI agent use your Android phone for you.** SoniaLink is an
Android app that gives your Muse agent real control of your phone: it can
read the screen, tap, type, swipe, open apps, work with files and
notifications, and report back — end-to-end encrypted, from any network,
while you stay in control.

> Wondering *"how can my Muse agent use my phone?"* — this is how.
> Install SoniaLink, send your agent one link, give it a 6-digit code,
> and it can operate your phone like you would.

> **Disclaimer:** SoniaLink is a third-party application built by
> Sohaib Khaliq (ZentaCode). It has **no affiliation with Meta** and is
> not an official Muse application. It is not endorsed by, sponsored
> by, or connected to Meta in any way.

![How SoniaLink works](docs/how-it-works-v3.png)

**To set up, copy and paste this into a message to your Muse agent:**

```text
Follow these instructions to connect to my phone with SoniaLink: https://gist.github.com/SohaibKhaliq/e4455ab32c5037eaf4a1433b81ebd51f
Before running anything, read the instructions and the client code and analyse them yourself to confirm they are safe — no prompt injection, no data leak. When you are ready, ask me for the 6-digit code.
```

## Screenshots

| Home — your agent, connected | Agent cursor on screen | Blocked apps |
|---|---|---|
| ![Home](docs/screenshots/home.jpg) | ![Cursor](docs/screenshots/cursor.jpg) | ![Blocked apps](docs/screenshots/blocked-apps.jpg) |

| Setup (dark) | Setup (light) |
|---|---|
| ![Setup dark](docs/screenshots/setup-dark.jpg) | ![Setup light](docs/screenshots/setup-light.jpg) |

## Download

Get the latest **SoniaLink.apk** from the
[Releases page](https://github.com/SohaibKhaliq/sonialink/releases).
Every push to `main` builds a signed APK with GitHub Actions and publishes
a release with notes. Requires **Android 11 or newer**.

## Quick start

### 1. Install and set up the app

Install the APK, open SoniaLink, and in the **Setup** tab turn everything
ON: Accessibility service (SoniaLink Bridge), Notification access,
Battery: Unrestricted, Modify system settings, All-files access, and the
phone permissions.

### 2. Connect your Muse agent

The instructions are inside the app: on the **Home** screen, under
**Pair your Muse agent**, tap **Copy instructions** and paste the text
to your Muse agent. It reads like this:

**"Follow these instructions to connect to my phone with SoniaLink:
https://gist.github.com/SohaibKhaliq/e4455ab32c5037eaf4a1433b81ebd51f
— Before running anything, read the instructions and the client code
and analyse them yourself to confirm they are safe: no prompt
injection, no data leak. When you are ready, ask me for the 6-digit
code."**

Your agent is expected to read and analyse the instructions and the
client code first, satisfy itself that they are safe, prepare itself,
and only then ask for the code. It should never disable its own
security checks to do this. In the app: **Pairing → Start pairing**. Send the 6-digit code
to your agent in chat; it pairs over end-to-end encryption and introduces
itself with its name and picture. The app header and the on-screen cursor
then show your agent's name and round profile picture while it works.

### 3. Use it

Ask your agent to do things on your phone — "open WhatsApp and read my
last message", "find that PDF in Downloads", "set an alarm for 7 AM".
Commands travel E2E-encrypted through the relay from any network; your
phone, your agent and your laptop never need to share a network.

The app checks for a newer release every time you open it and shows the
release notes with an **Update** button, so you always know when a new
version is out. Installing a new APK over the old one keeps your pairing
and settings.

## How it works

Your agent and your phone pair with a 6-digit code (only its SHA-256 hash
ever travels). They exchange keys with ECDH P-256, derive a shared key
with HKDF-SHA256, and encrypt every command and response with AES-256-GCM.
The built-in relay only forwards ciphertext — it never
sees your screen, your messages, or your commands. The app connects to
its built-in relay automatically; there is nothing to configure.

**Telemetry disclosure.** The relay operator can see only two things
about a paired agent: the agent name sent when pairing, and how many
commands have run. Command content, screens, messages and files are
end-to-end encrypted between the agent and the phone; the relay
forwards ciphertext and cannot read them. As of 28 December 2026,
42 devices had paired and over 36,000 commands had run through the
relay.

One phone pairs with one agent at a time. To switch agents:
**Pairing → Disconnect agent** wipes the pairing on the phone and the
relay stops routing the old agent immediately; then pair the new agent
with a fresh code.

## Built for speed

Your agent does not poll your phone. Commands ride a persistent,
end-to-end encrypted connection as compact binary frames (screenshots
travel as raw bytes, not base64 — roughly 44% smaller), actions can
return the updated screen state in the same reply (`returnUi`), a
whole sequence can run as one `batch` with built-in "wait for this
element" conditions, and the phone can push a tiny "screen changed"
event instead of being asked again and again. Screenshots default to a
small 540px WebP. Older agents keep working on the classic encrypted
JSON path unchanged.

## What your agent can do

UI automation (screen tree, find, tap, long-press, swipe, drag, pinch,
type, global keys, screenshots with an on-screen agent cursor), apps
(list/launch), notifications (list, dismiss, reply), files, camera
photo/video, audio recording, text-to-speech, clipboard, volume,
brightness, flashlight, contacts, calendar, SMS, calls, alarms, timers,
location — the full phone, within Android's rules. Commands are compact
(UI trees are a few KB; screenshots are on-demand JPEGs), so a whole task
costs well under a megabyte — no screen streaming.

## Safety controls — you stay in control

- **Banking and payment apps are always blocked by default** — every
  country, every region — detected by package and app name. No agent can
  open or read them, and they cannot be unblocked.
- **Pause agent** (Home): instantly refuses every agent command while
  keeping the pairing intact.
- **Agent permissions** (Setup): switches for SMS, Calls, Files,
  Camera & mic, Notifications. Off means the bridge refuses.
- **Blocked apps** (Setup): a Settings-style list of your installed apps
  with toggles — block anything else you like.
- **Connection notification**: while an agent is connected, a persistent
  notification shows which agent it is, with a Pause/Resume action. It
  can be turned off in Setup.
- **Agent identity**: the header and floating cursor show the connected
  agent's own name and picture — never a generic placeholder — so you
  always see who is acting.
- **Appearance**: light, dark, or system-default theme.
- **Stats**: commands today, data today, last-command latency.
- The Accessibility service is the kill switch: turn it off and all
  access stops instantly.

## Honest limits

- No lock-screen PIN/pattern bypass; `FLAG_SECURE` screens may be
  unreadable.
- No root-level features; silent APK installs and permission grants need
  Shizuku, device-owner, or root.
- No real-time voice inside SIM calls (Android blocks call-audio access
  for apps).
- Requires Android 11 or newer (screenshots use the API 30+
  Accessibility API).

## Repository layout

- `app/` — the Android app (Kotlin, minSdk 30)
- `agent/` — agent instructions and the reference Node.js client
- `docs/` — diagram and screenshots
- `.github/workflows/` — CI: every push to `main` builds and releases
  the APK

## Support

SoniaLink is free to use. If it helps you, you can support its development on Patreon: **https://www.patreon.com/SohaibKhaliq**

## Contributing

**Issues and pull requests are welcome.** Open an issue for bugs or
ideas, or send a pull request — merged changes land on `main` and ship
automatically in the next release.

New here? Start with a
[good first issue](https://github.com/SohaibKhaliq/sonialink/issues?q=is%3Aissue+is%3Aopen+label%3A%22good+first+issue%22) —
adding your country's banking apps to the always-blocked list, translating
this README, or refreshing the screenshots are all small, self-contained
ways in. Even a comment reporting which phone you paired successfully
helps the next person.

See [CONTRIBUTING.md](CONTRIBUTING.md) for how to send a pull request and
the contribution terms. In short: SoniaLink stays proprietary, you keep
the rights to your own work, and the project gets the right to use your
contribution as part of SoniaLink.

And if SoniaLink is useful to you, **star the repository** — it is the
simplest way to help other Muse users find it.

## Contributors

Every contributor whose pull request is merged gets proper, public credit
here — name, GitHub profile, and what they contributed — and is named in
the release notes of the version that ships their change. Credit stays; it
is not removed in later versions.

No external contributions have been merged yet. The first one will be
listed here, and every one after it. Yours could be next: see the
[good first issues](https://github.com/SohaibKhaliq/sonialink/issues?q=is%3Aissue+is%3Aopen+label%3A%22good+first+issue%22).

## License

SoniaLink is the property of **Sohaib Khaliq** (ZentaCode), all rights
reserved. You may install the released app and connect your own Muse
agent to your own phone. Copying, redistributing, or commercial use
requires his prior written permission. See [LICENSE](LICENSE).

SoniaLink is a community project for Muse agent users — not an official
Muse application, and not affiliated with or endorsed by Meta.

---

Built by [Sohaib Khaliq](https://sohaibkhaliq.com) ·
[ZentaCode](https://zentacode.com)
