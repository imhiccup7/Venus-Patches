package app.venus.audio

import android.content.Context
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.media.AudioRecord
import android.os.Build
import android.os.SystemClock
import com.facebook.react.bridge.Promise
import org.json.JSONObject
import java.io.File
import java.lang.ref.WeakReference
import java.lang.reflect.Field
import java.nio.charset.StandardCharsets
import java.nio.file.Files

/**
 * Keep Bluetooth audio clear in calls (#98), fix reported Bluetooth output status, and pick the microphone input.
 *
 * Bluetooth headphones have two profiles: A2DP / LE Audio playback (music quality) and hands-free/SCO (narrow two-way
 * phone line). While noHandsfree is on and micInput is not "bluetooth", Discord stays out of MODE_IN_COMMUNICATION and
 * SCO so audio plays over A2DP/LE Audio. Because Android then reports no SCO/communication device, Discord's output
 * button would show a Phone icon; getCommunicationDevice and isBluetoothScoOn report the connected Bluetooth device
 * unless the user picked Speaker, Earpiece, or Wired.
 *
 * Selecting "bluetooth" as the microphone input temporarily permits SCO/HFP so the headset mic works; switching back
 * to "auto", "phone", or "wired" returns to A2DP. Only Java/Android APIs: Discord obfuscates Kotlin stdlib helpers.
 */
object Handsfree {
    private const val PREFS = "venus-patches.json"
    private const val MAX_PREFS = 4 * 1024 * 1024
    private const val KEY = "noHandsfree"
    private const val KEY_MIC = "micInput"
    private const val BRIDGE_PREFIX = "venus-audio-v1:"
    private const val OVERRIDE_MS = 1500L

    private const val MIC_AUTO = "auto"
    private const val MIC_PHONE = "phone"
    private const val MIC_WIRED = "wired"
    private const val MIC_BLUETOOTH = "bluetooth"

    // SimpleDeviceType enum ordinals in Discord 351.11.
    private const val SIMPLE_SPEAKERPHONE = 2
    private const val SIMPLE_WIRED_HEADSET = 3
    private const val SIMPLE_EARPIECE = 4
    private const val SIMPLE_BLUETOOTH_HEADSET = 5

    @Volatile
    private var appContext: Context? = null
    @Volatile
    private var cachedEnabled = false
    @Volatile
    private var cachedMic = MIC_AUTO
    @Volatile
    private var overrideUntilMs = 0L
    @Volatile
    private var manualNonBt = false
    @Volatile
    private var lastCheckMs = 0L
    @Volatile
    private var lastMtime = -1L
    @Volatile
    private var lastLength = -1L
    private val cacheLock = Any()

    @Volatile
    private var liveRecord: WeakReference<AudioRecord>? = null
    @Volatile
    private var audioRecordField: Field? = null
    @Volatile
    private var fieldState = 0 // 0 = uninit, 1 = ok, -1 = failed

    /** Remembers Discord's application, right after Application.onCreate's super call. Reads nothing. */
    @JvmStatic
    fun init(context: Context?) {
        appContext = context?.applicationContext ?: context
    }

    /** AudioManager.setMode: call mode is skipped while A2DP/LE Audio output is connected unless BT mic is chosen. */
    @JvmStatic
    fun setMode(manager: AudioManager, mode: Int) {
        if (mode == AudioManager.MODE_NORMAL) {
            manualNonBt = false
        } else if (mode == AudioManager.MODE_IN_COMMUNICATION) {
            readSettings()
            if (shouldKeepA2dp(manager)) {
                if (manager.mode == AudioManager.MODE_IN_COMMUNICATION) manager.mode = AudioManager.MODE_NORMAL
                return
            }
        }
        manager.mode = mode
    }

    /** AudioManager.startBluetoothSco (Android 12 and older): skipped while A2DP should be preserved. */
    @JvmStatic
    @Suppress("DEPRECATION")
    fun startBluetoothSco(manager: AudioManager) {
        manualNonBt = false
        readSettings()
        if (shouldKeepA2dp(manager)) {
            leaveCallMode(manager)
            return
        }
        manager.startBluetoothSco()
    }

    /**
     * AudioManager.setCommunicationDevice (Android 12+ / API 31+): refuses hands-free (SCO / BLE headset) while
     * keeping A2DP unless the user picked the Bluetooth mic. Tracks manual speaker/earpiece/wired choices so the
     * reported output icon stays accurate.
     */
    @JvmStatic
    fun setCommunicationDevice(manager: AudioManager, device: AudioDeviceInfo?): Boolean {
        if (device == null || Build.VERSION.SDK_INT < 31) return false
        readSettings()
        val type = device.type
        val isHandsfree = type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO || type == AudioDeviceInfo.TYPE_BLE_HEADSET
        if (isHandsfree) {
            manualNonBt = false
            if (shouldKeepA2dp(manager)) {
                leaveCallMode(manager)
                return false
            }
        } else {
            manualNonBt = true
        }
        return manager.setCommunicationDevice(device)
    }

