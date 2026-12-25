package com.zentacode.sonialink

import android.content.Context
import android.util.Log
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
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
        ws?.close(1000, "service stopped")
        ws = null
        connected = false
        executor.shutdownNow()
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
                backoffSec = 5
                val hello = JSONObject()
                    .put("type", "hello")
                    .put("deviceId", E2eCrypto.deviceId(svc))
                    .put("deviceToken", deviceToken())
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

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                connected = false
                svc.updateConnectionNotification()
                scheduleReconnect()
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                connected = false
                svc.updateConnectionNotification()
                Log.w(BridgeAccessibilityService.TAG, "relay failure: ${t.message}")
                scheduleReconnect()
            }
        })
    }

    private fun scheduleReconnect() {
        if (stopped) return
        val delay = backoffSec
        backoffSec = (backoffSec * 2).coerceAtMost(60)
        runCatching {
            executor.schedule({ connect() }, delay, TimeUnit.SECONDS)
        }
    }

    private fun handle(webSocket: WebSocket, msg: JSONObject) {
        when (msg.optString("type")) {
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
