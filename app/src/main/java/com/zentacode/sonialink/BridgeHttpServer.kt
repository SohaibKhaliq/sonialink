package com.zentacode.sonialink

import android.content.Context
import android.util.Base64
import android.util.Log
import fi.iki.elonen.NanoHTTPD
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.security.SecureRandom
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.zip.GZIPInputStream
import java.util.concurrent.Semaphore
import java.util.concurrent.locks.ReentrantLock
import java.util.zip.GZIPOutputStream

/**
 * Full-phone API, end-to-end encrypted on every transport.
 *
 * Only three HTTP routes exist:
 *  - GET  /health  -> {ok:true} liveness only, no device data.
 *  - POST /pair    -> {codeHash, vmPub}: ECDH pairing authenticated by the
 *                     6-digit code (only its SHA-256 hash is sent). Returns
 *                     {phonePub, deviceId, iv, ct} where ct is the bridge
 *                     token encrypted with the derived AES-256-GCM key.
 *  - POST /e2e     -> {iv, ct}: AES-256-GCM envelope. Plaintext is
 *                     {token, method, path, query, body}; the response
 *                     envelope encrypts {status, mime, bodyB64}.
 *
 * The relay transport (RelayClient) carries the same envelopes, so the
 * relay server and any network observer see only hashes and ciphertext.
 * On Tailscale the same envelopes ride inside WireGuard.
 */
class BridgeHttpServer(private val svc: BridgeAccessibilityService) : NanoHTTPD(8765) {

    private val tools = PhoneTools(svc)

    // Parallel-lane safety: commands now run on several threads.
    // UI mutations share one surface, so they serialize on uiLock
    // (reentrant: /batch actions re-enter dispatch). Heavy work
    // (install/files/media) is capped at 2 at a time. Read-only
    // instant commands (health/ui/screenshot) take no lock, so a
    // stuck download can never block them.
    private val uiLock = ReentrantLock()
    private val statsLock = Any()
    private val heavyGate = Semaphore(2)
    // /batch is deliberately absent: each child dispatch serializes its
    // own UI mutation, so batch waits/long-polls never block taps.
    private val uiPaths = setOf("/tap", "/longpress", "/swipe", "/drag",
        "/pinch", "/scroll", "/nodeaction", "/type", "/key", "/launch",
        "/openurl", "/share", "/settings", "/camera", "/record",
        "/screen", "/call", "/alarm", "/sms", "/install")
    // Conflicting file operations serialize per canonical path;
    // unrelated files stay parallel.
    private val fileLocks = java.util.concurrent.ConcurrentHashMap<String, ReentrantLock>()
    private fun fileLock(path: String): ReentrantLock =
        fileLocks.computeIfAbsent(
            runCatching { java.io.File(path).canonicalPath }.getOrDefault(path)
        ) { ReentrantLock() }
    private val heavyPaths = setOf("/install", "/files/read",
        "/files/write", "/files/delete", "/media/recent")

    class Resp(val status: Int, val mime: String, val bytes: ByteArray) {
        // Opt-in extras (returnUi / returnShot), attached by dispatch.
        var ui: JSONObject? = null
        var shot: ByteArray? = null
        // Error category code only (paused, blocked_app, ...), sent to
        // the relay next to the encrypted reply so failures can be
        // counted without the relay ever seeing command content.
        var errCat: String? = null
    }

    /** Category for a failed reply, or null when it succeeded. */
    fun errCategory(resp: Resp): String? {
        var errorText = ""
        var failed = resp.status >= 400
        if (resp.mime == "application/json") {
            val obj = runCatching {
                JSONObject(String(resp.bytes, Charsets.UTF_8))
            }.getOrNull()
            if (obj != null && obj.has("ok") && !obj.optBoolean("ok", true)) {
                failed = true
                errorText = obj.optString("error").lowercase()
            }
        }
        if (!failed) return null
        return when {
            resp.status == 423 || "paused" in errorText -> "paused"
            "banking" in errorText || "blocked" in errorText -> "blocked_app"
            resp.status == 403 || "turned off" in errorText ||
                "permission" in errorText -> "permission_off"
            resp.status == 401 -> "auth"
            resp.status == 408 || "timeout" in errorText ||
                "timed out" in errorText -> "timeout"
            resp.status == 404 || "not found" in errorText ||
                "no such" in errorText -> "not_found"
            resp.status == 429 || resp.status == 503 ||
                "busy" in errorText -> "busy"
            resp.status == 400 -> "bad_request"
            resp.status >= 500 -> "internal"
            else -> "other"
        }
    }

    private val activity = ArrayDeque<String>()
    private val timeFmt = SimpleDateFormat("HH:mm:ss", Locale.US)

