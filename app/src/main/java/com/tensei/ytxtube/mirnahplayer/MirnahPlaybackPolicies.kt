package com.tensei.ytxtube.mirnahplayer

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.graphics.Bitmap
import android.hardware.display.DisplayManager
import android.os.Build
import android.view.Display
import android.view.SurfaceView
import android.view.TextureView
import android.view.View
import android.view.ViewGroup
import androidx.media3.common.PlaybackException
import java.util.Collections
import java.util.concurrent.CopyOnWriteArraySet
import kotlin.math.abs
import kotlin.math.round

data class Combo(val engine: EngineKind, val decoder: DecoderMode) {
    fun encode() = "${engine.name}:${decoder.name}"

    companion object {
        fun decode(s: String?): Combo? {
            val parts = s?.split(':')?.takeIf { it.size == 2 } ?: return null
            return runCatching { Combo(EngineKind.valueOf(parts[0]), DecoderMode.valueOf(parts[1])) }.getOrNull()
        }
    }
}

object PlaybackPlanner {
    const val EARLY_FREEZE_MS = 30_000L
    private val LIVE_RECONNECT_MS = longArrayOf(500, 1_000, 2_000, 3_000, 5_000, 8_000, 10_000, 10_000)

    fun initial(engine: EngineChoice, decoder: DecoderMode, remembered: Combo?): Combo {
        if (remembered != null && allowed(engine, remembered)) return remembered
        return when (engine) {
            EngineChoice.VLC -> Combo(EngineKind.VLC, decoder)
            else -> Combo(EngineKind.EXO, decoder)
        }
    }

    private fun allowed(choice: EngineChoice, c: Combo) = when (choice) {
        EngineChoice.AUTO -> true
        EngineChoice.EXO -> c.engine == EngineKind.EXO
        EngineChoice.VLC -> c.engine == EngineKind.VLC
    }

    fun next(choice: EngineChoice, tried: Set<Combo>, hdr: Boolean = false): Combo? {
        val order = if (hdr) {
            listOf(
                Combo(EngineKind.EXO, DecoderMode.AUTO),
                Combo(EngineKind.VLC, DecoderMode.AUTO),
                Combo(EngineKind.EXO, DecoderMode.SOFTWARE),
                Combo(EngineKind.VLC, DecoderMode.SOFTWARE),
            )
        } else {
            listOf(
                Combo(EngineKind.EXO, DecoderMode.AUTO),
                Combo(EngineKind.EXO, DecoderMode.SOFTWARE),
                Combo(EngineKind.VLC, DecoderMode.AUTO),
                Combo(EngineKind.VLC, DecoderMode.SOFTWARE),
            )
        }
        return order.firstOrNull { allowed(choice, it) && it !in tried }
    }

    fun shouldFallBack(kind: PlayErrorKind, isLive: Boolean = true) = when (kind) {
        PlayErrorKind.FORMAT, PlayErrorKind.DECODER, PlayErrorKind.NO_PICTURE,
        PlayErrorKind.START_TIMEOUT, PlayErrorKind.UNKNOWN -> true
        PlayErrorKind.NETWORK -> !isLive
        else -> false
    }

    fun shouldRetrySame(kind: PlayErrorKind) =
        kind == PlayErrorKind.REFUSED || kind == PlayErrorKind.NETWORK || kind == PlayErrorKind.BEHIND_LIVE

    fun liveReconnectDelayMs(attempt: Int): Long? = LIVE_RECONNECT_MS.getOrNull(attempt)

    fun frozenMeansDecoder(playedMs: Long, decoder: DecoderMode): Boolean =
        decoder != DecoderMode.SOFTWARE && playedMs in 0 until EARLY_FREEZE_MS

    fun shouldReconnectLive(kind: PlayErrorKind) =
        kind == PlayErrorKind.NETWORK || kind == PlayErrorKind.BEHIND_LIVE ||
            kind == PlayErrorKind.REFUSED || kind == PlayErrorKind.UNKNOWN

