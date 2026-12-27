package com.zentacode.sonialink

import android.Manifest
import android.app.NotificationManager
import android.app.RemoteInput
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.location.LocationManager
import android.media.AudioManager
import android.media.MediaRecorder
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import android.os.BatteryManager
import android.os.Build
import android.os.Environment
import android.os.PowerManager
import android.os.StatFs
import android.os.VibrationEffect
import android.os.Vibrator
import android.provider.AlarmClock
import android.provider.CalendarContract
import android.provider.ContactsContract
import android.provider.MediaStore
import android.provider.Settings
import android.speech.tts.TextToSpeech
import android.telephony.SmsManager
import android.util.Base64
import android.view.KeyEvent
import androidx.core.content.FileProvider
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.Locale

/**
 * Full-phone toolset behind the bridge: everything Android lets a user-granted
 * companion app do — apps, notifications, files, media, calls, SMS, contacts,
 * calendar, location, clipboard, audio, brightness, flashlight, camera, alarms,
 * recording, speech and settings — on top of the Accessibility UI control.
 * Hard limits stay honest: no lock-screen bypass, no FLAG_SECURE reads, no root.
 */
class PhoneTools(private val svc: BridgeAccessibilityService) {

    private val ctx: Context get() = svc
    private var recorder: MediaRecorder? = null
    private var recordFile: File? = null
    private var tts: TextToSpeech? = null
    @Volatile private var ttsReady = false
    private var torchOn = false

    private fun ok() = svc.ok()
    private fun err(m: String) = svc.err(m)
    private fun has(perm: String) = ctx.checkSelfPermission(perm) == PackageManager.PERMISSION_GRANTED
    private fun need(perm: String) = err("permission not granted: $perm — grant it in SoniaLink setup")

    private fun start(intent: Intent): JSONObject {
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        return try { ctx.startActivity(intent); ok() } catch (e: Exception) { err("start failed: ${e.message}") }
    }

    // ---------- device state ----------

