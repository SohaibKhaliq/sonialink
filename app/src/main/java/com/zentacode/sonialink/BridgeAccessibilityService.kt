package com.zentacode.sonialink

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.RectF
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.util.Log
import android.view.Display
import android.view.Gravity
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.ImageView
import androidx.core.app.NotificationCompat
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * SoniaLink bridge service: UI tree, semantic click, set-text, gestures, screenshot.
 * No ADB anywhere. Enabled by Sohaib in Settings -> Accessibility -> Installed apps.
 */
class BridgeAccessibilityService : AccessibilityService() {

    companion object {
        @Volatile var instance: BridgeAccessibilityService? = null
        const val TAG = "SoniaLink"
        // Banking & payment apps are ALWAYS blocked, by default, for
        // every agent — the user cannot unblock these.
        val BLOCKED_PREFIXES = listOf(
            "com.meezanbank", "pk.com.meezan", "com.jazzcash", "com.easypaisa",
            "com.google.android.apps.wallet", "com.paypal", "com.stripe",
            "com.hbl", "com.ubl", "com.mcb", "com.bankalfalah", "com.alfalah",
            "com.faysalbank", "com.jsbank", "com.askaribank", "com.soneribank",
            "com.habibmetro", "com.alliedbank", "com.nbp", "com.scb",
            "com.sadapay", "com.nayapay", "com.wise", "com.transferwise",
            "com.revolut", "com.binance", "com.coinbase", "com.raast",
            "com.kuickpay", "com.payfast", "com.samsung.android.spay",
            "com.google.android.apps.nbu.paisa", "in.org.npci",
            "pk.com.telenor.phoenix", "com.techlogix.mobilinkcustomer",
            "pk.upaisa", "com.ofss.tx"
        )
        // Package-name signals for banking/finance apps not listed above.
        val BANKING_KEYWORDS = listOf(
            "bank", "jazzcash", "easypaisa", "sadapay", "nayapay",
            "paypal", "meezan", "alfalah", "faysal", "askari", "soneri",
            "habib", "raast", "kuickpay", "payfast", "binance", "revolut",
            "upaisa", "paisa", "wallet", "phoenix"
        )
        // App-label signals: catches banking apps from any country or
        // region whose package name gives nothing away.
        val BANKING_LABEL_KEYWORDS = listOf(
            "bank", "jazzcash", "easypaisa", "upaisa", "meezan", "paypal",
            "sadapay", "nayapay", "wallet", "binance", "revolut", "wise",
            "alfalah", "faysal", "askari", "soneri", "habib", "raast",
            "hbl", "ubl", "mcb", "payfast", "kuickpay", "banco", "banque",
            "sparkasse", "volksbank", "caixa", "banc"
        )

        fun isBankingPackage(pkg: String): Boolean {
            val p = pkg.lowercase()
            if (BLOCKED_PREFIXES.any { p.startsWith(it) }) return true
            return BANKING_KEYWORDS.any { p.contains(it) }
        }

        fun isBankingLabel(label: String): Boolean {
            val l = label.lowercase()
            return BANKING_LABEL_KEYWORDS.any { l.contains(it) }
        }
    }

    private var server: BridgeHttpServer? = null
    private var relay: RelayClient? = null
    private val shotExecutor = Executors.newSingleThreadExecutor()

    // ---- S.O.N.I.A avatar cursor overlay ----
    private val mainHandler = Handler(Looper.getMainLooper())
    private var cursorView: ImageView? = null
    private var cursorParams: WindowManager.LayoutParams? = null
    private var cursorSizePx = 150
    private val fadeCursor = Runnable { cursorView?.animate()?.alpha(0f)?.setDuration(400)?.start() }

    private fun initCursor() {
        runCatching {
            val wm = getSystemService(WINDOW_SERVICE) as WindowManager
            val density = resources.displayMetrics.density
            cursorSizePx = (64 * density).toInt()
            val iv = ImageView(this).apply {
                setImageBitmap(buildCursorBitmap())
                alpha = 0f
            }
            val params = WindowManager.LayoutParams(
                cursorSizePx, cursorSizePx,
                WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE,
                PixelFormat.TRANSLUCENT
            ).apply { gravity = Gravity.TOP or Gravity.START; x = 40; y = 200 }
            wm.addView(iv, params)
            cursorView = iv
            cursorParams = params
            Log.i(TAG, "avatar cursor overlay ready")
        }.onFailure { Log.w(TAG, "cursor overlay failed: ${it.message}") }
    }

    /** Rebuild the cursor artwork from the connected agent's avatar. */
    fun refreshCursorArtwork() {
        mainHandler.post { cursorView?.setImageBitmap(buildCursorBitmap()) }
    }