    fun classifyExo(errorCode: Int, httpStatus: Int?): PlayErrorKind = when {
        errorCode == 1002 -> PlayErrorKind.BEHIND_LIVE
        errorCode == 2004 -> when (httpStatus) {
            401, 403, 407, 458 -> PlayErrorKind.REFUSED
            404, 410 -> PlayErrorKind.NOT_FOUND
            else -> PlayErrorKind.NETWORK
        }
        errorCode in 2000..2008 -> PlayErrorKind.NETWORK
        errorCode in 3001..3004 -> PlayErrorKind.FORMAT
        errorCode == 4005 -> PlayErrorKind.FORMAT
        errorCode in 4001..4006 || errorCode in 5001..5003 -> PlayErrorKind.DECODER
        else -> PlayErrorKind.UNKNOWN
    }
}

enum class BufferPreset { AUTO, LOW_LATENCY, BALANCED, STABLE, CUSTOM }

data class CustomBuffer(
    val minSec: Int = 5,
    val maxSec: Int = 30,
    val startSec: Int = 2,
    val rebufferSec: Int = 3,
    val maxMb: Int = 32,
)

enum class ClampReason { NONE, MEMORY, ORDER }

data class BufferParams(
    val minMs: Int,
    val maxMs: Int,
    val startMs: Int,
    val rebufferMs: Int,
    val maxBytes: Int,
    val liveOffsetMs: Long,
    val clamp: ClampReason = ClampReason.NONE,
    val backBufferMs: Int = 0,
) {
    val vlcNetworkCachingMs: Int get() = maxOf(startMs, minMs.coerceAtMost(maxMs).coerceAtMost(3_500))
    val vlcLiveCachingMs: Int get() = startMs.coerceAtLeast(300)
    val vlcFileCachingMs: Int get() = maxOf(startMs, minMs.coerceAtMost(3_500))
}

object BufferPlanner {
    private const val WORST_BYTES_PER_SEC = 1_500_000
    private const val VOD_TYPICAL_BYTES_PER_SEC = 500_000