    /**
     * Replacement for AudioManager.getCommunicationDevice() inside DiscordAudioManager2.getEffectiveAudioDevice().
     * Reports the connected Bluetooth communication device while A2DP is preserved so Discord shows the Bluetooth
     * icon and radio checkmark instead of Phone/Earpiece.
     */
    @JvmStatic
    fun getCommunicationDevice(manager: AudioManager): AudioDeviceInfo? {
        if (Build.VERSION.SDK_INT < 31) return null
        val comm = manager.getCommunicationDevice()
        readSettings()
        if (!manualNonBt && shouldKeepA2dp(manager)) {
            if (comm == null || comm.type == AudioDeviceInfo.TYPE_BUILTIN_EARPIECE ||
                comm.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO || comm.type == AudioDeviceInfo.TYPE_BLE_HEADSET) {
                val bt = findBluetoothCommDevice(manager)
                if (bt != null) return bt
            }
        }
        return comm
    }

    /**
     * Replacement for AudioManager.isBluetoothScoOn() inside DiscordAudioManager.getActiveAudioDevice() (API < 33).
     * Reports Bluetooth active while A2DP is preserved and the user has not chosen speaker, earpiece, or wired.
     */
    @JvmStatic
    @Suppress("DEPRECATION")
    fun isBluetoothScoOn(manager: AudioManager): Boolean {
        if (manager.isBluetoothScoOn) return true
        readSettings()
        return !manualNonBt && shouldKeepA2dp(manager)
    }

    /** Called at the start of DiscordAudioManager.setActiveAudioDevice(SimpleDeviceType) (API < 33). */
    @JvmStatic
    fun noteSimpleDevice(ordinal: Int) {
        if (ordinal == SIMPLE_BLUETOOTH_HEADSET) {
            manualNonBt = false
        } else if (ordinal == SIMPLE_SPEAKERPHONE || ordinal == SIMPLE_WIRED_HEADSET || ordinal == SIMPLE_EARPIECE) {
            manualNonBt = true
        }
    }

    /** Called at the start of WebRtcAudioRecord.startRecording(). Remembers AudioRecord and applies micInput. */
    @JvmStatic
    fun onStartRecording(recordObj: Any?) {
        if (recordObj == null) return
        val record = reflectAudioRecord(recordObj) ?: return
        liveRecord = WeakReference(record)
        readSettings()
        applyMicInput(record, cachedMic)
    }

    /** Called at the start of WebRtcAudioRecord.stopRecording(). Clears the live AudioRecord reference. */
    @JvmStatic
    fun onStopRecording() {
        liveRecord = null
    }

