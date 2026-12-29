package app.venus.rnnoise

import android.content.Context
import android.media.AudioFormat
import android.media.AudioRecord
import android.os.SystemClock
import org.json.JSONObject
import java.io.File
import java.lang.reflect.Field
import java.nio.ByteBuffer
import java.nio.charset.StandardCharsets
import java.nio.file.Files

/**
 * Offline RNNoise neural noise suppression on WebRtcAudioRecord's captured PCM buffer.
 *
 * Hooked right before WebRtcAudioRecord.nativeDataIsRecorded so it works on all Android phones
 * without Google Play Asset Delivery Krisp models, and continues working alongside Keep Bluetooth
 * audio clear in calls (which keeps AudioManager in MODE_NORMAL). Only Java/Android APIs are used
 * because Discord obfuscates Kotlin stdlib helpers.
 */
object Rnnoise {
    private const val PREFS = "venus-patches.json"
    private const val MAX_PREFS = 4 * 1024 * 1024
    private const val KEY_ON = "rnnoise"
    private const val KEY_MIX = "rnnoiseMix"
    private const val KEY_VAD = "rnnoiseVad"

    @Volatile
    private var appContext: Context? = null
    @Volatile
    private var libState = 0 // 0 = unloaded, 1 = loaded, -1 = unavailable
    @Volatile
    private var wasEnabled = false

    @Volatile
    private var cachedOn = false
    @Volatile
    private var cachedMix = 100
    @Volatile
    private var cachedVad = 0
    @Volatile
    private var lastCheckMs = 0L
    @Volatile
    private var lastMtime = -1L
    @Volatile
    private var lastLength = -1L
    private val cacheLock = Any()

    @Volatile
    private var fieldsReady = 0 // 0 = uninit, 1 = ok, -1 = failed
    @Volatile
    private var byteBufferField: Field? = null
    @Volatile
    private var audioRecordField: Field? = null
    @Volatile
    private var micMuteField: Field? = null
    @Volatile
    private var cachedRecordRef: java.lang.ref.WeakReference<AudioRecord>? = null
    @Volatile
    private var cachedFormat = 0
    @Volatile
    private var cachedRate = 0
    @Volatile
    private var cachedChannels = 0

    @JvmStatic
    private external fun nativeProcess(
        directBuf: ByteBuffer,
        bytesRead: Int,
        sampleRate: Int,
        channels: Int,
        mixPct: Int,
        vadPct: Int
    )

    @JvmStatic
    private external fun nativeReset()

    /** Remembers Discord's application right after Application.onCreate's super call. Reads nothing. */
    @JvmStatic
    fun init(context: Context?) {
        appContext = context?.applicationContext ?: context
    }

    /** Called immediately before WebRtcAudioRecord.nativeDataIsRecorded(nativeAudioRecord, bytesRead, captureTimeNs). */
    @JvmStatic
    fun process(recordObj: Any?, bytesRead: Int) {
        if (recordObj == null || bytesRead <= 0) return
        if (!refreshSettings()) {
            if (wasEnabled) {
                wasEnabled = false
                if (libState == 1) {
                    try { nativeReset() } catch (_: Throwable) { }
                }
            }
            return
        }
        wasEnabled = true
        if (!ensureLibrary()) return
        if (!ensureFields(recordObj)) return
        try {
            val mute = micMuteField?.getBoolean(recordObj) ?: false
            if (mute) return
            val record = audioRecordField?.get(recordObj) as? AudioRecord ?: return
            if (cachedRecordRef?.get() !== record) {
                cachedFormat = record.audioFormat
                cachedRate = record.sampleRate
                cachedChannels = record.channelCount
                cachedRecordRef = java.lang.ref.WeakReference(record)
            }
            if (cachedFormat != AudioFormat.ENCODING_PCM_16BIT) return
            val buffer = byteBufferField?.get(recordObj) as? ByteBuffer ?: return
            if (!buffer.isDirect) return
            if (isAllZero(buffer, bytesRead)) return
            nativeProcess(buffer, bytesRead, cachedRate, cachedChannels, cachedMix, cachedVad)
        } catch (_: Throwable) {
            // Never disrupt a live voice call if an unexpected buffer or OEM AudioRecord quirk occurs.
        }
    }

    private fun isAllZero(buffer: ByteBuffer, bytesRead: Int): Boolean {
        val limit = if (bytesRead < buffer.capacity()) bytesRead else buffer.capacity()
        var i = 0
        while (i + 7 < limit) {
            if (buffer.getLong(i) != 0L) return false
            i += 8
        }
        while (i < limit) {
            if (buffer.get(i).toInt() != 0) return false
            i++
        }
        return true
    }

    private fun ensureLibrary(): Boolean {
        val state = libState
        if (state != 0) return state == 1
        synchronized(cacheLock) {
            if (libState != 0) return libState == 1
            return try {
                System.loadLibrary("venus_rnnoise")
                libState = 1
                true
            } catch (_: Throwable) {
                libState = -1
                false
            }
        }
    }

    private fun ensureFields(recordObj: Any): Boolean {
        val state = fieldsReady
        if (state != 0) return state == 1
        synchronized(cacheLock) {
            if (fieldsReady != 0) return fieldsReady == 1
            return try {
                val cls = recordObj.javaClass
                val bb = cls.getDeclaredField("byteBuffer")
                val ar = cls.getDeclaredField("audioRecord")
                val mm = cls.getDeclaredField("microphoneMute")
                bb.isAccessible = true
                ar.isAccessible = true
                mm.isAccessible = true
                byteBufferField = bb
                audioRecordField = ar
                micMuteField = mm
                fieldsReady = 1
                true
            } catch (_: Throwable) {
                fieldsReady = -1
                false
            }
        }
    }

    private fun clampPct(value: Int, fallback: Int): Int {
        if (value < 0) return fallback
        return if (value > 100) 100 else value
    }

    /** Reads rnnoise/rnnoiseMix/rnnoiseVad from venus-patches.json with mtime + length + 500 ms caching. */
    private fun refreshSettings(): Boolean {
        val now = SystemClock.uptimeMillis()
        if (now - lastCheckMs < 500L) return cachedOn
        synchronized(cacheLock) {
            val now2 = SystemClock.uptimeMillis()
            if (now2 - lastCheckMs < 500L) return cachedOn
            return try {
                val context = appContext
                val file = if (context == null) null else File(context.filesDir, PREFS)
                if (file == null || !file.isFile || file.length() > MAX_PREFS) {
                    cachedOn = false
                    cachedMix = 100
                    cachedVad = 0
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
                        cachedMix = 100
                        cachedVad = 0
                        false
                    } else {
                        val json = JSONObject(text)
                        val on = json.optBoolean(KEY_ON, false)
                        cachedOn = on
                        cachedMix = clampPct(json.optInt(KEY_MIX, 100), 100)
                        cachedVad = clampPct(json.optInt(KEY_VAD, 0), 0)
                        on
                    }
                }
            } catch (_: Throwable) {
                cachedOn = false
                lastMtime = -1L
                lastLength = -1L
                lastCheckMs = SystemClock.uptimeMillis()
                false
            }
        }
    }
}
