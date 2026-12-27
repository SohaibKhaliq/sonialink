// Protocol tests for the binary SLB1 transport.
// Run: node --test agent/test/protocol.test.js
const test = require("node:test");
const assert = require("node:assert");
const crypto = require("crypto");
const client = require("../sonialink-client.js");

// Simulate pairing: agent keypair + phone keypair, shared session key.
function pairedKeys() {
  const agent = crypto.createECDH("prime256v1"); agent.generateKeys();
  const phone = crypto.createECDH("prime256v1"); phone.generateKeys();
  const deviceId = "test-device-123";
  const k = {
    deviceId,
    privateKey: agent.getPrivateKey().toString("base64"),
    phonePub: phone.getPublicKey().toString("base64"),
  };
  const phoneShared = phone.computeSecret(agent.getPublicKey());
  const phoneKey = Buffer.from(crypto.hkdfSync(
    "sha256", phoneShared, Buffer.from(deviceId),
    Buffer.from("sonialink-e2e-v1"), 32));
  return { k, deviceId, agentKey: client.sessionKey(k), phoneKey };
}

test("session key matches phone derivation and is cached", () => {
  const { k, agentKey, phoneKey } = pairedKeys();
  assert.deepStrictEqual(agentKey, phoneKey);
  assert.strictEqual(client.sessionKey(k), agentKey); // same Buffer: cached
});

test("frame byte layout is exactly SLB1 spec", () => {
  const iv = Buffer.alloc(12, 7);
  const ct = Buffer.alloc(20, 9);
  const frame = client.encodeFrame(1, "abc", 2, iv, ct);
  assert.strictEqual(frame.toString("ascii", 0, 4), "SLB1");
  assert.strictEqual(frame[4], 1);          // type cmd
  assert.strictEqual(frame[5], 3);          // idLen
  assert.strictEqual(frame.toString("utf8", 6, 9), "abc");
  assert.strictEqual(frame[9], 2);          // lane heavy
  assert.deepStrictEqual(frame.subarray(10, 22), iv);
  assert.deepStrictEqual(frame.subarray(22), ct);
  const parsed = client.decodeFrame(frame);
  assert.strictEqual(parsed.type, 1);
  assert.strictEqual(parsed.id, "abc");
  assert.strictEqual(parsed.lane, 2);
  assert.deepStrictEqual(Buffer.from(parsed.iv), iv);
  assert.deepStrictEqual(Buffer.from(parsed.ct), ct);
});

test("v2 plaintext: version, big-endian metaLen, meta, raw", () => {
  const raw = Buffer.from([0, 1, 2, 250, 255]);
  const plain = client.encodePlain({ hello: "world" }, raw);
  assert.strictEqual(plain[0], 2);
  assert.strictEqual(plain.readUInt16BE(1), Buffer.byteLength('{"hello":"world"}'));
  const back = client.decodePlain(plain);
  assert.deepStrictEqual(back.meta, { hello: "world" });
  assert.deepStrictEqual(Buffer.from(back.raw), raw);
  assert.throws(() => client.decodePlain(Buffer.from([1, 0, 0])));
});

test("binary cmd frame round-trips agent -> phone", () => {
  const { deviceId, agentKey, phoneKey } = pairedKeys();
  const meta = {
    token: "t", method: "POST", path: "/files/write", query: {},
    body: { path: "/sdcard/x.bin", rawBody: true }, acceptBinary: true,
  };
  const raw = crypto.randomBytes(5000);
  const frame = client.encBinaryFrame(
    agentKey, deviceId, client.FRAME_CMD, "cmd-1", client.laneByte("/files/write"),
    meta, raw);
  const decoded = client.decBinaryFrame(phoneKey, deviceId, frame);
  assert.strictEqual(decoded.type, 1);
  assert.strictEqual(decoded.id, "cmd-1");
  assert.strictEqual(decoded.lane, 2);
  assert.deepStrictEqual(decoded.meta, meta);
  assert.deepStrictEqual(Buffer.from(decoded.raw), raw);
});

test("binary result with returnShot: raw is picture, meta.json is answer", () => {
  const { deviceId, agentKey, phoneKey } = pairedKeys();
  const shot = crypto.randomBytes(30000);
  const meta = {
    status: 200, mime: "application/json", shotMime: "image/webp",
    json: { ok: true }, ui: { delta: true, hash: "h2", changed: [], removed: [] },
  };
  const frame = client.encBinaryFrame(
    phoneKey, deviceId, client.FRAME_RESULT, "cmd-2", 1, meta, shot);
  const decoded = client.decBinaryFrame(agentKey, deviceId, frame);
  const result = client.normalizeBinary(decoded.meta, decoded.raw);
  assert.strictEqual(result.status, 200);
  assert.deepStrictEqual(JSON.parse(result.body.toString()), { ok: true });
  assert.deepStrictEqual(Buffer.from(result.shot), shot);
  assert.strictEqual(result.shotMime, "image/webp");
  assert.strictEqual(result.ui.hash, "h2");
});

