package com.tensei.ytxtube.mirnahplayer

import android.app.Activity
import android.content.Context
import android.media.MediaFormat
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.LayoutInflater
import android.view.SurfaceView
import android.view.TextureView
import android.view.View
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.common.Tracks
import androidx.media3.common.VideoSize
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.HttpDataSource
import androidx.media3.datasource.TransferListener
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.Renderer
import androidx.media3.exoplayer.analytics.AnalyticsListener
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.mediacodec.MediaCodecSelector
import androidx.media3.exoplayer.mediacodec.MediaCodecUtil
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.trackselection.AdaptiveTrackSelection
import androidx.media3.exoplayer.trackselection.DefaultTrackSelector
import androidx.media3.exoplayer.upstream.BandwidthMeter
import androidx.media3.exoplayer.upstream.DefaultAllocator
import androidx.media3.exoplayer.upstream.DefaultBandwidthMeter
import androidx.media3.exoplayer.video.MediaCodecVideoRenderer
import androidx.media3.exoplayer.video.VideoRendererEventListener
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.CaptionStyleCompat
import androidx.media3.ui.PlayerView
import com.tensei.ytxtube.Net
import com.tensei.ytxtube.R
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import java.util.Locale
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

@UnstableApi
class MirnahExoEngine(
    private val ctx: Context,
    override val config: EngineConfig,
) : PlayerEngine {

    override val kind = EngineKind.EXO
    private val _events = MutableSharedFlow<EngineEvent>(extraBufferCapacity = 32, onBufferOverflow = BufferOverflow.DROP_OLDEST)
    override val events: Flow<EngineEvent> = _events

    private var bandwidthMeter: BandwidthMeter? = null
    private val bytesIn = AtomicLong(0L)
    private val jumps = AtomicLong(0L)

    private val transferCounter = object : TransferListener {
        override fun onTransferInitializing(source: DataSource, dataSpec: DataSpec, isNetwork: Boolean) {}
        override fun onTransferStart(source: DataSource, dataSpec: DataSpec, isNetwork: Boolean) {}
        override fun onBytesTransferred(source: DataSource, dataSpec: DataSpec, isNetwork: Boolean, bytesTransferred: Int) {
            if (isNetwork) bytesIn.addAndGet(bytesTransferred.toLong())
        }
        override fun onTransferEnd(source: DataSource, dataSpec: DataSpec, isNetwork: Boolean) {}
    }

    private val player: ExoPlayer
    private val trackSelector: DefaultTrackSelector
    private val playerView: PlayerView = (
        if (config.textureView) LayoutInflater.from(ctx).inflate(R.layout.exo_texture_player_view, null) as PlayerView
        else PlayerView(ctx)
        ).apply {
        useController = false
        setKeepContentOnPlayerReset(false)
    }
    override val view: View get() = playerView

    private val hardwareFirst = MediaCodecSelector { mime, secure, tunneling ->
        val all = MediaCodecUtil.getDecoderInfos(mime, secure, tunneling)
        val hw = all.filter { !it.softwareOnly }
        if (hw.isNotEmpty()) hw else all
    }
    private val softwareFirst = MediaCodecSelector { mime, secure, tunneling ->
        MediaCodecUtil.getDecoderInfos(mime, secure, tunneling).sortedBy { if (it.softwareOnly) 0 else 1 }
    }

    private val ccProbe = LiveCaptions.CcProbe()

    private val listener = object : Player.Listener {
        override fun onPlaybackStateChanged(state: Int) {
            when (state) {
                Player.STATE_BUFFERING -> _events.tryEmit(EngineEvent.Buffering)
                Player.STATE_READY -> _events.tryEmit(EngineEvent.Ready)
                Player.STATE_ENDED -> _events.tryEmit(EngineEvent.Ended)
            }
        }

        override fun onRenderedFirstFrame() {
            firstFrameRendered = true
            _events.tryEmit(EngineEvent.FirstFrame)
            applyFrameRate()
        }

        override fun onPlayerError(error: PlaybackException) {
            val status = (error.cause as? HttpDataSource.InvalidResponseCodeException)?.responseCode
            val cur = player.currentMediaItem?.localConfiguration
            val u = lastUrl
            if (u != null && HlsRetry.shouldRetry(error.errorCode, cur?.mimeType, hlsRetried)) {
                hlsRetried = true
                val keepPlaying = player.playWhenReady
                val at = if (config.isLive) lastStartMs else maxOf(lastStartMs, player.currentPosition)
                Log.i(TAG, "unknown container: retrying as HLS")
                openItem(
                    MediaItem.Builder().setUri(u).setMimeType(MimeTypes.APPLICATION_M3U8).apply {
                        if (config.isLive) setLiveConfiguration(MediaItem.LiveConfiguration.Builder().setTargetOffsetMs(config.buffer.liveOffsetMs).build())
                    }.build(),
                    at,
                    keepPlaying,
                )
                return
            }
            Log.e(TAG, "exo error code=${error.errorCodeName} http=${status ?: "-"} cause=${error.cause?.javaClass?.simpleName ?: "-"}")
            _events.tryEmit(EngineEvent.Error(PlaybackPlanner.classifyExo(error.errorCode, status), status))
        }

        override fun onVideoSizeChanged(videoSize: VideoSize) {
            if (videoSize.width > 0 && videoSize.height > 0) {
                val ratio = videoSize.width * videoSize.pixelWidthHeightRatio / videoSize.height
                _events.tryEmit(EngineEvent.VideoSizeChanged(ratio, videoSize.width, videoSize.height))
            }
            applyFrameRate()
        }

        override fun onTracksChanged(tracks: Tracks) {
            autoSelectTracks()
            forceHighestVideo()
            detectHdr(tracks)
        }
    }

    private var subLiftFraction = 0f
    private val subLiftOnLayout = View.OnLayoutChangeListener { v, _, top, _, bottom, _, oldTop, _, oldBottom ->
        if (bottom - top != oldBottom - oldTop) liftSubtitles(v)
    }

    @Volatile private var hdrSignalled = false
    private var videoForced = false
    private var audioManual = false
    private var textManual = false
    private var lastAutoAudio: String? = null
    private var lastAutoText: String? = null

    private var lastUrl: String? = null
    private var lastStartMs = 0L
    private var hlsRetried = false

    @Volatile private var firstFrameRendered = false
    @Volatile private var fpsMeasured = false
    private val fpsEstimator = FrameRateEstimator()
    private val mainHandler = Handler(Looper.getMainLooper())
    private var afrFps: Float? = null
    @Volatile private var released = false

    private val gateListener: () -> Unit = {
        mainHandler.post {
            afrFps = null
            applyFrameRate()
        }
    }

    init {
        val b = config.buffer
        val loadControl = DefaultLoadControl.Builder()
            .setAllocator(DefaultAllocator(true, 64 * 1024))
            .setBufferDurationsMs(b.minMs, b.maxMs.coerceAtLeast(b.minMs), b.startMs, b.rebufferMs)
            .setTargetBufferBytes(b.maxBytes)
            .setPrioritizeTimeOverSizeThresholds(false)
            .apply {
                if (!config.isLive && b.backBufferMs > 0) {
                    setBackBuffer(b.backBufferMs, true)
                }
            }
            .build()

        val connectMs = if (config.isLive) 6_000L else 10_000L
        val readMs = if (config.isLive) 8_000L else 20_000L
        val okClient = Net.mediaClient.newBuilder()
            .connectTimeout(connectMs, TimeUnit.MILLISECONDS)
            .readTimeout(readMs, TimeUnit.MILLISECONDS)
            .followRedirects(true)
            .followSslRedirects(true)
            .retryOnConnectionFailure(true)
            .build()

        val http = OkHttpDataSource.Factory(okClient)
            .setUserAgent(config.userAgent)
            .setDefaultRequestProperties(config.headers)
            .setTransferListener(transferCounter)

        val dataSources = DefaultDataSource.Factory(ctx, http)
        val mediaSources = DefaultMediaSourceFactory(ctx, LiveCaptions.extractorsFactory(ccProbe))
            .setDataSourceFactory(dataSources)

        val renderers = AudioOnlyFfmpegRenderersFactory(ctx).apply {
            setEnableDecoderFallback(true)
            when (config.decoder) {
                DecoderMode.HARDWARE -> {
                    setExtensionRendererMode(DefaultRenderersFactory.EXTENSION_RENDERER_MODE_PREFER)
                    setMediaCodecSelector(hardwareFirst)
                }
                DecoderMode.SOFTWARE -> {
                    setExtensionRendererMode(DefaultRenderersFactory.EXTENSION_RENDERER_MODE_PREFER)
                    setMediaCodecSelector(softwareFirst)
                }
                DecoderMode.AUTO -> setExtensionRendererMode(DefaultRenderersFactory.EXTENSION_RENDERER_MODE_ON)
            }
        }

        val bandwidth = DefaultBandwidthMeter.Builder(ctx)
            .setInitialBitrateEstimate(TrackPolicy.initialBitrateEstimate(config.maxVideoBitrateBps, config.maxQuality))
            .build()
        bandwidthMeter = bandwidth

        trackSelector = DefaultTrackSelector(
            ctx,
            AdaptiveTrackSelection.Factory(TrackPolicy.MIN_INCREASE_BUFFER_MS, 25_000, 25_000, 0.7f),
        )

        player = ExoPlayer.Builder(ctx, renderers)
            .setLoadControl(loadControl)
            .setMediaSourceFactory(mediaSources)
            .setBandwidthMeter(bandwidth)
            .setTrackSelector(trackSelector)
            .setReleaseTimeoutMs(RELEASE_WAIT_MS)
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(C.USAGE_MEDIA)
                    .setContentType(C.AUDIO_CONTENT_TYPE_MOVIE)
                    .build(),
                true,
            )
            .setHandleAudioBecomingNoisy(true)
            .setWakeMode(C.WAKE_MODE_NETWORK)
            .build().apply {
                playWhenReady = true
                addListener(listener)
                addAnalyticsListener(object : AnalyticsListener {
                    override fun onVideoInputFormatChanged(
                        eventTime: AnalyticsListener.EventTime,
                        format: androidx.media3.common.Format,
                        decoderReuseEvaluation: androidx.media3.exoplayer.DecoderReuseEvaluation?,
                    ) {
                        signalHdr(HdrOutput.contentKind(format.colorInfo?.colorTransfer, format.sampleMimeType))
                    }

                    override fun onAudioSinkError(eventTime: AnalyticsListener.EventTime, audioSinkError: Exception) {
                        val d = audioSinkError as? AudioSink.UnexpectedDiscontinuityException ?: return
                        val n = jumps.incrementAndGet()
                        Log.i(TAG, TimestampJumpLog.line(d.expectedPresentationTimeUs, d.actualPresentationTimeUs, n, config.isLive))
                    }
                })
                setVideoFrameMetadataListener { presentationTimeUs, _, format, mediaFormat ->
                    if (config.autoFrameRate && !fpsMeasured) {
                        fpsEstimator.add(presentationTimeUs)
                        if (fpsEstimator.estimate() != null) {
                            fpsMeasured = true
                            mainHandler.post { applyFrameRate() }
                        }
                    }
                    if (!hdrSignalled) {
                        val transfer = mediaFormat?.takeIf { it.containsKey(MediaFormat.KEY_COLOR_TRANSFER) }
                            ?.getInteger(MediaFormat.KEY_COLOR_TRANSFER)
                        signalHdr(HdrOutput.contentKind(transfer ?: format.colorInfo?.colorTransfer, format.sampleMimeType))
                    }
                }
            }

        playerView.player = player
        playerView.subtitleView?.apply {
            setApplyEmbeddedStyles(false)
            setApplyEmbeddedFontSizes(false)
            addOnLayoutChangeListener(subLiftOnLayout)
        }
        applySubtitleStyle(config.subtitleStyle)

        player.trackSelectionParameters = player.trackSelectionParameters.buildUpon()
            .setPreferredAudioLanguages(*config.preferredAudio.flatMap { languageVariants(it) }.distinct().toTypedArray())
            .setPreferredTextLanguages(*config.preferredText.flatMap { languageVariants(it) }.distinct().toTypedArray())
            .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, config.textOff)
            .setForceHighestSupportedBitrate(config.maxQuality)
            .build()

        trackSelector.setParameters(
            trackSelector.buildUponParameters().setTunnelingEnabled(
                TrackPolicy.tunnelingEffective(config.tunneling, config.textureView, config.decoder),
            ),
        )
        DisplayModeGate.addListener(gateListener)
    }

    private fun languageVariants(code: String): List<String> {
        val c = TrackChoice.normalizeLanguage(code) ?: return emptyList()
        val t = runCatching { Locale(c).isO3Language }.getOrNull()
        val b = when (c) {
            "fr" -> "fre"; "de" -> "ger"; "nl" -> "dut"; "zh" -> "chi"; "cs" -> "cze"
            "el" -> "gre"; "ro" -> "rum"; "sk" -> "slo"; "fa" -> "per"
            else -> null
        }
        return listOfNotNull(c, t, b)
    }

    private fun signalHdr(kind: String?) {
        if (kind == null || hdrSignalled) return
        hdrSignalled = true
        _events.tryEmit(EngineEvent.HdrDetected(kind))
    }

    private fun detectHdr(tracks: Tracks) {
        if (hdrSignalled) return
        for (g in tracks.groups) {
            if (g.type != C.TRACK_TYPE_VIDEO) continue
            for (i in 0 until g.length) {
                if (!g.isTrackSelected(i)) continue
                val f = g.getTrackFormat(i)
                val kind = HdrOutput.contentKind(f.colorInfo?.colorTransfer, f.sampleMimeType) ?: continue
                signalHdr(kind)
                return
            }
        }
    }

    private fun forceHighestVideo() {
        if (!config.maxQuality || videoForced) return
        val flat = player.currentTracks.groups.filter { it.type == C.TRACK_TYPE_VIDEO }.flatMap { g ->
            (0 until g.length).map { ti ->
                val f = g.getTrackFormat(ti)
                Triple(g, ti, TrackPolicy.VideoCandidate(f.width.coerceAtLeast(0), f.height.coerceAtLeast(0), f.bitrate.coerceAtLeast(0), g.isTrackSupported(ti)))
            }
        }
        if (flat.size < 2) return
        val best = TrackPolicy.highestIndex(flat.map { it.third })?.let { flat[it] } ?: return
        videoForced = true
        player.trackSelectionParameters = player.trackSelectionParameters.buildUpon()
            .setOverrideForType(TrackSelectionOverride(best.first.mediaTrackGroup, best.second))
            .build()
    }

    private data class Flat(val gi: Int, val ti: Int, val group: Tracks.Group, val cand: TrackChoice.Candidate)

    private fun flat(type: Int): List<Flat> =
        player.currentTracks.groups.withIndex().filter { it.value.type == type }.flatMap { (gi, g) ->
            (0 until g.length)
                .filter { g.isTrackSupported(it) && ccProbe.isVisible(g.getTrackFormat(it).sampleMimeType, g.getTrackFormat(it).accessibilityChannel) }
                .map { ti ->
                    val f = g.getTrackFormat(ti)
                    Flat(gi, ti, g, TrackChoice.Candidate(f.language, f.label))
                }
        }

    private fun autoSelectTracks() {
        if (!audioManual && config.preferredAudio.isNotEmpty()) {
            val a = flat(C.TRACK_TYPE_AUDIO)
            if (a.size > 1) TrackChoice.bestIndex(a.map { it.cand }, config.preferredAudio)?.let { a[it] }
                ?.takeIf { !it.group.isTrackSelected(it.ti) && lastAutoAudio != "${it.gi}:${it.ti}" }
                ?.let {
                    lastAutoAudio = "${it.gi}:${it.ti}"
                    player.trackSelectionParameters = player.trackSelectionParameters.buildUpon()
                        .setOverrideForType(TrackSelectionOverride(it.group.mediaTrackGroup, it.ti))
                        .build()
                }
        }
        if (!textManual && !config.textOff && config.preferredText.isNotEmpty()) {
            val t = flat(C.TRACK_TYPE_TEXT)
            if (t.isNotEmpty()) TrackChoice.bestIndex(t.map { it.cand }, config.preferredText)?.let { t[it] }
                ?.takeIf { !it.group.isTrackSelected(it.ti) && lastAutoText != "${it.gi}:${it.ti}" }
                ?.let {
                    lastAutoText = "${it.gi}:${it.ti}"
                    player.trackSelectionParameters = player.trackSelectionParameters.buildUpon()
                        .setOverrideForType(TrackSelectionOverride(it.group.mediaTrackGroup, it.ti))
                        .build()
                }
        }
    }

    override fun applySubtitleStyle(style: SubtitleStyle): Boolean {
        val c = SubtitleStyleMapper.toCaption(style)
        playerView.subtitleView?.apply {
            setStyle(CaptionStyleCompat(c.foregroundArgb, c.backgroundArgb, android.graphics.Color.TRANSPARENT, c.edgeType, c.edgeArgb, null))
            setFractionalTextSize(c.textSizeFraction)
            setBottomPaddingFraction(c.bottomPaddingFraction)
            subLiftFraction = c.areaLiftFraction
            liftSubtitles(this)
        }
        return true
    }

    private fun liftSubtitles(v: View) {
        val pad = (v.height * subLiftFraction).toInt()
        if (v.paddingBottom != pad) v.setPadding(v.paddingLeft, v.paddingTop, v.paddingRight, pad)
    }

    override val reusable: Boolean get() = true

    override fun load(url: String, startPositionMs: Long) {
        if (released) return
        audioManual = false
        textManual = false
        lastAutoAudio = null
        lastAutoText = null
        hdrSignalled = false
        videoForced = false
        firstFrameRendered = false
        fpsMeasured = false
        afrFps = null
        fpsEstimator.reset()
        ccProbe.clear()
        if (player.mediaItemCount > 0) {
            player.stop()
            player.trackSelectionParameters = player.trackSelectionParameters.buildUpon()
                .clearOverrides()
                .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, config.textOff)
                .build()
        }
        val item = MediaItem.Builder().setUri(url).apply {
            if (config.isLive) {
                setLiveConfiguration(MediaItem.LiveConfiguration.Builder().setTargetOffsetMs(config.buffer.liveOffsetMs).build())
            }
        }.build()
        lastUrl = url
        lastStartMs = startPositionMs
        hlsRetried = false
        openItem(item, startPositionMs)
    }

    private fun openItem(item: MediaItem, startPositionMs: Long, play: Boolean = true) {
        player.setMediaItem(item)
        player.prepare()
        if (startPositionMs > 5_000) player.seekTo(startPositionMs)
        if (play) player.play() else player.pause()
    }

    override fun play() = player.play()
    override fun pause() = player.pause()
    override fun seekTo(ms: Long) = player.seekTo(ms)
    override val isPlaying get() = player.isPlaying
    override val positionMs get() = player.currentPosition
    override val durationMs get() = if (player.duration == C.TIME_UNSET) -1L else player.duration

    override fun renderedFrames(): Long = player.videoDecoderCounters?.let { c ->
        c.ensureUpdated()
        (c.renderedOutputBufferCount + c.skippedOutputBufferCount + c.droppedBufferCount).toLong()
    } ?: -1L

    override fun colorDebug(): String? = runCatching {
        val v = player.videoFormat ?: return@runCatching null
        val ci = v.colorInfo
        "mime=${v.sampleMimeType} codecs=${v.codecs} transfer=${ci?.colorTransfer} space=${ci?.colorSpace}"
    }.getOrNull()

    private fun tracks(type: Int): List<TrackInfo> =
        player.currentTracks.groups.withIndex().filter { it.value.type == type }.flatMap { (gi, g) ->
            (0 until g.length)
                .filter { ccProbe.isVisible(g.getTrackFormat(it).sampleMimeType, g.getTrackFormat(it).accessibilityChannel) }
                .map { ti ->
                    val f = g.getTrackFormat(ti)
                    val label = TrackChoice.humanLabel(
                        language = f.language,
                        label = f.label ?: if (type == C.TRACK_TYPE_TEXT) LiveCaptions.ccLabel(f.sampleMimeType, f.accessibilityChannel) else null,
                        codec = if (type == C.TRACK_TYPE_AUDIO) TrackChoice.codecLabel(f.sampleMimeType) else null,
                        channels = if (type == C.TRACK_TYPE_AUDIO) f.channelCount else 0,
                        forced = f.selectionFlags and C.SELECTION_FLAG_FORCED != 0,
                        index = ti + 1,
                        ui = Locale(config.uiLanguage),
                    )
                    TrackInfo("$gi:$ti", label, g.isTrackSelected(ti), TrackChoice.normalizeLanguage(f.language) ?: TrackChoice.languageFromLabel(f.label))
                }
        }

    override fun audioTracks() = tracks(C.TRACK_TYPE_AUDIO)
    override fun subtitleTracks() = tracks(C.TRACK_TYPE_TEXT)

    private fun select(id: String, type: Int, enableText: Boolean = false) {
        val parts = id.split(':')
        val gi = parts.getOrNull(0)?.toIntOrNull() ?: return
        val ti = parts.getOrNull(1)?.toIntOrNull() ?: return
        val group = player.currentTracks.groups.getOrNull(gi) ?: return
        val b = player.trackSelectionParameters.buildUpon()
        if (type == C.TRACK_TYPE_TEXT) b.setTrackTypeDisabled(C.TRACK_TYPE_TEXT, !enableText)
        player.trackSelectionParameters = b.setOverrideForType(TrackSelectionOverride(group.mediaTrackGroup, ti)).build()
    }

    override fun selectAudio(id: String) {
        audioManual = true
        select(id, C.TRACK_TYPE_AUDIO)
    }

    override fun selectSubtitle(id: String?) {
        textManual = true
        if (id == null) {
            player.trackSelectionParameters = player.trackSelectionParameters.buildUpon().setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true).build()
        } else {
            select(id, C.TRACK_TYPE_TEXT, enableText = true)
        }
    }

    override fun setAspect(mode: AspectMode) {
        playerView.resizeMode = when (mode) {
            AspectMode.FIT -> AspectRatioFrameLayout.RESIZE_MODE_FIT
            AspectMode.FILL -> AspectRatioFrameLayout.RESIZE_MODE_FILL
            AspectMode.ZOOM -> AspectRatioFrameLayout.RESIZE_MODE_ZOOM
            AspectMode.R16_9 -> AspectRatioFrameLayout.RESIZE_MODE_FIXED_WIDTH
            AspectMode.R4_3 -> AspectRatioFrameLayout.RESIZE_MODE_FIXED_HEIGHT
        }
    }

    override fun setSpeed(speed: Float) {
        player.playbackParameters = PlaybackParameters(speed)
    }

    override fun setLoop(enabled: Boolean) {
        player.repeatMode = if (enabled) Player.REPEAT_MODE_ONE else Player.REPEAT_MODE_OFF
    }

    override fun refreshVideoSurface() {
        if (released) return
        val v = playerView.videoSurfaceView ?: return
        player.clearVideoSurface()
        mainHandler.postDelayed({
            if (released) return@postDelayed
            when (v) {
                is SurfaceView -> player.setVideoSurfaceView(v)
                is TextureView -> player.setVideoTextureView(v)
            }
        }, REFRESH_SURFACE_GAP_MS)
    }

    override fun setMuted(muted: Boolean) {
        player.volume = if (muted) 0f else 1f
    }

    override val hasVideo get() = player.currentTracks.groups.any { it.type == C.TRACK_TYPE_VIDEO && it.length > 0 }

    override fun limitQuality(maxHeight: Int, maxBitrateBps: Int?) {
        if (config.maxQuality) return
        player.trackSelectionParameters = player.trackSelectionParameters.buildUpon()
            .setMaxVideoSize(Int.MAX_VALUE, maxHeight.coerceAtLeast(240))
            .setMaxVideoBitrate(maxBitrateBps ?: Int.MAX_VALUE)
            .build()
    }

    override fun loadProgress(): Long = runCatching { player.bufferedPosition }.getOrDefault(-1L)
    override fun startupProgress(): Long = maxOf(bytesIn.get(), loadProgress().coerceAtLeast(0L))
    override fun bytesReceived(): Long = bytesIn.get()
    override fun timestampJumps(): Long = jumps.get()

    override fun stats(): EngineStats {
        val v = player.videoFormat
        val a = player.audioFormat
        val counters = player.videoDecoderCounters
        val res = v?.takeIf { it.width > 0 && it.height > 0 }?.let { "${it.width}×${it.height}" }
            ?: player.videoSize.takeIf { it.width > 0 && it.height > 0 }?.let { "${it.width}×${it.height}" }
        return EngineStats(
            resolution = res,
            videoCodec = v?.sampleMimeType?.substringAfter('/'),
            frameRate = v?.frameRate?.takeIf { it > 0 },
            videoBitrateKbps = v?.bitrate?.takeIf { it > 0 }?.div(1000),
            audioCodec = TrackChoice.codecLabel(a?.sampleMimeType) ?: a?.sampleMimeType?.substringAfter('/'),
            audioChannels = a?.channelCount?.takeIf { it > 0 },
            bufferedSeconds = ((player.bufferedPosition - player.currentPosition).coerceAtLeast(0) / 1000).toInt(),
            droppedFrames = counters?.droppedBufferCount,
            hardwareDecoding = v?.let { config.decoder != DecoderMode.SOFTWARE },
            hdrKind = v?.let { HdrOutput.contentKind(it.colorInfo?.colorTransfer, it.sampleMimeType) },
            bandwidthKbps = bandwidthMeter?.bitrateEstimate?.takeIf { it > 0 }?.div(1000)?.toInt(),
        )
    }

    private fun detectedFrameRate(): Float? {
        if (!firstFrameRendered) return null
        if (!config.isLive) FrameRatePolicy.snap(fpsEstimator.estimate())?.let { return it }
        return FrameRatePolicy.snap(player.videoFormat?.frameRate?.takeIf { it > 0f })
    }

    private fun applyFrameRate() {
        if (!config.autoFrameRate || released || !DisplayModeGate.fullscreen) return
        val act = (ctx as? Activity) ?: return
        val fps = detectedFrameRate() ?: return
        if (fps == afrFps) return
        afrFps = fps
        @Suppress("DEPRECATION") val display = act.windowManager.defaultDisplay ?: return
        @Suppress("DEPRECATION") val cur = display.mode ?: return
        fun info(m: android.view.Display.Mode) = DisplayModeInfo(m.modeId, m.refreshRate, m.physicalWidth, m.physicalHeight)
        @Suppress("DEPRECATION")
        val id = FrameRatePolicy.chooseMode(fps, info(cur), display.supportedModes.map(::info)) ?: return
        val lp = act.window.attributes
        if (lp.preferredDisplayModeId != id) {
            lp.preferredDisplayModeId = id
            act.window.attributes = lp
            DisplayModeGate.noteSwitch()
        }
    }

    override fun release() {
        if (released) return
        released = true
        DisplayModeGate.removeListener(gateListener)
        mainHandler.removeCallbacksAndMessages(null)
        runCatching { player.removeListener(listener) }
        runCatching { player.release() }
        runCatching { playerView.subtitleView?.removeOnLayoutChangeListener(subLiftOnLayout) }
        runCatching { playerView.player = null }
    }

    private companion object {
        const val TAG = "MirnahExo"
        const val RELEASE_WAIT_MS = 50L
        const val REFRESH_SURFACE_GAP_MS = 150L
    }
}