    fun resolve(
        preset: BufferPreset,
        custom: CustomBuffer,
        heapClassMb: Int,
        lowRam: Boolean,
        isLive: Boolean = true,
    ): BufferParams {
        val raw = if (isLive) {
            when (preset) {
                BufferPreset.LOW_LATENCY -> Raw(2_000, 12_000, 600, 1_500, if (lowRam) 12 else 24, 3_000)
                BufferPreset.BALANCED -> Raw(5_000, 30_000, 1_200, 3_000, if (lowRam) 16 else 48, 6_000)
                BufferPreset.STABLE -> Raw(15_000, 60_000, 3_000, 5_000, if (lowRam) 24 else 96, 12_000)
                BufferPreset.CUSTOM -> Raw(custom.minSec * 1000, custom.maxSec * 1000, custom.startSec * 1000, custom.rebufferSec * 1000, custom.maxMb, 6_000)
                BufferPreset.AUTO ->
                    if (lowRam) Raw(3_000, 15_000, 500, 2_000, 16, 3_000)
                    else Raw(5_000, 30_000, 800, 2_500, 48, 6_000)
            }
        } else {
            // VOD & series: instant YouTube-style start (250 ms) + generous forward runway
            // and back-buffer so playback begins immediately and seeking stays smooth.
            when (preset) {
                BufferPreset.LOW_LATENCY -> Raw(
                    min = if (lowRam) 5_000 else 8_000,
                    max = if (lowRam) 35_000 else 60_000,
                    start = 250,
                    rebuffer = 1_000,
                    mb = if (lowRam) 20 else 64,
                    liveOffset = 0L,
                    back = if (lowRam) 12_000 else 20_000,
                )
                BufferPreset.BALANCED -> Raw(
                    min = if (lowRam) 8_000 else 15_000,
                    max = if (lowRam) 50_000 else 120_000,
                    start = 500,
                    rebuffer = 1_500,
                    mb = if (lowRam) 28 else 96,
                    liveOffset = 0L,
                    back = if (lowRam) 15_000 else 30_000,
                )
                BufferPreset.STABLE -> Raw(
                    min = if (lowRam) 12_000 else 20_000,
                    max = if (lowRam) 75_000 else 180_000,
                    start = 1_000,
                    rebuffer = 2_500,
                    mb = if (lowRam) 32 else 128,
                    liveOffset = 0L,
                    back = if (lowRam) 20_000 else 45_000,
                )
                BufferPreset.CUSTOM -> Raw(
                    min = custom.minSec * 1000,
                    max = maxOf(custom.maxSec * 1000, 30_000),
                    start = custom.startSec * 1000,
                    rebuffer = custom.rebufferSec * 1000,
                    mb = maxOf(custom.maxMb, 48),
                    liveOffset = 0L,
                    back = if (lowRam) 15_000 else 30_000,
                )
                BufferPreset.AUTO ->
                    if (lowRam) Raw(6_000, 45_000, 250, 1_200, 24, 0L, 15_000)
                    else Raw(10_000, 90_000, 250, 1_200, 80, 0L, 30_000)
            }
        }
        var clamp = ClampReason.NONE
        var max = raw.max.coerceAtLeast(1_000)
        var min = raw.min.coerceIn(500, max)
        var start = raw.start.coerceIn(200, min)
        var rebuffer = raw.rebuffer.coerceIn(200, max)
        if (raw.min > raw.max || raw.start > raw.min) clamp = ClampReason.ORDER
        val heapCapMb = if (isLive) {
            (heapClassMb / 4).coerceAtLeast(8)
        } else {
            (heapClassMb * 3 / 8).coerceIn(16, 160)
        }
        var mb = raw.mb.coerceAtLeast(4)
        val hardCap = if (lowRam) minOf(heapCapMb, if (isLive) 16 else 32) else heapCapMb
        if (mb > hardCap) { mb = hardCap; clamp = ClampReason.MEMORY }
        val bytesPerSec = if (isLive) WORST_BYTES_PER_SEC else VOD_TYPICAL_BYTES_PER_SEC
        val maxByMemoryMs = (mb.toLong() * 1_048_576L * 1_000L / bytesPerSec).toInt()
        if (max > maxByMemoryMs) {
            max = maxByMemoryMs.coerceAtLeast(2_000)
            min = min.coerceAtMost(max); start = start.coerceAtMost(min); rebuffer = rebuffer.coerceAtMost(min)
            clamp = ClampReason.MEMORY
        }
        rebuffer = rebuffer.coerceAtMost(min)
        val backCap = when {
            mb <= 24 -> 15_000
            mb <= 48 -> 20_000
            else -> raw.back
        }
        val backMs = if (isLive) 0 else raw.back.coerceIn(0, backCap)
        return BufferParams(min, max, start, rebuffer, mb * 1_048_576, raw.liveOffset, clamp, backMs)
    }

    private data class Raw(
        val min: Int,
        val max: Int,
        val start: Int,
        val rebuffer: Int,
        val mb: Int,
        val liveOffset: Long,
        val back: Int = 0,
    )
}

object TrackPolicy {
    data class VideoCandidate(val width: Int, val height: Int, val bitrate: Int, val supported: Boolean)

    const val DEFAULT_INITIAL_BPS = 8_000_000L
    const val MAX_QUALITY_INITIAL_BPS = 25_000_000L
    const val MIN_INCREASE_BUFFER_MS = 4_000

    fun initialBitrateEstimate(maxBitrateBps: Int?, maxQuality: Boolean): Long = when {
        maxQuality -> MAX_QUALITY_INITIAL_BPS
        maxBitrateBps != null -> (maxBitrateBps * 3L / 2).coerceIn(2_000_000L, DEFAULT_INITIAL_BPS)
        else -> DEFAULT_INITIAL_BPS
    }

    fun tunnelingEffective(pref: Boolean, textureView: Boolean, decoder: DecoderMode): Boolean =
        pref && !textureView && decoder != DecoderMode.SOFTWARE

    fun highestIndex(candidates: List<VideoCandidate>): Int? =
        candidates.withIndex().filter { it.value.supported }
            .maxWithOrNull(
                compareBy<IndexedValue<VideoCandidate>>(
                    { it.value.width.toLong().coerceAtLeast(0) * it.value.height.coerceAtLeast(0) },
                    { it.value.bitrate },
                ).thenBy { -it.index }
            )
            ?.index
}

object HdrOutput {
    const val TRANSFER_ST2084 = 6
    const val TRANSFER_HLG = 7
    const val MIME_DOLBY_VISION = "video/dolby-vision"

