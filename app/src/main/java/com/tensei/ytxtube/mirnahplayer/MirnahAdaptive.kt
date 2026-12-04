package com.tensei.ytxtube.mirnahplayer

import android.app.ActivityManager
import android.content.Context
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.hardware.display.DisplayManager
import android.media.MediaCodecList
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.Build
import android.os.Process
import android.view.Display
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import org.json.JSONArray
import kotlin.math.pow

enum class Tier { LOW, MID, HIGH }
enum class NetQuality { POOR, FAIR, GOOD, EXCELLENT }
enum class NetType { ETHERNET, WIFI, MOBILE, OTHER, NONE }

data class HwCodec(val maxWidth: Int, val maxHeight: Int, val maxFps: Int)

data class DeviceInfo(
    val ramMb: Int,
    val memoryClassMb: Int,
    val lowRamFlag: Boolean,
    val cores: Int,
    val is64Bit: Boolean,
    val sdk: Int,
    val h264: HwCodec?,
    val hevc: HwCodec?,
    val vp9: HwCodec?,
    val av1: HwCodec?,
    val screenWidth: Int,
    val screenHeight: Int,
    val hdr: Boolean,
    val benchmarkMs: Long?,
)

data class DeviceProfile(val info: DeviceInfo, val tier: Tier)

object DeviceClassifier {
    fun tier(i: DeviceInfo): Tier {
        if (i.lowRamFlag || i.ramMb < 1800 || i.memoryClassMb < 160) return Tier.LOW
        if (i.benchmarkMs != null && i.benchmarkMs > 900) return Tier.LOW
        var score = 0
        score += when {
            i.ramMb >= 3500 -> 2
            i.ramMb >= 2300 -> 1
            else -> 0
        }
        if (i.cores >= 4) score += 1
        if (i.cores >= 8) score += 1
        if (i.is64Bit) score += 1
        if (i.memoryClassMb >= 256) score += 1
        i.benchmarkMs?.let { score += if (it < 120) 1 else if (it > 350) -1 else 0 }
        return if (score >= 5) Tier.HIGH else if (score >= 2) Tier.MID else Tier.LOW
    }
}

data class NetSample(
    val type: NetType,
    val linkKbps: Int?,
    val metered: Boolean,
    val measuredKbps: Int?,
    val ttfbMs: Int?,
    val rebuffersRecent: Int,
    val errorsRecent: Int,
)

object NetClassifier {
    fun quality(s: NetSample, previous: NetQuality?): NetQuality {
        if (s.type == NetType.NONE) return NetQuality.POOR
        val kbps = s.measuredKbps ?: s.linkKbps?.let { (it * 0.5).toInt() } ?: 6_000
        val bounds = intArrayOf(3_000, 8_000, 25_000)
        fun level(k: Double): Int = bounds.count { k >= it }
        var lvl = level(kbps.toDouble())
        if (previous != null && lvl > previous.ordinal) {
            lvl = level(kbps / 1.25).coerceAtLeast(previous.ordinal).coerceAtMost(lvl)
        }
        if (s.type == NetType.MOBILE) lvl = lvl.coerceAtMost(NetQuality.GOOD.ordinal)
        if (s.ttfbMs != null && s.ttfbMs > 1500) lvl = lvl.coerceAtMost(NetQuality.FAIR.ordinal)
        if (s.rebuffersRecent >= 3 || s.errorsRecent >= 3) lvl = (lvl - 1).coerceAtLeast(0)
        else if (s.rebuffersRecent >= 1) lvl = lvl.coerceAtMost(NetQuality.GOOD.ordinal)
        return NetQuality.entries[lvl]
    }
}

data class AutoSettings(
    val lowRam: Boolean,
    val bufferPreset: BufferPreset,
    val maxVideoHeight: Int,
    val maxVideoBitrateBps: Int?,
)

object AutoTuner {
    const val LOW_TIER_MAX_HEIGHT = 720
    const val LOW_TIER_MAX_BITRATE = 6_000_000