@UnstableApi
private class AudioOnlyFfmpegRenderersFactory(ctx: Context) : DefaultRenderersFactory(ctx) {
    override fun buildAudioSink(
        context: Context,
        enableFloatOutput: Boolean,
        enableAudioOutputPlaybackParams: Boolean,
    ): AudioSink? = super.buildAudioSink(context, enableFloatOutput, enableAudioOutputPlaybackParams)
        ?.let { JumpTolerantAudioSink(it) }

    override fun buildVideoRenderers(
        context: Context,
        extensionRendererMode: Int,
        mediaCodecSelector: MediaCodecSelector,
        enableDecoderFallback: Boolean,
        eventHandler: Handler,
        eventListener: VideoRendererEventListener,
        allowedVideoJoiningTimeMs: Long,
        out: ArrayList<Renderer>,
    ) {
        super.buildVideoRenderers(
            context, extensionRendererMode, mediaCodecSelector, enableDecoderFallback,
            eventHandler, eventListener, allowedVideoJoiningTimeMs, out,
        )
        out.removeAll { it.javaClass.name.contains("FfmpegVideoRenderer") }
        val i = out.indexOfFirst { it.javaClass == MediaCodecVideoRenderer::class.java }
        if (i >= 0) {
            out[i] = HostSurfaceVideoRenderer(
                MediaCodecVideoRenderer.Builder(context)
                    .setCodecAdapterFactory(codecAdapterFactory)
                    .setMediaCodecSelector(mediaCodecSelector)
                    .setAllowedJoiningTimeMs(allowedVideoJoiningTimeMs)
                    .setEnableDecoderFallback(enableDecoderFallback)
                    .setEventHandler(eventHandler)
                    .setEventListener(eventListener)
                    .setMaxDroppedFramesToNotify(MAX_DROPPED_FRAMES_TO_NOTIFY),
            )
        }
    }

    private companion object {
        const val MAX_DROPPED_FRAMES_TO_NOTIFY = 50
    }
}
