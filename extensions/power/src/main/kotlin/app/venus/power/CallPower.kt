package app.venus.power

import android.app.ActivityManager
import android.app.ApplicationExitInfo
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.provider.Settings
import com.facebook.react.bridge.Promise
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.lang.ref.WeakReference
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Keeps voice calls alive when the phone sleeps, reports screen-off state and last Android exit reason to Venus JS,
 * and allows attaching/releasing locks mid-call when callSleep is toggled.
 *
 * Fixes two bugs in Discord 351.11's com.discord.foreground_service.utils.Wakelocks:
 * 1) wakeLockWifi is created but never acquired, letting Wi-Fi sleep and drop UDP voice packets.
 * 2) wakeLockPartial expires after a single 1-hour lease (3,600,000 ms) with no renewal.
 *
 * While a foreground service is active and callSleep is enabled, CallPower holds a renewed
 * PARTIAL_WAKE_LOCK (60-minute lease renewed every 45 minutes), acquires a WifiLock, and
 * listens for ACTION_SCREEN_OFF / ACTION_SCREEN_ON. Everything is released immediately when
 * the foreground service stops. Uses only Java/Android APIs (Discord obfuscates Kotlin stdlib).
 */
object CallPower {
    private const val PREFS = "venus-patches.json"
    private const val MAX_PREFS = 4 * 1024 * 1024
    private const val KEY_ON = "callSleep"
    private const val KEY_WIFI = "callSleepWifiLock"
    private const val BRIDGE_PREFIX = "venus-power-v1:"
    private const val WAKE_TAG = "venus:call_keepalive"
    private const val WIFI_TAG = "venus:call_wifi"
    private const val LEASE_MS = 60L * 60L * 1000L
    private const val RENEW_MS = 45L * 60L * 1000L
    private const val MAX_EVENTS = 40

    private val lock = Any()
    private val mainHandler = Handler(Looper.getMainLooper())
    private val eventRing = arrayOfNulls<String>(MAX_EVENTS)
    private var eventCount = 0
    private var eventPos = 0

    @Volatile
    private var appContext: Context? = null
    @Volatile
    private var serviceContext: WeakReference<Context>? = null
    @Volatile
    private var serviceActive = false
    @Volatile
    private var cachedOn = false
    @Volatile
    private var cachedWifi = true
    @Volatile
    private var overrideUntilMs = 0L
    @Volatile
    private var lastCheckMs = 0L
    @Volatile
    private var lastMtime = -1L
    @Volatile
    private var lastLength = -1L

    @Volatile
    private var callActive = false
    @Volatile
    private var screenOff = false
    private var receiverRegistered = false
    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null