    /**
     * Cursor artwork: the connected agent's full picture — no crop,
     * no arrow. The whole image fits inside the frame with rounded
     * corners, so the user sees exactly which agent is driving.
     * Until the agent's profile arrives, a ring-only placeholder in
     * the same frame color marks the tap point instead.
     */
    private fun buildCursorBitmap(): Bitmap {
        val size = 224
        val out = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(out)
        val avatarFile = BridgeHttpServer.agentAvatarFile(this)
        val src = if (avatarFile.exists()) {
            BitmapFactory.decodeFile(avatarFile.absolutePath)
        } else null
        if (src != null) {
            val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
            val center = size / 2f
            val radius = size / 2f - 8f
            // Round frame, picture fills it: scale so the picture covers
            // the circle's width, centered — the face stays fully visible.
            canvas.save()
            val path = Path().apply {
                addCircle(center, center, radius, Path.Direction.CW)
            }
            canvas.clipPath(path)
            // Fill the round frame edge to edge, face centered in the
            // upper half so the head clears the top curve.
            val scale = (radius * 2f * 1.12f) / src.width
            val w = src.width * scale
            val h = src.height * scale
            val top = center - h * 0.42f
            canvas.drawBitmap(
                src, null,
                RectF(center - w / 2f, top, center + w / 2f, top + h),
                paint
            )
            canvas.restore()
            paint.style = Paint.Style.STROKE
            paint.strokeWidth = 8f
            paint.color = android.graphics.Color.parseColor("#1B7FE0")
            canvas.drawCircle(center, center, radius, paint)
            return out
        }
        // No avatar stored yet (e.g. the agent paired without sending
        // one): draw a ring-only placeholder so the user still sees
        // where the agent taps. Same ring color as the picture frame;
        // the picture replaces it as soon as a profile arrives.
        val ring = Paint(Paint.ANTI_ALIAS_FLAG)
        ring.style = Paint.Style.STROKE
        ring.strokeWidth = 8f
        ring.color = android.graphics.Color.parseColor("#1B7FE0")
        val center = size / 2f
        canvas.drawCircle(center, center, size / 2f - 8f, ring)
        return out
    }

    /** Move the picture so its center sits on (x, y); pulse on tap. */
    fun showCursor(x: Int, y: Int, pulse: Boolean = true) {
        mainHandler.post {
            val iv = cursorView ?: return@post
            val params = cursorParams ?: return@post
            val wm = getSystemService(WINDOW_SERVICE) as WindowManager
            // Picture center sits on the tap point.
            params.x = (x - cursorSizePx / 2).coerceAtLeast(0)
            params.y = (y - cursorSizePx / 2).coerceAtLeast(0)
            runCatching { wm.updateViewLayout(iv, params) }
            iv.animate().cancel()
            iv.alpha = 1f
            if (pulse) {
                iv.scaleX = 0.8f; iv.scaleY = 0.8f
                iv.animate().scaleX(1.15f).scaleY(1.15f).setDuration(120)
                    .withEndAction { iv.animate().scaleX(1f).scaleY(1f).setDuration(140).start() }
                    .start()
            }
            mainHandler.removeCallbacks(fadeCursor)
            mainHandler.postDelayed(fadeCursor, 2600)
        }
    }

    private fun removeCursor() {
        mainHandler.removeCallbacks(fadeCursor)
        cursorView?.let { v ->
            runCatching { (getSystemService(WINDOW_SERVICE) as WindowManager).removeView(v) }
        }
        cursorView = null
        cursorParams = null
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        Log.i(TAG, "accessibility service connected")
        // Relay-only transport: the HTTP listener is not started; the
        // server object only dispatches E2E envelopes arriving via relay.
        server = BridgeHttpServer(this)
        relay = RelayClient(this, server!!).also { it.startIfEnabled() }
        initCursor()
        mainHandler.postDelayed(relayWatchdog, 45000)
    }

    // Keep the relay always connected: if it drops and stays down, restart it.
    private val relayWatchdog = object : Runnable {
        override fun run() {
            val prefs = getSharedPreferences("sonialink", MODE_PRIVATE)
            if (prefs.getBoolean("relay_enabled", true) && !relayConnected()) {
                Log.w(TAG, "relay watchdog: restarting relay")
                restartRelay()
            }
            mainHandler.postDelayed(this, 45000)
        }
    }