    /** Handled via FileModule.readFile("venus-audio-v1:...", arg, promise). */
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
                readSettings()
                promise.resolve(buildStatusJson(ctx).toString())
            } else if ("set-mic" == action) {
                val mode = normalizeMic(argument)
                if (mode == null) {
                    promise.reject("invalid_mic", "Invalid microphone mode")
                } else {
                    cachedMic = mode
                    overrideUntilMs = SystemClock.uptimeMillis() + OVERRIDE_MS
                    if (ctx != null) {
                        applyAudioRouteForMic(ctx, mode)
                        val rec = liveRecord?.get()
                        if (rec != null) applyMicInput(rec, mode)
                    }
                    promise.resolve(buildStatusJson(ctx).toString())
                }
            } else {
                promise.reject("unknown", "Unknown audio command: " + action)
            }
            true
        } catch (t: Throwable) {
            try { promise.reject("audio_error", t.message ?: "Handsfree error") } catch (_: Throwable) { }
            true
        }
    }

    private fun buildStatusJson(ctx: Context?): JSONObject {
        val out = JSONObject()
        val manager = ctx?.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
        val rec = liveRecord?.get()
        val btConnected = if (manager != null) keepA2dp(manager, true) else false
        val btOut = if (manager != null) findBluetoothOutputName(manager) else ""
        val phoneMic = if (manager != null) findInputDevice(manager, MIC_PHONE) else null
        val wiredMic = if (manager != null) findInputDevice(manager, MIC_WIRED) else null
        val btMic = if (manager != null) findInputDevice(manager, MIC_BLUETOOTH) else null
        var activeKind = "none"
        var activeName = ""
        if (rec != null) {
            val routed = try { rec.routedDevice } catch (_: Throwable) { null }
            if (routed != null) {
                activeKind = inputKind(routed.type)
                activeName = safeName(routed)
            }
        }
        out.put("micInput", cachedMic)
        out.put("callActive", rec != null)
        out.put("noHandsfree", cachedEnabled)
        out.put("btConnected", btConnected)
        out.put("btName", btOut)
        out.put("phoneMicName", if (phoneMic != null) safeName(phoneMic) else "")
        out.put("wiredMicName", if (wiredMic != null) safeName(wiredMic) else "")
        out.put("btMicName", if (btMic != null) safeName(btMic) else "")
        out.put("activeMicKind", activeKind)
        out.put("activeMicName", activeName)
        return out
    }

    private fun shouldKeepA2dp(manager: AudioManager): Boolean {
        if (!cachedEnabled) return false
        if (MIC_BLUETOOTH == cachedMic) return false
        return keepA2dp(manager, true)
    }

    @Suppress("DEPRECATION")
    private fun applyAudioRouteForMic(ctx: Context, mode: String) {
        val manager = ctx.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return
        if (liveRecord?.get() == null) return
        try {
            if (MIC_BLUETOOTH == mode) {
                if (!keepA2dp(manager, true)) return
                manualNonBt = false
                if (Build.VERSION.SDK_INT >= 31) {
                    val bt = findBluetoothCommDevice(manager)
                    if (bt != null) {
                        if (manager.mode != AudioManager.MODE_IN_COMMUNICATION) {
                            manager.mode = AudioManager.MODE_IN_COMMUNICATION
                        }
                        manager.setCommunicationDevice(bt)
                    }
                } else {
                    if (manager.mode != AudioManager.MODE_IN_COMMUNICATION) {
                        manager.mode = AudioManager.MODE_IN_COMMUNICATION
                    }
                    manager.startBluetoothSco()
                }
            } else if (cachedEnabled && !manualNonBt && keepA2dp(manager, true)) {
                if (Build.VERSION.SDK_INT >= 31) {
                    val comm = manager.getCommunicationDevice()
                    if (comm != null && (comm.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO || comm.type == AudioDeviceInfo.TYPE_BLE_HEADSET)) {
                        manager.clearCommunicationDevice()
                    }
                } else {
                    manager.stopBluetoothSco()
                    manager.isBluetoothScoOn = false
                }
                leaveCallMode(manager)
            }
        } catch (_: Throwable) { }
    }

    private fun applyMicInput(record: AudioRecord, mode: String) {
        try {
            if (MIC_AUTO == mode) {
                record.setPreferredDevice(null)
                return
            }
            val ctx = appContext ?: return
            val manager = ctx.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return
            val target = findInputDevice(manager, mode)
            record.setPreferredDevice(target)
        } catch (_: Throwable) { }
    }

    private fun findInputDevice(manager: AudioManager, mode: String): AudioDeviceInfo? {
        return try {
            val inputs = manager.getDevices(AudioManager.GET_DEVICES_INPUTS)
            if (MIC_PHONE == mode) {
                for (d in inputs) if (d.type == AudioDeviceInfo.TYPE_BUILTIN_MIC) return d
                null
            } else if (MIC_WIRED == mode) {
                for (d in inputs) if (d.type == AudioDeviceInfo.TYPE_WIRED_HEADSET) return d
                for (d in inputs) if (d.type == AudioDeviceInfo.TYPE_USB_HEADSET) return d
                for (d in inputs) if (d.type == AudioDeviceInfo.TYPE_USB_DEVICE) return d
                null
            } else if (MIC_BLUETOOTH == mode) {
                if (Build.VERSION.SDK_INT >= 31) {
                    for (d in inputs) if (d.type == AudioDeviceInfo.TYPE_BLE_HEADSET) return d
                }
                for (d in inputs) if (d.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO) return d
                null
            } else {
                null
            }
        } catch (_: Throwable) { null }
    }

    private fun inputKind(type: Int): String {
        if (type == AudioDeviceInfo.TYPE_BUILTIN_MIC) return MIC_PHONE
        if (type == AudioDeviceInfo.TYPE_WIRED_HEADSET || type == AudioDeviceInfo.TYPE_USB_HEADSET || type == AudioDeviceInfo.TYPE_USB_DEVICE) {
            return MIC_WIRED
        }
        if (type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO || (Build.VERSION.SDK_INT >= 31 && type == AudioDeviceInfo.TYPE_BLE_HEADSET)) {
            return MIC_BLUETOOTH
        }
        return "other"
    }

    private fun findBluetoothCommDevice(manager: AudioManager): AudioDeviceInfo? {
        return try {
            if (Build.VERSION.SDK_INT >= 31) {
                val avail = manager.availableCommunicationDevices
                for (d in avail) {
                    val t = d.type
                    if (t == AudioDeviceInfo.TYPE_BLUETOOTH_SCO || t == AudioDeviceInfo.TYPE_BLE_HEADSET) return d
                }
            }
            val outputs = manager.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
            for (d in outputs) {
                val t = d.type
                if (t == AudioDeviceInfo.TYPE_BLUETOOTH_SCO || (Build.VERSION.SDK_INT >= 31 && t == AudioDeviceInfo.TYPE_BLE_HEADSET)) return d
            }
            null
        } catch (_: Throwable) { null }
    }

    private fun findBluetoothOutputName(manager: AudioManager): String {
        return try {
            val outputs = manager.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
            for (d in outputs) {
                val t = d.type
                if (t == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP || (Build.VERSION.SDK_INT >= 31 && t == AudioDeviceInfo.TYPE_BLE_SPEAKER)) {
                    return safeName(d)
                }
            }
            ""
        } catch (_: Throwable) { "" }
    }

    private fun safeName(device: AudioDeviceInfo): String {
        return try {
            val raw = device.productName?.toString() ?: ""
            raw
        } catch (_: Throwable) { "" }
    }

    private fun reflectAudioRecord(recordObj: Any): AudioRecord? {
        val state = fieldState
        if (state == -1) return null
        if (state == 0) {
            synchronized(cacheLock) {
                if (fieldState == 0) {
                    try {
                        val f = recordObj.javaClass.getDeclaredField("audioRecord")
                        f.isAccessible = true
                        audioRecordField = f
                        fieldState = 1
                    } catch (_: Throwable) {
                        fieldState = -1
                        return null
                    }
                }
                true
            }
        }
        return try { audioRecordField?.get(recordObj) as? AudioRecord } catch (_: Throwable) { null }
    }

    /** Headphones that connect in the middle of a call: drop call mode so their A2DP/LE Audio side carries the sound. */
    private fun leaveCallMode(manager: AudioManager) {
        try {
            if (manager.mode == AudioManager.MODE_IN_COMMUNICATION) manager.mode = AudioManager.MODE_NORMAL
        } catch (_: Throwable) { }
    }

    private fun keepA2dp(manager: AudioManager, isEnabled: Boolean): Boolean {
        if (!isEnabled) return false
        return try {
            val outputs = manager.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
            var found = false
            for (device in outputs) {
                val t = device.type
                if (t == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP ||
                    (Build.VERSION.SDK_INT >= 31 && t == AudioDeviceInfo.TYPE_BLE_SPEAKER)) {
                    found = true
                    break
                }
            }
            found
        } catch (_: Throwable) { false }
    }

    private fun normalizeMic(value: String?): String? {
        if (MIC_AUTO == value || MIC_PHONE == value || MIC_WIRED == value || MIC_BLUETOOTH == value) return value
        return null
    }

    /**
     * Reads noHandsfree and micInput from venus-patches.json, cached by mtime, file length, and a 500 ms interval.
     */
    private fun readSettings() {
        val now = SystemClock.uptimeMillis()
        if (now - lastCheckMs < 500L) return
        synchronized(cacheLock) {
            val now2 = SystemClock.uptimeMillis()
            if (now2 - lastCheckMs < 500L) return
            try {
                val context = appContext
                val file = if (context == null) null else File(context.filesDir, PREFS)
                if (file == null || !file.isFile || file.length() > MAX_PREFS) {
                    cachedEnabled = false
                    if (now2 >= overrideUntilMs) cachedMic = MIC_AUTO
                    lastMtime = -1L
                    lastLength = -1L
                    lastCheckMs = now2
                    false
                } else {
                    val mtime = file.lastModified()
                    val length = file.length()
                    if (mtime == lastMtime && length == lastLength) {
                        lastCheckMs = now2
                        return
                    }
                    val text = String(Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8)
                    lastMtime = mtime
                    lastLength = length
                    lastCheckMs = now2
                    @Suppress("PLATFORM_CLASS_MAPPED_TO_KOTLIN", "CAST_NEVER_SUCCEEDS")
                    val raw = text as java.lang.String
                    val hasOn = raw.indexOf("\"$KEY\":true") >= 0
                    val hasMic = raw.indexOf("\"$KEY_MIC\"") >= 0
                    if (!hasOn && !hasMic) {
                        cachedEnabled = false
                        if (now2 >= overrideUntilMs) cachedMic = MIC_AUTO
                    } else {
                        val json = JSONObject(text)
                        cachedEnabled = json.optBoolean(KEY, false)
                        if (now2 >= overrideUntilMs) {
                            cachedMic = normalizeMic(json.optString(KEY_MIC, MIC_AUTO)) ?: MIC_AUTO
                        }
                    }
                    true
                }
            } catch (_: Throwable) {
                cachedEnabled = false
                if (SystemClock.uptimeMillis() >= overrideUntilMs) cachedMic = MIC_AUTO
                lastMtime = -1L
                lastLength = -1L
                lastCheckMs = SystemClock.uptimeMillis()
                false
            }
        }
    }
}