    fun activitySnapshot(): List<String> = synchronized(activity) { activity.toList() }

    private fun logActivity(method: String, uri: String, status: Int) {
        synchronized(activity) {
            activity.addLast("${timeFmt.format(Date())} $method $uri → $status")
            while (activity.size > 50) activity.removeFirst()
        }
    }

    companion object {
        fun token(ctx: Context): String {
            val prefs = ctx.getSharedPreferences("sonialink", Context.MODE_PRIVATE)
            var t = prefs.getString("token", null)
            if (t.isNullOrEmpty()) {
                val bytes = ByteArray(24).also { SecureRandom().nextBytes(it) }
                t = bytes.joinToString("") { "%02x".format(it) }
                prefs.edit().putString("token", t).apply()
            }
            return t
        }

        fun newPairCode(ctx: Context): String {
            val code = (100000 + SecureRandom().nextInt(900000)).toString()
            ctx.getSharedPreferences("sonialink", Context.MODE_PRIVATE).edit()
                .putString("pair_code", code)
                .putLong("pair_expiry", System.currentTimeMillis() + 5 * 60_000)
                .putInt("pair_attempts", 0).apply()
            return code
        }

        fun pairExpiry(ctx: Context): Long =
            ctx.getSharedPreferences("sonialink", Context.MODE_PRIVATE).getLong("pair_expiry", 0)

        /**
         * Store the connected agent's display profile (name + avatar image).
         * Sent by the agent at pairing time and updatable later via the
         * encrypted /agent-profile command. The app header and the on-screen
         * cursor show this profile.
         */
        fun saveAgentProfile(ctx: Context, name: String, avatarB64: String) {
            val prefs = ctx.getSharedPreferences("sonialink", Context.MODE_PRIVATE)
            val ed = prefs.edit()
            if (name.isNotBlank()) ed.putString("agent_name", name.take(60))
            ed.apply()
            if (avatarB64.isNotBlank() && avatarB64.length < 3_000_000) {
                runCatching {
                    val bytes = android.util.Base64.decode(avatarB64, android.util.Base64.DEFAULT)
                    if (bytes.size in 1..2_000_000) {
                        java.io.File(ctx.filesDir, "agent_avatar.img").writeBytes(bytes)
                    }
                }
            }
        }

        fun agentName(ctx: Context): String =
            ctx.getSharedPreferences("sonialink", Context.MODE_PRIVATE)
                .getString("agent_name", null) ?: "Your Muse agent"

        fun agentAvatarFile(ctx: Context): java.io.File =
            java.io.File(ctx.filesDir, "agent_avatar.img")

        /**
         * True when this phone is paired but the connected agent has no
         * avatar stored (file missing or empty). Reported in /health so
         * the agent's client can self-heal by re-sending its profile;
         * until then the app shows a ring placeholder instead of the
         * agent's picture.
         */
        fun profileMissing(ctx: Context): Boolean {
            val paired = ctx.getSharedPreferences("sonialink", Context.MODE_PRIVATE)
                .getBoolean("paired_once", false)
            if (!paired) return false
            val f = agentAvatarFile(ctx)
            return !f.exists() || f.length() == 0L
        }

        /**
         * Disconnect the paired agent completely: E2E keys, bridge token,
         * relay device token and the agent profile are all reset, so the
         * old agent can no longer reach this phone. The phone can then be
         * paired with a different agent from the Pairing tab.
         */
        fun unpair(ctx: Context) {
            val prefs = ctx.getSharedPreferences("sonialink", Context.MODE_PRIVATE)
            val rnd = SecureRandom()
            fun hex(n: Int): String {
                val b = ByteArray(n).also { rnd.nextBytes(it) }
                return b.joinToString("") { "%02x".format(it) }
            }
            prefs.edit()
                .remove("pair_code").remove("pair_expiry").remove("pair_attempts")
                .putBoolean("paired_once", false)
                .remove("e2e_priv_enc").remove("e2e_pub").remove("e2e_vm_pub")
                .remove("agent_name")
                .putString("token", hex(24))
                .putString("device_token", hex(32))
                .apply()
            E2eCrypto.invalidateSessionKey()
            runCatching { agentAvatarFile(ctx).delete() }
        }

        fun currentPairCode(ctx: Context): String? {
            val prefs = ctx.getSharedPreferences("sonialink", Context.MODE_PRIVATE)
            if (System.currentTimeMillis() > prefs.getLong("pair_expiry", 0)) return null
            return prefs.getString("pair_code", null)
        }

        /**
         * Validate a pairing attempt by code hash and complete the ECDH
         * exchange. Returns the pair response envelope, or null on failure.
         * Shared by the direct HTTP /pair route and the relay transport.
         */
        fun e2ePair(ctx: Context, codeHash: String, vmPubB64: String): JSONObject? {
            val prefs = ctx.getSharedPreferences("sonialink", Context.MODE_PRIVATE)
            val saved = prefs.getString("pair_code", null) ?: return null
            val expiry = prefs.getLong("pair_expiry", 0)
            val attempts = prefs.getInt("pair_attempts", 0) + 1
            prefs.edit().putInt("pair_attempts", attempts).apply()
            if (System.currentTimeMillis() > expiry || attempts > 5) {
                prefs.edit().remove("pair_code").apply(); return null
            }
            if (E2eCrypto.codeHash(saved) != codeHash) return null
            prefs.edit().remove("pair_code").putBoolean("paired_once", true).apply()
            val phonePub = E2eCrypto.phonePublicKeyB64(ctx)
            val key = E2eCrypto.completePairing(ctx, vmPubB64)
            val env = E2eCrypto.encrypt(
                ctx, key, JSONObject().put("token", token(ctx)).toString()
            )
            return JSONObject()
                .put("phonePub", phonePub)
                .put("deviceId", E2eCrypto.deviceId(ctx))
                .put("iv", env.getString("iv"))
                .put("ct", env.getString("ct"))
        }
    }

