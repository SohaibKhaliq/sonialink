package com.zentacode.sonialink

import android.Manifest
import android.app.AlertDialog
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.Uri
import android.os.BatteryManager
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.provider.Settings
import android.view.View
import android.widget.EditText
import android.widget.ImageView
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import com.google.android.material.switchmaterial.SwitchMaterial
import java.net.Inet4Address
import java.net.NetworkInterface

/**
 * SoniaLink dashboard: bridge status, connection info, pairing code,
 * setup checklist, cross-network relay switch and recent activity.
 */
class MainActivity : AppCompatActivity() {

    private data class NavItem(
        val root: Int, val pill: Int, val icon: Int, val label: Int, val section: Int
    )

    private val handler = Handler(Looper.getMainLooper())
    private var pairCode: String? = null
    private var pairExpiry: Long = 0

    private val ticker = object : Runnable {
        override fun run() {
            refresh()
            handler.postDelayed(this, 1000)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        // Floating pill navigation
        val navItems = listOf(
            NavItem(R.id.navHome, R.id.navHomePill, R.id.navHomeIcon, R.id.navHomeLabel, R.id.secHome),
            NavItem(R.id.navPairing, R.id.navPairingPill, R.id.navPairingIcon, R.id.navPairingLabel, R.id.secPairing),
            NavItem(R.id.navSetup, R.id.navSetupPill, R.id.navSetupIcon, R.id.navSetupLabel, R.id.secSetup),
            NavItem(R.id.navActivity, R.id.navActivityPill, R.id.navActivityIcon, R.id.navActivityLabel, R.id.secActivity),
            NavItem(R.id.navAbout, R.id.navAboutPill, R.id.navAboutIcon, R.id.navAboutLabel, R.id.secAbout)
        )
        fun selectNav(index: Int) {
            val accent = getColor(R.color.accent)
            val muted = getColor(R.color.text_muted)
            navItems.forEachIndexed { i, item ->
                val selected = i == index
                val pill = findViewById<View>(item.pill)
                pill.setBackgroundResource(if (selected) R.drawable.bg_nav_pill else 0)
                findViewById<ImageView>(item.icon).setColorFilter(if (selected) accent else muted)
                val label = findViewById<TextView>(item.label)
                label.visibility = if (selected) View.VISIBLE else View.GONE
                label.setTextColor(accent)
                val sec = findViewById<View>(item.section)
                if (selected) {
                    sec.visibility = View.VISIBLE
                    sec.alpha = 0f
                    sec.translationY = 28f
                    sec.animate().alpha(1f).translationY(0f).setDuration(220).start()
                    pill.scaleX = 0.85f
                    pill.scaleY = 0.85f
                    pill.animate().scaleX(1f).scaleY(1f).setDuration(180).start()
                } else {
                    sec.visibility = View.GONE
                }
            }
        }
        navItems.forEachIndexed { i, item ->
            findViewById<View>(item.root).setOnClickListener { selectNav(i) }
        }
        selectNav(0)

        findViewById<View>(R.id.btnPair).setOnClickListener { startPairing() }
        findViewById<View>(R.id.btnDisconnect).setOnClickListener { confirmDisconnect() }
        findViewById<View>(R.id.rowAccessibility).setOnClickListener {
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        }
        findViewById<View>(R.id.rowNotifications).setOnClickListener {
            startActivity(Intent("android.settings.ACTION_NOTIFICATION_LISTENER_SETTINGS"))
        }
        findViewById<View>(R.id.rowBattery).setOnClickListener {
            startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                Uri.parse("package:$packageName")))
        }
        findViewById<View>(R.id.rowWriteSettings).setOnClickListener {
            startActivity(Intent(Settings.ACTION_MANAGE_WRITE_SETTINGS,
                Uri.parse("package:$packageName")))
        }
        findViewById<View>(R.id.rowAllFiles).setOnClickListener {
            startActivity(Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
                Uri.parse("package:$packageName")))
        }
        findViewById<View>(R.id.btnPermissions).setOnClickListener { requestPerms() }
        findViewById<View>(R.id.btnToken).setOnClickListener { showToken() }
        findViewById<View>(R.id.btnAlert).setOnClickListener {
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        }

        val prefs = getSharedPreferences("sonialink", Context.MODE_PRIVATE)
        val etUrl = findViewById<EditText>(R.id.etRelayUrl)
        etUrl.setText(prefs.getString("relay_url", RelayClient.DEFAULT_URL))
        val sw = findViewById<SwitchMaterial>(R.id.switchRelay)
        sw.isChecked = prefs.getBoolean("relay_enabled", true)
        sw.setOnCheckedChangeListener { _, checked ->
            prefs.edit()
                .putBoolean("relay_enabled", checked)
                .putString("relay_url", etUrl.text.toString().trim())
                .apply()
            BridgeAccessibilityService.instance?.restartRelay()
            refresh()
        }
    }

    private var alertShown = false

    override fun onResume() {
        super.onResume()
        handler.post(ticker)
        // Advise immediately when Accessibility is off: S.O.N.I.A cannot work.
        if (BridgeAccessibilityService.instance == null && !alertShown) {
            alertShown = true
            AlertDialog.Builder(this)
                .setTitle("Accessibility is off")
                .setMessage("Your Muse agent can't use this phone until SoniaLink Bridge is turned on in Accessibility settings.")
                .setPositiveButton("Turn on now") { _, _ ->
                    startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
                }
                .setNegativeButton("Later", null)
                .show()
        }
        if (BridgeAccessibilityService.instance != null) alertShown = false
    }

    override fun onPause() {
        handler.removeCallbacks(ticker)
        super.onPause()
    }

    private fun startPairing() {
        pairCode = BridgeHttpServer.newPairCode(this)
        pairExpiry = BridgeHttpServer.pairExpiry(this)
        pairCode?.let { BridgeAccessibilityService.instance?.announcePairCode(it) }
        refresh()
    }

    private fun requestPerms() {
        ActivityCompat.requestPermissions(this, arrayOf(
            Manifest.permission.CAMERA,
            Manifest.permission.RECORD_AUDIO,
            Manifest.permission.READ_CONTACTS,
            Manifest.permission.READ_CALENDAR,
            Manifest.permission.CALL_PHONE,
            Manifest.permission.SEND_SMS,
            Manifest.permission.ACCESS_FINE_LOCATION,
            Manifest.permission.ACCESS_COARSE_LOCATION,
            Manifest.permission.READ_EXTERNAL_STORAGE,
            Manifest.permission.POST_NOTIFICATIONS
        ), 42)
    }

    private fun showToken() {
        AlertDialog.Builder(this)
            .setTitle("Bridge token")
            .setMessage("Secure handover only. Never paste this in chat.\n\n" +
                BridgeHttpServer.token(this))
            .setPositiveButton("Close", null)
            .show()
    }

    private fun refresh() {
        val svc = BridgeAccessibilityService.instance
        val running = svc != null
        val prefs = getSharedPreferences("sonialink", Context.MODE_PRIVATE)

        val relayOn = svc?.relayConnected() == true
        val relayEnabled = prefs.getBoolean("relay_enabled", true)

        findViewById<View>(R.id.dotStatus).setBackgroundResource(
            if (running && relayOn) R.drawable.bg_dot_ok else R.drawable.bg_dot_off)
        updatePulse(running && relayOn)
        findViewById<TextView>(R.id.tvAgentStatus).text = when {
            running && relayOn -> "SoniaLink · Connected"
            !running -> "SoniaLink · Accessibility off"
            else -> "SoniaLink · Connecting…"
        }
        findViewById<TextView>(R.id.tvAgentName).text = BridgeHttpServer.agentName(this)
        loadAgentAvatar()
        val tvBig = findViewById<TextView>(R.id.tvStatusBig)
        val tvSub = findViewById<TextView>(R.id.tvStatusSub)
        when {
            !running -> {
                tvBig.text = "Not connected"
                tvSub.text = "Accessibility is off — turn it on so your agent can work."
            }
            !relayEnabled -> {
                tvBig.text = "Relay off"
                tvSub.text = "Turn the relay on to connect from any network."
            }
            relayOn -> {
                tvBig.text = "Connected"
                tvSub.text = "Reachable from any network."
            }
            else -> {
                tvBig.text = "Connecting…"
                tvSub.text = "Relay is reconnecting automatically."
            }
        }
        findViewById<View>(R.id.cardAlert).visibility = if (running) View.GONE else View.VISIBLE

        findViewById<TextView>(R.id.tvDevice).text =
            "${Build.MODEL} · Android ${Build.VERSION.RELEASE}"
        findViewById<TextView>(R.id.tvBattery).text = batteryText()

        val paired = prefs.getBoolean("paired_once", false)
        val tvPaired = findViewById<TextView>(R.id.tvPaired)
        tvPaired.text = if (paired) "Yes" else "Not yet"
        tvPaired.setTextColor(getColor(if (paired) R.color.ok else R.color.warn))

        // Pairing code boxes + countdown
        val tvCountdown = findViewById<TextView>(R.id.tvCountdown)
        val codeBoxes = findViewById<View>(R.id.codeBoxes)
        val tvPairedBig = findViewById<TextView>(R.id.tvPairedBig)
        val boxIds = listOf(R.id.code1, R.id.code2, R.id.code3, R.id.code4, R.id.code5, R.id.code6)
        val code = pairCode
        if (code != null) {
            val left = ((pairExpiry - System.currentTimeMillis()) / 1000).toInt()
            if (left > 0) {
                codeBoxes.visibility = View.VISIBLE
                tvPairedBig.visibility = View.GONE
                boxIds.forEachIndexed { i, id ->
                    findViewById<TextView>(id).text =
                        if (i < code.length) code[i].toString() else "–"
                }
                tvCountdown.text = "Send this code to your Muse agent in chat. Expires in ${left / 60}:${"%02d".format(left % 60)}."
            } else {
                pairCode = null
                boxIds.forEach { findViewById<TextView>(it).text = "–" }
                tvCountdown.text = "Code expired. Tap Start pairing for a new one."
            }
        } else if (paired) {
            codeBoxes.visibility = View.GONE
            tvPairedBig.visibility = View.VISIBLE
            tvCountdown.text = "Paired with ${BridgeHttpServer.agentName(this)}. To switch agents, disconnect first, then start pairing with the new agent."
        } else {
            codeBoxes.visibility = View.VISIBLE
            tvPairedBig.visibility = View.GONE
        }
        findViewById<View>(R.id.btnDisconnect).visibility =
            if (paired && code == null) View.VISIBLE else View.GONE

        // Checklist
        setRow(R.id.dotAccessibility, R.id.stateAccessibility, running)
        setRow(R.id.dotNotifications, R.id.stateNotifications, notificationAccessOn())
        setRow(R.id.dotBattery, R.id.stateBattery, batteryUnrestricted())
        setRow(R.id.dotWriteSettings, R.id.stateWriteSettings, Settings.System.canWrite(this))
        setRow(R.id.dotAllFiles, R.id.stateAllFiles,
            Environment.isExternalStorageManager())

        // Relay status
        val tvRelay = findViewById<TextView>(R.id.tvRelayStatus)
        tvRelay.text = when {
            !prefs.getBoolean("relay_enabled", true) -> "Relay: off"
            relayOn -> "Relay: connected — your Muse agent can reach this phone from any network."
            else -> "Relay: connecting… (needs the Accessibility service ON)"
        }

        // Activity log
        val log = svc?.serverLog() ?: emptyList()
        findViewById<TextView>(R.id.tvLog).text =
            if (log.isEmpty()) "No bridge activity yet." else log.takeLast(6).joinToString("\n")
    }

    private fun setRow(dotId: Int, stateId: Int, on: Boolean) {
        findViewById<View>(dotId).setBackgroundResource(
            if (on) R.drawable.bg_dot_ok else R.drawable.bg_dot_off)
        val state = findViewById<TextView>(stateId)
        state.text = if (on) "ON" else "OFF"
        state.setTextColor(getColor(if (on) R.color.ok else R.color.danger))
    }

    private fun confirmDisconnect() {
        val name = BridgeHttpServer.agentName(this)
        androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle("Disconnect $name?")
            .setMessage("This phone will forget the pairing keys, tokens and agent profile. $name will no longer be able to reach this phone. You can then pair a different Muse agent.")
            .setPositiveButton("Disconnect") { _, _ ->
                BridgeHttpServer.unpair(this)
                pairCode = null
                avatarLoadedFor = -1
                BridgeAccessibilityService.instance?.let {
                    it.restartRelay()
                    it.refreshCursorArtwork()
                }
                Toast.makeText(this, "Agent disconnected", Toast.LENGTH_SHORT).show()
                refresh()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private var avatarLoadedFor: Long = -1

    private fun loadAgentAvatar() {
        val f = BridgeHttpServer.agentAvatarFile(this)
        val iv = findViewById<ImageView>(R.id.imgAgentAvatar)
        if (!f.exists()) {
            if (avatarLoadedFor != 0L) {
                avatarLoadedFor = 0
                iv.setPadding(12, 12, 12, 12)
                iv.setImageResource(R.drawable.ic_person)
            }
            return
        }
        val stamp = f.lastModified()
        if (stamp == avatarLoadedFor) return
        avatarLoadedFor = stamp
        runCatching {
            val src = android.graphics.BitmapFactory.decodeFile(f.absolutePath) ?: return
            val size = 224
            val out = android.graphics.Bitmap.createBitmap(size, size, android.graphics.Bitmap.Config.ARGB_8888)
            val canvas = android.graphics.Canvas(out)
            val paint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG)
            canvas.save()
            val path = android.graphics.Path().apply {
                addCircle(size / 2f, size / 2f, size / 2f, android.graphics.Path.Direction.CW)
            }
            canvas.clipPath(path)
            val scale = maxOf(size.toFloat() / src.width, size.toFloat() / src.height)
            val w = src.width * scale
            val h = src.height * scale
            canvas.drawBitmap(
                src, null,
                android.graphics.RectF((size - w) / 2f, (size - h) / 2f, (size + w) / 2f, (size + h) / 2f),
                paint
            )
            canvas.restore()
            iv.setPadding(0, 0, 0, 0)
            iv.setImageBitmap(out)
        }
    }

    private var pulseAnim: android.animation.ObjectAnimator? = null

    private fun updatePulse(connected: Boolean) {
        val ring = findViewById<View>(R.id.dotRing)
        if (connected) {
            ring.visibility = View.VISIBLE
            if (pulseAnim == null) {
                pulseAnim = android.animation.ObjectAnimator.ofFloat(ring, "alpha", 0.55f, 0f).apply {
                    duration = 1400
                    repeatCount = android.animation.ValueAnimator.INFINITE
                    addUpdateListener {
                        val t = it.animatedFraction
                        ring.scaleX = 0.6f + 0.9f * t
                        ring.scaleY = 0.6f + 0.9f * t
                    }
                    start()
                }
            }
        } else {
            pulseAnim?.cancel()
            pulseAnim = null
            ring.visibility = View.INVISIBLE
        }
    }

    private fun batteryText(): String {
        val intent = registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
            ?: return "—"
        val level = intent.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
        val scale = intent.getIntExtra(BatteryManager.EXTRA_SCALE, -1)
        val status = intent.getIntExtra(BatteryManager.EXTRA_STATUS, -1)
        if (level < 0 || scale <= 0) return "—"
        val pct = level * 100 / scale
        val charging = status == BatteryManager.BATTERY_STATUS_CHARGING ||
            status == BatteryManager.BATTERY_STATUS_FULL
        return if (charging) "$pct% · charging" else "$pct%"
    }

    private fun notificationAccessOn(): Boolean {
        val flat = Settings.Secure.getString(contentResolver, "enabled_notification_listeners")
            ?: return false
        val cn = ComponentName(this, SoniaNotificationListener::class.java)
        return flat.split(":").any { ComponentName.unflattenFromString(it) == cn }
    }

    private fun batteryUnrestricted(): Boolean {
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        return pm.isIgnoringBatteryOptimizations(packageName)
    }

    private fun lanIp(): String? {
        var lan: String? = null
        runCatching {
            val ifaces = NetworkInterface.getNetworkInterfaces()
            while (ifaces.hasMoreElements()) {
                val addrs = ifaces.nextElement().inetAddresses
                while (addrs.hasMoreElements()) {
                    val a = addrs.nextElement()
                    if (a is Inet4Address && !a.isLoopbackAddress && a.isSiteLocalAddress) {
                        lan = a.hostAddress
                    }
                }
            }
        }
        return lan
    }
}