    private fun notifyServiceOff() {
        runCatching {
            val nm = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
            nm.createNotificationChannel(
                NotificationChannel("sonialink_alerts", "SoniaLink alerts",
                    NotificationManager.IMPORTANCE_HIGH))
            val pi = PendingIntent.getActivity(
                this, 7,
                Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
            val n = NotificationCompat.Builder(this, "sonialink_alerts")
                .setSmallIcon(R.mipmap.ic_launcher)
                .setContentTitle("SoniaLink is off")
                .setContentText("Turn Accessibility on so your Muse agent can use this phone.")
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .setAutoCancel(true)
                .setContentIntent(pi)
                .build()
            nm.notify(7001, n)
        }
    }

    /** Tell the user which agent just paired, so a wrong agent is obvious. */
    fun notifyAgentConnected(name: String) {
        runCatching {
            val nm = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
            nm.createNotificationChannel(
                NotificationChannel("sonialink_alerts", "SoniaLink alerts",
                    NotificationManager.IMPORTANCE_HIGH))
            val pi = PendingIntent.getActivity(
                this, 8,
                Intent(this, MainActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
            val n = NotificationCompat.Builder(this, "sonialink_alerts")
                .setSmallIcon(R.mipmap.ic_launcher)
                .setContentTitle("Agent connected")
                .setContentText("$name is now paired with this phone.")
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .setAutoCancel(true)
                .setContentIntent(pi)
                .build()
            nm.notify(7002, n)
        }
    }

    /**
     * Persistent status notification while an agent is connected, so the
     * user always knows the phone is reachable. Dismissible via the
     * Setup toggle; carries a Pause/Resume action.
     */
    fun updateConnectionNotification() {
        runCatching {
            val nm = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
            val prefs = getSharedPreferences("sonialink", MODE_PRIVATE)
            val show = prefs.getBoolean("conn_notif", true) &&
                prefs.getBoolean("paired_once", false) && relayConnected()
            if (!show) {
                nm.cancel(7003)
                return
            }
            nm.createNotificationChannel(
                NotificationChannel("sonialink_status", "SoniaLink status",
                    NotificationManager.IMPORTANCE_LOW))
            val paused = prefs.getBoolean("paused", false)
            val name = BridgeHttpServer.agentName(this)
            val openPi = PendingIntent.getActivity(
                this, 9,
                Intent(this, MainActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
            val pausePi = PendingIntent.getBroadcast(
                this, 10,
                Intent("com.zentacode.sonialink.TOGGLE_PAUSE").setPackage(packageName),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
            val n = NotificationCompat.Builder(this, "sonialink_status")
                .setSmallIcon(R.mipmap.ic_launcher)
                .setContentTitle(if (paused) "$name is paused" else "$name is connected")
                .setContentText(
                    if (paused) "Agent commands are paused. Tap Resume to continue."
                    else "Your Muse agent can use this phone right now.")
                .setPriority(NotificationCompat.PRIORITY_LOW)
                .setOngoing(true)
                .setContentIntent(openPi)
                .addAction(0, if (paused) "Resume" else "Pause", pausePi)
                .build()
            nm.notify(7003, n)
        }
    }

    override fun onUnbind(intent: Intent?): Boolean {
        notifyServiceOff()
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        mainHandler.removeCallbacks(relayWatchdog)
        removeCursor()
        relay?.stop()
        relay = null
        server?.stop()
        instance = null
        super.onDestroy()
    }

    fun relayConnected(): Boolean = relay?.connected == true
    fun restartRelay() { relay?.restart() }
    fun announcePairCode(code: String) { relay?.announce(code) }
    fun serverLog(): List<String> = server?.activitySnapshot() ?: emptyList()

    /** Set by RelayClient: fired on every accessibility event (ui-push). */
    @Volatile var onUiChanged: (() -> Unit)? = null

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        // Wake any /ui/wait long-poll so it can re-check the tree hash.
        synchronized(uiLock) { uiLock.notifyAll() }
        runCatching { onUiChanged?.invoke() }
    }
    override fun onInterrupt() { Log.w(TAG, "service interrupted") }

    fun currentPackage(): String = rootInActiveWindow?.packageName?.toString() ?: ""
    fun isBlocked(pkg: String): Boolean {
        if (isBankingPackage(pkg)) return true
        // Banking apps from any country: the visible app name gives
        // them away even when the package name does not.
        val label = runCatching {
            packageManager.getApplicationLabel(
                packageManager.getApplicationInfo(pkg, 0)).toString()
        }.getOrDefault("")
        if (label.isNotEmpty() && isBankingLabel(label)) return true
        // User's own additions (Setup → Blocked apps), one package per line.
        val custom = getSharedPreferences("sonialink", MODE_PRIVATE)
            .getString("custom_blocklist", "") ?: ""
        return custom.split("\n", ",").map { it.trim() }
            .filter { it.isNotEmpty() }.any { pkg == it || pkg.startsWith(it) }
    }

    /**
     * Serialize the active window's node tree. Password values are masked.
     * Compact mode (default) keeps only nodes that carry meaning — text, description,
     * resource id, clickable or editable — which cuts payload to a few KB per read.
     * The response carries an MD5 "hash" of the node list so the caller can poll
     * cheaply: pass ?hash=<previous> and get {"unchanged":true} (~40 bytes) back.
     */
    fun treeJson(compact: Boolean = true): JSONObject {
        val root = rootInActiveWindow
        val out = JSONObject()
        out.put("package", currentPackage())
        val nodes = JSONArray()
        if (root != null) walk(root, nodes, 0, compact, "0")
        out.put("nodes", nodes)
        val md = java.security.MessageDigest.getInstance("MD5")
        out.put("hash", md.digest(nodes.toString().toByteArray()).joinToString("") { "%02x".format(it) })
        return out
    }

    // ---- UI delta + long-poll wait (speed) ----

    private val uiStateLock = Any()
    private val uiLock = Object()
    @Volatile private var lastSentHash: String? = null
    private var lastSentNodes: Map<String, String> = emptyMap()
    private var lastSentCompact = true

    private fun nodeMapOf(tree: JSONObject): Map<String, String> {
        val map = LinkedHashMap<String, String>()
        val nodes = tree.optJSONArray("nodes") ?: return map
        for (i in 0 until nodes.length()) {
            val nd = nodes.optJSONObject(i) ?: continue
            val p = nd.optString("path")
            if (p.isNotEmpty()) map[p] = nd.toString()
        }
        return map
    }

    /** Caller must hold uiStateLock. */
    private fun storeLastSentLocked(tree: JSONObject, compact: Boolean) {
        lastSentHash = tree.optString("hash")
        lastSentNodes = nodeMapOf(tree)
        lastSentCompact = compact
    }

    /** Caller must hold uiStateLock. Delta form when base matches the last sent tree. */
    private fun deltaOrFullLocked(tree: JSONObject, compact: Boolean, base: String?): JSONObject {
        val hash = tree.optString("hash")
        val canDelta = base != null && base == lastSentHash &&
            compact == lastSentCompact && lastSentNodes.isNotEmpty()
        val out: JSONObject
        if (canDelta) {
            val newMap = nodeMapOf(tree)
            val changed = JSONArray()
            for ((p, s) in newMap) if (lastSentNodes[p] != s) changed.put(JSONObject(s))
            val removed = JSONArray()
            for (p in lastSentNodes.keys) if (!newMap.containsKey(p)) removed.put(p)
            out = JSONObject().put("delta", true).put("hash", hash)
                .put("package", tree.optString("package"))
                .put("changed", changed).put("removed", removed)
        } else {
            out = tree
        }
        storeLastSentLocked(tree, compact)
        return out
    }

    /**
     * /ui response with speed options: knownHash match -> tiny unchanged
     * reply (legacy behaviour); base == last sent hash -> delta of
     * changed/removed nodes keyed by node path; otherwise the full tree.
     */
    fun uiResponse(compact: Boolean, base: String?, knownHash: String?): JSONObject {
        val tree = treeJson(compact)
        val hash = tree.optString("hash")
        synchronized(uiStateLock) {
            if (knownHash != null && knownHash == hash) {
                storeLastSentLocked(tree, compact)
                return ok().put("unchanged", true).put("hash", hash)
            }
            return deltaOrFullLocked(tree, compact, base)
        }
    }

    /**
     * Long-poll: return as soon as the UI hash differs from sinceHash
     * (with the full or delta tree), or {changed:false} on timeout.
     * Accessibility events wake the loop; hash recompute is throttled
     * to at most every 150 ms.
     */
    fun uiWait(sinceHash: String?, timeoutMs: Long, compact: Boolean, base: String?): JSONObject {
        val deadline = System.currentTimeMillis() + timeoutMs.coerceIn(0, 25_000)
        var lastCompute = 0L
        while (true) {
            val now = System.currentTimeMillis()
            if (lastCompute > 0 && now - lastCompute < 150) {
                synchronized(uiLock) { uiLock.wait(150 - (now - lastCompute)) }
            }
            val tree = treeJson(compact)
            lastCompute = System.currentTimeMillis()
            val hash = tree.optString("hash")
            if (sinceHash.isNullOrEmpty() || hash != sinceHash) {
                synchronized(uiStateLock) {
                    return deltaOrFullLocked(tree, compact, base).put("changed", true)
                }
            }
            val remaining = deadline - System.currentTimeMillis()
            if (remaining <= 0) return JSONObject().put("changed", false).put("hash", hash)
            synchronized(uiLock) { uiLock.wait(minOf(remaining, 200L)) }
        }
    }

    /**
     * Snapshot the current tree as the delta base and return its hash.
     * Used before an action with returnUi so the reply can carry only
     * what the action changed.
     */
    fun uiSnapshotHash(): String {
        val tree = treeJson(true)
        synchronized(uiStateLock) { storeLastSentLocked(tree, true) }
        return tree.optString("hash")
    }

    /**
     * After an action: wait briefly (max [maxWaitMs]) for the UI hash to
     * move away from [beforeHash], then return the delta against it
     * (full tree when the base no longer matches). Never returns tree
     * content for a blocked/banking foreground app.
     */
    fun uiDeltaAfter(beforeHash: String?, maxWaitMs: Long = 400): JSONObject? {
        if (isBlocked(currentPackage())) return null
        val deadline = System.currentTimeMillis() + maxWaitMs.coerceIn(0, 400)
        while (beforeHash != null && System.currentTimeMillis() < deadline) {
            if (treeJson(true).optString("hash") != beforeHash) break
            val remaining = deadline - System.currentTimeMillis()
            if (remaining <= 0) break
            synchronized(uiLock) { uiLock.wait(minOf(remaining, 100L)) }
        }
        if (isBlocked(currentPackage())) return null
        return uiResponse(true, beforeHash, null)
    }

    /**
     * Meta for a pushed ui-event: hash always, package only when the
     * foreground app is not blocked/banking (its name never leaves).
     */
    fun uiPushMeta(): JSONObject {
        val pkg = currentPackage()
        val meta = JSONObject()
            .put("type", "ui-changed")
            .put("hash", treeJson(true).optString("hash"))
            .put("at", System.currentTimeMillis())
        if (pkg.isNotEmpty() && !isBlocked(pkg)) meta.put("package", pkg)
        return meta
    }

    /**
     * Wait until an element with [text] or [id] appears (or, with
     * [gone], disappears). Aborts on pause or a blocked foreground app.
     * Returns {ok, found, waitedMs}; ok=false with an error on timeout.
     */
    fun waitForElement(text: String?, id: String?, timeoutMs: Long, gone: Boolean): JSONObject {
        if (text.isNullOrEmpty() && id.isNullOrEmpty())
            return err("give text or id").put("found", false).put("waitedMs", 0)
        val started = System.currentTimeMillis()
        val deadline = started + timeoutMs.coerceIn(0, 25_000)
        fun present(): Boolean = resolve(text, id) != null
        while (true) {
            if (getSharedPreferences("sonialink", MODE_PRIVATE).getBoolean("paused", false))
                return err("paused by user").put("found", false)
                    .put("waitedMs", System.currentTimeMillis() - started)
            if (isBlocked(currentPackage()))
                return err("current app is blocklisted").put("found", false)
                    .put("waitedMs", System.currentTimeMillis() - started)
            val found = present()
            if (found != gone)
                return ok().put("found", found)
                    .put("waitedMs", System.currentTimeMillis() - started)
            val remaining = deadline - System.currentTimeMillis()
            if (remaining <= 0)
                return err(
                    if (gone) "timeout waiting for element to disappear"
                    else "timeout waiting for element"
                ).put("found", found)
                    .put("waitedMs", System.currentTimeMillis() - started)
            synchronized(uiLock) { uiLock.wait(minOf(remaining, 150L)) }
        }
    }

    private fun walk(node: AccessibilityNodeInfo, acc: JSONArray, depth: Int, compact: Boolean, path: String) {
        if (depth > 40) return
        val text = if (node.isPassword) "***" else (node.text?.toString() ?: "")
        val desc = node.contentDescription?.toString() ?: ""
        val id = node.viewIdResourceName ?: ""
        val meaningful = text.isNotEmpty() || desc.isNotEmpty() || id.isNotEmpty() ||
            node.isClickable || node.isEditable
        if (!compact || meaningful) {
            val b = Rect().also { node.getBoundsInScreen(it) }
            val o = JSONObject()
            o.put("text", text)
            o.put("desc", desc)
            o.put("id", id)
            o.put("class", node.className?.toString() ?: "")
            o.put("clickable", node.isClickable)
            o.put("editable", node.isEditable)
            o.put("focused", node.isFocused)
            o.put("bounds", JSONArray(listOf(b.left, b.top, b.right, b.bottom)))
            o.put("path", path)
            acc.put(o)
        }
        for (i in 0 until node.childCount) node.getChild(i)?.let { walk(it, acc, depth + 1, compact, "$path/$i") }
    }

    private fun findByText(root: AccessibilityNodeInfo, needle: String): AccessibilityNodeInfo? {
        val n = needle.trim().lowercase()
        var partial: AccessibilityNodeInfo? = null
        fun dfs(node: AccessibilityNodeInfo): AccessibilityNodeInfo? {
            val t = node.text?.toString()?.trim()?.lowercase() ?: ""
            val d = node.contentDescription?.toString()?.trim()?.lowercase() ?: ""
            if (t == n || d == n) return node
            if (partial == null && (t.contains(n) || d.contains(n))) partial = node
            for (i in 0 until node.childCount) node.getChild(i)?.let { dfs(it)?.let { r -> return r } }
            return null
        }
        return dfs(root) ?: partial
    }

    /** Tap by visible text: semantic ACTION_CLICK first, gesture at node center as fallback. */
    fun tapText(text: String): JSONObject {
        val root = rootInActiveWindow ?: return err("no active window")
        if (isBlocked(currentPackage())) return err("current app is blocklisted")
        val node = findByText(root, text) ?: return err("no element containing '$text'")
        var target: AccessibilityNodeInfo? = node
        while (target != null && !target.isClickable) target = target.parent
        if (target != null && target.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
            val b = Rect().also { node.getBoundsInScreen(it) }
            showCursor(b.centerX(), b.centerY())
            Log.i(TAG, "tap_text '$text' via ACTION_CLICK")
            return ok().put("via", "click")
        }
        val b = Rect().also { node.getBoundsInScreen(it) }
        val r = tapXY(b.centerX(), b.centerY())
        Log.i(TAG, "tap_text '$text' via gesture (${b.centerX()},${b.centerY()})")
        return r.put("via", "gesture")
    }

    fun tapXY(x: Int, y: Int): JSONObject {
        if (isBlocked(currentPackage())) return err("current app is blocklisted")
        showCursor(x, y)
        val path = Path().apply { moveTo(x.toFloat(), y.toFloat()) }
        return gesture(path, 60)
    }

    fun swipe(x1: Int, y1: Int, x2: Int, y2: Int, ms: Long): JSONObject {
        if (isBlocked(currentPackage())) return err("current app is blocklisted")
        showCursor(x1, y1, pulse = false)
        mainHandler.postDelayed({ showCursor(x2, y2) }, ms.coerceIn(50, 3000) / 2)
        val path = Path().apply { moveTo(x1.toFloat(), y1.toFloat()); lineTo(x2.toFloat(), y2.toFloat()) }
        return gesture(path, ms.coerceIn(50, 3000))
    }

    private fun gesture(path: Path, durationMs: Long): JSONObject {
        val latch = CountDownLatch(1)
        var done = false
        val g = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0, durationMs)).build()
        dispatchGesture(g, object : GestureResultCallback() {
            override fun onCompleted(gd: GestureDescription?) { done = true; latch.countDown() }
            override fun onCancelled(gd: GestureDescription?) { latch.countDown() }
        }, null)
        latch.await(5, TimeUnit.SECONDS)
        return if (done) ok() else err("gesture cancelled or timed out")
    }

    /** Exact text entry via ACTION_SET_TEXT on the focused input. */
    fun typeText(text: String): JSONObject {
        if (isBlocked(currentPackage())) return err("current app is blocklisted")
        val focus = findFocus(AccessibilityNodeInfo.FOCUS_INPUT) ?: return err("no focused input field")
        val args = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
        }
        val done = focus.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
        val b = Rect().also { focus.getBoundsInScreen(it) }
        showCursor(b.centerX(), b.centerY())
        Log.i(TAG, "type ${text.length} chars -> $done")
        return if (done) ok() else err("ACTION_SET_TEXT refused by the field")
    }

    fun globalKey(key: String): JSONObject {
        val action = when (key.uppercase()) {
            "BACK" -> GLOBAL_ACTION_BACK
            "HOME" -> GLOBAL_ACTION_HOME
            "RECENTS" -> GLOBAL_ACTION_RECENTS
            "NOTIFICATIONS" -> GLOBAL_ACTION_NOTIFICATIONS
            "QUICK_SETTINGS" -> GLOBAL_ACTION_QUICK_SETTINGS
            "POWER_DIALOG" -> GLOBAL_ACTION_POWER_DIALOG
            "LOCK_SCREEN" -> GLOBAL_ACTION_LOCK_SCREEN
            "TAKE_SCREENSHOT" -> GLOBAL_ACTION_TAKE_SCREENSHOT
            "SPLIT_SCREEN" -> GLOBAL_ACTION_TOGGLE_SPLIT_SCREEN
            else -> return err("key must be BACK|HOME|RECENTS|NOTIFICATIONS|QUICK_SETTINGS|POWER_DIALOG|LOCK_SCREEN|TAKE_SCREENSHOT|SPLIT_SCREEN")
        }
        val dm = resources.displayMetrics
        showCursor(dm.widthPixels / 2, dm.heightPixels - (90 * dm.density).toInt())
        return if (performGlobalAction(action)) ok() else err("global action refused")
    }

    // ---------- full gesture & node control ----------

    private fun findById(root: AccessibilityNodeInfo, id: String): AccessibilityNodeInfo? {
        val list = root.findAccessibilityNodeInfosByViewId(id)
        if (!list.isNullOrEmpty()) return list[0]
        fun dfs(node: AccessibilityNodeInfo): AccessibilityNodeInfo? {
            if ((node.viewIdResourceName ?: "").endsWith(id)) return node
            for (i in 0 until node.childCount) node.getChild(i)?.let { dfs(it)?.let { r -> return r } }
            return null
        }
        return dfs(root)
    }

    private fun resolve(text: String?, id: String?): AccessibilityNodeInfo? {
        val root = rootInActiveWindow ?: return null
        return when {
            !id.isNullOrEmpty() -> findById(root, id)
            !text.isNullOrEmpty() -> findByText(root, text)
            else -> null
        }
    }

    private fun nodeJson(node: AccessibilityNodeInfo): JSONObject {
        val b = Rect().also { node.getBoundsInScreen(it) }
        return JSONObject()
            .put("text", if (node.isPassword) "***" else (node.text?.toString() ?: ""))
            .put("desc", node.contentDescription?.toString() ?: "")
            .put("id", node.viewIdResourceName ?: "")
            .put("class", node.className?.toString() ?: "")
            .put("clickable", node.isClickable).put("editable", node.isEditable)
            .put("scrollable", node.isScrollable).put("focused", node.isFocused)
            .put("bounds", JSONArray(listOf(b.left, b.top, b.right, b.bottom)))
    }

    fun find(text: String?, id: String?): JSONObject {
        val root = rootInActiveWindow ?: return err("no active window")
        val arr = JSONArray()
        fun dfs(node: AccessibilityNodeInfo, depth: Int) {
            if (depth > 40 || arr.length() >= 50) return
            val hit = when {
                !id.isNullOrEmpty() -> (node.viewIdResourceName ?: "").endsWith(id)
                !text.isNullOrEmpty() -> {
                    val n = text.lowercase()
                    (node.text?.toString()?.lowercase()?.contains(n) == true) ||
                        (node.contentDescription?.toString()?.lowercase()?.contains(n) == true)
                }
                else -> false
            }
            if (hit) arr.put(nodeJson(node))
            for (i in 0 until node.childCount) node.getChild(i)?.let { dfs(it, depth + 1) }
        }
        dfs(root, 0)
        return ok().put("matches", arr).put("package", currentPackage())
    }

    fun windowsJson(): JSONObject {
        val arr = JSONArray()
        for (w in windows ?: emptyList()) {
            val b = Rect().also { w.getBoundsInScreen(it) }
            val root = w.root
            arr.put(JSONObject().put("id", w.id).put("type", w.type)
                .put("package", root?.packageName?.toString() ?: "")
                .put("title", w.title?.toString() ?: "")
                .put("active", w.isActive).put("focused", w.isFocused)
                .put("bounds", JSONArray(listOf(b.left, b.top, b.right, b.bottom))))
        }
        return ok().put("windows", arr)
    }

    fun tapId(id: String): JSONObject {
        val node = resolve(null, id) ?: return err("no element with id '$id'")
        var target: AccessibilityNodeInfo? = node
        while (target != null && !target.isClickable) target = target.parent
        if (target != null && target.performAction(AccessibilityNodeInfo.ACTION_CLICK))
            return ok().put("via", "click")
        val b = Rect().also { node.getBoundsInScreen(it) }
        return tapXY(b.centerX(), b.centerY()).put("via", "gesture")
    }

    fun longPress(text: String?, id: String?, x: Int?, y: Int?, ms: Long): JSONObject {
        if (isBlocked(currentPackage())) return err("current app is blocklisted")
        val node = resolve(text, id)
        if (node != null) {
            var target: AccessibilityNodeInfo? = node
            while (target != null && !target.isLongClickable) target = target.parent
            if (target != null && target.performAction(AccessibilityNodeInfo.ACTION_LONG_CLICK))
                return ok().put("via", "longclick")
            val b = Rect().also { node.getBoundsInScreen(it) }
            val path = Path().apply { moveTo(b.centerX().toFloat(), b.centerY().toFloat()) }
            return gesture(path, ms.coerceIn(300, 5000)).put("via", "gesture")
        }
        if (x != null && y != null) {
            val path = Path().apply { moveTo(x.toFloat(), y.toFloat()) }
            return gesture(path, ms.coerceIn(300, 5000))
        }
        return err("give text, id, or x/y")
    }

    fun drag(x1: Int, y1: Int, x2: Int, y2: Int, ms: Long): JSONObject {
        if (isBlocked(currentPackage())) return err("current app is blocklisted")
        val path = Path().apply { moveTo(x1.toFloat(), y1.toFloat()); lineTo(x2.toFloat(), y2.toFloat()) }
        return gesture(path, ms.coerceIn(100, 5000))
    }

    fun pinch(cx: Int, cy: Int, fromR: Int, toR: Int, ms: Long): JSONObject {
        if (isBlocked(currentPackage())) return err("current app is blocklisted")
        val latch = CountDownLatch(1)
        var done = false
        val p1 = Path().apply { moveTo((cx - fromR).toFloat(), cy.toFloat()); lineTo((cx - toR).toFloat(), cy.toFloat()) }
        val p2 = Path().apply { moveTo((cx + fromR).toFloat(), cy.toFloat()); lineTo((cx + toR).toFloat(), cy.toFloat()) }
        val dur = ms.coerceIn(100, 3000)
        val g = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(p1, 0, dur))
            .addStroke(GestureDescription.StrokeDescription(p2, 0, dur)).build()
        dispatchGesture(g, object : GestureResultCallback() {
            override fun onCompleted(gd: GestureDescription?) { done = true; latch.countDown() }
            override fun onCancelled(gd: GestureDescription?) { latch.countDown() }
        }, null)
        latch.await(5, TimeUnit.SECONDS)
        return if (done) ok() else err("pinch cancelled or timed out")
    }

    fun scroll(text: String?, id: String?, forward: Boolean): JSONObject {
        if (isBlocked(currentPackage())) return err("current app is blocklisted")
        val node = resolve(text, id)
        var target: AccessibilityNodeInfo? = node
        while (target != null && !target.isScrollable) target = target.parent
        if (target == null) {
            val root = rootInActiveWindow
            fun dfs(n: AccessibilityNodeInfo): AccessibilityNodeInfo? {
                if (n.isScrollable) return n
                for (i in 0 until n.childCount) n.getChild(i)?.let { dfs(it)?.let { r -> return r } }
                return null
            }
            target = root?.let { dfs(it) }
        }
        if (target != null) {
            val act = if (forward) AccessibilityNodeInfo.ACTION_SCROLL_FORWARD
                      else AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD
            if (target.performAction(act)) return ok().put("via", "scroll-action")
        }
        val dm = resources.displayMetrics
        val cx = dm.widthPixels / 2; val cy = dm.heightPixels / 2
        val dy = dm.heightPixels / 3
        return swipe(cx, if (forward) cy + dy else cy - dy, cx, if (forward) cy - dy else cy + dy, 300)
            .put("via", "swipe")
    }

    fun nodeAction(text: String?, id: String?, action: String, progress: Float?): JSONObject {
        if (isBlocked(currentPackage())) return err("current app is blocklisted")
        val node = resolve(text, id) ?: return err("element not found")
        val act = when (action.lowercase()) {
            "click" -> AccessibilityNodeInfo.ACTION_CLICK
            "longclick" -> AccessibilityNodeInfo.ACTION_LONG_CLICK
            "focus" -> AccessibilityNodeInfo.ACTION_FOCUS
            "accessibility_focus" -> AccessibilityNodeInfo.ACTION_ACCESSIBILITY_FOCUS
            "clear_focus" -> AccessibilityNodeInfo.ACTION_CLEAR_FOCUS
            "select" -> AccessibilityNodeInfo.ACTION_SELECT
            "cut" -> AccessibilityNodeInfo.ACTION_CUT
            "copy" -> AccessibilityNodeInfo.ACTION_COPY
            "paste" -> AccessibilityNodeInfo.ACTION_PASTE
            "expand" -> AccessibilityNodeInfo.ACTION_EXPAND
            "collapse" -> AccessibilityNodeInfo.ACTION_COLLAPSE
            "scroll_forward" -> AccessibilityNodeInfo.ACTION_SCROLL_FORWARD
            "scroll_backward" -> AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD
            "set_progress" -> AccessibilityNodeInfo.AccessibilityAction.ACTION_SET_PROGRESS.id
            else -> return err("unknown action '$action'")
        }
        val done = if (act == AccessibilityNodeInfo.AccessibilityAction.ACTION_SET_PROGRESS.id && progress != null) {
            val args = Bundle().apply {
                putFloat(AccessibilityNodeInfo.ACTION_ARGUMENT_PROGRESS_VALUE, progress) }
            node.performAction(act, args)
        } else node.performAction(act)
        return if (done) ok().put("action", action) else err("action '$action' refused by the element")
    }

    fun launch(pkg: String): JSONObject {
        if (isBlocked(pkg)) return err("package $pkg is blocklisted")
        val intent = packageManager.getLaunchIntentForPackage(pkg) ?: return err("no launch intent for $pkg")
        intent.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
        startActivity(intent)
        Log.i(TAG, "launch $pkg")
        return ok()
    }

    /**
     * Screenshot bytes (API 30+), data-light by default: JPEG scaled to maxW px wide
     * at the given quality (~80–200 KB on the A50 instead of a 1–3 MB PNG).
     * Pass png=true only when pixel-exact evidence is needed. Null on failure.
     */
    fun screenshot(maxW: Int = 720, quality: Int = 70, png: Boolean = false): ByteArray? {
        if (Build.VERSION.SDK_INT < 30) return null
        val latch = CountDownLatch(1)
        var bytes: ByteArray? = null
        takeScreenshot(Display.DEFAULT_DISPLAY, shotExecutor,
            object : TakeScreenshotCallback {
                override fun onSuccess(result: ScreenshotResult) {
                    val bmp = Bitmap.wrapHardwareBuffer(result.hardwareBuffer, result.colorSpace)
                    if (bmp != null) {
                        var sw = bmp.copy(Bitmap.Config.ARGB_8888, false)
                        bmp.recycle()
                        if (sw.width > maxW) {
                            val h = (sw.height.toFloat() * maxW / sw.width).toInt()
                            val scaled = Bitmap.createScaledBitmap(sw, maxW, h, true)
                            sw.recycle()
                            sw = scaled
                        }
                        val baos = ByteArrayOutputStream()
                        if (png) sw.compress(Bitmap.CompressFormat.PNG, 100, baos)
                        else sw.compress(Bitmap.CompressFormat.JPEG, quality.coerceIn(30, 95), baos)
                        bytes = baos.toByteArray()
                        sw.recycle()
                    }
                    runCatching { result.hardwareBuffer.close() }
                    latch.countDown()
                }
                override fun onFailure(errorCode: Int) {
                    Log.w(TAG, "screenshot failed: $errorCode"); latch.countDown()
                }
            })
        latch.await(10, TimeUnit.SECONDS)
        return bytes
    }

    /**
     * Screenshot with speed options: format jpeg|webp|png, quality,
     * scale (0.25–1.0 of the captured bitmap), region crop in device px
     * {x,y,w,h}. With scale == null and region == null this matches the
     * legacy behaviour (resize to maxW wide).
     */
    fun screenshotEx(format: String, quality: Int, scale: Float?, region: IntArray?, maxW: Int): ByteArray? {
        if (Build.VERSION.SDK_INT < 30) return null
        val latch = CountDownLatch(1)
        var bytes: ByteArray? = null
        takeScreenshot(Display.DEFAULT_DISPLAY, shotExecutor,
            object : TakeScreenshotCallback {
                override fun onSuccess(result: ScreenshotResult) {
                    val bmp = Bitmap.wrapHardwareBuffer(result.hardwareBuffer, result.colorSpace)
                    if (bmp != null) {
                        var sw = bmp.copy(Bitmap.Config.ARGB_8888, false)
                        bmp.recycle()
                        if (region != null && region.size == 4) {
                            val x = region[0].coerceIn(0, sw.width - 1)
                            val y = region[1].coerceIn(0, sw.height - 1)
                            val w = region[2].coerceIn(1, sw.width - x)
                            val h = region[3].coerceIn(1, sw.height - y)
                            val cropped = Bitmap.createBitmap(sw, x, y, w, h)
                            sw.recycle()
                            sw = cropped
                        }
                        if (scale != null) {
                            val s = scale.coerceIn(0.25f, 1.0f)
                            if (s < 1.0f) {
                                val nw = (sw.width * s).toInt().coerceAtLeast(1)
                                val nh = (sw.height * s).toInt().coerceAtLeast(1)
                                val scaled = Bitmap.createScaledBitmap(sw, nw, nh, true)
                                sw.recycle()
                                sw = scaled
                            }
                        } else if (sw.width > maxW) {
                            val h = (sw.height.toFloat() * maxW / sw.width).toInt()
                            val scaled = Bitmap.createScaledBitmap(sw, maxW, h, true)
                            sw.recycle()
                            sw = scaled
                        }
                        val baos = ByteArrayOutputStream()
                        when (format) {
                            "png" -> sw.compress(Bitmap.CompressFormat.PNG, 100, baos)
                            "webp" -> sw.compress(Bitmap.CompressFormat.WEBP_LOSSY, quality.coerceIn(30, 95), baos)
                            else -> sw.compress(Bitmap.CompressFormat.JPEG, quality.coerceIn(30, 95), baos)
                        }
                        bytes = baos.toByteArray()
                        sw.recycle()
                    }
                    runCatching { result.hardwareBuffer.close() }
                    latch.countDown()
                }
                override fun onFailure(errorCode: Int) {
                    Log.w(TAG, "screenshot failed: $errorCode"); latch.countDown()
                }
            })
        latch.await(10, TimeUnit.SECONDS)
        return bytes
    }

    /** Small default screenshot: 540px WebP quality 55 (returnShot). */
    fun smallShot(): ByteArray? = screenshotEx("webp", 55, null, null, 540)

    fun ok(): JSONObject = JSONObject().put("ok", true)
    fun err(msg: String): JSONObject = JSONObject().put("ok", false).put("error", msg)
}