    fun settings(device: DeviceProfile, quality: NetQuality): AutoSettings {
        val tier = device.tier
        val i = device.info
        val bufferPreset = when (quality) {
            NetQuality.POOR, NetQuality.FAIR -> BufferPreset.STABLE
            NetQuality.GOOD -> if (tier == Tier.LOW) BufferPreset.AUTO else BufferPreset.BALANCED
            NetQuality.EXCELLENT -> if (tier == Tier.LOW) BufferPreset.AUTO else BufferPreset.LOW_LATENCY
        }
        val hwH264Height = i.h264?.maxHeight ?: 720
        var maxH = minOf(i.screenHeight.coerceAtLeast(480), hwH264Height.coerceAtLeast(720))
        if (tier == Tier.LOW) maxH = minOf(maxH, LOW_TIER_MAX_HEIGHT)
        if (tier != Tier.HIGH || i.hevc == null) maxH = minOf(maxH, 1080)
        maxH = when (quality) {
            NetQuality.POOR -> minOf(maxH, 480)
            NetQuality.FAIR -> minOf(maxH, 720)
            else -> maxH
        }
        var maxBitrate = when (quality) {
            NetQuality.POOR -> 2_000_000
            NetQuality.FAIR -> 5_000_000
            NetQuality.GOOD -> 12_000_000
            NetQuality.EXCELLENT -> null
        }
        if (tier == Tier.LOW) maxBitrate = minOf(maxBitrate ?: LOW_TIER_MAX_BITRATE, LOW_TIER_MAX_BITRATE)
        return AutoSettings(
            lowRam = tier == Tier.LOW,
            bufferPreset = bufferPreset,
            maxVideoHeight = maxH,
            maxVideoBitrateBps = maxBitrate,
        )
    }
}

class PlaybackAdapter(
    private val upThreshold: Int = 2,
    private val windowMs: Long = 60_000,
    private val calmMs: Long = 90_000,
    val maxLevel: Int = 3,
) {
    var level: Int = 0
        private set
    private val rebuffers = ArrayDeque<Long>()
    private var lastChangeAt = Long.MIN_VALUE / 2

    fun onRebuffer(now: Long): Int {
        rebuffers.addLast(now)
        while (rebuffers.isNotEmpty() && now - rebuffers.first() > windowMs) rebuffers.removeFirst()
        if (rebuffers.size >= upThreshold && level < maxLevel && now - lastChangeAt >= windowMs) {
            level++
            lastChangeAt = now
            rebuffers.clear()
        }
        return level
    }

    fun tick(now: Long): Int {
        while (rebuffers.isNotEmpty() && now - rebuffers.first() > calmMs) rebuffers.removeFirst()
        val calm = rebuffers.isEmpty() && now - lastChangeAt >= calmMs
        if (calm && level > 0) {
            level--
            lastChangeAt = now
        }
        return level
    }

    companion object {
        fun bump(base: BufferPreset, level: Int): BufferPreset {
            val order = listOf(BufferPreset.LOW_LATENCY, BufferPreset.AUTO, BufferPreset.BALANCED, BufferPreset.STABLE)
            val i = order.indexOf(base).let { if (it < 0) 1 else it }
            return order[(i + level).coerceAtMost(order.lastIndex)]
        }

        fun scaleBitrate(base: Int?, level: Int, fallback: Int = 12_000_000): Int? =
            if (level == 0) base else ((base ?: fallback) / 1.5.pow(level.toDouble())).toInt().coerceAtLeast(800_000)
    }
}

data class ResolvedPlayback(
    val engine: EngineChoice,
    val decoder: DecoderMode,
    val buffer: BufferParams,
    val bufferPreset: BufferPreset,
    val maxVideoHeight: Int,
    val maxVideoBitrateBps: Int?,
    val lowRam: Boolean = false,
    val heapClassMb: Int = 192,
    val maxQuality: Boolean = false,
    val tunneling: Boolean = false,
    val autoFrameRate: Boolean = false,
)

object PlaybackResolver {
    fun resolve(auto: AutoSettings, heapClassMb: Int, levelBump: Int = 0): ResolvedPlayback {
        val eng = MirnahPlayerPrefs.engineChoice
        val dec = MirnahPlayerPrefs.decoderMode
        val presetPref = MirnahPlayerPrefs.bufferPreset
        val preset = if (presetPref == BufferPreset.AUTO) {
            PlaybackAdapter.bump(auto.bufferPreset, levelBump)
        } else {
            presetPref
        }
        val maxQ = MirnahPlayerPrefs.maxQuality
        return ResolvedPlayback(
            engine = eng,
            decoder = dec,
            buffer = BufferPlanner.resolve(preset, CustomBuffer(), heapClassMb, auto.lowRam),
            bufferPreset = preset,
            maxVideoHeight = if (maxQ) Int.MAX_VALUE else auto.maxVideoHeight,
            maxVideoBitrateBps = if (maxQ) null else PlaybackAdapter.scaleBitrate(auto.maxVideoBitrateBps, levelBump),
            lowRam = auto.lowRam,
            heapClassMb = heapClassMb,
            maxQuality = maxQ,
            tunneling = MirnahPlayerPrefs.tunneling,
            autoFrameRate = MirnahPlayerPrefs.autoFrameRate,
        )
    }
}