    private fun jsonResp(status: Int, obj: JSONObject): Resp =
        Resp(status, "application/json", obj.toString().toByteArray(Charsets.UTF_8))

    private fun toHttp(resp: Resp): Response = newFixedLengthResponse(
        Response.Status.lookup(resp.status) ?: Response.Status.OK,
        resp.mime, resp.bytes.inputStream(), resp.bytes.size.toLong()
    )

    override fun serve(session: IHTTPSession): Response {
        val uri = session.uri
        return try {
            when {
                uri == "/health" && session.method == Method.GET ->
                    toHttp(jsonResp(200, JSONObject().put("ok", true).put("service", "sonialink")))
                uri == "/pair" && session.method == Method.POST -> {
                    val body = readJsonBody(session)
                    val result = e2ePair(
                        svc, body.optString("codeHash"), body.optString("vmPub")
                    )
                    if (result != null) toHttp(jsonResp(200, result.put("ok", true)))
                    else toHttp(jsonResp(401, svc.err("bad or expired pairing code")))
                }
                uri == "/e2e" && session.method == Method.POST -> {
                    val envelope = readJsonBody(session)
                    toHttp(handleE2e(envelope))
                }
                else -> toHttp(jsonResp(404, svc.err("unknown path")))
            }
        } catch (e: Exception) {
            Log.w(BridgeAccessibilityService.TAG, "serve $uri failed", e)
            toHttp(jsonResp(500, svc.err("failed: ${e.message}")))
        }
    }

    private fun readJsonBody(session: IHTTPSession): JSONObject {
        val map = HashMap<String, String>()
        session.parseBody(map)
        val raw = map["postData"] ?: return JSONObject()
        return runCatching { JSONObject(raw) }.getOrDefault(JSONObject())
    }