    fun contentKind(colorTransfer: Int?, mime: String?): String? = when {
        mime.equals(MIME_DOLBY_VISION, ignoreCase = true) -> "dv"
        colorTransfer == TRANSFER_ST2084 -> "hdr10"
        colorTransfer == TRANSFER_HLG -> "hlg"
        else -> null
    }

    fun displayHdrCapable(supportedHdrTypes: IntArray?, isHdr: Boolean?): Boolean =
        (supportedHdrTypes?.isNotEmpty() == true) || isHdr == true

    fun shouldSwitchToSurface(
        contentHdr: Boolean,
        displayHdr: Boolean,
        currentlyTexture: Boolean,
        userPref: String,
        alreadySwitched: Boolean,
        surfaceKnownBad: Boolean,
    ): Boolean = contentHdr && displayHdr && currentlyTexture && userPref == "auto" && !alreadySwitched && !surfaceKnownBad

    fun describe(kind: String, displayHdr: Boolean, texture: Boolean, engine: EngineKind): String =
        "hdr content=$kind display=${if (displayHdr) "hdr" else "sdr"} surface=${if (texture) "texture" else "surface"} engine=${engine.name}"

    fun displayHdrCapable(ctx: Context): Boolean = runCatching {
        val dm = ctx.getSystemService(Context.DISPLAY_SERVICE) as DisplayManager
        val d = dm.getDisplay(Display.DEFAULT_DISPLAY) ?: return@runCatching false
        @Suppress("DEPRECATION") val types = d.hdrCapabilities?.supportedHdrTypes
        displayHdrCapable(types, if (Build.VERSION.SDK_INT >= 26) d.isHdr else null)
    }.getOrDefault(false)

    private const val PREFS = "mirnah_hdr_output"
    private const val KEY_SURFACE_BAD = "surface_bad"

    fun surfaceKnownBad(ctx: Context): Boolean =
        runCatching { ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(KEY_SURFACE_BAD, false) }.getOrDefault(false)

    fun rememberSurfaceBad(ctx: Context) {
        runCatching { ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean(KEY_SURFACE_BAD, true).apply() }
    }
}

object HlsRetry {
    fun shouldRetry(errorCode: Int, mimeType: String?, alreadyTried: Boolean): Boolean =
        !alreadyTried && mimeType == null && (
            errorCode == PlaybackException.ERROR_CODE_PARSING_CONTAINER_UNSUPPORTED ||
                errorCode == PlaybackException.ERROR_CODE_PARSING_CONTAINER_MALFORMED
            )
}

data class ProgressMark(val frames: Long, val positionMs: Long)

object BufferingProgress {
    const val MIN_FRAMES = 2L
    const val MIN_POSITION_MS = 250L

    fun moved(prev: ProgressMark?, now: ProgressMark?): Boolean {
        if (prev == null || now == null) return false
        if (prev.frames >= 0 && now.frames >= 0 && now.frames - prev.frames >= MIN_FRAMES) return true
        return abs(now.positionMs - prev.positionMs) >= MIN_POSITION_MS
    }
}

/**
 * Detects genuinely frozen live streams without mistaking backward timestamp resets for freezes.
 */
class FrozenLiveDetector(private val limitMs: Long = 10_000L) {
    private var lastPos = Long.MIN_VALUE
    private var lastFrames = Long.MIN_VALUE
    private var lastBytes = Long.MIN_VALUE
    private var lastJumps = Long.MIN_VALUE
    private var posSince = 0L
    private var framesSince = 0L
    private var bytesSince = 0L
    private var jumpAt = Long.MIN_VALUE

    var lastReason: String = ""
        private set
    var positionStallIgnored: Boolean = false
        private set

