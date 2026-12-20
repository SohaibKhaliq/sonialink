package com.zentacode.sonialink

import android.content.Context
import android.util.Base64
import android.util.Log
import fi.iki.elonen.NanoHTTPD
import org.json.JSONArray
import org.json.JSONObject
import java.security.SecureRandom
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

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

    class Resp(val status: Int, val mime: String, val bytes: ByteArray)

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
        val cmd = runCatching { JSONObject(plain) }.getOrNull()
            ?: return jsonResp(400, svc.err("bad command"))
        if (cmd.optString("token") != token(svc)) {
            return jsonResp(401, svc.err("bad token"))
        }
        val method = cmd.optString("method", "GET")
        val path = cmd.optString("path", "/health")
        val query = cmd.optJSONObject("query") ?: JSONObject()
        val params = mutableMapOf<String, String>()
        query.keys().forEach { k -> params[k] = query.optString(k) }
        val body = cmd.optJSONObject("body") ?: JSONObject()
        val resp = dispatch(method, path, params, body)
        val outPlain = JSONObject()
            .put("status", resp.status)
            .put("mime", resp.mime)
            .put("bodyB64", Base64.encodeToString(resp.bytes, Base64.NO_WRAP))
        val env = E2eCrypto.encrypt(svc, key, outPlain.toString())
        return jsonResp(200, env)
    }

    /** Internal routing. Callers must have authenticated (E2E token check). */
    fun dispatch(
        method: String, uri: String, params: Map<String, String>, body: JSONObject
    ): Resp {
        val prefs = svc.getSharedPreferences("sonialink", Context.MODE_PRIVATE)
        // Pause: the user can suspend the agent without unpairing.
        if (prefs.getBoolean("paused", false) && uri != "/health") {
            val r = jsonResp(423, svc.err("paused by user"))
            logActivity(method, uri, r.status)
            return r
        }
        // Per-agent permission gates set by the user in Setup.
        val gate = when {
            uri.startsWith("/sms") -> "perm_sms" to "SMS"
            uri.startsWith("/call") -> "perm_calls" to "Calls"
            uri.startsWith("/files") -> "perm_files" to "Files"
            uri == "/camera" || uri == "/record" -> "perm_media" to "Camera & mic"
            uri.startsWith("/notifications") -> "perm_notifications" to "Notifications"
            else -> null
        }
        if (gate != null && !prefs.getBoolean(gate.first, true)) {
            val r = jsonResp(403, svc.err("${gate.second} is turned off for the agent in SoniaLink Setup"))
            logActivity(method, uri, r.status)
            return r
        }
        val started = System.currentTimeMillis()
        val resp = try {
            route(method, uri, params, body)
        } catch (e: Exception) {
            Log.w(BridgeAccessibilityService.TAG, "dispatch $uri failed", e)
            jsonResp(500, svc.err("failed: ${e.message}"))
        }
        // Stats: commands today, approximate bytes, last processing time.
        val today = java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.US).format(java.util.Date())
        val ed = prefs.edit()
        if (prefs.getString("stats_day", "") != today) {
            ed.putString("stats_day", today).putInt("stats_cmds", 0).putLong("stats_bytes", 0)
        }
        ed.putInt("stats_cmds", prefs.getInt("stats_cmds", 0) + 1)
            .putLong("stats_bytes", prefs.getLong("stats_bytes", 0) + resp.bytes.size + body.toString().length)
            .putLong("stats_last_ms", System.currentTimeMillis() - started)
            .apply()
        logActivity(method, uri, resp.status)
        return resp
    }

    private fun route(
        method: String, uri: String, params: Map<String, String>, body: JSONObject
    ): Resp {
        fun q(name: String): String? = params[name]
        fun text(name: String): String? = body.optString(name).ifEmpty { q(name) }
        fun ok(obj: JSONObject) = jsonResp(200, obj)
        return when (uri) {
            "/health" -> ok(tools.deviceInfo().put("service", "sonialink-v4")
                .put("relay", if (svc.relayConnected()) "connected" else "off")
                .put("paused", svc.getSharedPreferences("sonialink", Context.MODE_PRIVATE).getBoolean("paused", false))
                .put("e2e", "aes-256-gcm"))
            "/device" -> ok(tools.deviceInfo())
            "/agent-profile" -> {
                saveAgentProfile(svc, body.optString("name"), body.optString("avatarB64"))
                svc.refreshCursorArtwork()
                ok(JSONObject().put("ok", true).put("profile", "saved"))
            }
            "/location" -> ok(tools.location())
            "/log" -> ok(svc.ok().put("items", JSONArray(activitySnapshot())))
            "/screenshot" -> {
                val png = q("format") == "png"
                val w = q("w")?.toIntOrNull() ?: 720
                val quality = q("q")?.toIntOrNull() ?: 70
                val img = svc.screenshot(w, quality, png)
                if (img == null) jsonResp(500, svc.err("screenshot failed"))
                else Resp(200, if (png) "image/png" else "image/jpeg", img)
            }
            "/ui" -> {
                val full = q("full") == "1"
                val tree = svc.treeJson(compact = !full)
                val prev = q("hash")
                if (prev != null && prev == tree.optString("hash"))
                    ok(svc.ok().put("unchanged", true).put("hash", prev))
                else ok(tree)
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
            "/files/write" -> ok(tools.filesWrite(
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
            else -> jsonResp(404, svc.err("unknown path"))
        }
    }
}