    /**
     * Decrypt one E2E command envelope, verify the bridge token inside it,
     * dispatch, and return the encrypted response envelope.
     * Used by both the direct /e2e route and the relay transport.
     */
    fun handleE2e(envelope: JSONObject): Resp {
        val key = E2eCrypto.sessionKey(svc)
            ?: return jsonResp(401, svc.err("not paired"))
        val plain = runCatching { E2eCrypto.decrypt(svc, key, envelope) }.getOrNull()
            ?: return jsonResp(401, svc.err("decrypt failed"))
        var cmd = runCatching { JSONObject(plain) }.getOrNull()
            ?: return jsonResp(400, svc.err("bad command"))
        // Speed: newer clients may gzip large command plaintexts.
        if (cmd.optBoolean("gz", false)) {
            val raw = runCatching { Base64.decode(cmd.optString("data"), Base64.DEFAULT) }.getOrNull()
                ?: return jsonResp(400, svc.err("bad gz payload"))
            val inner = runCatching { String(gunzip(raw), Charsets.UTF_8) }.getOrNull()
                ?: return jsonResp(400, svc.err("gunzip failed"))
            cmd = runCatching { JSONObject(inner) }.getOrNull()
                ?: return jsonResp(400, svc.err("bad command"))
        }
        if (cmd.optString("token") != token(svc)) {
            return jsonResp(401, svc.err("bad token"))
        }
        val acceptGz = cmd.optBoolean("acceptGz", false)
        val method = cmd.optString("method", "GET")
        val path = cmd.optString("path", "/health")
        val query = cmd.optJSONObject("query") ?: JSONObject()
        val params = mutableMapOf<String, String>()
        query.keys().forEach { k -> params[k] = query.optString(k) }
        val body = cmd.optJSONObject("body") ?: JSONObject()
        val resp = dispatch(method, path, params, body)
        // returnUi / returnShot on the classic path ride inside the
        // JSON reply object (or beside bodyB64 for binary replies).
        var respBytes = resp.bytes
        if ((resp.ui != null || resp.shot != null) && resp.mime == "application/json") {
            runCatching {
                val obj = JSONObject(String(resp.bytes, Charsets.UTF_8))
                resp.ui?.let { obj.put("ui", it) }
                resp.shot?.let {
                    obj.put("shotB64", Base64.encodeToString(it, Base64.NO_WRAP))
                    obj.put("shotMime", "image/webp")
                }
                respBytes = obj.toString().toByteArray(Charsets.UTF_8)
            }
        }
        val outPlain = JSONObject()
            .put("status", resp.status)
            .put("mime", resp.mime)
            .put("bodyB64", Base64.encodeToString(respBytes, Base64.NO_WRAP))
        if (resp.mime != "application/json") {
            resp.ui?.let { outPlain.put("ui", it) }
            resp.shot?.let {
                outPlain.put("shotB64", Base64.encodeToString(it, Base64.NO_WRAP))
                outPlain.put("shotMime", "image/webp")
            }
        }
        val outJson = outPlain.toString()
        val outBytes = outJson.toByteArray(Charsets.UTF_8)
        // Speed: gzip large responses, but only when the client asked
        // for it — older clients never set acceptGz and keep working.
        val plainOut = if (acceptGz && outBytes.size > 2048) {
            JSONObject().put("gz", true)
                .put("data", Base64.encodeToString(gzip(outBytes), Base64.NO_WRAP)).toString()
        } else outJson
        val env = E2eCrypto.encrypt(svc, key, plainOut)
        return jsonResp(200, env).also { it.errCat = resp.errCat }
    }

    /**
     * Binary transport: one SLB1 cmd frame in, one SLB1 result frame
     * out (null = drop with log). Same token check, pause/permission
     * gates and dispatch as the JSON envelope; the reply body travels
     * as raw bytes inside the v2 plaintext instead of base64.
     */
    class BinaryResult(val bytes: ByteArray, val errCat: String?)

    fun handleE2eBinary(frameBytes: ByteArray): BinaryResult? {
        val frame = SlbFrame.parse(frameBytes) ?: run {
            Log.w(BridgeAccessibilityService.TAG, "binary frame malformed, dropped")
            return null
        }
        if (frame.type != SlbFrame.TYPE_CMD) {
            Log.w(BridgeAccessibilityService.TAG, "binary frame type ${frame.type}, dropped")
            return null
        }
        val key = E2eCrypto.sessionKey(svc) ?: run {
            Log.w(BridgeAccessibilityService.TAG, "binary cmd while unpaired, dropped")
            return null
        }
        fun errorFrame(status: Int, msg: String): ByteArray {
            val meta = JSONObject().put("status", status).put("mime", "application/json")
            val (iv, ct) = E2eCrypto.encryptBinary(
                svc, key, meta, svc.err(msg).toString().toByteArray(Charsets.UTF_8))
            return SlbFrame.encode(SlbFrame.TYPE_RESULT, frame.id, frame.lane, iv, ct)
        }
        val plain = E2eCrypto.decryptBinary(svc, key, frame.iv, frame.ct)
            ?: return BinaryResult(errorFrame(401, "decrypt failed"), "auth")
        val meta = plain.meta
        if (meta.optString("token") != token(svc)) return BinaryResult(errorFrame(401, "bad token"), "auth")
        val method = meta.optString("method", "GET")
        val path = meta.optString("path", "/health")
        val query = meta.optJSONObject("query") ?: JSONObject()
        val params = mutableMapOf<String, String>()
        query.keys().forEach { k -> params[k] = query.optString(k) }
        val body = meta.optJSONObject("body") ?: JSONObject()
        val rawBody = if (body.optBoolean("rawBody", false)) plain.body else null
        val resp = dispatch(method, path, params, body, rawBody)
        val outMeta = JSONObject().put("status", resp.status).put("mime", resp.mime)
        resp.ui?.let { outMeta.put("ui", it) }
        // returnShot with a JSON answer: raw body is the small picture,
        // the JSON answer moves into meta.json.
        val shot = resp.shot
        var rawOut: ByteArray = resp.bytes
        if (shot != null && resp.mime == "application/json") {
            outMeta.put("shotMime", "image/webp")
            outMeta.put("json", runCatching {
                JSONObject(String(resp.bytes, Charsets.UTF_8))
            }.getOrDefault(JSONObject()))
            rawOut = shot
        }
        // Meta is capped at 64 KB by the v2 header. Shed extras rather
        // than fail the whole reply: ui first, then the shot (the JSON
        // answer itself then travels as the raw body again).
        if (outMeta.toString().length > 60_000 && outMeta.has("ui")) {
            outMeta.remove("ui")
            outMeta.put("uiOmitted", true)
        }
        if (outMeta.toString().length > 60_000 && outMeta.has("json")) {
            outMeta.remove("json")
            outMeta.remove("shotMime")
            outMeta.put("shotOmitted", true)
            rawOut = resp.bytes
        }
        val (iv, ct) = E2eCrypto.encryptBinary(svc, key, outMeta, rawOut)
        return BinaryResult(
            SlbFrame.encode(SlbFrame.TYPE_RESULT, frame.id, frame.lane, iv, ct),
            resp.errCat)
    }