object MirnahPlayerPrefs {
    private const val PREFS = "mirnah_player_prefs"
    private const val KEY_ENGINE = "engine_choice"
    private const val KEY_DECODER = "decoder_mode"
    private const val KEY_BUFFER = "buffer_preset"
    private const val KEY_MAX_QUALITY = "max_quality"
    private const val KEY_TUNNELING = "tunneling"
    private const val KEY_AFR = "auto_frame_rate"
    private const val KEY_LIVE_FORMAT = "live_stream_format"

    private var prefs: SharedPreferences? = null

    private var _engineChoice by mutableStateOf(EngineChoice.AUTO)
    private var _decoderMode by mutableStateOf(DecoderMode.AUTO)
    private var _bufferPreset by mutableStateOf(BufferPreset.AUTO)
    private var _liveStreamFormat by mutableStateOf(LiveStreamFormat.AUTO)
    private var _maxQuality by mutableStateOf(false)

    val engineChoice: EngineChoice get() = _engineChoice
    val decoderMode: DecoderMode get() = _decoderMode
    val bufferPreset: BufferPreset get() = _bufferPreset
    val liveStreamFormat: LiveStreamFormat get() = _liveStreamFormat
    val maxQuality: Boolean get() = _maxQuality
    var tunneling by mutableStateOf(false)
        private set
    var autoFrameRate by mutableStateOf(false)
        private set

    fun init(context: Context) {
        if (prefs != null) return
        val p = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE).also { prefs = it }
        _engineChoice = p.getString(KEY_ENGINE, null)?.let { runCatching { EngineChoice.valueOf(it) }.getOrNull() } ?: EngineChoice.AUTO
        _decoderMode = p.getString(KEY_DECODER, null)?.let { runCatching { DecoderMode.valueOf(it) }.getOrNull() } ?: DecoderMode.AUTO
        _bufferPreset = p.getString(KEY_BUFFER, null)?.let { runCatching { BufferPreset.valueOf(it) }.getOrNull() } ?: BufferPreset.AUTO
        _liveStreamFormat = p.getString(KEY_LIVE_FORMAT, null)?.let { runCatching { LiveStreamFormat.valueOf(it) }.getOrNull() } ?: LiveStreamFormat.AUTO
        _maxQuality = p.getBoolean(KEY_MAX_QUALITY, false)
        tunneling = p.getBoolean(KEY_TUNNELING, false)
        autoFrameRate = p.getBoolean(KEY_AFR, false)
    }

    fun setEngineChoice(choice: EngineChoice) {
        _engineChoice = choice
        prefs?.edit()?.putString(KEY_ENGINE, choice.name)?.apply()
    }

    fun setDecoderMode(mode: DecoderMode) {
        _decoderMode = mode
        prefs?.edit()?.putString(KEY_DECODER, mode.name)?.apply()
    }

    fun setBufferPreset(preset: BufferPreset) {
        _bufferPreset = preset
        prefs?.edit()?.putString(KEY_BUFFER, preset.name)?.apply()
    }

    fun setLiveStreamFormat(format: LiveStreamFormat) {
        _liveStreamFormat = format
        prefs?.edit()?.putString(KEY_LIVE_FORMAT, format.name)?.apply()
    }

    fun setMaxQuality(enabled: Boolean) {
        _maxQuality = enabled
        prefs?.edit()?.putBoolean(KEY_MAX_QUALITY, enabled)?.apply()
    }
}

class MirnahNetworkMonitor(ctx: Context) {
    private val cm = ctx.applicationContext.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
    private var ewmaKbps: Double? = null
    private val rebuffers = ArrayDeque<Long>()
    private val errors = ArrayDeque<Long>()
    private val _sample = MutableStateFlow(NetSample(NetType.OTHER, null, false, null, null, 0, 0))
    val sample: StateFlow<NetSample> = _sample.asStateFlow()