    fun feed(
        nowMs: Long,
        playing: Boolean,
        positionMs: Long,
        frames: Long,
        checkFrames: Boolean,
        bytes: Long = -1L,
        jumps: Long = 0L,
    ): Boolean {
        if (!playing) { reset(); return false }
        if (positionMs != lastPos) { lastPos = positionMs; posSince = nowMs }
        val framesKnown = checkFrames && frames >= 0
        if (!framesKnown) { lastFrames = Long.MIN_VALUE; framesSince = nowMs }
        else if (frames != lastFrames) { lastFrames = frames; framesSince = nowMs }
        if (bytes < 0) { lastBytes = Long.MIN_VALUE; bytesSince = 0L }
        else if (bytes != lastBytes) { lastBytes = bytes; bytesSince = nowMs }
        if (lastJumps != Long.MIN_VALUE && jumps != lastJumps) jumpAt = nowMs
        lastJumps = jumps

        val framesStalled = framesKnown && nowMs - framesSince >= limitMs
        val positionStalled = nowMs - posSince >= limitMs
        val bytesMoving = bytes >= 0 && nowMs - bytesSince < limitMs
        val recentJump = jumpAt != Long.MIN_VALUE && nowMs - jumpAt < limitMs
        val framesMoving = framesKnown && !framesStalled
        val positionFrozen = positionStalled && !framesMoving && !bytesMoving && !recentJump
        positionStallIgnored = positionStalled && !positionFrozen

        val frozen = framesStalled || positionFrozen
        if (frozen) { lastReason = if (framesStalled) "frames" else "position"; reset() }
        return frozen
    }

    fun reason(): String = lastReason

    fun reset() {
        lastPos = Long.MIN_VALUE; lastFrames = Long.MIN_VALUE; lastBytes = Long.MIN_VALUE; lastJumps = Long.MIN_VALUE
        posSince = 0L; framesSince = 0L; bytesSince = 0L; jumpAt = Long.MIN_VALUE; positionStallIgnored = false
    }
}

class LiveRecoveryPolicy(
    private val shortWindowMs: Long = 120_000L,
    private val longWindowMs: Long = 600_000L,
    private val maxLong: Int = 16,
    private val exoFailuresForVlc: Int = 3,
) {
    enum class Cause { ENDED, FROZEN, STALL, ERROR }

    sealed interface Decision {
        data class Reconnect(val delayMs: Long, val attempt: Int) : Decision
        data object SwitchToVlc : Decision
        data object GiveUp : Decision
    }

    private val attempts = ArrayDeque<Long>()
    private val exoFailures = ArrayDeque<Long>()

    fun onFailure(nowMs: Long, engine: EngineKind, cause: Cause, vlcAllowed: Boolean): Decision {
        while (attempts.isNotEmpty() && nowMs - attempts.first() >= longWindowMs) attempts.removeFirst()
        while (exoFailures.isNotEmpty() && nowMs - exoFailures.first() >= shortWindowMs) exoFailures.removeFirst()
        val recent = attempts.count { nowMs - it < shortWindowMs }
        val delayMs = PlaybackPlanner.liveReconnectDelayMs(recent)
        if (delayMs == null || attempts.size >= maxLong) return Decision.GiveUp
        if (engine == EngineKind.EXO && cause != Cause.ENDED) {
            exoFailures.addLast(nowMs)
            if (vlcAllowed && exoFailures.size >= exoFailuresForVlc) {
                exoFailures.clear()
                attempts.addLast(nowMs)
                return Decision.SwitchToVlc
            }
        }
        attempts.addLast(nowMs)
        return Decision.Reconnect(delayMs, recent + 1)
    }

    fun reset() {
        attempts.clear()
        exoFailures.clear()
    }
}

class LiveEngineMemo {
    private val keys = Collections.synchronizedSet(HashSet<String>())
    fun preferVlc(key: String) { keys += key }
    fun prefersVlc(key: String) = key in keys
    fun clear() = keys.clear()

    companion object { val session = LiveEngineMemo() }
}

data class DisplayModeInfo(val id: Int, val refreshHz: Float, val width: Int, val height: Int)

object FrameRatePolicy {
    val STANDARD = floatArrayOf(23.976f, 24f, 25f, 29.97f, 30f, 50f, 59.94f, 60f)
    private const val SNAP_TOLERANCE_HZ = 0.12f
    private const val MATCH_TOLERANCE = 0.005f

    fun snap(fps: Float?): Float? {
        if (fps == null || !fps.isFinite() || fps <= 0f) return null
        val best = STANDARD.minByOrNull { abs(it - fps) } ?: return null
        return if (abs(best - fps) <= SNAP_TOLERANCE_HZ) best else null
    }

