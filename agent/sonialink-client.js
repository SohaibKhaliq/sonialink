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

// Parallel lanes: the lane hint rides OUTSIDE the encrypted envelope
// (relay sees only the lane word, never the command), so the phone can
// run instant work immediately while heavy work runs in the background.
// Old relays/phones ignore the extra fields and keep working.
function laneFor(path) {
  if (["/health", "/device", "/ui", "/screenshot", "/find", "/windows",
       "/apps", "/location", "/log"].includes(path)) return "instant";
  if (["/install", "/files/read", "/files/write", "/files/delete",
       "/media/recent"].includes(path)) return "heavy";
  return "normal";
}
async function cmd(method, path, body = {}) {
  const k = loadKey();
  const key = sessionKey(k);
  const env = enc(key, k.deviceId, { token: k.token, method, path, query: {}, body });
  const r = await post("/cmd",
    { ...env, lane: laneFor(path), taskId: crypto.randomUUID() },
    { "x-relay-token": k.relayToken });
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
