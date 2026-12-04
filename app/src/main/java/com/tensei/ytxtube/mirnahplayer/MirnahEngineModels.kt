package com.tensei.ytxtube.mirnahplayer

import android.os.Build
import android.view.View
import kotlinx.coroutines.flow.Flow
import java.util.Locale

enum class EngineKind { EXO, VLC }
enum class EngineChoice { AUTO, EXO, VLC }
enum class DecoderMode { AUTO, HARDWARE, SOFTWARE }
enum class LiveStreamFormat { AUTO, TS, HLS }
enum class LiveFormatKind { TS, HLS }
enum class AspectMode { FIT, FILL, ZOOM, R16_9, R4_3 }

enum class PlayErrorKind {
    NETWORK,
    REFUSED,
    NOT_FOUND,
    FORMAT,
    DECODER,
    NO_PICTURE,
    BEHIND_LIVE,
    START_TIMEOUT,
    UNKNOWN,
}

sealed interface EngineEvent {
    data object Buffering : EngineEvent
    data object Ready : EngineEvent
    data object FirstFrame : EngineEvent
    data object Ended : EngineEvent
    data class VideoSizeChanged(val aspect: Float, val width: Int, val height: Int) : EngineEvent
    data class HdrDetected(val kind: String) : EngineEvent
    data class Error(val kind: PlayErrorKind, val httpStatus: Int? = null) : EngineEvent
}

data class TrackInfo(
    val id: String,
    val label: String,
    val selected: Boolean,
    val language: String? = null,
)

data class EngineStats(
    val resolution: String? = null,
    val videoCodec: String? = null,
    val frameRate: Float? = null,
    val videoBitrateKbps: Int? = null,
    val audioCodec: String? = null,
    val audioChannels: Int? = null,
    val bufferedSeconds: Int? = null,
    val droppedFrames: Int? = null,
    val hardwareDecoding: Boolean? = null,
    val hdrKind: String? = null,
    val bandwidthKbps: Int? = null,
)

data class EngineConfig(
    val decoder: DecoderMode,
    val buffer: BufferParams,
    val isLive: Boolean,
    val autoFrameRate: Boolean,
    val userAgent: String,
    val subtitleStyle: SubtitleStyle = SubtitleStyle.DEFAULT,
    val preferredAudio: List<String> = emptyList(),
    val preferredText: List<String> = emptyList(),
    val textOff: Boolean = false,
    val uiLanguage: String = Locale.getDefault().language,
    val textureView: Boolean = false,
    val headers: Map<String, String> = emptyMap(),
    val maxQuality: Boolean = false,
    val maxVideoBitrateBps: Int? = null,
    val tunneling: Boolean = false,
)

/**
 * Use TextureView on touch devices (so Compose graphicsLayer transforms, rounded clips,
 * pinch-zoom, and miniplayer morphing render cleanly) and on NVIDIA devices; use SurfaceView
 * on standard Android TV boxes for lower overhead in 4K.
 */
fun useTextureView(pref: String, touch: Boolean, manufacturer: String = Build.MANUFACTURER ?: ""): Boolean = when (pref) {
    "texture" -> true
    "surface" -> false
    else -> touch || manufacturer.equals("NVIDIA", ignoreCase = true)
}

interface PlayerEngine {
    val kind: EngineKind
    val config: EngineConfig
    val view: View
    val events: Flow<EngineEvent>

    fun load(url: String, startPositionMs: Long = 0)
    val reusable: Boolean get() = false

    fun play()
    fun pause()
    fun seekTo(ms: Long)

    val isPlaying: Boolean
    val positionMs: Long
    val durationMs: Long

    fun audioTracks(): List<TrackInfo>
    fun subtitleTracks(): List<TrackInfo>
    fun selectAudio(id: String)
    fun selectSubtitle(id: String?)
    fun setAspect(mode: AspectMode)
    fun setSpeed(speed: Float)
    fun setLoop(enabled: Boolean)
    val hasVideo: Boolean
    fun limitQuality(maxHeight: Int, maxBitrateBps: Int?)
    fun stats(): EngineStats
    fun loadProgress(): Long = -1L
    fun startupProgress(): Long = maxOf(loadProgress(), bytesReceived())
    fun renderedFrames(): Long = -1L
    fun bytesReceived(): Long = -1L
    fun timestampJumps(): Long = 0L
    fun colorDebug(): String? = null

    fun applySubtitleStyle(style: SubtitleStyle): Boolean = false
    fun setMuted(muted: Boolean) {}
    fun onVideoDetaching() {}
    fun onVideoReattached() {}
    fun refreshVideoSurface() {}
    val surfaceReady: Boolean get() = FrameProbe.surfaceReady(view)
    fun release()
}