    private val screenReceiver: BroadcastReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            val action = intent?.action ?: return
            if (Intent.ACTION_SCREEN_OFF == action) {
                screenOff = true
                recordEvent("screen-off")
            } else if (Intent.ACTION_SCREEN_ON == action) {
                screenOff = false
                recordEvent("screen-on")
            }
        }
    }

    private val renewTask: Runnable = object : Runnable {
        override fun run() {
            renewWakeLock()
        }
    }

    /** Remembers Discord's application right after Application.onCreate's super call. Reads nothing. */
    @JvmStatic
    fun init(context: Context?) {
        appContext = context?.applicationContext ?: context
    }

    /** Called at the start of Wakelocks.acquire(Context). Returns true when Venus owns the call locks. */
    @JvmStatic
    fun onAcquire(context: Context?): Boolean {
        val ctx = context?.applicationContext ?: appContext ?: return false
        appContext = ctx
        synchronized(lock) {
            serviceActive = true
            serviceContext = WeakReference(ctx)
            true
        }
        if (!refreshEnabled()) {
            recordEvent("acquire-skipped-off")
            releaseLocksOnly()
            return false
        }
        return acquireInternal(ctx, cachedWifi)
    }

    /** Called at the start of Wakelocks.release(). Always releases Venus locks cleanly. */
    @JvmStatic
    fun onRelease() {
        synchronized(lock) {
            serviceActive = false
            serviceContext = null
            true
        }
        recordEvent("service-release")
        releaseLocksOnly()
    }

    /** Handled via FileModule.saveFileToGallery("venus-power-v1:...", arg, "", promise). */
    @JvmStatic
    fun dispatch(command: String?, argument: String?, promise: Promise?): Boolean {
        if (command == null) return false
        @Suppress("PLATFORM_CLASS_MAPPED_TO_KOTLIN", "CAST_NEVER_SUCCEEDS")
        val cmd = command as java.lang.String
        if (!cmd.startsWith(BRIDGE_PREFIX)) return false
        val action = cmd.substring(BRIDGE_PREFIX.length)
        if (promise == null) return true
        return try {
            val ctx = appContext
            if ("status" == action) {
                promise.resolve(statusJson(ctx).toString())
            } else if ("sync" == action) {
                val wantOn = "on" == argument || "on:1" == argument || "on:0" == argument
                val wantWifi = if ("on:0" == argument) false else if ("on:1" == argument || "on" == argument) true else cachedWifi
                cachedOn = wantOn
                cachedWifi = wantWifi
                overrideUntilMs = SystemClock.uptimeMillis() + 1500L
                val svcCtx = serviceContext?.get() ?: ctx
                if (wantOn && serviceActive && svcCtx != null) {
                    if (!callActive) {
                        recordEvent("mid-call-attach")
                        acquireInternal(svcCtx, wantWifi)
                    } else {
                        val toggled: Boolean
                        synchronized(lock) {
                            toggled = syncWifiLockLocked(svcCtx, wantWifi)
                            true
                        }
                        if (toggled) recordEvent(if (wantWifi) "wifi-lock-on" else "wifi-lock-off")
                    }
                } else if (!wantOn && callActive) {
                    recordEvent("mid-call-detach")
                    releaseLocksOnly()
                }
                promise.resolve(statusJson(ctx).toString())
            } else if ("battery-settings" == action) {
                if (ctx == null) {
                    promise.reject("unavailable", "Context unavailable")
                } else {
                    val intent = Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)
                    intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    ctx.startActivity(intent)
                    promise.resolve("ok")
                }
            } else {
                promise.reject("unknown", "Unknown power command: " + action)
            }
            true
        } catch (t: Throwable) {
            try { promise.reject("power_error", t.message ?: "CallPower error") } catch (_: Throwable) { }
            true
        }
    }

    private fun statusJson(ctx: Context?): JSONObject {
        val pm = ctx?.getSystemService(Context.POWER_SERVICE) as? PowerManager
        val interactive = try { pm?.isInteractive ?: true } catch (_: Throwable) { true }
        val ignoring = try {
            if (ctx != null && pm != null) pm.isIgnoringBatteryOptimizations(ctx.packageName) else false
        } catch (_: Throwable) { false }
        val isOff = if (callActive && receiverRegistered) screenOff else !interactive
        val wakeHeld = try { wakeLock?.isHeld ?: false } catch (_: Throwable) { false }
        val wifiHeld = try { wifiLock?.isHeld ?: false } catch (_: Throwable) { false }
        val out = JSONObject()
        out.put("screenOff", isOff || !interactive)
        out.put("ignoringBattery", ignoring)
        out.put("callActive", callActive)
        out.put("serviceActive", serviceActive)
        out.put("wakeHeld", wakeHeld)
        out.put("wifiHeld", wifiHeld)
        val arr = JSONArray()
        synchronized(lock) {
            val start = if (eventCount < MAX_EVENTS) 0 else eventPos
            var i = 0
            while (i < eventCount) {
                val entry = eventRing[(start + i) % MAX_EVENTS]
                if (entry != null) arr.put(entry)
                i++
            }
            true
        }
        out.put("events", arr)
        if (ctx != null) {
            val exitObj = lastExitJson(ctx)
            if (exitObj != null) out.put("lastExit", exitObj)
        }
        return out
    }

    private fun lastExitJson(ctx: Context): JSONObject? {
        if (Build.VERSION.SDK_INT < 30) return null
        return try {
            val am = ctx.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager ?: return null
            val list = am.getHistoricalProcessExitReasons(ctx.packageName, 0, 5)
            var i = 0
            while (i < list.size) {
                val info = list.get(i)
                if (info.processName == ctx.packageName) {
                    val obj = JSONObject()
                    obj.put("reason", exitReasonName(info.reason))
                    obj.put("status", info.status)
                    obj.put("timestamp", info.timestamp)
                    obj.put("when", stamp(info.timestamp))
                    obj.put("importance", info.importance)
                    obj.put("pssMb", info.pss / 1024L)
                    obj.put("rssMb", info.rss / 1024L)
                    val desc = info.description
                    obj.put("description", if (desc != null) desc else "")
                    return obj
                }
                i++
            }
            null
        } catch (_: Throwable) { null }
    }

    private fun exitReasonName(reason: Int): String = when (reason) {
        ApplicationExitInfo.REASON_ANR -> "ANR"
        ApplicationExitInfo.REASON_CRASH -> "CRASH"
        ApplicationExitInfo.REASON_CRASH_NATIVE -> "CRASH_NATIVE"
        ApplicationExitInfo.REASON_DEPENDENCY_DIED -> "DEPENDENCY_DIED"
        ApplicationExitInfo.REASON_EXCESSIVE_RESOURCE_USAGE -> "EXCESSIVE_RESOURCE_USAGE"
        ApplicationExitInfo.REASON_EXIT_SELF -> "EXIT_SELF"
        ApplicationExitInfo.REASON_FREEZER -> "FREEZER"
        ApplicationExitInfo.REASON_INITIALIZATION_FAILURE -> "INITIALIZATION_FAILURE"
        ApplicationExitInfo.REASON_LOW_MEMORY -> "LOW_MEMORY"
        ApplicationExitInfo.REASON_OTHER -> "OTHER"
        ApplicationExitInfo.REASON_PERMISSION_CHANGE -> "PERMISSION_CHANGE"
        ApplicationExitInfo.REASON_SIGNALED -> "SIGNALED"
        ApplicationExitInfo.REASON_USER_REQUESTED -> "USER_REQUESTED"
        ApplicationExitInfo.REASON_USER_STOPPED -> "USER_STOPPED"
        else -> "REASON_" + reason
    }

    private fun recordEvent(label: String) {
        val line = stamp(System.currentTimeMillis()) + " " + label
        synchronized(lock) {
            eventRing[eventPos] = line
            eventPos = (eventPos + 1) % MAX_EVENTS
            if (eventCount < MAX_EVENTS) eventCount++
            true
        }
    }

    private fun stamp(ms: Long): String = try {
        SimpleDateFormat("HH:mm:ss", Locale.US).format(Date(ms))
    } catch (_: Throwable) { "" }

    private fun acquireInternal(ctx: Context, wantWifi: Boolean): Boolean {
        var wakeOk = false
        var wifiOk = false
        synchronized(lock) {
            callActive = true
            try {
                val pm = ctx.getSystemService(Context.POWER_SERVICE) as? PowerManager
                if (pm != null) {
                    screenOff = try { !pm.isInteractive } catch (_: Throwable) { false }
                    if (pm.isWakeLockLevelSupported(PowerManager.PARTIAL_WAKE_LOCK)) {
                        var wl = wakeLock
                        if (wl == null) {
                            wl = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, WAKE_TAG)
                            wl.setReferenceCounted(false)
                            wakeLock = wl
                        }
                        wl.acquire(LEASE_MS)
                        wakeOk = try { wl.isHeld } catch (_: Throwable) { false }
                    }
                }
            } catch (_: Throwable) { }
            syncWifiLockLocked(ctx, wantWifi)
            wifiOk = try { wifiLock?.isHeld ?: false } catch (_: Throwable) { false }
            registerScreenReceiver(ctx)
            mainHandler.removeCallbacks(renewTask)
            mainHandler.postDelayed(renewTask, RENEW_MS)
            true
        }
        recordEvent("acquire wake=" + wakeOk + " wifi=" + wifiOk + (if (!wantWifi) " (wifi-off)" else ""))
        return true
    }

    private fun syncWifiLockLocked(ctx: Context, wantWifi: Boolean): Boolean {
        return try {
            if (wantWifi) {
                val wm = ctx.getSystemService(Context.WIFI_SERVICE) as? WifiManager ?: return false
                var wifi = wifiLock
                if (wifi == null) {
                    val mode = if (Build.VERSION.SDK_INT >= 29) 4 else 3 // LOW_LATENCY / HIGH_PERF
                    wifi = wm.createWifiLock(mode, WIFI_TAG)
                    wifi.setReferenceCounted(false)
                    wifiLock = wifi
                }
                if (!wifi.isHeld) {
                    wifi.acquire()
                    true
                } else {
                    false
                }
            } else {
                val wifi = wifiLock
                val wasHeld = if (wifi != null && wifi.isHeld) {
                    wifi.release()
                    true
                } else {
                    false
                }
                wifiLock = null
                wasHeld
            }
        } catch (_: Throwable) {
            false
        }
    }

    private fun renewWakeLock(): Boolean {
        var wakeOk = false
        var wifiOk = false
        val stopped: Boolean
        synchronized(lock) {
            if (!callActive) return false
            if (!refreshEnabled()) {
                releaseInternalLocked()
                stopped = true
            } else {
                stopped = false
                try {
                    val wl = wakeLock
                    if (wl != null) {
                        wl.acquire(LEASE_MS)
                        wakeOk = try { wl.isHeld } catch (_: Throwable) { false }
                    }
                } catch (_: Throwable) { }
                val ctx = serviceContext?.get() ?: appContext
                if (ctx != null) {
                    syncWifiLockLocked(ctx, cachedWifi)
                } else if (!cachedWifi) {
                    try {
                        val wifi = wifiLock
                        if (wifi != null && wifi.isHeld) wifi.release()
                    } catch (_: Throwable) { }
                    wifiLock = null
                }
                wifiOk = try { wifiLock?.isHeld ?: false } catch (_: Throwable) { false }
                mainHandler.removeCallbacks(renewTask)
                mainHandler.postDelayed(renewTask, RENEW_MS)
            }
            true
        }
        if (stopped) recordEvent("renew-stopped-off") else recordEvent("renew wake=" + wakeOk + " wifi=" + wifiOk)
        return !stopped
    }

    private fun releaseLocksOnly(): Boolean {
        synchronized(lock) {
            releaseInternalLocked()
            true
        }
        return true
    }

    private fun releaseInternalLocked() {
        callActive = false
        screenOff = false
        mainHandler.removeCallbacks(renewTask)
        try {
            val wl = wakeLock
            if (wl != null && wl.isHeld) wl.release()
        } catch (_: Throwable) { }
        wakeLock = null
        try {
            val wifi = wifiLock
            if (wifi != null && wifi.isHeld) wifi.release()
        } catch (_: Throwable) { }
        wifiLock = null
        unregisterScreenReceiver()
    }

    private fun registerScreenReceiver(ctx: Context) {
        if (receiverRegistered) return
        try {
            val filter = IntentFilter()
            filter.addAction(Intent.ACTION_SCREEN_OFF)
            filter.addAction(Intent.ACTION_SCREEN_ON)
            if (Build.VERSION.SDK_INT >= 33) {
                ctx.registerReceiver(screenReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
            } else {
                ctx.registerReceiver(screenReceiver, filter)
            }
            receiverRegistered = true
        } catch (_: Throwable) { }
    }

    private fun unregisterScreenReceiver() {
        if (!receiverRegistered) return
        try {
            appContext?.unregisterReceiver(screenReceiver)
        } catch (_: Throwable) { }
        receiverRegistered = false
    }

    /** Reads callSleep and callSleepWifiLock from venus-patches.json with mtime + length + 500 ms caching. */
    private fun refreshEnabled(): Boolean {
        val now = SystemClock.uptimeMillis()
        if (now < overrideUntilMs) return cachedOn
        if (now - lastCheckMs < 500L) return cachedOn
        synchronized(lock) {
            val now2 = SystemClock.uptimeMillis()
            if (now2 < overrideUntilMs) return cachedOn
            if (now2 - lastCheckMs < 500L) return cachedOn
            return try {
                val context = appContext
                val file = if (context == null) null else File(context.filesDir, PREFS)
                if (file == null || !file.isFile || file.length() > MAX_PREFS) {
                    cachedOn = false
                    cachedWifi = true
                    lastMtime = -1L
                    lastLength = -1L
                    lastCheckMs = now2
                    false
                } else {
                    val mtime = file.lastModified()
                    val length = file.length()
                    if (mtime == lastMtime && length == lastLength) {
                        lastCheckMs = now2
                        return cachedOn
                    }
                    val text = String(Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8)
                    lastMtime = mtime
                    lastLength = length
                    lastCheckMs = now2
                    @Suppress("PLATFORM_CLASS_MAPPED_TO_KOTLIN", "CAST_NEVER_SUCCEEDS")
                    val raw = text as java.lang.String
                    if (raw.indexOf("\"$KEY_ON\":true") < 0) {
                        cachedOn = false
                        cachedWifi = raw.indexOf("\"$KEY_WIFI\":false") < 0
                        false
                    } else {
                        val json = JSONObject(text)
                        val on = json.optBoolean(KEY_ON, false)
                        cachedOn = on
                        cachedWifi = json.optBoolean(KEY_WIFI, true)
                        on
                    }
                }
            } catch (_: Throwable) {
                cachedOn = false
                cachedWifi = true
                lastMtime = -1L
                lastLength = -1L
                lastCheckMs = SystemClock.uptimeMillis()
                false
            }
        }
    }
}