    /** Encrypted binary error result (e.g. lane full); null if unpaired. */
    fun binaryErrorFrame(id: String, lane: Int, status: Int, msg: String): ByteArray? {
        val key = E2eCrypto.sessionKey(svc) ?: return null
        val meta = JSONObject().put("status", status).put("mime", "application/json")
        val (iv, ct) = E2eCrypto.encryptBinary(
            svc, key, meta, svc.err(msg).toString().toByteArray(Charsets.UTF_8))
        return SlbFrame.encode(SlbFrame.TYPE_RESULT, id, lane, iv, ct)
    }

    private fun gzip(data: ByteArray): ByteArray {
        val baos = ByteArrayOutputStream()
        GZIPOutputStream(baos).use { it.write(data) }
        return baos.toByteArray()
    }

    private fun gunzip(data: ByteArray): ByteArray =
        GZIPInputStream(data.inputStream()).use { it.readBytes() }

    /** Internal routing. Callers must have authenticated (E2E token check). */
    fun dispatch(
        method: String, uri: String, params: Map<String, String>, body: JSONObject,
        rawBody: ByteArray? = null
    ): Resp {
        val prefs = svc.getSharedPreferences("sonialink", Context.MODE_PRIVATE)
        // Pause + per-agent permission gates. Checked before queueing
        // AND again after any lock/permit wait, immediately before
        // routing, so a command that waited still respects revocation.
        fun blocked(): Resp? {
            if (prefs.getBoolean("paused", false) && uri != "/health")
                return jsonResp(423, svc.err("paused by user"))
            val gate = when {
                uri.startsWith("/sms") -> "perm_sms" to "SMS"
                uri.startsWith("/call") -> "perm_calls" to "Calls"
                uri.startsWith("/files") -> "perm_files" to "Files"
                uri == "/camera" || uri == "/record" -> "perm_media" to "Camera & mic"
                uri.startsWith("/notifications") -> "perm_notifications" to "Notifications"
                else -> null
            }
            if (gate != null && !prefs.getBoolean(gate.first, true))
                return jsonResp(403, svc.err("${gate.second} is turned off for the agent in SoniaLink Setup"))
            return null
        }
        blocked()?.let { it.errCat = errCategory(it); logActivity(method, uri, it.status); return it }
        val wantUi = body.optBoolean("returnUi", false)
        val wantShot = body.optBoolean("returnShot", false)
        val started = System.currentTimeMillis()
        val resp = try {
            fun guarded(): Resp {
                blocked()?.let { return it }
                // /health stays answerable while paused, but extras
                // must not leak UI/picture through it in that state.
                val extrasAllowed = uri != "/health" ||
                    !prefs.getBoolean("paused", false)
                // returnUi: snapshot before the action (under the same
                // lock the action runs with) so the reply delta is
                // exactly what this action changed. Never snapshot or
                // return UI/picture for a blocked/banking foreground,
                // and paused/permission-blocked replies carry neither.
                val beforeHash = if (extrasAllowed && wantUi &&
                    !svc.isBlocked(svc.currentPackage()))
                    runCatching { svc.uiSnapshotHash() }.getOrNull() else null
                val r = route(method, uri, params, body, rawBody)
                if (extrasAllowed && wantUi)
                    r.ui = runCatching { svc.uiDeltaAfter(beforeHash) }.getOrNull()
                if (extrasAllowed && wantShot && r.mime == "application/json" &&
                    !svc.isBlocked(svc.currentPackage())
                ) r.shot = runCatching { svc.smallShot() }.getOrNull()
                return r
            }
            val filePath = if (uri.startsWith("/files/"))
                body.optString("path").ifEmpty { params["path"] ?: "" } else null
            when {
                // Install opens the installer UI and is heavy: take both.
                uri == "/install" -> { uiLock.lock(); try {
                    heavyGate.acquire(); try { guarded() } finally { heavyGate.release() }
                } finally { uiLock.unlock() } }
                uri in uiPaths -> { uiLock.lock(); try { guarded() } finally { uiLock.unlock() } }
                filePath != null -> { val fl = fileLock(filePath); fl.lock(); try {
                    heavyGate.acquire(); try { guarded() } finally { heavyGate.release() }
                } finally { fl.unlock() } }
                uri in heavyPaths -> { heavyGate.acquire(); try { guarded() } finally { heavyGate.release() } }
                else -> guarded()
            }
        } catch (e: Exception) {
            Log.w(BridgeAccessibilityService.TAG, "dispatch $uri failed", e)
            jsonResp(500, svc.err("failed: ${e.message}"))
        }
        // Stats: commands today, approximate bytes, last processing time.
        val today = java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.US).format(java.util.Date())
        synchronized(statsLock) {
        val ed = prefs.edit()
        if (prefs.getString("stats_day", "") != today) {
            ed.putString("stats_day", today).putInt("stats_cmds", 0).putLong("stats_bytes", 0)
        }
        ed.putInt("stats_cmds", prefs.getInt("stats_cmds", 0) + 1)
            .putLong("stats_bytes", prefs.getLong("stats_bytes", 0) + resp.bytes.size + body.toString().length)
            .putLong("stats_last_ms", System.currentTimeMillis() - started)
            .apply()
        }
        resp.errCat = errCategory(resp)
        logActivity(method, uri, resp.status)
        return resp
    }

    /** Region as "x,y,w,h" or {"x":..,"y":..,"w":..,"h":..} in device px. */
    private fun parseRegion(s: String?): IntArray? {
        if (s.isNullOrBlank()) return null
        return runCatching {
            val t = s.trim()
            if (t.startsWith("{")) {
                val o = JSONObject(t)
                intArrayOf(o.getInt("x"), o.getInt("y"), o.getInt("w"), o.getInt("h"))
            } else {
                val p = t.split(",").map { it.trim().toInt() }
                if (p.size == 4) intArrayOf(p[0], p[1], p[2], p[3]) else null
            }
        }.getOrNull()
    }

    private fun route(
        method: String, uri: String, params: Map<String, String>, body: JSONObject,
        rawBody: ByteArray? = null
    ): Resp {
        fun q(name: String): String? = params[name]
        fun text(name: String): String? = body.optString(name).ifEmpty { q(name) }
        fun ok(obj: JSONObject) = jsonResp(200, obj)
        return when (uri) {
            "/health" -> ok(tools.deviceInfo().put("service", "sonialink-v4")
                .put("relay", if (svc.relayConnected()) "connected" else "off")
                .put("paused", svc.getSharedPreferences("sonialink", Context.MODE_PRIVATE).getBoolean("paused", false))
                .put("profileMissing", profileMissing(svc))
                .put("e2e", "aes-256-gcm")
                .put("caps", JSONObject()
                    .put("batch", true).put("uiDelta", true).put("gz", true)
                    .put("webp", true).put("uiWait", true).put("lanes", true)
                    .put("binary", true).put("uiPush", true)
                    .put("waitFor", true).put("returnUi", true)
                    .put("returnShot", true)
                    .put("errCat", true)))
            "/device" -> ok(tools.deviceInfo())
            "/agent-profile" -> {
                saveAgentProfile(svc, body.optString("name"), body.optString("avatarB64"))
                svc.refreshCursorArtwork()
                // The persistent notification shows the agent name; keep
                // it current when a (self-healed) profile lands.
                svc.updateConnectionNotification()
                ok(JSONObject().put("ok", true).put("profile", "saved"))
            }
            "/location" -> ok(tools.location())
            "/log" -> ok(svc.ok().put("items", JSONArray(activitySnapshot())))
            "/screenshot" -> {
                // No params at all -> small fast default (540px WebP
                // q55). Any explicit param keeps the classic defaults
                // for the rest, so older clients see no change.
                val explicit = listOf("format", "quality", "q", "scale", "region", "w")
                    .any { q(it) != null }
                val format = (q("format") ?: if (explicit) "jpeg" else "webp").lowercase()
                val quality = q("quality")?.toIntOrNull() ?: q("q")?.toIntOrNull()
                    ?: if (explicit) 70 else 55
                val scale = q("scale")?.toFloatOrNull()
                val region = parseRegion(q("region"))
                val w = q("w")?.toIntOrNull() ?: if (explicit) 720 else 540
                val img = svc.screenshotEx(format, quality, scale, region, w)
                if (img == null) jsonResp(500, svc.err("screenshot failed"))
                else Resp(200, when (format) {
                    "png" -> "image/png"
                    "webp" -> "image/webp"
                    else -> "image/jpeg"
                }, img)
            }
            "/ui" -> {
                val compact = q("full") != "1"
                val base = if (q("delta") == "1") q("base") else null
                ok(svc.uiResponse(compact, base, q("hash")))
            }
            "/windows" -> ok(svc.windowsJson())
            "/find" -> ok(svc.find(q("text"), q("id")))
            "/tap" -> ok(when {
                body.has("id") -> svc.tapId(body.getString("id"))
                body.has("text") -> svc.tapText(body.getString("text"))
                else -> svc.tapXY(body.getInt("x"), body.getInt("y"))
            })
            "/longpress" -> ok(svc.longPress(
                text("text"), text("id"),
                if (body.has("x")) body.getInt("x") else null,
                if (body.has("y")) body.getInt("y") else null,
                body.optLong("ms", 600)))
            "/swipe" -> ok(svc.swipe(
                body.getInt("x1"), body.getInt("y1"), body.getInt("x2"), body.getInt("y2"),
                body.optLong("ms", 300)))
            "/drag" -> ok(svc.drag(
                body.getInt("x1"), body.getInt("y1"), body.getInt("x2"), body.getInt("y2"),
                body.optLong("ms", 600)))
            "/pinch" -> ok(svc.pinch(
                body.getInt("cx"), body.getInt("cy"),
                body.optInt("from", 60), body.optInt("to", 240), body.optLong("ms", 400)))
            "/scroll" -> ok(svc.scroll(
                text("text"), text("id"), (text("direction") ?: "forward") != "backward"))
            "/nodeaction" -> ok(svc.nodeAction(
                text("text"), text("id"), body.getString("action"),
                if (body.has("progress")) body.getDouble("progress").toFloat() else null))
            "/type" -> ok(svc.typeText(body.getString("text")))
            "/key" -> ok(svc.globalKey(body.getString("key")))
            "/launch" -> ok(if (body.has("label"))
                tools.launchLabel(body.getString("label")) else svc.launch(body.getString("package")))
            "/apps" -> ok(tools.apps(q("all") != "1"))
            "/openurl" -> ok(tools.openUrl(body.getString("url")))
            "/share" -> ok(tools.shareText(
                body.getString("text"), body.optString("package").ifEmpty { null }))
            "/settings" -> ok(tools.openSettings(body.getString("what")))
            "/install" -> ok(tools.installApk(body.getString("path")))
            "/alarm" -> ok(tools.alarm(
                body.optInt("hour", 7), body.optInt("minute", 0),
                body.optString("message", ""), body.optInt("timerSec", 0)))
            "/call" -> ok(tools.call(
                body.getString("number"), body.optBoolean("direct", false)))
            "/sms" -> ok(tools.sms(
                body.getString("number"), body.getString("text"), body.optBoolean("send", false)))
            "/contacts" -> ok(tools.contacts(
                q("q") ?: "", q("limit")?.toIntOrNull() ?: 20))
            "/calendar" -> ok(tools.calendar(
                q("days")?.toIntOrNull() ?: 7))
            "/notifications" -> ok(tools.notifications())
            "/notification" -> ok(tools.notificationAction(
                body.getString("key"), body.optInt("action", 0),
                body.optBoolean("dismiss", false),
                body.optString("reply").ifEmpty { null }))
            "/files/list" -> ok(tools.filesList(q("path") ?: ""))
            "/files/read" -> ok(tools.filesRead(
                q("path") ?: "", q("max")?.toIntOrNull() ?: 1_000_000))
            "/files/write" -> ok(
                if (body.optBoolean("rawBody", false) && rawBody != null)
                    tools.filesWriteBytes(body.getString("path"), rawBody)
                else tools.filesWrite(
                    body.getString("path"),
                    if (body.has("text")) body.getString("text") else null,
                    if (body.has("base64")) body.getString("base64") else null))
            "/files/delete" -> ok(tools.filesDelete(body.getString("path")))
            "/files/mkdir" -> ok(tools.filesMkdir(body.getString("path")))
            "/media/recent" -> ok(tools.mediaRecent(
                q("kind") ?: "image", q("limit")?.toIntOrNull() ?: 20))
            "/camera" -> ok(tools.camera(body.optBoolean("video", false)))
            "/record" -> ok(tools.record(body.getString("action")))
            "/speak" -> ok(tools.speak(body.getString("text")))
            "/clipboard" -> ok(if (method == "POST")
                tools.clipboardSet(body.getString("text")) else tools.clipboardGet())
            "/volume" -> ok(tools.volume(
                body.optString("stream", "music"),
                if (body.has("level")) body.getInt("level") else null,
                if (body.has("delta")) body.getInt("delta") else null))
            "/brightness" -> ok(tools.brightness(body.getInt("level")))
            "/screentimeout" -> ok(tools.screenTimeout(body.getInt("ms")))
            "/flashlight" -> ok(tools.flashlight(body.getBoolean("on")))
            "/media" -> ok(tools.media(body.getString("key")))
            "/dnd" -> ok(tools.dnd(body.getBoolean("on")))
            "/vibrate" -> ok(tools.vibrate(body.optLong("ms", 200)))
            "/screen" -> ok(tools.screen(body.getString("action")))
            "/ui/wait" -> {
                val timeout = body.optLong("timeoutMs", 8000).coerceIn(0, 25_000)
                val since = body.optString("sinceHash").ifEmpty { q("sinceHash") }
                val compact = q("full") != "1" && !body.optBoolean("full", false)
                val wantDelta = q("delta") == "1" || body.optInt("delta", 0) == 1 ||
                    body.optBoolean("delta", false)
                val base = if (wantDelta) body.optString("base").ifEmpty { q("base") } else null
                ok(svc.uiWait(since, timeout, compact, base))
            }
            "/waitfor" -> ok(svc.waitForElement(
                text("text"), text("id"),
                body.optLong("timeoutMs", q("timeoutMs")?.toLongOrNull() ?: 8000),
                body.optBoolean("gone", q("gone") == "1" || q("gone") == "true")))
            "/batch" -> {
                val actions = body.optJSONArray("actions") ?: JSONArray()
                val results = JSONArray()
                val stopOnError = body.optBoolean("stopOnError", false)
                val n = minOf(actions.length(), 20)
                for (i in 0 until n) {
                    val a = actions.optJSONObject(i) ?: JSONObject()
                    val m = a.optString("method", "GET")
                    val p = a.optString("path", "")
                    val aq = a.optJSONObject("query") ?: JSONObject()
                    val aparams = mutableMapOf<String, String>()
                    aq.keys().forEach { k -> aparams[k] = aq.optString(k) }
                    val ab = a.optJSONObject("body") ?: JSONObject()
                    // Conditional action: wait for an element first.
                    // On timeout the action is skipped with a clear
                    // error; the rest of the batch still runs unless
                    // stopOnError. Gates re-check in dispatch() after
                    // the wait, and the wait itself aborts on pause.
                    val wf = a.optJSONObject("waitFor")
                    if (wf != null) {
                        val waited = svc.waitForElement(
                            wf.optString("text").ifEmpty { null },
                            wf.optString("id").ifEmpty { null },
                            wf.optLong("timeoutMs", 8000),
                            wf.optBoolean("gone", false))
                        if (!waited.optBoolean("ok", false)) {
                            val waitStatus =
                                if (waited.optString("error") == "paused by user") 423 else 408
                            results.put(JSONObject().put("status", waitStatus)
                                .put("body", waited.put("skipped", true)))
                            if (stopOnError) break
                            continue
                        }
                    }
                    // dispatch() re-applies pause + permission gates per action.
                    val r = if (p == "/batch") jsonResp(400, svc.err("nested batch not allowed"))
                            else dispatch(m, p, aparams, ab)
                    val item = JSONObject().put("status", r.status)
                    if (r.mime == "application/json") {
                        val itemBody = runCatching { JSONObject(String(r.bytes, Charsets.UTF_8)) }
                            .getOrDefault(JSONObject().put("raw", String(r.bytes, Charsets.UTF_8)))
                        r.ui?.let { itemBody.put("ui", it) }
                        r.shot?.let {
                            itemBody.put("shotB64", Base64.encodeToString(it, Base64.NO_WRAP))
                            itemBody.put("shotMime", "image/webp")
                        }
                        item.put("body", itemBody)
                    } else {
                        val itemBody = JSONObject()
                            .put("b64", Base64.encodeToString(r.bytes, Base64.NO_WRAP))
                            .put("contentType", r.mime)
                        r.ui?.let { itemBody.put("ui", it) }
                        item.put("body", itemBody)
                    }
                    results.put(item)
                    if (stopOnError && r.status >= 400) break
                    val waitMs = a.optLong("waitMs", 0).coerceIn(0, 10_000)
                    if (waitMs > 0) Thread.sleep(waitMs)
                }
                ok(JSONObject().put("ok", true).put("results", results))
            }
            else -> jsonResp(404, svc.err("unknown path"))
        }
    }
}
