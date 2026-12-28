package com.zentacode.sonialink

import android.content.Context
import android.util.Log
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import okio.ByteString.Companion.toByteString
import org.json.JSONObject
import java.util.UUID
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

/**
 * Cross-network relay client, end-to-end encrypted.
 *
 * The phone dials OUT to the relay over WebSocket (works on any network:
 * home Wi-Fi, mobile data, office), so S.O.N.I.A can reach it without
 * Tailscale or port forwarding. The relay only routes ciphertext:
 *  - hello announces the SHA-256 hash of the current pairing code,
 *  - pair-request carries S.O.N.I.A's ECDH public key; the phone validates
 *    the code hash itself and answers with its public key plus the bridge
 *    token encrypted under the derived AES-256-GCM key,
 *  - cmd-enc / result carry the same E2E envelopes as the direct /e2e route.
 */
class RelayClient(
    private val svc: BridgeAccessibilityService,
    private val server: BridgeHttpServer
) {
    companion object {
        const val DEFAULT_URL = "wss://relay.zentacode.com/ws"
    }

    private val prefs = svc.getSharedPreferences("sonialink", Context.MODE_PRIVATE)
    private val executor = Executors.newSingleThreadScheduledExecutor()
    // Parallel lanes: one slow command must never block the rest.
    // Instant (health/screenshot/tap hints) always has its own threads,
    // heavy (install/files) runs in the background, normal is the rest.
    // Lane is a plaintext hint from newer clients; old clients send none
    // and land in normal, which is still parallel. Same-surface safety
    // (UI mutations) is enforced inside BridgeHttpServer.dispatch.
    private fun lane(threads: Int, queue: Int) = ThreadPoolExecutor(
        threads, threads, 30, TimeUnit.SECONDS,
        ArrayBlockingQueue(queue)
    ) { r -> Thread(r, "sonialink-lane").apply { isDaemon = true } }
    private val instantLane = lane(2, 32)
    private val normalLane = lane(4, 64)
    private val heavyLane = lane(2, 16)
    private val http = OkHttpClient.Builder()
        .pingInterval(30, TimeUnit.SECONDS)
        .build()

    @Volatile var connected: Boolean = false
        private set
    @Volatile private var ws: WebSocket? = null
    @Volatile private var stopped = false
    private var backoffSec = 5L
    @Volatile private var connectedAtMs = 0L
    @Volatile private var reconnectScheduled = false

    // UI push: agent subscribes with {type:"ui-subscribe", on:true};
    // accessibility events then produce throttled encrypted ui-event
    // frames (hash changed only, at least 250 ms apart). Off by
    // default, reset on disconnect, silent while paused.
    @Volatile private var uiSubscribed = false
    private val uiPushExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "sonialink-uipush").apply { isDaemon = true }
    }
    private val uiPushLock = Any()
    private var uiPushQueued = false
    private var lastUiPushAt = 0L
    private var lastUiHash: String? = null

    init {
        svc.onUiChanged = { maybePushUi() }
    }

    private fun maybePushUi() {
        if (!uiSubscribed || stopped) return
        synchronized(uiPushLock) {
            if (uiPushQueued) return
            uiPushQueued = true
        }
        runCatching {
            uiPushExecutor.execute {
                // Clear before pushing so an event landing mid-push
                // queues one more (hash-checked) run instead of being lost.
                synchronized(uiPushLock) { uiPushQueued = false }
                pushUiNow()
            }
        }.onFailure { synchronized(uiPushLock) { uiPushQueued = false } }
    }

    private fun pushUiNow() {
        val socket = ws ?: return
        if (!uiSubscribed || stopped) return
        // Pause: no ui-events at all while the user has paused.
        if (prefs.getBoolean("paused", false)) return
        val sinceLast = System.currentTimeMillis() - lastUiPushAt
        if (lastUiPushAt > 0 && sinceLast < 250) {
            Thread.sleep(250 - sinceLast)
            if (!uiSubscribed || stopped || prefs.getBoolean("paused", false)) return
        }
        val key = E2eCrypto.sessionKey(svc) ?: return
        // uiPushMeta omits the package for blocked/banking apps.
        val meta = svc.uiPushMeta()
        val hash = meta.optString("hash")
        if (hash == lastUiHash) return
        val (iv, ct) = E2eCrypto.encryptBinary(svc, key, meta, ByteArray(0))
        val frame = SlbFrame.encode(
            SlbFrame.TYPE_UI_EVENT, "", SlbFrame.LANE_INSTANT, iv, ct)
        if (socket.send(frame.toByteString())) {
            lastUiHash = hash
            lastUiPushAt = System.currentTimeMillis()
        }
    }

    private fun deviceToken(): String {
        var t = prefs.getString("device_token", null)
        if (t.isNullOrEmpty()) {
            t = UUID.randomUUID().toString() + UUID.randomUUID().toString()
            prefs.edit().putString("device_token", t).apply()
        }
        return t
    }

    fun startIfEnabled() {
        // The relay is fixed and always on; there is no user switch.
        connect()
    }

    fun restart() {
        stopped = false
        ws?.close(1000, "restart")
        ws = null
        connected = false
        startIfEnabled()
    }

    fun stop() {
        stopped = true
        uiSubscribed = false
        ws?.close(1000, "service stopped")
        ws = null
        connected = false
        executor.shutdownNow()
        uiPushExecutor.shutdownNow()
        instantLane.shutdownNow(); normalLane.shutdownNow(); heavyLane.shutdownNow()
    }

    fun announce(code: String) {
        ws?.send(
            JSONObject().put("type", "code")
                .put("codeHash", E2eCrypto.codeHash(code)).toString()
        )
    }

    private fun connect() {
        if (stopped) return
        val url = DEFAULT_URL
        Log.i(BridgeAccessibilityService.TAG, "relay connecting to $url")
        val request = Request.Builder().url(url).build()
        ws = http.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                connected = true
                connectedAtMs = System.currentTimeMillis()
                // Backoff is NOT reset here: a connection that opens
                // then drops at once must keep backing off instead of
                // reconnecting every few seconds forever. It resets
                // only after a stable connection (see scheduleReconnect).
                uiSubscribed = false
                lastUiHash = null
                val hello = JSONObject()
                    .put("type", "hello")
                    .put("deviceId", E2eCrypto.deviceId(svc))
                    .put("deviceToken", deviceToken())
                    .put("caps", JSONObject()
                        .put("binary", true).put("uiPush", true))
                BridgeHttpServer.currentPairCode(svc)?.let {
                    hello.put("codeHash", E2eCrypto.codeHash(it))
                }
                webSocket.send(hello.toString())
                Log.i(BridgeAccessibilityService.TAG, "relay connected")
                svc.updateConnectionNotification()
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                runCatching { handle(webSocket, JSONObject(text)) }
                    .onFailure { Log.w(BridgeAccessibilityService.TAG, "relay msg failed", it) }
            }

            override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                runCatching { handleBinary(webSocket, bytes.toByteArray()) }
                    .onFailure { Log.w(BridgeAccessibilityService.TAG, "relay binary failed", it) }
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                connected = false
                uiSubscribed = false
                svc.updateConnectionNotification()
                scheduleReconnect()
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                connected = false
                uiSubscribed = false
                svc.updateConnectionNotification()
                Log.w(BridgeAccessibilityService.TAG, "relay failure: ${t.message}")
                scheduleReconnect()
            }
        })
    }

    private fun scheduleReconnect() {
        if (stopped || reconnectScheduled) return
        // A connection that stayed up a minute was healthy; start the
        // backoff fresh. Quick drops keep doubling up to the cap.
        if (connectedAtMs > 0 &&
            System.currentTimeMillis() - connectedAtMs > 60_000) backoffSec = 5
        connectedAtMs = 0
        val delay = backoffSec
        backoffSec = (backoffSec * 2).coerceAtMost(60)
        reconnectScheduled = true
        runCatching {
            executor.schedule({
                reconnectScheduled = false
                connect()
            }, delay, TimeUnit.SECONDS)
        }.onFailure { reconnectScheduled = false }
    }

    /** Binary cmd frame from the relay; result frame goes back as-is. */
    private fun handleBinary(webSocket: WebSocket, bytes: ByteArray) {
        val frame = SlbFrame.parse(bytes)
        if (frame == null || frame.type != SlbFrame.TYPE_CMD) {
            Log.w(BridgeAccessibilityService.TAG, "binary frame dropped (bad header/type)")
            return
        }
        val pool = when (frame.lane) {
            SlbFrame.LANE_INSTANT -> instantLane
            SlbFrame.LANE_HEAVY -> heavyLane
            else -> normalLane
        }
        val task = Runnable {
            runCatching {
                server.handleE2eBinary(bytes)?.let { result ->
                    // Category code only, ahead of the encrypted frame
                    // (same socket, ordered), so the relay can count
                    // phone-side failures without seeing content.
                    result.errCat?.let { cat ->
                        webSocket.send(JSONObject().put("type", "err-cat")
                            .put("id", frame.id).put("cat", cat).toString())
                    }
                    webSocket.send(result.bytes.toByteString())
                }
            }.onFailure { Log.w(BridgeAccessibilityService.TAG, "binary cmd failed", it) }
        }
        try {
            pool.execute(task)
        } catch (e: RejectedExecutionException) {
            server.binaryErrorFrame(frame.id, frame.lane, 503, "phone busy: lane full, retry")
                ?.let { webSocket.send(it.toByteString()) }
        }
    }

    private fun handle(webSocket: WebSocket, msg: JSONObject) {
        when (msg.optString("type")) {
            "ui-subscribe" -> {
                uiSubscribed = msg.optBoolean("on", false)
                if (uiSubscribed) {
                    lastUiHash = null
                    maybePushUi()
                }
                Log.i(BridgeAccessibilityService.TAG, "ui-subscribe on=$uiSubscribed")
            }
            "pair-request" -> {
                val result = BridgeHttpServer.e2ePair(
                    svc, msg.optString("codeHash"), msg.optString("vmPub")
                )
                if (result != null) {
                    // The pairing agent may introduce itself: name + avatar.
                    BridgeHttpServer.saveAgentProfile(
                        svc, msg.optString("agentName"), msg.optString("avatarB64")
                    )
                    svc.refreshCursorArtwork()
                    svc.notifyAgentConnected(BridgeHttpServer.agentName(svc))
                    // Refresh the persistent status notification right
                    // away, so the new pairing shows even when the
                    // pair arrived without a name/avatar.
                    svc.updateConnectionNotification()
                }
                val out = if (result != null) {
                    result.put("type", "pair-accept")
                } else {
                    JSONObject().put("type", "pair-reject")
                }
                webSocket.send(out.toString())
            }
            "cmd-enc" -> {
                val id = msg.optString("id")
                val envelope = JSONObject()
                    .put("iv", msg.optString("iv"))
                    .put("ct", msg.optString("ct"))
                val pool = when (msg.optString("lane")) {
                    "instant" -> instantLane
                    "heavy" -> heavyLane
                    else -> normalLane
                }
                val task = Runnable {
                    runCatching {
                        val resp = server.handleE2e(envelope)
                        val out = JSONObject().put("type", "result").put("id", id)
                        if (resp.status == 200) {
                            val env = JSONObject(String(resp.bytes, Charsets.UTF_8))
                            out.put("iv", env.getString("iv")).put("ct", env.getString("ct"))
                            resp.errCat?.let { out.put("errCat", it) }
                        } else {
                            out.put("error", String(resp.bytes, Charsets.UTF_8))
                        }
                        webSocket.send(out.toString())
                    }.onFailure { Log.w(BridgeAccessibilityService.TAG, "cmd failed", it) }
                }
                try {
                    pool.execute(task)
                } catch (e: RejectedExecutionException) {
                    // Lane full: answer honestly instead of queueing forever.
                    webSocket.send(JSONObject().put("type", "result").put("id", id)
                        .put("error", "phone busy: lane full, retry").toString())
                }
            }
        }
    }
}