test("ui-event frame round-trips with empty id and raw", () => {
  const { deviceId, agentKey, phoneKey } = pairedKeys();
  const meta = { type: "ui-changed", hash: "abc", package: "com.example", at: 123 };
  const frame = client.encBinaryFrame(
    phoneKey, deviceId, client.FRAME_UI_EVENT, "", 0, meta, Buffer.alloc(0));
  const decoded = client.decBinaryFrame(agentKey, deviceId, frame);
  assert.strictEqual(decoded.type, 3);
  assert.strictEqual(decoded.id, "");
  assert.deepStrictEqual(decoded.meta, meta);
  assert.strictEqual(decoded.raw.length, 0);
});

test("malformed frames are rejected, tampering fails auth", () => {
  const { deviceId, agentKey, phoneKey } = pairedKeys();
  assert.strictEqual(client.decodeFrame(Buffer.from("XXXX....")), null);
  assert.strictEqual(client.decodeFrame(Buffer.alloc(10)), null);
  const frame = client.encBinaryFrame(
    agentKey, deviceId, 1, "x", 1, { token: "t" }, Buffer.alloc(0));
  const tampered = Buffer.from(frame);
  tampered[tampered.length - 1] ^= 0xff;
  assert.throws(() => client.decBinaryFrame(phoneKey, deviceId, tampered));
  const wrongDevice = client.encBinaryFrame(
    agentKey, "other-device", 1, "x", 1, { token: "t" }, Buffer.alloc(0));
  assert.throws(() => client.decBinaryFrame(phoneKey, deviceId, wrongDevice));
});

test("classic JSON envelope still works (old agents/phones)", () => {
  const { deviceId, agentKey, phoneKey } = pairedKeys();
  const env = client.enc(agentKey, deviceId,
    { token: "t", method: "GET", path: "/health", query: {}, body: {} });
  assert.deepStrictEqual(client.dec(phoneKey, deviceId, env),
    { token: "t", method: "GET", path: "/health", query: {}, body: {} });
});

test("lane mapping", () => {
  assert.strictEqual(client.laneByte("/health"), 0);
  assert.strictEqual(client.laneByte("/screenshot"), 0);
  assert.strictEqual(client.laneByte("/tap"), 1);
  assert.strictEqual(client.laneByte("/files/write"), 2);
});

// ---- integration: fake relay + phone over a real WebSocket ----
// Minimal RFC6455 server (no dependencies) that decrypts cmd frames
// like the phone and answers result / ui-event frames.
const http = require("http");
const fs = require("fs");
const os = require("os");
const path = require("path");
const { spawn } = require("child_process");

function wsFrame(opcode, payload) {
  const len = payload.length;
  let head;
  if (len < 126) { head = Buffer.alloc(2); head[1] = len; }
  else if (len < 65536) { head = Buffer.alloc(4); head[1] = 126; head.writeUInt16BE(len, 2); }
  else { head = Buffer.alloc(10); head[1] = 127; head.writeBigUInt64BE(BigInt(len), 2); }
  head[0] = 0x80 | opcode;
  return Buffer.concat([head, payload]);
}

function fakeRelay(phoneKey, deviceId, seen) {
  const server = http.createServer();
  server.on("upgrade", (req, socket) => {
    seen.url = req.url;
    const accept = crypto.createHash("sha1")
      .update(req.headers["sec-websocket-key"] +
        "258EAFA5-E914-47DA-95CA-C5AB0DC85B11").digest("base64");
    socket.write("HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\n" +
      `Connection: Upgrade\r\nSec-WebSocket-Accept: ${accept}\r\n\r\n`);
    let buf = Buffer.alloc(0);
    socket.on("data", (chunk) => {
      buf = Buffer.concat([buf, chunk]);
      for (;;) {
        if (buf.length < 2) return;
        const opcode = buf[0] & 0x0f;
        const masked = buf[1] & 0x80;
        let len = buf[1] & 0x7f, pos = 2;
        if (len === 126) { if (buf.length < 4) return; len = buf.readUInt16BE(2); pos = 4; }
        else if (len === 127) { if (buf.length < 10) return; len = Number(buf.readBigUInt64BE(2)); pos = 10; }
        const maskLen = masked ? 4 : 0;
        if (buf.length < pos + maskLen + len) return;
        let payload = buf.subarray(pos + maskLen, pos + maskLen + len);
        if (masked) {
          const mask = buf.subarray(pos, pos + 4);
          payload = Buffer.from(payload.map((b, i) => b ^ mask[i % 4]));
        }
        buf = buf.subarray(pos + maskLen + len);
        if (opcode === 8) { socket.end(); return; }
        if (opcode === 9) { socket.write(wsFrame(0x0a, payload)); continue; }
        if (opcode === 1) {
          const msg = JSON.parse(payload.toString());
          seen.text.push(msg);
          if (msg.type === "ui-subscribe" && msg.on) {
            const ev = client.encBinaryFrame(phoneKey, deviceId,
              client.FRAME_UI_EVENT, "", 0,
              { type: "ui-changed", hash: "h9", package: "com.example", at: 42 },
              Buffer.alloc(0));
            socket.write(wsFrame(2, ev));
          }
        } else if (opcode === 2) {
          const decoded = client.decBinaryFrame(phoneKey, deviceId, payload);
          seen.cmds.push(decoded.meta.path);
          let meta, raw;
          if (decoded.meta.path === "/screenshot") {
            meta = { status: 200, mime: "image/webp" };
            raw = Buffer.alloc(40000, 3);
          } else if (decoded.meta.body && decoded.meta.body.returnShot) {
            meta = { status: 200, mime: "application/json",
              shotMime: "image/webp", json: { ok: true },
              ui: { delta: true, hash: "h2", changed: [], removed: [] } };
            raw = Buffer.alloc(20000, 5);
          } else {
            meta = { status: 200, mime: "application/json" };
            raw = Buffer.from(JSON.stringify({ ok: true, path: decoded.meta.path }));
          }
          const frame = client.encBinaryFrame(phoneKey, deviceId,
            client.FRAME_RESULT, decoded.id, decoded.lane, meta, raw);
          socket.write(wsFrame(2, frame));
        }
      }
    });
  });
  return server;
}

