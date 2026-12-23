package com.zentacode.sonialink

import android.Manifest
import android.app.AlertDialog
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Typeface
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
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import com.google.android.material.switchmaterial.SwitchMaterial
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.Inet4Address
import java.net.NetworkInterface
import java.net.URL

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
        applyThemeMode()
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
            findViewById<View>(R.id.secBlocked).visibility = View.GONE
            findViewById<View>(R.id.navBar).visibility = View.VISIBLE
            val accent = getColor(R.color.accent)
            val muted = getColor(R.color.text_muted)
            navItems.forEachIndexed { i, item ->
                val selected = i == index
                val pill = findViewById<View>(item.pill)
                pill.setBackgroundResource(if (selected) R.drawable.bg_nav_pill else 0)
                findViewById<ImageView>(item.icon).setColorFilter(if (selected) accent else muted)
                val label = findViewById<TextView>(item.label)
                label.setTextColor(if (selected) accent else muted)
                label.setTypeface(null, if (selected) Typeface.BOLD else Typeface.NORMAL)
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
        findViewById<View>(R.id.btnCopyInstructions).setOnClickListener {
            val text = findViewById<TextView>(R.id.tvPairInstructions).text
            val cm = getSystemService(CLIPBOARD_SERVICE) as android.content.ClipboardManager
            cm.setPrimaryClip(android.content.ClipData.newPlainText(
                "SoniaLink pairing instructions", text))
            Toast.makeText(this, "Instructions copied — paste them to your Muse agent",
                Toast.LENGTH_SHORT).show()
        }
        findViewById<View>(R.id.btnDisconnect).setOnClickListener { confirmDisconnect() }
        setupAgentControls()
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

    }

    private var alertShown = false

    override fun onResume() {
        super.onResume()
        activityResumed = true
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
        checkForUpdate()
    }

    override fun onPause() {
        activityResumed = false
        updateCheckQueued = false
        handler.removeCallbacks(ticker)
        // Leaving the foreground ends this session: the next time the
        // app comes back (Home and reopen resumes this same Activity),
        // the update check runs again and a dismissed update dialog
        // is shown again. Dismiss any open update dialog first, so
        // reopening never stacks a second prompt over the old one.
        updateDialog?.dismiss()
        updateDialog = null
        updateDialogShownFor = null
        super.onPause()
    }

    // ---- Update check ---------------------------------------------------
    // On every app open, ask GitHub for the latest release. If it is newer
    // than this build, show the release notes with an Update button.
    // "Later" only dismisses for this session: the next app open asks
    // again, so users are never stuck on an old version silently.
    // Offline or any error: fail quietly, the app works as normal.

    // Only guards against concurrent checks; reset when a check ends,
    // so every new foreground session checks again (an offline first
    // attempt retries, and "Later" reminds on the next app open).
    // All three fields are touched on the main thread only.
    private var updateCheckInFlight = false
    private var updateCheckQueued = false
    private var activityResumed = false
    private var updateDialogShownFor: String? = null
    private var updateDialog: AlertDialog? = null

    private fun checkForUpdate() {
        if (updateCheckInFlight) {
            // A resume during an in-flight check still needs its own
            // check: queue one for when the current request ends, so
            // a failed old request never leaves this session unchecked.
            updateCheckQueued = true
            return
        }
        updateCheckInFlight = true
        Thread {
            try {
            runCatching {
                val conn = URL(
                    "https://api.github.com/repos/SohaibKhaliq/sonialink/releases/latest"
                ).openConnection() as HttpURLConnection
                conn.connectTimeout = 5000
                conn.readTimeout = 5000
                // GitHub API rejects requests without a User-Agent.
                conn.setRequestProperty("User-Agent", "SoniaLink-Android")
                conn.setRequestProperty("Accept", "application/vnd.github+json")
                if (conn.responseCode != 200) return@runCatching
                val text = conn.inputStream.bufferedReader().use { it.readText() }
                conn.disconnect()
                val json = JSONObject(text)
                val tag = json.optString("tag_name")
                if (tag.isBlank()) return@runCatching
                val current = runCatching {
                    packageManager.getPackageInfo(packageName, 0).versionName
                }.getOrNull() ?: "0"
                if (!isNewerVersion(tag, current)) return@runCatching
                // Prefer the APK asset link; fall back to the release page.
                var downloadUrl = json.optString("html_url")
                val assets = json.optJSONArray("assets")
                if (assets != null) {
                    for (i in 0 until assets.length()) {
                        val asset = assets.optJSONObject(i) ?: continue
                        if (asset.optString("name").endsWith(".apk", ignoreCase = true)) {
                            val url = asset.optString("browser_download_url")
                            if (url.isNotBlank()) downloadUrl = url
                            break
                        }
                    }
                }
                val notes = cleanReleaseNotes(json.optString("body"))
                runOnUiThread {
                    // Never show the prompt from the background: if the
                    // session already ended, the next app open checks
                    // again and shows it then.
                    if (isFinishing || isDestroyed || !activityResumed) return@runOnUiThread
                    if (updateDialogShownFor == tag) return@runOnUiThread
                    if (updateDialog?.isShowing == true) return@runOnUiThread
                    updateDialogShownFor = tag
                    val label = if (tag.startsWith("v", ignoreCase = true)) tag else "v$tag"
                    val message = buildString {
                        append("A new version of SoniaLink is available. ")
                        append("Updating keeps your pairing and settings.")
                        if (notes.isNotBlank()) {
                            append("\n\n")
                            append(notes)
                        }
                    }
                    val dialog = AlertDialog.Builder(this)
                        .setTitle("Update available — $label")
                        .setMessage(message)
                        .setPositiveButton("Update") { _, _ ->
                            val opened = runCatching {
                                startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(downloadUrl)))
                            }.isSuccess
                            if (!opened) {
                                Toast.makeText(this,
                                    "Could not open the download page",
                                    Toast.LENGTH_SHORT).show()
                            }
                        }
                        .setNegativeButton("Later", null)
                        .create()
                    // Dismissal callbacks are asynchronous: only clear
                    // the field if it still points at this dialog, so
                    // a stale callback cannot orphan a replacement.
                    dialog.setOnDismissListener {
                        if (updateDialog === dialog) updateDialog = null
                    }
                    updateDialog = dialog
                    dialog.show()
                }
            }
            // Any failure (offline, rate limit, bad JSON) is silent.
            } finally {
                // Reset the guard on the main thread, where it is read
                // and set, so onResume always observes the fresh value.
                runOnUiThread {
                    updateCheckInFlight = false
                    if (updateCheckQueued) {
                        updateCheckQueued = false
                        // Only retry while resumed: if that session
                        // already ended, the next onResume starts a
                        // fresh check instead of running in background.
                        if (activityResumed && !isFinishing && !isDestroyed) {
                            checkForUpdate()
                        }
                    }
                }
            }
        }.start()
    }

    /** Numeric dotted-version compare; "v" prefix and junk are ignored. */
    private fun versionParts(version: String): List<Int> =
        version.trim().removePrefix("v").removePrefix("V")
            .split(".")
            .map { part -> part.takeWhile { it.isDigit() }.toIntOrNull() ?: 0 }

    private fun isNewerVersion(latest: String, current: String): Boolean {
        val a = versionParts(latest)
        val b = versionParts(current)
        // A tag with no digits at all is malformed: never prompt for it.
        if (a.all { it == 0 }) return false
        for (i in 0 until maxOf(a.size, b.size)) {
            val x = a.getOrElse(i) { 0 }
            val y = b.getOrElse(i) { 0 }
            if (x != y) return x > y
        }
        return false
    }

    /** Release notes are Markdown; strip the markers for the dialog. */
    private fun cleanReleaseNotes(body: String): String {
        val cleaned = body.lines()
            .map { line ->
                line.trim()
                    .removePrefix("## ").removePrefix("# ")
                    .replace("**", "")
                    .replace("`", "")
            }
            .joinToString("\n")
            .replace(Regex("\n{3,}"), "\n\n")
            .trim()
        return if (cleaned.length > 1500) cleaned.take(1500).trimEnd() + "…" else cleaned
    }

    private fun startPairing() {
        pairCode = BridgeHttpServer.newPairCode(this)
        pairExpiry = BridgeHttpServer.pairExpiry(this)
        // Reconnect so the hello carries the code hash even if the
        // socket was down (e.g. right after a disconnect/token rotation).
        BridgeAccessibilityService.instance?.restartRelay()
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
        val relayEnabled = true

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
            prefs.getBoolean("paused", false) -> {
                tvBig.text = "Paused"
                tvSub.text = "Agent commands are paused. Pairing stays intact."
            }
            !running -> {
                tvBig.text = "Not connected"
                tvSub.text = "Accessibility is off — turn it on so your agent can work."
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
        val btnCopyCode = findViewById<View>(R.id.btnCopyCode)
        btnCopyCode.visibility = if (code != null) View.VISIBLE else View.GONE
        // Stats
        val swPause = findViewById<com.google.android.material.switchmaterial.SwitchMaterial>(R.id.swPause)
        val pausedNow = prefs.getBoolean("paused", false)
        if (swPause.isChecked != pausedNow) swPause.isChecked = pausedNow
        findViewById<TextView>(R.id.tvStatsCmds).text = prefs.getInt("stats_cmds", 0).toString()
        val bytes = prefs.getLong("stats_bytes", 0)
        findViewById<TextView>(R.id.tvStatsData).text = when {
            bytes >= 1_000_000 -> "%.1f MB".format(bytes / 1_000_000.0)
            bytes >= 1000 -> "${bytes / 1000} KB"
            else -> "$bytes B"
        }
        val lastMs = prefs.getLong("stats_last_ms", -1)
        findViewById<TextView>(R.id.tvStatsMs).text = if (lastMs >= 0) "$lastMs ms" else "—"
        if (prefs.getBoolean("paused", false)) {
            tvCountdown.text = "Agent is paused. Turn off Pause agent on Home to resume."
        }

        // Checklist
        setRow(R.id.dotAccessibility, R.id.stateAccessibility, running)
        setRow(R.id.dotNotifications, R.id.stateNotifications, notificationAccessOn())
        setRow(R.id.dotBattery, R.id.stateBattery, batteryUnrestricted())
        setRow(R.id.dotWriteSettings, R.id.stateWriteSettings, Settings.System.canWrite(this))
        setRow(R.id.dotAllFiles, R.id.stateAllFiles,
            Environment.isExternalStorageManager())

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

    private fun applyThemeMode() {
        val mode = getSharedPreferences("sonialink", MODE_PRIVATE).getString("theme_mode", "system")
        androidx.appcompat.app.AppCompatDelegate.setDefaultNightMode(
            when (mode) {
                "light" -> androidx.appcompat.app.AppCompatDelegate.MODE_NIGHT_NO
                "dark" -> androidx.appcompat.app.AppCompatDelegate.MODE_NIGHT_YES
                else -> androidx.appcompat.app.AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM
            }
        )
    }

    private fun setupAgentControls() {
        val prefs = getSharedPreferences("sonialink", MODE_PRIVATE)
        val rg = findViewById<android.widget.RadioGroup>(R.id.rgTheme)
        rg.check(
            when (prefs.getString("theme_mode", "system")) {
                "light" -> R.id.rbThemeLight
                "dark" -> R.id.rbThemeDark
                else -> R.id.rbThemeSystem
            }
        )
        rg.setOnCheckedChangeListener { _, id ->
            val mode = when (id) {
                R.id.rbThemeLight -> "light"
                R.id.rbThemeDark -> "dark"
                else -> "system"
            }
            prefs.edit().putString("theme_mode", mode).apply()
            applyThemeMode()
        }
        val swPause = findViewById<com.google.android.material.switchmaterial.SwitchMaterial>(R.id.swPause)
        swPause.isChecked = prefs.getBoolean("paused", false)
        swPause.setOnCheckedChangeListener { _, on ->
            prefs.edit().putBoolean("paused", on).apply()
            BridgeAccessibilityService.instance?.updateConnectionNotification()
            Toast.makeText(this, if (on) "Agent paused" else "Agent resumed", Toast.LENGTH_SHORT).show()
            refresh()
        }
        val perms = listOf(
            R.id.swPermSms to "perm_sms", R.id.swPermCalls to "perm_calls",
            R.id.swPermFiles to "perm_files", R.id.swPermMedia to "perm_media",
            R.id.swPermNotif to "perm_notifications"
        )
        for ((id, key) in perms) {
            val sw = findViewById<com.google.android.material.switchmaterial.SwitchMaterial>(id)
            sw.isChecked = prefs.getBoolean(key, true)
            sw.setOnCheckedChangeListener { _, on -> prefs.edit().putBoolean(key, on).apply() }
        }
        val swConn = findViewById<com.google.android.material.switchmaterial.SwitchMaterial>(R.id.swConnNotif)
        swConn.isChecked = prefs.getBoolean("conn_notif", true)
        swConn.setOnCheckedChangeListener { _, on ->
            prefs.edit().putBoolean("conn_notif", on).apply()
            BridgeAccessibilityService.instance?.updateConnectionNotification()
        }
        findViewById<View>(R.id.btnBlocklist).setOnClickListener { editBlocklist() }
        findViewById<View>(R.id.btnCopyCode).setOnClickListener {
            val code = pairCode ?: return@setOnClickListener
            val cm = getSystemService(CLIPBOARD_SERVICE) as android.content.ClipboardManager
            cm.setPrimaryClip(android.content.ClipData.newPlainText("SoniaLink pairing", code))
            Toast.makeText(this, "Pairing code copied", Toast.LENGTH_SHORT).show()
        }
        findViewById<View>(R.id.btnCopyLog).setOnClickListener {
            val cm = getSystemService(CLIPBOARD_SERVICE) as android.content.ClipboardManager
            cm.setPrimaryClip(android.content.ClipData.newPlainText(
                "SoniaLink activity", findViewById<TextView>(R.id.tvLog).text))
            Toast.makeText(this, "Activity log copied", Toast.LENGTH_SHORT).show()
        }
    }

    private fun editBlocklist() {
        // Settings-style screen: app icon, name, toggle. No popup.
        showSection(R.id.secBlocked)
        findViewById<View>(R.id.btnBlockedBack).setOnClickListener { showSection(R.id.secSetup) }
        val container = findViewById<LinearLayout>(R.id.llBlockedApps)
        container.removeAllViews()
        val prefs = getSharedPreferences("sonialink", MODE_PRIVATE)
        val blocked = (prefs.getString("custom_blocklist", "") ?: "")
            .split("\n", ",").map { it.trim() }.filter { it.isNotEmpty() }.toMutableSet()
        val pm = packageManager
        val intent = android.content.Intent(android.content.Intent.ACTION_MAIN)
            .addCategory(android.content.Intent.CATEGORY_LAUNCHER)
        val apps = pm.queryIntentActivities(intent, 0)
            .map { it.activityInfo.packageName to it.loadLabel(pm).toString() }
            .distinctBy { it.first }
            .filter { (pkg, _) ->
                runCatching {
                    val flags = pm.getApplicationInfo(pkg, 0).flags
                    flags and android.content.pm.ApplicationInfo.FLAG_SYSTEM == 0 &&
                        pkg != packageName
                }.getOrDefault(false)
            }
            .sortedBy { it.second.lowercase() }
        val dp = resources.displayMetrics.density
        fun save() = prefs.edit().putString("custom_blocklist", blocked.joinToString("\n")).apply()
        for ((index, app) in apps.withIndex()) {
            val (pkg, label) = app
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = android.view.Gravity.CENTER_VERTICAL
                setPadding(0, (12 * dp).toInt(), 0, (12 * dp).toInt())
            }
            val icon = ImageView(this).apply {
                layoutParams = LinearLayout.LayoutParams((46 * dp).toInt(), (46 * dp).toInt())
                runCatching { setImageDrawable(pm.getApplicationIcon(pkg)) }
            }
            val texts = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                setPadding((14 * dp).toInt(), 0, (10 * dp).toInt(), 0)
            }
            texts.addView(TextView(this).apply {
                text = label
                textSize = 16f
                setTextColor(getColor(R.color.text_primary))
                maxLines = 1
                ellipsize = android.text.TextUtils.TruncateAt.END
            })
            texts.addView(TextView(this).apply {
                // Banking apps are always blocked; others show size,
                // like Samsung Settings → Apps.
                text = if (BridgeAccessibilityService.isBankingPackage(pkg) ||
                    BridgeAccessibilityService.isBankingLabel(label)) {
                    "Always blocked · banking"
                } else runCatching {
                    val bytes = java.io.File(pm.getApplicationInfo(pkg, 0).sourceDir).length()
                    if (bytes >= 1_000_000) "%.2f MB".format(bytes / 1_000_000.0)
                    else "${bytes / 1000} KB"
                }.getOrDefault(pkg)
                textSize = 12f
                setTextColor(getColor(R.color.text_muted))
                maxLines = 1
                ellipsize = android.text.TextUtils.TruncateAt.END
            })
            val banking = BridgeAccessibilityService.isBankingPackage(pkg) ||
                BridgeAccessibilityService.isBankingLabel(label)
            val sw = com.google.android.material.switchmaterial.SwitchMaterial(this).apply {
                isChecked = banking || blocked.contains(pkg)
                isEnabled = !banking
                setOnCheckedChangeListener { _, on ->
                    if (on) blocked.add(pkg) else blocked.remove(pkg)
                    save()
                }
            }
            row.addView(icon); row.addView(texts); row.addView(sw)
            row.setOnClickListener { if (!banking) sw.isChecked = !sw.isChecked }
            container.addView(row)
            if (index < apps.lastIndex) {
                container.addView(View(this).apply {
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT, (1 * dp).toInt().coerceAtLeast(1))
                    setBackgroundColor(getColor(R.color.border))
                })
            }
        }
        if (apps.isEmpty()) {
            container.addView(TextView(this).apply {
                text = "No user-installed apps found."
                setPadding(0, (16 * dp).toInt(), 0, (16 * dp).toInt())
                setTextColor(getColor(R.color.text_muted))
            })
        }
    }

    private fun showSection(sectionId: Int) {
        val sections = listOf(
            R.id.secHome, R.id.secPairing, R.id.secSetup,
            R.id.secActivity, R.id.secAbout, R.id.secBlocked
        )
        for (id in sections) {
            findViewById<View>(id).visibility = if (id == sectionId) View.VISIBLE else View.GONE
        }
        // Blocked apps is its own screen: no bottom navigation there.
        findViewById<View>(R.id.navBar).visibility =
            if (sectionId == R.id.secBlocked) View.GONE else View.VISIBLE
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
        if (!f.exists() || f.length() == 0L) {
            val paired = getSharedPreferences("sonialink", MODE_PRIVATE)
                .getBoolean("paired_once", false)
            if (paired) {
                // Paired but the agent has not sent a picture yet: show
                // the same ring placeholder as the tap cursor instead
                // of a generic person icon. Sentinel -2 = ring state.
                if (avatarLoadedFor != -2L) {
                    avatarLoadedFor = -2
                    val size = 224
                    val out = android.graphics.Bitmap.createBitmap(
                        size, size, android.graphics.Bitmap.Config.ARGB_8888)
                    val canvas = android.graphics.Canvas(out)
                    val ring = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG)
                    ring.style = android.graphics.Paint.Style.STROKE
                    ring.strokeWidth = 8f
                    ring.color = android.graphics.Color.parseColor("#1B7FE0")
                    canvas.drawCircle(size / 2f, size / 2f, size / 2f - 8f, ring)
                    iv.setPadding(0, 0, 0, 0)
                    iv.setImageBitmap(out)
                }
            } else if (avatarLoadedFor != 0L) {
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
            val paint = android.graphics.Paint(
                android.graphics.Paint.ANTI_ALIAS_FLAG or android.graphics.Paint.FILTER_BITMAP_FLAG)
            val center = size / 2f
            val radius = size / 2f
            // Round frame filled by the picture, like the Windows cursor.
            canvas.save()
            val path = android.graphics.Path().apply {
                addCircle(center, center, radius, android.graphics.Path.Direction.CW)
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
                android.graphics.RectF(center - w / 2f, top, center + w / 2f, top + h),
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