    fun deviceInfo(): JSONObject {
        val o = ok()
        o.put("model", Build.MODEL).put("manufacturer", Build.MANUFACTURER)
        o.put("android", Build.VERSION.RELEASE).put("sdk", Build.VERSION.SDK_INT)
        o.put("package", svc.currentPackage())
        val pm = ctx.getSystemService(Context.POWER_SERVICE) as PowerManager
        o.put("screenOn", pm.isInteractive)
        val bat = ctx.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        if (bat != null) {
            val level = bat.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
            val scale = bat.getIntExtra(BatteryManager.EXTRA_SCALE, 100)
            o.put("batteryPct", if (scale > 0) level * 100 / scale else level)
            o.put("charging", bat.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) != 0)
        }
        val stat = StatFs(Environment.getDataDirectory().path)
        o.put("storageFreeMb", stat.availableBytes / (1024 * 1024))
        o.put("storageTotalMb", stat.totalBytes / (1024 * 1024))
        val cm = ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val caps = cm.activeNetwork?.let { cm.getNetworkCapabilities(it) }
        o.put("network", when {
            caps == null -> "none"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "wifi"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "cellular"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN) -> "vpn"
            else -> "other"
        })
        val dm = ctx.resources.displayMetrics
        o.put("screenW", dm.widthPixels).put("screenH", dm.heightPixels)
        o.put("notificationsAccess", SoniaNotificationListener.instance != null)
        return o
    }

    fun location(): JSONObject {
        if (!has(Manifest.permission.ACCESS_FINE_LOCATION) && !has(Manifest.permission.ACCESS_COARSE_LOCATION))
            return need(Manifest.permission.ACCESS_FINE_LOCATION)
        val lm = ctx.getSystemService(Context.LOCATION_SERVICE) as LocationManager
        var best: android.location.Location? = null
        for (p in lm.getProviders(true)) {
            val l = try { lm.getLastKnownLocation(p) } catch (e: SecurityException) { null }
            if (l != null && (best == null || l.time > best!!.time)) best = l
        }
        val b = best ?: return err("no location fix yet — open Maps once, then retry")
        return ok().put("lat", b.latitude).put("lng", b.longitude)
            .put("accuracyM", b.accuracy.toDouble()).put("provider", b.provider ?: "")
            .put("ageSec", (System.currentTimeMillis() - b.time) / 1000)
    }

    // ---------- apps & intents ----------

    fun apps(launchableOnly: Boolean): JSONObject {
        val pm = ctx.packageManager
        val arr = JSONArray()
        if (launchableOnly) {
            val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
            for (ri in pm.queryIntentActivities(intent, 0)) {
                arr.put(JSONObject().put("label", ri.loadLabel(pm).toString())
                    .put("package", ri.activityInfo.packageName))
            }
        } else {
            for (ai in pm.getInstalledApplications(0)) {
                arr.put(JSONObject().put("label", pm.getApplicationLabel(ai).toString())
                    .put("package", ai.packageName)
                    .put("system", (ai.flags and android.content.pm.ApplicationInfo.FLAG_SYSTEM) != 0))
            }
        }
        return ok().put("apps", arr).put("count", arr.length())
    }

    fun launchLabel(label: String): JSONObject {
        val pm = ctx.packageManager
        val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val n = label.trim().lowercase()
        var partial: String? = null
        for (ri in pm.queryIntentActivities(intent, 0)) {
            val l = ri.loadLabel(pm).toString().lowercase()
            if (l == n) return svc.launch(ri.activityInfo.packageName)
            if (partial == null && l.contains(n)) partial = ri.activityInfo.packageName
        }
        return partial?.let { svc.launch(it) } ?: err("no app labelled '$label'")
    }

    fun openUrl(url: String): JSONObject = start(Intent(Intent.ACTION_VIEW, Uri.parse(url)))

    fun shareText(text: String, pkg: String?): JSONObject {
        val i = Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, text)
        if (!pkg.isNullOrEmpty()) { if (svc.isBlocked(pkg)) return err("package is blocklisted"); i.setPackage(pkg) }
        return start(Intent.createChooser(i, "Share"))
    }

    fun openSettings(what: String): JSONObject {
        val pkgUri = Uri.parse("package:${ctx.packageName}")
        val intent = when (what.lowercase()) {
            "accessibility" -> Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)
            "notification_access" -> Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)
            "app_details" -> Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, pkgUri)
            "battery" -> Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)
            "wifi" -> Intent(Settings.Panel.ACTION_WIFI)
            "bluetooth" -> Intent(Settings.ACTION_BLUETOOTH_SETTINGS)
            "location" -> Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS)
            "display" -> Intent(Settings.ACTION_DISPLAY_SETTINGS)
            "sound" -> Intent(Settings.ACTION_SOUND_SETTINGS)
            "notifications" -> Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                .putExtra(Settings.EXTRA_APP_PACKAGE, ctx.packageName)
            "write_settings" -> Intent(Settings.ACTION_MANAGE_WRITE_SETTINGS, pkgUri)
            "all_files" -> Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION)
            "usage_access" -> Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS)
            "dnd" -> Intent(Settings.ACTION_NOTIFICATION_POLICY_ACCESS_SETTINGS)
            "tether" -> Intent("android.settings.TETHER_SETTINGS")
            "security" -> Intent(Settings.ACTION_SECURITY_SETTINGS)
            "apps" -> Intent(Settings.ACTION_MANAGE_ALL_APPLICATIONS_SETTINGS)
            else -> return err("unknown settings page '$what'")
        }
        return start(intent)
    }

    fun installApk(path: String): JSONObject {
        val f = File(path)
        if (!f.exists()) return err("apk not found: $path")
        val uri = FileProvider.getUriForFile(ctx, "${ctx.packageName}.fileprovider", f)
        val i = Intent(Intent.ACTION_VIEW).setDataAndType(uri, "application/vnd.android.package-archive")
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        return start(i).put("note", "installer opened — confirm Install on screen")
    }

    fun alarm(hour: Int, minute: Int, message: String, timerSec: Int): JSONObject {
        return if (timerSec > 0) start(Intent(AlarmClock.ACTION_SET_TIMER)
            .putExtra(AlarmClock.EXTRA_LENGTH, timerSec).putExtra(AlarmClock.EXTRA_MESSAGE, message)
            .putExtra(AlarmClock.EXTRA_SKIP_UI, false))
        else start(Intent(AlarmClock.ACTION_SET_ALARM).putExtra(AlarmClock.EXTRA_HOUR, hour)
            .putExtra(AlarmClock.EXTRA_MINUTES, minute).putExtra(AlarmClock.EXTRA_MESSAGE, message)
            .putExtra(AlarmClock.EXTRA_SKIP_UI, false))
    }

    // ---------- calls & SMS ----------

    fun call(number: String, direct: Boolean): JSONObject {
        val uri = Uri.parse("tel:$number")
        return if (direct) {
            if (!has(Manifest.permission.CALL_PHONE)) need(Manifest.permission.CALL_PHONE)
            else start(Intent(Intent.ACTION_CALL, uri))
        } else start(Intent(Intent.ACTION_DIAL, uri))
    }

    fun sms(number: String, text: String, send: Boolean): JSONObject {
        if (send) {
            if (!has(Manifest.permission.SEND_SMS)) return need(Manifest.permission.SEND_SMS)
            return try {
                val sm = SmsManager.getDefault()
                val parts = sm.divideMessage(text)
                if (parts.size <= 1) sm.sendTextMessage(number, null, text, null, null)
                else sm.sendMultipartTextMessage(number, null, parts, null, null)
                ok().put("sent", true)
            } catch (e: Exception) { err("sms failed: ${e.message}") }
        }
        return start(Intent(Intent.ACTION_SENDTO, Uri.parse("smsto:$number"))
            .putExtra("sms_body", text))
    }

    // ---------- contacts & calendar ----------

    fun contacts(q: String, limit: Int): JSONObject {
        if (!has(Manifest.permission.READ_CONTACTS)) return need(Manifest.permission.READ_CONTACTS)
        val arr = JSONArray()
        val cur = ctx.contentResolver.query(
            ContactsContract.CommonDataKinds.Phone.CONTENT_URI,
            arrayOf(ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME, ContactsContract.CommonDataKinds.Phone.NUMBER),
            "${ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME} LIKE ?", arrayOf("%$q%"), null)
        cur?.use {
            while (it.moveToNext() && arr.length() < limit.coerceIn(1, 100)) {
                arr.put(JSONObject().put("name", it.getString(0) ?: "").put("number", it.getString(1) ?: ""))
            }
        }
        return ok().put("contacts", arr)
    }

    fun calendar(days: Int): JSONObject {
        if (!has(Manifest.permission.READ_CALENDAR)) return need(Manifest.permission.READ_CALENDAR)
        val begin = System.currentTimeMillis()
        val end = begin + days.coerceIn(1, 31) * 86_400_000L
        val uri = CalendarContract.Instances.CONTENT_URI.buildUpon()
            .appendPath(begin.toString()).appendPath(end.toString()).build()
        val arr = JSONArray()
        val cur = ctx.contentResolver.query(uri,
            arrayOf(CalendarContract.Instances.TITLE, CalendarContract.Instances.BEGIN,
                CalendarContract.Instances.END, CalendarContract.Instances.EVENT_LOCATION),
            null, null, "${CalendarContract.Instances.BEGIN} ASC")
        cur?.use {
            while (it.moveToNext() && arr.length() < 100) {
                arr.put(JSONObject().put("title", it.getString(0) ?: "")
                    .put("begin", it.getLong(1)).put("end", it.getLong(2))
                    .put("location", it.getString(3) ?: ""))
            }
        }
        return ok().put("events", arr)
    }

    // ---------- notifications ----------

    fun notifications(): JSONObject {
        val l = SoniaNotificationListener.instance ?: return err("notification access not enabled — open settings notification_access")
        val arr = JSONArray()
        for (sbn in l.activeNotifications ?: emptyArray()) {
            val ex = sbn.notification.extras
            val actions = JSONArray()
            sbn.notification.actions?.forEachIndexed { i, a ->
                actions.put(JSONObject().put("index", i).put("title", a.title?.toString() ?: "")
                    .put("reply", a.remoteInputs?.isNotEmpty() == true))
            }
            arr.put(JSONObject().put("key", sbn.key).put("package", sbn.packageName)
                .put("title", ex.getString("android.title") ?: "")
                .put("text", ex.getCharSequence("android.text")?.toString() ?: "")
                .put("time", sbn.postTime).put("actions", actions))
        }
        return ok().put("notifications", arr)
    }

    fun notificationAction(key: String, actionIndex: Int, dismiss: Boolean, reply: String?): JSONObject {
        val l = SoniaNotificationListener.instance ?: return err("notification access not enabled")
        val sbn = (l.activeNotifications ?: emptyArray()).firstOrNull { it.key == key }
            ?: return err("notification not found")
        if (dismiss) { l.cancelNotification(key); return ok().put("dismissed", true) }
        val actions = sbn.notification.actions ?: return err("notification has no actions")
        if (actionIndex !in actions.indices) return err("action index out of range")
        val a = actions[actionIndex]
        return try {
            if (!reply.isNullOrEmpty()) {
                val inputs = a.remoteInputs ?: return err("action does not accept a reply")
                val intent = Intent()
                val bundle = android.os.Bundle()
                for (ri in inputs) bundle.putCharSequence(ri.resultKey, reply)
                RemoteInput.addResultsToIntent(inputs, intent, bundle)
                a.actionIntent.send(ctx, 0, intent)
            } else a.actionIntent.send()
            ok().put("fired", a.title?.toString() ?: "")
        } catch (e: Exception) { err("action failed: ${e.message}") }
    }

    // ---------- files & media ----------

    private fun fileJson(f: File) = JSONObject().put("name", f.name).put("path", f.absolutePath)
        .put("dir", f.isDirectory).put("size", if (f.isFile) f.length() else 0L)
        .put("modified", f.lastModified())

    fun filesList(path: String): JSONObject {
        val dir = if (path.isEmpty()) Environment.getExternalStorageDirectory() else File(path)
        if (!dir.exists()) return err("path not found: ${dir.absolutePath}")
        if (dir.isFile) return ok().put("entries", JSONArray().put(fileJson(dir)))
        val arr = JSONArray()
        dir.listFiles()?.sortedWith(compareBy({ !it.isDirectory }, { it.name.lowercase() }))
            ?.forEach { arr.put(fileJson(it)) }
        return ok().put("path", dir.absolutePath).put("entries", arr)
            .put("allFilesAccess", if (Build.VERSION.SDK_INT >= 30) Environment.isExternalStorageManager() else true)
    }

    fun filesRead(path: String, maxBytes: Int): JSONObject {
        val f = File(path)
        if (!f.isFile) return err("file not found: $path")
        val cap = maxBytes.coerceIn(1, 5_000_000)
        val bytes = f.inputStream().use { input ->
            val buf = ByteArray(cap); var off = 0
            while (off < cap) { val n = input.read(buf, off, cap - off); if (n < 0) break; off += n }
            buf.copyOf(off)
        }
        return ok().put("path", path).put("size", f.length())
            .put("truncated", f.length() > cap)
            .put("base64", Base64.encodeToString(bytes, Base64.NO_WRAP))
    }

    fun filesWrite(path: String, text: String?, base64: String?): JSONObject {
        val f = File(path)
        return try {
            f.parentFile?.mkdirs()
            when {
                base64 != null -> f.writeBytes(Base64.decode(base64, Base64.DEFAULT))
                text != null -> f.writeText(text)
                else -> return err("provide text or base64")
            }
            ok().put("path", path).put("size", f.length())
        } catch (e: Exception) { err("write failed: ${e.message}") }
    }

    /** Raw-bytes write for the binary transport (no base64 round trip). */
    fun filesWriteBytes(path: String, bytes: ByteArray): JSONObject {
        val f = File(path)
        return try {
            f.parentFile?.mkdirs()
            f.writeBytes(bytes)
            ok().put("path", path).put("size", f.length())
        } catch (e: Exception) { err("write failed: ${e.message}") }
    }

    fun filesDelete(path: String): JSONObject {
        val f = File(path)
        if (!f.exists()) return err("not found: $path")
        val done = if (f.isDirectory) f.deleteRecursively() else f.delete()
        return if (done) ok().put("deleted", path) else err("delete refused (permission?)")
    }

    fun filesMkdir(path: String): JSONObject {
        val f = File(path)
        return if (f.exists() || f.mkdirs()) ok().put("path", path) else err("mkdir failed")
    }

    fun mediaRecent(kind: String, limit: Int): JSONObject {
        val video = kind.lowercase() == "video"
        val uri = if (video) MediaStore.Video.Media.EXTERNAL_CONTENT_URI else MediaStore.Images.Media.EXTERNAL_CONTENT_URI
        val arr = JSONArray()
        val cur = ctx.contentResolver.query(uri,
            arrayOf(MediaStore.MediaColumns._ID, MediaStore.MediaColumns.DISPLAY_NAME,
                MediaStore.MediaColumns.DATE_ADDED, MediaStore.MediaColumns.SIZE),
            null, null, "${MediaStore.MediaColumns.DATE_ADDED} DESC")
        cur?.use {
            while (it.moveToNext() && arr.length() < limit.coerceIn(1, 100)) {
                val id = it.getLong(0)
                arr.put(JSONObject().put("name", it.getString(1) ?: "")
                    .put("uri", Uri.withAppendedPath(uri, id.toString()).toString())
                    .put("added", it.getLong(2)).put("size", it.getLong(3)))
            }
        }
        return ok().put("media", arr)
    }

    fun camera(video: Boolean): JSONObject {
        val dir = File(ctx.getExternalFilesDir(Environment.DIRECTORY_PICTURES), "SoniaLink").apply { mkdirs() }
        val f = File(dir, if (video) "vid_${System.currentTimeMillis()}.mp4" else "img_${System.currentTimeMillis()}.jpg")
        val uri = FileProvider.getUriForFile(ctx, "${ctx.packageName}.fileprovider", f)
        val i = Intent(if (video) MediaStore.ACTION_VIDEO_CAPTURE else MediaStore.ACTION_IMAGE_CAPTURE)
            .putExtra(MediaStore.EXTRA_OUTPUT, uri).addFlags(Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
        return start(i).put("outputPath", f.absolutePath).put("note", "camera open — tap the shutter via /tap")
    }

    fun record(action: String): JSONObject {
        return when (action.lowercase()) {
            "start" -> {
                if (!has(Manifest.permission.RECORD_AUDIO)) return need(Manifest.permission.RECORD_AUDIO)
                if (recorder != null) return err("already recording")
                val dir = File(ctx.getExternalFilesDir(Environment.DIRECTORY_MUSIC), "SoniaLink").apply { mkdirs() }
                val f = File(dir, "rec_${System.currentTimeMillis()}.m4a")
                return try {
                    recorder = MediaRecorder().apply {
                        setAudioSource(MediaRecorder.AudioSource.MIC)
                        setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
                        setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
                        setOutputFile(f.absolutePath); prepare(); start()
                    }
                    recordFile = f; ok().put("recording", f.absolutePath)
                } catch (e: Exception) { recorder = null; err("record failed: ${e.message}") }
            }
            "stop" -> {
                val r = recorder ?: return err("not recording")
                return try { r.stop(); r.release(); recorder = null
                    ok().put("path", recordFile?.absolutePath ?: "").put("size", recordFile?.length() ?: 0L)
                } catch (e: Exception) { recorder = null; err("stop failed: ${e.message}") }
            }
            else -> err("action must be start|stop")
        }
    }

    fun speak(text: String): JSONObject {
        if (tts == null) {
            tts = TextToSpeech(ctx) { status -> ttsReady = status == TextToSpeech.SUCCESS
                if (ttsReady) tts?.language = Locale.US }
            return ok().put("queued", true).put("note", "speech engine warming up — repeat in a few seconds")
        }
        if (!ttsReady) return ok().put("queued", true)
        tts?.speak(text, TextToSpeech.QUEUE_ADD, null, "sonialink")
        return ok().put("spoken", true)
    }

    // ---------- system controls ----------

    fun clipboardGet(): JSONObject {
        val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        val text = cm.primaryClip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.coerceToText(ctx)?.toString() ?: ""
        return ok().put("text", text)
    }

    fun clipboardSet(text: String): JSONObject {
        val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        cm.setPrimaryClip(ClipData.newPlainText("sonialink", text))
        return ok()
    }

    fun volume(stream: String, level: Int?, delta: Int?): JSONObject {
        val am = ctx.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        val s = when (stream.lowercase()) {
            "music", "media" -> AudioManager.STREAM_MUSIC
            "ring" -> AudioManager.STREAM_RING
            "notification" -> AudioManager.STREAM_NOTIFICATION
            "alarm" -> AudioManager.STREAM_ALARM
            "call", "voice" -> AudioManager.STREAM_VOICE_CALL
            else -> return err("stream must be music|ring|notification|alarm|call")
        }
        val max = am.getStreamMaxVolume(s)
        val target = when {
            level != null -> level
            delta != null -> am.getStreamVolume(s) + delta
            else -> return ok().put("stream", stream).put("level", am.getStreamVolume(s)).put("max", max)
        }.coerceIn(0, max)
        am.setStreamVolume(s, target, 0)
        return ok().put("stream", stream).put("level", am.getStreamVolume(s)).put("max", max)
    }

    fun brightness(level: Int): JSONObject {
        if (!Settings.System.canWrite(ctx)) return err("write-settings access needed — open settings write_settings")
        Settings.System.putInt(ctx.contentResolver, Settings.System.SCREEN_BRIGHTNESS_MODE,
            Settings.System.SCREEN_BRIGHTNESS_MODE_MANUAL)
        Settings.System.putInt(ctx.contentResolver, Settings.System.SCREEN_BRIGHTNESS, level.coerceIn(1, 255))
        return ok().put("brightness", level.coerceIn(1, 255))
    }

    fun screenTimeout(ms: Int): JSONObject {
        if (!Settings.System.canWrite(ctx)) return err("write-settings access needed — open settings write_settings")
        Settings.System.putInt(ctx.contentResolver, Settings.System.SCREEN_OFF_TIMEOUT, ms.coerceAtLeast(1000))
        return ok().put("timeoutMs", ms)
    }

    fun flashlight(on: Boolean): JSONObject {
        val cm = ctx.getSystemService(Context.CAMERA_SERVICE) as CameraManager
        val id = cm.cameraIdList.firstOrNull {
            cm.getCameraCharacteristics(it).get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
        } ?: return err("no flashlight found")
        return try { cm.setTorchMode(id, on); torchOn = on; ok().put("flashlight", on) }
        catch (e: Exception) { err("torch failed: ${e.message}") }
    }

    fun media(key: String): JSONObject {
        val code = when (key.lowercase()) {
            "play_pause", "play", "pause" -> KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE
            "next" -> KeyEvent.KEYCODE_MEDIA_NEXT
            "prev", "previous" -> KeyEvent.KEYCODE_MEDIA_PREVIOUS
            "stop" -> KeyEvent.KEYCODE_MEDIA_STOP
            else -> return err("key must be play_pause|next|prev|stop")
        }
        val am = ctx.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        am.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, code))
        am.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_UP, code))
        return ok()
    }

    fun dnd(on: Boolean): JSONObject {
        val nm = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (!nm.isNotificationPolicyAccessGranted) return err("DND access needed — open settings dnd")
        nm.setInterruptionFilter(if (on) NotificationManager.INTERRUPTION_FILTER_NONE
            else NotificationManager.INTERRUPTION_FILTER_ALL)
        return ok().put("dnd", on)
    }

    fun vibrate(ms: Long): JSONObject {
        val v = ctx.getSystemService(Context.VIBRATOR_SERVICE) as Vibrator
        v.vibrate(VibrationEffect.createOneShot(ms.coerceIn(10, 5000), VibrationEffect.DEFAULT_AMPLITUDE))
        return ok()
    }

    fun screen(action: String): JSONObject = when (action.lowercase()) {
        "wake" -> {
            val pm = ctx.getSystemService(Context.POWER_SERVICE) as PowerManager
            @Suppress("DEPRECATION")
            val wl = pm.newWakeLock(PowerManager.SCREEN_BRIGHT_WAKE_LOCK or PowerManager.ACQUIRE_CAUSES_WAKEUP, "sonialink:wake")
            wl.acquire(3000); ok().put("screenOn", pm.isInteractive)
        }
        "lock" -> svc.globalKey("LOCK_SCREEN")
        else -> err("action must be wake|lock")
    }
}