    private fun multiple(refreshHz: Float, fps: Float): Int = round(refreshHz / fps).toInt().coerceAtLeast(1)

    fun compatible(refreshHz: Float, fps: Float): Boolean {
        if (refreshHz <= 0f || fps <= 0f) return false
        val target = fps * multiple(refreshHz, fps)
        return abs(refreshHz - target) <= target * MATCH_TOLERANCE
    }

    fun chooseMode(fps: Float?, current: DisplayModeInfo, modes: List<DisplayModeInfo>): Int? {
        if (fps == null || fps <= 0f) return null
        if (compatible(current.refreshHz, fps)) return null
        return modes.filter { it.width == current.width && it.height == current.height && compatible(it.refreshHz, fps) }
            .minWithOrNull(compareBy<DisplayModeInfo>({ multiple(it.refreshHz, fps) }, { abs(it.refreshHz - fps * multiple(it.refreshHz, fps)) }))
            ?.id
    }
}

class FrameRateEstimator(private val samplesNeeded: Int = 48) {
    private val deltas = ArrayList<Long>()
    private var last = NONE

    @Synchronized fun add(ptsUs: Long) {
        val prev = last
        last = ptsUs
        if (prev == NONE) return
        val d = ptsUs - prev
        if (d <= 0L || d > MAX_GAP_US) { deltas.clear(); return }
        if (deltas.size < samplesNeeded) deltas.add(d)
    }

    @Synchronized fun estimate(): Float? {
        if (deltas.size < samplesNeeded) return null
        val median = deltas.sorted()[deltas.size / 2]
        return if (median > 0) 1_000_000f / median else null
    }

    @Synchronized fun reset() { deltas.clear(); last = NONE }

    private companion object {
        const val NONE = Long.MIN_VALUE
        const val MAX_GAP_US = 250_000L
    }
}

object DisplayModeGate {
    @Volatile var fullscreen = false
        private set
    @Volatile var lastSwitchMs = 0L
        private set

    fun noteSwitch(nowMs: Long = System.currentTimeMillis()) { lastSwitchMs = nowMs }
    fun settling(nowMs: Long = System.currentTimeMillis()) = lastSwitchMs > 0 && nowMs - lastSwitchMs < SETTLE_MS

    const val SETTLE_MS = 8_000L
    private val listeners = CopyOnWriteArraySet<() -> Unit>()

    fun addListener(l: () -> Unit) { listeners += l }
    fun removeListener(l: () -> Unit) { listeners -= l }

    fun enter() { fullscreen = true; listeners.forEach { it() } }

    fun exit(ctx: Context) {
        fullscreen = false
        var c: Context? = ctx
        while (c is ContextWrapper && c !is Activity) c = c.baseContext
        val w = (c as? Activity)?.window ?: return
        val lp = w.attributes
        if (lp.preferredDisplayModeId != 0) { lp.preferredDisplayModeId = 0; w.attributes = lp }
    }
}

object FrameProbe {
    private const val W = 32
    private const val H = 18

    fun maxLuma(px: IntArray): Int = px.maxOfOrNull { p ->
        val r = (p shr 16) and 0xFF; val g = (p shr 8) and 0xFF; val b = p and 0xFF
        (r * 299 + g * 587 + b * 114) / 1000
    } ?: 0

    fun isBlack(px: IntArray, threshold: Int = 20): Boolean = maxLuma(px) < threshold

    internal fun videoView(root: View): View? {
        if (root is TextureView || root is SurfaceView) return root
        if (root !is ViewGroup) return null
        val all = ArrayList<View>()
        fun walk(v: View) {
            if (v is TextureView || v is SurfaceView) all += v
            else if (v is ViewGroup) for (i in 0 until v.childCount) walk(v.getChildAt(i))
        }
        walk(root)
        return all.firstOrNull { it is TextureView } ?: all.firstOrNull()
    }

    fun surfaceReady(root: View): Boolean {
        if (!shownIn(root)) return false
        val v = videoView(root)
        if (v != null && v !== root && !shownIn(v)) return false
        return when (v) {
            is SurfaceView -> v.holder.surface?.isValid == true
            is TextureView -> v.isAvailable
            else -> true
        }
    }