    @Volatile private var started = false
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    fun start(onNetworkAvailable: () -> Unit = {}) {
        if (started) return
        synchronized(this) {
            if (started) return
            started = true
        }
        scope.launch {
            publish()
            runCatching {
                cm.registerDefaultNetworkCallback(object : ConnectivityManager.NetworkCallback() {
                    override fun onAvailable(network: Network) {
                        reset()
                        publish()
                        onNetworkAvailable()
                    }
                    override fun onLost(network: Network) { publish() }
                    override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) { publish() }
                })
            }
        }
    }

    private fun reset() { synchronized(this) { ewmaKbps = null } }

    fun recordPlayerBitrate(bps: Long) {
        if (bps <= 0) return
        val kbps = bps / 1000.0
        synchronized(this) { ewmaKbps = ewmaKbps?.let { it * 0.7 + kbps * 0.3 } ?: kbps }
        publish()
    }

    fun onRebuffer() { synchronized(this) { rebuffers.addLast(System.currentTimeMillis()) }; publish() }
    fun onError() { synchronized(this) { errors.addLast(System.currentTimeMillis()) }; publish() }

    private fun prune(q: ArrayDeque<Long>): Int {
        val now = System.currentTimeMillis()
        while (q.isNotEmpty() && now - q.first() > 120_000) q.removeFirst()
        return q.size
    }

    private fun publish() { _sample.value = snapshot() }

    private fun snapshot(): NetSample = synchronized(this) {
        val caps = runCatching { cm.getNetworkCapabilities(cm.activeNetwork) }.getOrNull()
        val type = when {
            caps == null -> NetType.NONE
            caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> NetType.ETHERNET
            caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> NetType.WIFI
            caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> NetType.MOBILE
            else -> NetType.OTHER
        }
        NetSample(
            type = type,
            linkKbps = caps?.linkDownstreamBandwidthKbps?.takeIf { it > 0 },
            metered = caps?.let { !it.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED) } ?: false,
            measuredKbps = ewmaKbps?.toInt(),
            ttfbMs = null,
            rebuffersRecent = prune(rebuffers),
            errorsRecent = prune(errors),
        )
    }
}

class MirnahDeviceProfile(private val ctx: Context, val network: MirnahNetworkMonitor) {
    private val appCtx = ctx.applicationContext
    private val sp = appCtx.getSharedPreferences("mirnah_adaptive_device", Context.MODE_PRIVATE)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var previousQuality: NetQuality? = null

    val heapClassMb: Int = (appCtx.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager).memoryClass

    private val _auto: MutableStateFlow<AutoSettings>
    val auto: StateFlow<AutoSettings> get() = _auto.asStateFlow()

    @Volatile private var deviceProfile: DeviceProfile

    init {
        val cached = if (sp.contains("bench")) sp.getLong("bench", 0L) else null
        val quick = readQuick(cached)
        deviceProfile = DeviceProfile(quick, DeviceClassifier.tier(quick))
        _auto = MutableStateFlow(compute(deviceProfile, network.sample.value))
        scope.launch {
            val bench = cached ?: benchmarkMs().also { sp.edit().putLong("bench", it).apply() }
            val full = readFull(bench)
            deviceProfile = DeviceProfile(full, DeviceClassifier.tier(full))
            _auto.value = compute(deviceProfile, network.sample.value)
        }
        scope.launch {
            network.sample.collect { s ->
                delay(500)
                _auto.value = compute(deviceProfile, s)
            }
        }
    }

    private fun compute(device: DeviceProfile, net: NetSample): AutoSettings {
        val q = NetClassifier.quality(net, previousQuality).also { previousQuality = it }
        return AutoTuner.settings(device, q)
    }

    private fun readQuick(bench: Long?): DeviceInfo {
        val am = appCtx.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        val mi = ActivityManager.MemoryInfo().also(am::getMemoryInfo)
        val dm = appCtx.resources.displayMetrics
        val mode = modeSize()
        return DeviceInfo(
            ramMb = (mi.totalMem / 1_048_576L).toInt(),
            memoryClassMb = am.memoryClass,
            lowRamFlag = am.isLowRamDevice,
            cores = Runtime.getRuntime().availableProcessors(),
            is64Bit = Process.is64Bit(),
            sdk = Build.VERSION.SDK_INT,
            h264 = null, hevc = null, vp9 = null, av1 = null,
            screenWidth = maxOf(maxOf(dm.widthPixels, dm.heightPixels), mode?.let { maxOf(it.first, it.second) } ?: 0),
            screenHeight = maxOf(minOf(dm.widthPixels, dm.heightPixels), mode?.let { minOf(it.first, it.second) } ?: 0),
            hdr = false,
            benchmarkMs = bench,
        )
    }

    private fun readFull(bench: Long?): DeviceInfo = readQuick(bench).copy(
        h264 = hw("video/avc"),
        hevc = hw("video/hevc"),
        vp9 = hw("video/x-vnd.on2.vp9"),
        av1 = hw("video/av01"),
        hdr = HdrOutput.displayHdrCapable(appCtx),
    )

