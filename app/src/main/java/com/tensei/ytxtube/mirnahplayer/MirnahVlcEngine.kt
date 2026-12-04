package com.tensei.ytxtube.mirnahplayer

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.net.Uri
import android.os.Build
import android.view.View
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import org.videolan.libvlc.LibVLC
import org.videolan.libvlc.Media
import org.videolan.libvlc.MediaPlayer
import org.videolan.libvlc.interfaces.IMedia
import org.videolan.libvlc.util.VLCVideoLayout
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

class MirnahVlcEngine(
    private val ctx: Context,
    override val config: EngineConfig,
) : PlayerEngine {

    override val kind = EngineKind.VLC
    private val _events = MutableSharedFlow<EngineEvent>(extraBufferCapacity = 32, onBufferOverflow = BufferOverflow.DROP_OLDEST)
    override val events: Flow<EngineEvent> = _events

    private val layout = VLCVideoLayout(ctx)
    override val view: View get() = layout

    private val libVlc: LibVLC
    private val mp: MediaPlayer
    private var firstFrame = false
    @Volatile private var loopEnabled = false
    @Volatile private var lastUrl: String = ""

    private val networkCachingMs = if (config.isLive) {
        maxOf(config.buffer.startMs, 2_000).coerceAtMost(maxOf(config.buffer.minMs, 2_000))
    } else {
        config.buffer.vlcNetworkCachingMs
    }

    @Volatile private var released = false
    private val commands = VlcCommandQueue("mirnah-vlc-engine")
    private val cache = VlcStateCache()
    @Volatile private var voutCount = 0
    private val refreshPending = AtomicBoolean(false)

    @Volatile private var audioManual = false
    @Volatile private var textManual = false
    private var lastAutoAudio: String? = null
    private var textOffDone = false
    private var lastAutoText: String? = null
    private var maxHeight = Int.MAX_VALUE
    private var maxBitrateBps: Int? = null
    @Volatile private var videoCut = false

    private val audioManager = ctx.applicationContext.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
    private var focusRequest: AudioFocusRequest? = null
    private val focusListener = AudioManager.OnAudioFocusChangeListener { change ->
        when (change) {
            AudioManager.AUDIOFOCUS_LOSS, AudioManager.AUDIOFOCUS_LOSS_TRANSIENT -> pause()
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK -> setVolumeLevel(30)
            AudioManager.AUDIOFOCUS_GAIN -> setVolumeLevel(if (muted) 0 else 100)
        }
    }
    @Volatile private var muted = false

    private val noisyReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == AudioManager.ACTION_AUDIO_BECOMING_NOISY) pause()
        }
    }
    private var noisyRegistered = false

    private fun requestAudioFocus() {
        val am = audioManager ?: return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val req = focusRequest ?: AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_MOVIE)
                        .build(),
                )
                .setOnAudioFocusChangeListener(focusListener)
                .build().also { focusRequest = it }
            am.requestAudioFocus(req)
        } else {
            @Suppress("DEPRECATION")
            am.requestAudioFocus(focusListener, AudioManager.STREAM_MUSIC, AudioManager.AUDIOFOCUS_GAIN)
        }
    }

    private fun abandonAudioFocus() {
        val am = audioManager ?: return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            focusRequest?.let { am.abandonAudioFocusRequest(it) }
        } else {
            @Suppress("DEPRECATION")
            am.abandonAudioFocus(focusListener)
        }
    }

    private fun setVolumeLevel(vol: Int) {
        commands.post { if (!released) mp.setVolume(vol) }
    }

    private fun requestRefresh() {
        if (released || !refreshPending.compareAndSet(false, true)) return
        commands.post {
            refreshPending.set(false)
            if (!released) refreshNow()
        }
    }

    private fun refreshNow() {
        cache.videoTracks = maxOf(runCatching { mp.videoTracksCount }.getOrDefault(0), if (voutCount > 0) 1 else 0)
        cache.audio = snapshot(runCatching { mp.audioTracks }.getOrNull(), runCatching { mp.audioTrack }.getOrDefault(-1))
        cache.text = snapshot(runCatching { mp.spuTracks }.getOrNull(), runCatching { mp.spuTrack }.getOrDefault(-1))
        cache.stats = runCatching { readStats() }.getOrDefault(cache.stats)
        runCatching {
            val v = mp.currentVideoTrack ?: return@runCatching
            if (v.width > 0 && v.height > 0) {
                val aspect = if (v.sarNum > 0 && v.sarDen > 0) {
                    (v.width.toFloat() * v.sarNum / v.sarDen) / v.height.toFloat()
                } else {
                    v.width.toFloat() / v.height.toFloat()
                }
                if (aspect > 0f && kotlin.math.abs(aspect - cache.lastAspect) > 0.01f) {
                    cache.lastAspect = aspect
                    _events.tryEmit(EngineEvent.VideoSizeChanged(aspect, v.width, v.height))
                }
            }
        }
    }

    private fun snapshot(list: Array<MediaPlayer.TrackDescription>?, selected: Int) =
        VlcStateCache.Tracks(list.orEmpty().filter { it.id >= 0 }.map { it.id to (it.name ?: "") }, selected)

    init {
        val b = config.buffer
        val opts = arrayListOf(
            "--quiet",
            "--network-caching=$networkCachingMs",
            "--live-caching=${b.vlcLiveCachingMs}",
            "--file-caching=${b.vlcFileCachingMs}",
            "--http-user-agent=${config.userAgent}",
            "--codec=all",
        )
        if (config.decoder == DecoderMode.SOFTWARE) opts += "--no-mediacodec-dr"
        opts += SubtitleStyleMapper.toVlcOptions(config.subtitleStyle)
        libVlc = LibVLC(ctx, opts)
        mp = MediaPlayer(libVlc)
        mp.attachViews(layout, null, false, config.textureView)
        runCatching {
            val filter = IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY)
            if (Build.VERSION.SDK_INT >= 33) {
                ctx.applicationContext.registerReceiver(noisyReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
            } else {
                ctx.applicationContext.registerReceiver(noisyReceiver, filter)
            }
            noisyRegistered = true
        }
        mp.setEventListener { e ->
            when (e.type) {
                MediaPlayer.Event.Buffering -> {
                    cache.onBuffering(e.buffering)
                    _events.tryEmit(if (e.buffering >= 100f) EngineEvent.Ready else EngineEvent.Buffering)
                }
                MediaPlayer.Event.Playing -> {
                    cache.onPlaying(true)
                    _events.tryEmit(EngineEvent.Ready)
                    requestRefresh()
                }
                MediaPlayer.Event.Paused, MediaPlayer.Event.Stopped -> cache.onPlaying(false)
                MediaPlayer.Event.TimeChanged -> cache.onTime(e.timeChanged)
                MediaPlayer.Event.LengthChanged -> cache.onLength(e.lengthChanged)
                MediaPlayer.Event.Vout -> {
                    voutCount = e.voutCount
                    cache.onVout(e.voutCount)
                    if (e.voutCount > 0 && !firstFrame) {
                        firstFrame = true
                        _events.tryEmit(EngineEvent.FirstFrame)
                        postAutoSelect()
                    }
                }
                MediaPlayer.Event.ESAdded -> if (!released) {
                    postAutoSelect()
                    requestRefresh()
                }
                MediaPlayer.Event.ESDeleted, MediaPlayer.Event.ESSelected -> requestRefresh()
                MediaPlayer.Event.EndReached -> {
                    cache.onPlaying(false)
                    if (!config.isLive && loopEnabled && lastUrl.isNotBlank()) {
                        load(lastUrl, 0L)
                    } else {
                        _events.tryEmit(EngineEvent.Ended)
                    }
                }
                MediaPlayer.Event.EncounteredError -> {
                    cache.onPlaying(false)
                    _events.tryEmit(EngineEvent.Error(if (firstFrame) PlayErrorKind.NETWORK else PlayErrorKind.FORMAT))
                }
            }
        }
    }

    private fun autoSelectTracks() {
        if (!audioManual && config.preferredAudio.isNotEmpty()) {
            val tracks = mp.audioTracks.orEmpty().filter { it.id >= 0 }
            if (tracks.size > 1) TrackChoice.bestIndex(
                tracks.map { TrackChoice.Candidate(null, it.name) },
                config.preferredAudio,
            )?.let { tracks[it] }?.takeIf { it.id != mp.audioTrack && lastAutoAudio != it.id.toString() }?.let {
                lastAutoAudio = it.id.toString()
                mp.audioTrack = it.id
            }
        }
        if (!textManual) {
            val tracks = mp.spuTracks.orEmpty().filter { it.id >= 0 }
            if (config.textOff) {
                if (!textOffDone && tracks.isNotEmpty()) {
                    textOffDone = true
                    mp.spuTrack = -1
                }
            } else if (config.preferredText.isNotEmpty()) {
                TrackChoice.bestIndex(tracks.map { TrackChoice.Candidate(null, it.name) }, config.preferredText)
                    ?.let { tracks[it] }
                    ?.takeIf { it.id != mp.spuTrack && lastAutoText != it.id.toString() }
                    ?.let {
                        lastAutoText = it.id.toString()
                        mp.spuTrack = it.id
                    }
            }
        }
    }

    private fun postAutoSelect() {
        commands.post {
            if (!released) {
                autoSelectTracks()
                refreshNow()
            }
        }
    }

    override val reusable: Boolean get() = true

    override fun load(url: String, startPositionMs: Long) {
        if (released) return
        lastUrl = url
        firstFrame = false
        audioManual = false
        textManual = false
        textOffDone = false
        lastAutoAudio = null
        lastAutoText = null
        val height = maxHeight
        val bitrate = maxBitrateBps
        cache.onLoad()
        requestAudioFocus()
        commands.post {
            if (released) return@post
            if (mp.media != null) runCatching { mp.stop() }
            val media = Media(libVlc, Uri.parse(url)).apply {
                when (config.decoder) {
                    DecoderMode.HARDWARE -> setHWDecoderEnabled(true, true)
                    DecoderMode.SOFTWARE -> setHWDecoderEnabled(false, false)
                    DecoderMode.AUTO -> setHWDecoderEnabled(true, false)
                }
                addOption(":network-caching=$networkCachingMs")
                addOption(":live-caching=${config.buffer.vlcLiveCachingMs}")
                addOption(":file-caching=${config.buffer.vlcFileCachingMs}")
                if (height != Int.MAX_VALUE) addOption(":preferred-resolution=${height.coerceAtLeast(240)}")
                bitrate?.let { addOption(":adaptive-maxbitrate=$it") }
                if (startPositionMs > 5_000) addOption(":start-time=${startPositionMs / 1000}")
            }
            mp.media = media
            media.release()
            if (!released) mp.play()
        }
    }

    override fun play() {
        requestAudioFocus()
        commands.post { if (!released) mp.play() }
    }

    override fun pause() {
        commands.post { if (!released) mp.pause() }
    }

    override fun seekTo(ms: Long) {
        cache.onSeek(ms)
        commands.post { if (!released) mp.time = ms }
    }

    override val isPlaying get() = !released && cache.playing
    override val positionMs get() = if (released) 0L else cache.timeMs
    override val durationMs get() = if (released) -1L else cache.lengthMs
    override fun startupProgress(): Long = cache.startupMark

    private fun vlcTracks(t: VlcStateCache.Tracks): List<TrackInfo> {
        val ui = Locale(config.uiLanguage)
        return t.list.mapIndexed { i, (id, name) ->
            TrackInfo(
                id = id.toString(),
                label = TrackChoice.humanLabel(null, name, null, 0, false, i + 1, ui),
                selected = id == t.selected,
                language = TrackChoice.languageFromLabel(name),
            )
        }
    }

    override fun audioTracks(): List<TrackInfo> = if (released) emptyList() else vlcTracks(cache.audio).also { requestRefresh() }
    override fun subtitleTracks(): List<TrackInfo> = if (released) emptyList() else vlcTracks(cache.text).also { requestRefresh() }

    override fun selectAudio(id: String) {
        audioManual = true
        val t = id.toIntOrNull() ?: return
        cache.audio = cache.audio.copy(selected = t)
        commands.post { if (!released) mp.audioTrack = t }
        requestRefresh()
    }

    override fun selectSubtitle(id: String?) {
        textManual = true
        val t = id?.toIntOrNull() ?: -1
        cache.text = cache.text.copy(selected = t)
        commands.post { if (!released) mp.spuTrack = t }
        requestRefresh()
    }

    override fun setAspect(mode: AspectMode) {
        commands.post {
            if (released) return@post
            mp.setAspectRatio(null)
            when (mode) {
                AspectMode.FIT -> mp.videoScale = MediaPlayer.ScaleType.SURFACE_BEST_FIT
                AspectMode.FILL -> mp.videoScale = MediaPlayer.ScaleType.SURFACE_FILL
                AspectMode.ZOOM -> mp.videoScale = MediaPlayer.ScaleType.SURFACE_FIT_SCREEN
                AspectMode.R16_9 -> mp.setAspectRatio("16:9")
                AspectMode.R4_3 -> mp.setAspectRatio("4:3")
            }
        }
    }

    override fun setSpeed(speed: Float) {
        commands.post { if (!released) mp.rate = speed }
    }

    override fun setLoop(enabled: Boolean) {
        loopEnabled = enabled
    }

    override fun setMuted(muted: Boolean) {
        this.muted = muted
        setVolumeLevel(if (muted) 0 else 100)
    }

    override fun onVideoDetaching() {
        if (released || videoCut) return
        videoCut = true
        commands.postAndWait(VIDEO_CUT_WAIT_MS) { if (!released) mp.setVideoTrackEnabled(false) }
    }

    override fun onVideoReattached() {
        if (released) return
        val cutFirst = !videoCut
        videoCut = false
        commands.post {
            if (released) return@post
            if (cutFirst) runCatching { mp.setVideoTrackEnabled(false) }
            runCatching { mp.setVideoTrackEnabled(true) }
            runCatching { mp.updateVideoSurfaces() }
        }
    }

    override val hasVideo: Boolean
        get() {
            if (released) return false
            val has = cache.videoTracks > 0
            if (!has) requestRefresh()
            return has
        }

    override fun limitQuality(maxHeight: Int, maxBitrateBps: Int?) {
        this.maxHeight = maxHeight
        this.maxBitrateBps = maxBitrateBps
    }

    private fun audioChannels(): Int? = runCatching {
        val m = mp.media ?: return@runCatching null
        (0 until m.trackCount).map { m.getTrack(it) }
            .filterIsInstance<IMedia.AudioTrack>()
            .firstOrNull { it.channels > 0 }?.channels
    }.getOrNull()

    override fun stats(): EngineStats {
        if (released) return EngineStats()
        requestRefresh()
        return cache.stats
    }

    private fun readStats(): EngineStats {
        val v = mp.currentVideoTrack
        val s = mp.media?.stats
        return EngineStats(
            resolution = v?.let { "${it.width}×${it.height}" },
            videoCodec = v?.codec,
            frameRate = v?.frameRateNum?.takeIf { it > 0 && v.frameRateDen > 0 }?.let { it.toFloat() / v.frameRateDen },
            videoBitrateKbps = s?.inputBitrate?.let { (it * 8000).toInt() },
            audioCodec = null,
            audioChannels = audioChannels(),
            bufferedSeconds = null,
            droppedFrames = s?.lostPictures,
            hardwareDecoding = config.decoder != DecoderMode.SOFTWARE,
        )
    }

    override fun release() {
        if (released) return
        if (voutCount > 0 && !videoCut) commands.postAndWait(VIDEO_CUT_WAIT_MS) { mp.setVideoTrackEnabled(false) }
        released = true
        runCatching { mp.setEventListener(null) }
        abandonAudioFocus()
        if (noisyRegistered) {
            runCatching { ctx.applicationContext.unregisterReceiver(noisyReceiver) }
            noisyRegistered = false
        }
        commands.close {
            runCatching { mp.stop() }
            runCatching { mp.detachViews() }
            runCatching { mp.release() }
            runCatching { libVlc.release() }
        }
    }

    private companion object {
        const val VIDEO_CUT_WAIT_MS = 300L
    }
}