    fun shownIn(v: View): Boolean = v.isAttachedToWindow && v.isShown && v.width > 0 && v.height > 0

    fun sample(root: View): IntArray? {
        val v = videoView(root) ?: return null
        if (v.width == 0 || v.height == 0) return null
        if (v is TextureView) {
            val bmp = runCatching { v.getBitmap(W, H) }.getOrNull() ?: return null
            return pixels(bmp)
        }
        return null
    }

    private fun pixels(bmp: Bitmap): IntArray {
        val px = IntArray(bmp.width * bmp.height)
        bmp.getPixels(px, 0, bmp.width, 0, 0, bmp.width, bmp.height)
        bmp.recycle()
        return px
    }
}

object VideoOutputPolicy {
    fun refusePlaceholder(realOutputNow: Boolean, realOutputSeen: Boolean): Boolean = !realOutputNow && !realOutputSeen

    class Tracker {
        var now = false
            private set
        var seen = false
            private set

        fun onOutput(real: Boolean) { now = real; if (real) seen = true }
        val refusePlaceholder: Boolean get() = refusePlaceholder(now, seen)
    }
}

object SurfaceWatch {
    fun shouldReattach(sameHost: Boolean, surfaceShown: Boolean, hasVideo: Boolean, playing: Boolean, firstFrame: Boolean): Boolean =
        sameHost && surfaceShown && hasVideo && playing && !firstFrame
}

/**
 * Rewrites Xtream live stream URLs between MPEG-TS (.ts) and HLS (.m3u8) cleanly,
 * preserving query parameters/fragments while leaving non-Xtream extensionless URLs intact.
 */
object LiveUrlPolicy {
    fun isHlsUrl(url: String): Boolean {
        val path = url.substringBefore('?').substringBefore('#').lowercase()
        return path.endsWith(".m3u8") || path.endsWith(".m3u") || path.contains("/hls/")
    }

    fun formatOf(url: String): LiveFormatKind =
        if (isHlsUrl(url)) LiveFormatKind.HLS else LiveFormatKind.TS

    fun rewriteLiveUrl(url: String, target: LiveFormatKind): String {
        val qIdx = url.indexOfAny(charArrayOf('?', '#'))
        val base = if (qIdx >= 0) url.substring(0, qIdx) else url
        val suffix = if (qIdx >= 0) url.substring(qIdx) else ""
        val ext = if (target == LiveFormatKind.HLS) ".m3u8" else ".ts"
        val low = base.lowercase()
        val rewritten = when {
            low.endsWith(".m3u8") -> base.dropLast(5) + ext
            low.endsWith(".m3u") -> base.dropLast(4) + ext
            low.endsWith(".ts") -> base.dropLast(3) + ext
            else -> base
        }
        return rewritten + suffix
    }
}

/**
 * Detects frequent live rebuffer stutters in a sliding window so AUTO stream-format mode
 * can seamlessly fall back between TS and HLS without ping-ponging.
 */
class LiveStutterDetector(
    private val threshold: Int = 3,
    private val windowMs: Long = 45_000L,
    private val minGapMs: Long = 3_000L,
    private val cooldownMs: Long = 60_000L,
) {
    private val events = ArrayDeque<Long>()
    private var lastEventMs: Long = 0L
    private var lastSwitchMs: Long = 0L

    @Synchronized
    fun recordStutter(nowMs: Long = System.currentTimeMillis()): Boolean {
        if (lastSwitchMs > 0L && nowMs - lastSwitchMs < cooldownMs) return false
        if (lastEventMs > 0L && nowMs - lastEventMs < minGapMs) return false
        lastEventMs = nowMs
        while (events.isNotEmpty() && nowMs - events.first() > windowMs) {
            events.removeFirst()
        }
        events.addLast(nowMs)
        return events.size >= threshold
    }

    @Synchronized
    fun noteSwitched(nowMs: Long = System.currentTimeMillis()) {
        lastSwitchMs = nowMs
        lastEventMs = 0L
        events.clear()
    }

    @Synchronized
    fun resetEvents() {
        lastEventMs = 0L
        events.clear()
    }

    @Synchronized
    fun resetAll() {
        lastEventMs = 0L
        lastSwitchMs = 0L
        events.clear()
    }
}