test("serve: persistent ws, binary results, ui events, one connection", async () => {
  const { k, deviceId, phoneKey } = pairedKeys();
  k.token = "bridge-token";
  k.relayToken = "relay-token";
  const seen = { text: [], cmds: [], url: "" };
  const server = fakeRelay(phoneKey, deviceId, seen);
  await new Promise((r) => server.listen(0, "127.0.0.1", r));
  const port = server.address().port;
  const dir = fs.mkdtempSync(path.join(os.tmpdir(), "sonialink-test-"));
  const keyfile = path.join(dir, "key.json");
  fs.writeFileSync(keyfile, JSON.stringify(k), { mode: 0o600 });
  const child = spawn(process.execPath,
    [path.join(__dirname, "..", "sonialink-client.js"), "serve"],
    { env: { ...process.env,
        SONIALINK_RELAY: `http://127.0.0.1:${port}`,
        SONIALINK_KEYFILE: keyfile },
      stdio: ["pipe", "pipe", "pipe"] });
  const lines = [];
  let notify = null;
  child.stdout.setEncoding("utf8");
  let partial = "";
  child.stdout.on("data", (d) => {
    partial += d;
    let i;
    while ((i = partial.indexOf("\n")) >= 0) {
      lines.push(JSON.parse(partial.slice(0, i)));
      partial = partial.slice(i + 1);
      if (notify) { const n = notify; notify = null; n(); }
    }
  });
  async function waitLine(pred) {
    const deadline = Date.now() + 8000;
    for (;;) {
      const found = lines.find(pred);
      if (found) return found;
      if (Date.now() > deadline) throw new Error("timeout; lines=" + JSON.stringify(lines));
      await new Promise((r) => { notify = r; setTimeout(r, 200); });
    }
  }
  try {
    child.stdin.write(JSON.stringify({ id: "1", method: "GET", path: "/health" }) + "\n");
    child.stdin.write(JSON.stringify({ id: "2", method: "POST", path: "/tap",
      body: { text: "OK", returnUi: true, returnShot: true } }) + "\n");
    child.stdin.write(JSON.stringify({ id: "3", method: "GET", path: "/screenshot" }) + "\n");
    child.stdin.write(JSON.stringify({ op: "watch-ui", on: true }) + "\n");
    const health = await waitLine((l) => l.id === "1");
    assert.strictEqual(health.ok, true);
    assert.strictEqual(health.body.path, "/health");
    const tap = await waitLine((l) => l.id === "2");
    assert.strictEqual(tap.body.ok, true);
    assert.strictEqual(tap.ui.hash, "h2");
    assert.strictEqual(Buffer.from(tap.shotB64, "base64").length, 20000);
    assert.strictEqual(tap.shotMime, "image/webp");
    const shot = await waitLine((l) => l.id === "3");
    assert.strictEqual(shot.bodyEncoding, "base64");
    assert.strictEqual(Buffer.from(shot.body, "base64").length, 40000);
    const ev = await waitLine((l) => l.type === "ui-event");
    assert.strictEqual(ev.hash, "h9");
    assert.strictEqual(ev.package, "com.example");
    // agent-hello with caps + ui-subscribe reached the relay as text.
    const hello = seen.text.find((m) => m.type === "agent-hello");
    assert.deepStrictEqual(hello.caps, { binary: true, uiPush: true });
    assert.ok(seen.text.some((m) => m.type === "ui-subscribe" && m.on === true));
    assert.deepStrictEqual(seen.cmds.sort(), ["/health", "/screenshot", "/tap"]);
  } finally {
    child.stdin.end();
    child.kill();
    server.close();
    fs.rmSync(dir, { recursive: true, force: true });
  }
});