    private fun modeSize(): Pair<Int, Int>? = runCatching {
        if (!isTvDevice()) return@runCatching null
        val dm = appCtx.getSystemService(Context.DISPLAY_SERVICE) as DisplayManager
        val d = dm.getDisplay(Display.DEFAULT_DISPLAY) ?: return@runCatching null
        @Suppress("DEPRECATION")
        d.mode?.let { it.physicalWidth to it.physicalHeight }
    }.getOrNull()

    private fun isTvDevice(): Boolean = runCatching {
        val uiMode = appCtx.resources.configuration.uiMode and Configuration.UI_MODE_TYPE_MASK
        uiMode == Configuration.UI_MODE_TYPE_TELEVISION ||
            appCtx.packageManager.hasSystemFeature(PackageManager.FEATURE_LEANBACK)
    }.getOrDefault(false)

    private fun hw(mime: String): HwCodec? = runCatching {
        MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos.asSequence()
            .filter { !it.isEncoder && it.supportedTypes.any { t -> t.equals(mime, true) } }
            .filter { if (Build.VERSION.SDK_INT >= 29) it.isHardwareAccelerated else !(it.name.startsWith("OMX.google") || it.name.startsWith("c2.android")) }
            .mapNotNull { runCatching { it.getCapabilitiesForType(mime).videoCapabilities }.getOrNull() }
            .map { v -> HwCodec(v.supportedWidths.upper, v.supportedHeights.upper, v.supportedFrameRates.upper.toInt()) }
            .maxByOrNull { it.maxWidth * it.maxHeight }
    }.getOrNull()

    private fun benchmarkMs(): Long {
        val t0 = System.nanoTime()
        val sb = StringBuilder("[")
        for (i in 0 until 400) sb.append("{\"id\":$i,\"name\":\"Channel $i\"},")
        sb.setLength(sb.length - 1); sb.append("]")
        repeat(3) {
            val a = JSONArray(sb.toString())
            for (i in 0 until a.length()) a.getJSONObject(i).getString("name")
        }
        return (System.nanoTime() - t0) / 1_000_000
    }
}

interface ChannelPlaybackMemory {
    fun combo(channelKey: String): Combo?
    fun bufferPreset(channelKey: String): BufferPreset?
    fun remember(channelKey: String, combo: Combo?, preset: BufferPreset?)
    fun audioLang(channelKey: String): String? = null
    fun rememberAudioLang(channelKey: String, lang: String) {}
    fun liveFormat(channelKey: String): LiveFormatKind? = null
    fun rememberLiveFormat(channelKey: String, format: LiveFormatKind) {}
}

class PrefsChannelPlaybackMemory(ctx: Context) : ChannelPlaybackMemory {
    private val sp = ctx.applicationContext.getSharedPreferences("mirnah_channel_playback", Context.MODE_PRIVATE)

    override fun combo(channelKey: String) = Combo.decode(sp.getString("c:$channelKey", null))
    override fun bufferPreset(channelKey: String) =
        sp.getString("b:$channelKey", null)?.let { runCatching { BufferPreset.valueOf(it) }.getOrNull() }
    override fun audioLang(channelKey: String) = sp.getString("a:$channelKey", null)
    override fun liveFormat(channelKey: String) =
        sp.getString("f:$channelKey", null)?.let { runCatching { LiveFormatKind.valueOf(it) }.getOrNull() }

    @Synchronized
    override fun rememberAudioLang(channelKey: String, lang: String) {
        sp.edit().putString("a:$channelKey", lang).putLong("t:$channelKey", System.currentTimeMillis()).apply()
    }

    @Synchronized
    override fun rememberLiveFormat(channelKey: String, format: LiveFormatKind) {
        sp.edit().putString("f:$channelKey", format.name).putLong("t:$channelKey", System.currentTimeMillis()).apply()
    }

    @Synchronized
    override fun remember(channelKey: String, combo: Combo?, preset: BufferPreset?) {
        val e = sp.edit()
        combo?.let { e.putString("c:$channelKey", it.encode()) }
        preset?.let { e.putString("b:$channelKey", it.name) }
        e.putLong("t:$channelKey", System.currentTimeMillis())
        val stamps = sp.all.filterKeys { it.startsWith("t:") }.mapValues { (it.value as? Long) ?: 0L }
        if (stamps.size >= MAX) {
            stamps.entries.sortedBy { it.value }.take(stamps.size - MAX + 1).forEach { (k, _) ->
                val id = k.removePrefix("t:")
                e.remove("t:$id").remove("c:$id").remove("b:$id").remove("a:$id").remove("f:$id")
            }
        }
        e.apply()
    }

    private companion object { const val MAX = 500 }
}
