package com.tensei.ytxtube.mirnahplayer

import android.content.Context
import android.os.Build
import android.util.Log
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import com.tensei.ytxtube.LanguageSettings
import com.tensei.ytxtube.Net
import com.tensei.ytxtube.TvMode
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

enum class Phase { LOADING, PLAYING, ENDED, ERROR }

enum class Notice { USING_EXO, USING_VLC, USING_SOFTWARE, USING_HLS, USING_TS, RETRYING }

data class SessionState(
    val phase: Phase = Phase.LOADING,
    val error: PlayErrorKind? = null,
    val errorHttp: Int? = null,
    val combo: Combo = Combo(EngineKind.EXO, DecoderMode.AUTO),
    val bufferPreset: BufferPreset = BufferPreset.AUTO,
    val liveFormat: LiveFormatKind = LiveFormatKind.TS,
    val hasPicture: Boolean = false,
    val hdr: String? = null,
    val buffering: Boolean = false,
    val audioOnly: Boolean = false,
    val videoAspect: Float = 16f / 9f,
    val videoWidth: Int = 0,
    val videoHeight: Int = 0,
)

object MirnahErrorText {
    fun message(kind: PlayErrorKind, http: Int?, isLive: Boolean): String = when (kind) {
        PlayErrorKind.NETWORK -> when {
            http == 429 -> "السيرفر مزدحم أو تم تجاوز حد الاتصالات المسموح (HTTP 429)."
            http != null && http in 500..599 -> "عطل مؤقت في سيرفر البث (HTTP $http)، جرّب مجدداً بعد قليل."
            http != null && http in 400..499 -> "رفض السيرفر طلب التشغيل (HTTP $http)."
            isLive -> "انقطع البث المباشر أو تعذّر الوصول للسيرفر. تحقق من الإنترنت وجرّب مجدداً."
            else -> "تعذّر تحميل الفيديو من السيرفر. تحقق من اتصالك بالإنترنت."
        }
        PlayErrorKind.REFUSED -> if (isLive) {
            "السيرفر رفض تشغيل القناة (HTTP ${http ?: 403}) — قد يكون الاشتراك مستخدماً على جهاز آخر."
        } else {
            "السيرفر رفض الوصول إلى الملف (HTTP ${http ?: 403})."
        }
        PlayErrorKind.NOT_FOUND -> if (isLive) {
            "القناة غير متوفرة حالياً على السيرفر (HTTP ${http ?: 404})."
        } else {
            "الملف غير موجود على السيرفر (HTTP ${http ?: 404})."
        }
        PlayErrorKind.FORMAT -> "صيغة البث غير مدعومة أو تالفة حتى بعد التبديل بين المحركات."
        PlayErrorKind.DECODER -> "تعذّر فك تشفير الفيديو على هذا الجهاز."
        PlayErrorKind.NO_PICTURE -> "الصوت يعمل لكن تعذّر عرض الصورة على هذا الجهاز."
        PlayErrorKind.START_TIMEOUT -> "انتهت مهلة بدء التشغيل — السيرفر بطيء جداً أو القناة متوقفة."
        PlayErrorKind.BEHIND_LIVE, PlayErrorKind.UNKNOWN ->
            if (isLive) "تعذّر تشغيل البث المباشر حالياً." else "تعذّر تشغيل الفيديو حالياً."
    }

    fun noticeText(notice: Notice): String = when (notice) {
        Notice.USING_EXO -> "تم التبديل إلى محرك ExoPlayer"
        Notice.USING_VLC -> "تم التبديل إلى محرك LibVLC للتوافق"
        Notice.USING_SOFTWARE -> "تم التبديل إلى فك التشفير البرمجي (FFmpeg)"
        Notice.USING_HLS -> "تم التبديل تلقائياً إلى بث M3U8 (HLS) لتقليل التقطيع"
        Notice.USING_TS -> "تم التبديل تلقائياً إلى بث MPEG-TS لتقليل التقطيع"
        Notice.RETRYING -> "جاري إعادة الاتصال بالبث…"
    }
}

@OptIn(UnstableApi::class)
class MirnahPlaybackSession(
    private val ctx: Context,
    private val scope: CoroutineScope,
    private val deviceProfile: MirnahDeviceProfile,
    private val memory: ChannelPlaybackMemory,
) {
    val container = FrameLayout(ctx)

    private val _state = MutableStateFlow(SessionState())
    val state: StateFlow<SessionState> = _state.asStateFlow()

    private val _notices = MutableSharedFlow<Notice>(extraBufferCapacity = 8)
    val notices: SharedFlow<Notice> = _notices.asSharedFlow()

    @Volatile var appForeground: Boolean = true
    var engine: PlayerEngine? = null
        private set

    private var url = ""
    private var channelKey: String? = null
    private var isLive = false
    private var resumeMs = 0L
    private var speed = 1f
    private var loopEnabled = false
    private var muted = false

    private var tried = mutableSetOf<Combo>()
    private var sameRetries = 0
    private var combo = Combo(EngineKind.EXO, DecoderMode.AUTO)
    private var presetOverride: BufferPreset? = null
    private var liveKind = LiveFormatKind.TS
    private var triedLiveKinds = mutableSetOf<LiveFormatKind>()
    private val liveStutter = LiveStutterDetector()

    private var eventsJob: Job? = null
    private var watchdog: Job? = null
    private var blackJob: Job? = null
    private var rememberJob: Job? = null
    private var openJob: Job? = null
    private var adaptJob: Job? = null
    private var audioOnlyJob: Job? = null
    private var reconnectJob: Job? = null
    private var stallJob: Job? = null
    private var bufferingWatchJob: Job? = null
    private var frozenJob: Job? = null
    private var startupJob: Job? = null
    private var errorJob: Job? = null
    private var surfaceWatchJob: Job? = null

    private val adapter = PlaybackAdapter()
    private val recovery = LiveRecoveryPolicy()
    private val liveEngineMemo = LiveEngineMemo.session

    private var firstFrame = false
    private var manualSwitch = false
    private var vlcBySession = false
    private var everPlayed = false
    private var playedSinceMs = 0L
    private var lastHttp: Int? = null
    private var launchedAtNs = 0L
    private var launchedBuffer: BufferParams? = null
    private var launchedSpeed = 1f
    private var uaAttempt = 0
    private var launchedUaAttempt = 0

    private fun streamUserAgent(engineKind: EngineKind): String = when (uaAttempt) {
        0 -> if (engineKind == EngineKind.VLC) {
            "VLC/3.0.18 LibVLC/3.0.18"
        } else {
            "ExoPlayerLib/2.18.6 (Linux;Android ${Build.VERSION.SDK_INT})"
        }
        1 -> "IPTVSmartersPro"
        2 -> "Lavf/60.16.100"
        else -> Net.USER_AGENT
    }

    // Use TextureView on phones/tablets & NVIDIA so Compose transforms, rounded corners,
    // pinch-to-zoom, and miniplayer morphing work without SurfaceView hole artifacts.
    private val baseTextureView = useTextureView(
        pref = "auto",
        touch = !TvMode.isTv,
        manufacturer = Build.MANUFACTURER ?: "",
    )
    private var textureNow = baseTextureView
    private var hdrKind: String? = null
    private var hdrSwitched = false
    private var hdrSurfaceTrial = false

    private var hostGeneration = 0
    private var surfaceReattaches = 0

    private fun currentSettings(): ResolvedPlayback =
        PlaybackResolver.resolve(deviceProfile.auto.value, deviceProfile.heapClassMb, adapter.level)

    private fun bufferFor(s: ResolvedPlayback): BufferParams {
        val preset = presetOverride ?: s.bufferPreset
        return BufferPlanner.resolve(preset, CustomBuffer(), s.heapClassMb, s.lowRam, isLive = isLive)
    }

    private fun effectiveUrl(): String =
        if (isLive) LiveUrlPolicy.rewriteLiveUrl(url, liveKind) else url

    private fun initialLiveKind(rawUrl: String): LiveFormatKind {
        if (!isLive) return LiveFormatKind.TS
        return when (MirnahPlayerPrefs.liveStreamFormat) {
            LiveStreamFormat.TS -> LiveFormatKind.TS
            LiveStreamFormat.HLS -> LiveFormatKind.HLS
            LiveStreamFormat.AUTO -> channelKey?.let { memory.liveFormat(it) } ?: LiveUrlPolicy.formatOf(rawUrl)
        }
    }

    private fun alternateLiveKind(): LiveFormatKind =
        if (liveKind == LiveFormatKind.TS) LiveFormatKind.HLS else LiveFormatKind.TS

    private fun canAutoSwitchLiveFormat(): Boolean {
        val alt = alternateLiveKind()
        return isLive &&
            MirnahPlayerPrefs.liveStreamFormat == LiveStreamFormat.AUTO &&
            alt !in triedLiveKinds &&
            LiveUrlPolicy.rewriteLiveUrl(url, alt) != effectiveUrl()
    }

    private fun switchLiveFormat(target: LiveFormatKind, automatic: Boolean, forceRelaunch: Boolean = false) {
        if (!isLive) return
        liveKind = target
        triedLiveKinds += target
        liveStutter.noteSwitched()
        sameRetries = 0
        recovery.reset()
        if (automatic) {
            _notices.tryEmit(if (target == LiveFormatKind.HLS) Notice.USING_HLS else Notice.USING_TS)
        }
        val e = engine
        val curUrl = effectiveUrl()
        if (!forceRelaunch && e != null && e.reusable && _state.value.phase != Phase.ERROR) {
            watchdog?.cancel()
            blackJob?.cancel()
            rememberJob?.cancel()
            stallJob?.cancel()
            bufferingWatchJob?.cancel()
            frozenJob?.cancel()
            startupJob?.cancel()
            reconnectJob?.cancel()
            errorJob?.cancel()
            firstFrame = false
            launchedAtNs = System.nanoTime()
            _state.value = _state.value.copy(
                phase = Phase.LOADING,
                error = null,
                errorHttp = null,
                buffering = false,
                liveFormat = liveKind,
            )
            armSurfaceWatch(e)
            e.load(curUrl, 0L)
            armStartup(e)
        } else {
            launch(combo)
        }
    }

    private fun tryAutoSwitchLiveFormat(reason: String, forceRelaunch: Boolean = false): Boolean {
        if (!canAutoSwitchLiveFormat()) return false
        val alt = alternateLiveKind()
        Log.i(TAG, "$reason on $liveKind -> auto-switching to $alt")
        switchLiveFormat(alt, automatic = true, forceRelaunch = forceRelaunch)
        return true
    }

    private fun maybeAutoSwitchOnStutter(): Boolean {
        if (!canAutoSwitchLiveFormat()) return false
        if (!liveStutter.recordStutter()) return false
        return tryAutoSwitchLiveFormat("live stutter threshold reached")
    }

    fun attachToHost(host: FrameLayout) {
        if (container.parent === host) return
        val old = container.parent as? ViewGroup
        if (old != null) {
            engine?.onVideoDetaching()
            old.removeView(container)
        }
        hostGeneration++
        host.addView(container, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        container.visibility = View.VISIBLE
        host.post {
            if (container.parent === host) {
                engine?.onVideoReattached()
                engine?.let { if (!firstFrame) armSurfaceWatch(it) }
            }
        }
    }

    fun prepareDetach() {
        engine?.onVideoDetaching()
    }

    fun start(
        url: String,
        channelKey: String?,
        isLive: Boolean,
        resumeMs: Long = 0L,
        speed: Float = 1f,
        loop: Boolean = false,
    ) {
        this.url = url
        this.channelKey = channelKey
        this.isLive = isLive
        this.resumeMs = if (isLive) 0L else resumeMs
        this.speed = speed
        this.loopEnabled = loop && !isLive

        tried = mutableSetOf()
        sameRetries = 0
        manualSwitch = false
        vlcBySession = false
        hdrKind = null
        hdrSwitched = false
        hdrSurfaceTrial = false
        lastHttp = null
        playedSinceMs = 0L
        uaAttempt = 0
        liveKind = initialLiveKind(url)
        triedLiveKinds = mutableSetOf(liveKind)
        liveStutter.resetAll()
        recovery.reset()
        everPlayed = false
        cancelWatchers()

        val s = currentSettings()
        presetOverride = channelKey?.let { memory.bufferPreset(it) }
        val next0 = PlaybackPlanner.initial(s.engine, s.decoder, channelKey?.let { memory.combo(it) })
        val next = if (isLive && next0.engine == EngineKind.EXO && channelKey != null &&
            liveEngineMemo.prefersVlc(channelKey) && s.engine != EngineChoice.EXO
        ) {
            vlcBySession = true
            Combo(EngineKind.VLC, next0.decoder)
        } else {
            next0
        }

        val e = engine
        val buf = bufferFor(s)
        // Fast live zapping: reuse the active engine in-place when settings match.
        if (isLive && e != null && e.reusable && next == combo && uaAttempt == launchedUaAttempt &&
            buf == launchedBuffer && textureNow == baseTextureView && _state.value.phase != Phase.ERROR
        ) {
            watchdog?.cancel()
            blackJob?.cancel()
            rememberJob?.cancel()
            tried = mutableSetOf(combo)
            firstFrame = false
            launchedAtNs = System.nanoTime()
            _state.value = SessionState(
                phase = Phase.LOADING,
                combo = combo,
                bufferPreset = presetOverride ?: s.bufferPreset,
                liveFormat = liveKind,
                videoAspect = _state.value.videoAspect,
            )
            armSurfaceWatch(e)
            e.load(effectiveUrl(), 0L)
            armStartup(e)
        } else {
            combo = next
            textureNow = baseTextureView
            launch(combo)
        }

        adaptJob?.cancel()
        adaptJob = scope.launch {
            while (true) {
                delay(5_000)
                applyQualityLimit(adapter.tick(System.currentTimeMillis()))
            }
        }
    }

    fun retry() {
        tried = mutableSetOf()
        sameRetries = 0
        uaAttempt = 0
        liveKind = initialLiveKind(url)
        triedLiveKinds = mutableSetOf(liveKind)
        liveStutter.resetAll()
        recovery.reset()
        everPlayed = false
        launch(combo)
    }

    fun reload() {
        engine?.let { if (!isLive && it.positionMs > 0) resumeMs = it.positionMs }
        _state.value = _state.value.copy(buffering = false)
        retry()
    }

    fun onNetworkBack() {
        if (url.isBlank()) return
        val st = _state.value
        if (st.phase == Phase.ERROR || (isLive && st.buffering)) {
            Log.i(TAG, "network back: resetting recovery and retrying")
            retry()
        }
    }

    fun switchTo(target: Combo, persistForChannel: Boolean = true) {
        manualSwitch = true
        vlcBySession = false
        tried = mutableSetOf()
        combo = target
        if (!isLive) {
            engine?.let { if (it.positionMs > 0) resumeMs = it.positionMs }
        }
        if (persistForChannel) channelKey?.let { memory.remember(it, target, null) }
        launch(target)
    }

    fun setBufferPreset(preset: BufferPreset) {
        presetOverride = preset
        channelKey?.let { memory.remember(it, null, preset) }
        if (!isLive) {
            engine?.let { if (it.positionMs > 0) resumeMs = it.positionMs }
        }
        launch(combo)
    }

    fun setLiveFormat(format: LiveStreamFormat) {
        val target = when (format) {
            LiveStreamFormat.TS -> LiveFormatKind.TS
            LiveStreamFormat.HLS -> LiveFormatKind.HLS
            LiveStreamFormat.AUTO -> channelKey?.let { memory.liveFormat(it) } ?: LiveUrlPolicy.formatOf(url)
        }
        if (format != LiveStreamFormat.AUTO) {
            channelKey?.let { memory.rememberLiveFormat(it, target) }
        }
        if (!isLive) {
            _state.value = _state.value.copy(liveFormat = target)
            return
        }
        triedLiveKinds = mutableSetOf(target)
        liveStutter.resetAll()
        if (target != liveKind) {
            switchLiveFormat(target, automatic = false)
        } else {
            _state.value = _state.value.copy(liveFormat = target)
            if (_state.value.phase == Phase.ERROR) retry()
        }
    }

    fun play() {
        val st = _state.value
        if (st.phase == Phase.ENDED && !isLive && url.isNotBlank()) {
            engine?.load(effectiveUrl(), 0L)
            return
        }
        engine?.play()
    }

    fun pause() {
        engine?.pause()
    }

    fun togglePlay() {
        val e = engine ?: return
        if (e.isPlaying) pause() else play()
    }

    fun seekTo(ms: Long) {
        if (isLive) return
        engine?.seekTo(ms.coerceAtLeast(0L))
    }

    fun setSpeed(value: Float) {
        speed = value
        launchedSpeed = value
        engine?.setSpeed(value)
    }

    fun setLoop(enabled: Boolean) {
        loopEnabled = enabled && !isLive
        engine?.setLoop(loopEnabled)
    }

    fun setMuted(muted: Boolean) {
        this.muted = muted
        engine?.setMuted(muted)
    }

    fun selectAudio(id: String) {
        val e = engine ?: return
        val lang = e.audioTracks().firstOrNull { it.id == id }?.language
        e.selectAudio(id)
        if (lang != null) channelKey?.let { memory.rememberAudioLang(it, lang) }
    }

    fun selectSubtitle(id: String?) {
        engine?.selectSubtitle(id)
    }

    fun audioTracks(): List<TrackInfo> = engine?.audioTracks().orEmpty()
    fun subtitleTracks(): List<TrackInfo> = engine?.subtitleTracks().orEmpty()
    fun stats(): EngineStats? = engine?.stats()

    val isPlaying: Boolean get() = engine?.isPlaying == true
    val positionMs: Long get() = engine?.positionMs ?: 0L
    val durationMs: Long get() = engine?.durationMs ?: -1L
    val bufferedMs: Long get() = engine?.loadProgress()?.coerceAtLeast(0L) ?: 0L

    private fun launch(c: Combo) {
        eventsJob?.cancel()
        watchdog?.cancel()
        blackJob?.cancel()
        rememberJob?.cancel()
        cancelWatchers()
        releaseEngine()

        combo = c
        tried += c
        firstFrame = false
        launchedAtNs = System.nanoTime()

        val s = currentSettings()
        val buffer = bufferFor(s)
        launchedBuffer = buffer
        _state.value = SessionState(
            phase = Phase.LOADING,
            combo = c,
            bufferPreset = presetOverride ?: s.bufferPreset,
            liveFormat = liveKind,
            videoAspect = _state.value.videoAspect,
        )

        val needNatives = c.engine == EngineKind.VLC && !VlcNatives.ready
        if (needNatives) {
            openJob = scope.launch {
                VlcNatives.await()
                launchEngine(c, s, buffer)
            }
        } else {
            launchEngine(c, s, buffer)
        }
    }

    private fun launchEngine(c: Combo, s: ResolvedPlayback, buffer: BufferParams) {
        if (url.isBlank()) return
        launchedUaAttempt = uaAttempt
        val uiLang = runCatching { LanguageSettings.effectiveLanguageCode() }.getOrElse { "ar" }
        val audioPref = TrackChoice.effectivePreferred(emptyList(), channelKey?.let { memory.audioLang(it) }, uiLang)
        val cfg = EngineConfig(
            decoder = c.decoder,
            buffer = buffer,
            isLive = isLive,
            autoFrameRate = s.autoFrameRate,
            userAgent = streamUserAgent(c.engine),
            subtitleStyle = SubtitleStyle.DEFAULT,
            preferredAudio = audioPref,
            preferredText = emptyList(),
            textOff = true,
            uiLanguage = uiLang,
            textureView = textureNow,
            headers = emptyMap(),
            maxQuality = s.maxQuality,
            maxVideoBitrateBps = PlaybackAdapter.scaleBitrate(s.maxVideoBitrateBps, adapter.level),
            tunneling = s.tunneling,
        )

        val e = runCatching {
            if (c.engine == EngineKind.EXO) MirnahExoEngine(ctx, cfg) else MirnahVlcEngine(ctx, cfg)
        }.getOrElse {
            Log.e(TAG, "failed creating engine ${c.engine}", it)
            onError(PlayErrorKind.UNKNOWN)
            return
        }

        engine = e
        container.removeAllViews()
        container.addView(e.view, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        container.visibility = View.VISIBLE
        armSurfaceWatch(e)
        if (muted) e.setMuted(true)
        if (speed != 1f) e.setSpeed(speed)
        if (loopEnabled) e.setLoop(true)
        e.limitQuality(s.maxVideoHeight, if (s.maxQuality) null else PlaybackAdapter.scaleBitrate(s.maxVideoBitrateBps, adapter.level))

        eventsJob = scope.launch { e.events.collect { onEvent(it, e) } }
        e.load(effectiveUrl(), resumeMs)
        armStartup(e)
    }

    private fun applyQualityLimit(level: Int) {
        val s = currentSettings()
        engine?.limitQuality(s.maxVideoHeight, if (s.maxQuality) null else PlaybackAdapter.scaleBitrate(s.maxVideoBitrateBps, level))
    }

    private fun armSurfaceWatch(e: PlayerEngine) {
        surfaceWatchJob?.cancel()
        surfaceWatchJob = scope.launch {
            var reattachedGen = -1
            var elapsed = 0L
            while (elapsed < SURFACE_WATCH_MAX_MS) {
                if (engine !== e || firstFrame || _state.value.audioOnly) return@launch
                if (!e.surfaceReady || reattachedGen == hostGeneration) {
                    delay(SURFACE_POLL_MS)
                    elapsed += SURFACE_POLL_MS
                    continue
                }
                val gen = hostGeneration
                delay(SURFACE_REATTACH_MS)
                elapsed += SURFACE_REATTACH_MS
                if (engine !== e || firstFrame) return@launch
                if (SurfaceWatch.shouldReattach(gen == hostGeneration, e.surfaceReady, e.hasVideo, e.isPlaying, firstFrame)) {
                    Log.i(TAG, "surface reattach engine=${combo.engine}")
                    surfaceReattaches++
                    e.refreshVideoSurface()
                    reattachedGen = gen
                }
            }
        }
    }

    private fun confirmAudioOnly(e: PlayerEngine) {
        if (e.hasVideo || firstFrame) {
            audioOnlyJob?.cancel()
            if (_state.value.audioOnly) _state.value = _state.value.copy(audioOnly = false)
            return
        }
        if (_state.value.audioOnly || audioOnlyJob?.isActive == true) return
        audioOnlyJob = scope.launch {
            delay(AUDIO_ONLY_CONFIRM_MS)
            if (engine === e && !firstFrame && !e.hasVideo && _state.value.phase != Phase.ERROR) {
                _state.value = _state.value.copy(audioOnly = true)
            }
        }
    }

    private fun onEvent(ev: EngineEvent, e: PlayerEngine) {
        when (ev) {
            EngineEvent.Buffering -> if (firstFrame) {
                if (isLive && maybeAutoSwitchOnStutter()) return
                if (!_state.value.buffering) {
                    _state.value = _state.value.copy(buffering = true)
                }
                deviceProfile.network.onRebuffer()
                applyQualityLimit(adapter.onRebuffer(System.currentTimeMillis()))
                armStall()
                if (bufferingWatchJob?.isActive != true) armBufferingWatch(e)
            } else if (e.hasVideo && startupJob?.isActive != true) {
                armStartup(e)
            }

            EngineEvent.Ready -> {
                bufferingWatchJob?.cancel()
                if (_state.value.buffering) _state.value = _state.value.copy(buffering = false)
                confirmAudioOnly(e)
                stallJob?.cancel()
                startupJob?.cancel()
                if (!firstFrame && watchdog?.isActive != true) armPictureWatchdog(e)
            }

            EngineEvent.FirstFrame -> {
                firstFrame = true
                audioOnlyJob?.cancel()
                watchdog?.cancel()
                blackJob?.cancel()
                stallJob?.cancel()
                bufferingWatchJob?.cancel()
                startupJob?.cancel()
                everPlayed = true
                if (playedSinceMs == 0L) playedSinceMs = System.currentTimeMillis()
                if (isLive && frozenJob?.isActive != true) armFrozenWatch(e)
                lastHttp = null
                e.stats().bandwidthKbps?.let { if (it > 0) deviceProfile.network.recordPlayerBitrate(it * 1000L) }
                _state.value = _state.value.copy(
                    phase = Phase.PLAYING,
                    error = null,
                    errorHttp = null,
                    liveFormat = liveKind,
                    hasPicture = true,
                    buffering = false,
                )
                armBlackPictureCheck(e)
                rememberJob?.cancel()
                val settledCombo = combo
                val settledKind = liveKind
                rememberJob = scope.launch {
                    delay(5_000)
                    if ((tried.size > 1 || manualSwitch) && !vlcBySession) {
                        channelKey?.let { memory.remember(it, settledCombo, null) }
                    }
                    if (isLive && triedLiveKinds.size > 1) {
                        delay(5_000)
                        if (engine === e && firstFrame && !_state.value.buffering && liveKind == settledKind) {
                            channelKey?.let { memory.rememberLiveFormat(it, settledKind) }
                        }
                    }
                }
                sameRetries = 0
            }

            is EngineEvent.VideoSizeChanged -> {
                if (ev.aspect > 0f) {
                    _state.value = _state.value.copy(
                        videoAspect = ev.aspect,
                        videoWidth = ev.width,
                        videoHeight = ev.height,
                    )
                }
            }

            is EngineEvent.HdrDetected -> onHdr(ev.kind, e)

            EngineEvent.Ended -> {
                if (isLive) {
                    reconnectLive(LiveRecoveryPolicy.Cause.ENDED)
                } else {
                    _state.value = _state.value.copy(phase = Phase.ENDED, buffering = false)
                }
            }

            is EngineEvent.Error -> onError(ev.kind, ev.httpStatus)
        }
    }

    private fun onHdr(kind: String, e: PlayerEngine) {
        if (engine !== e) return
        hdrKind = kind
        _state.value = _state.value.copy(hdr = kind)
        val displayHdr = HdrOutput.displayHdrCapable(ctx)
        val pref = if (TvMode.isTv && !Build.MANUFACTURER.equals("NVIDIA", ignoreCase = true)) "auto" else "texture"
        val switch = HdrOutput.shouldSwitchToSurface(
            contentHdr = true,
            displayHdr = displayHdr,
            currentlyTexture = e.config.textureView,
            userPref = pref,
            alreadySwitched = hdrSwitched,
            surfaceKnownBad = HdrOutput.surfaceKnownBad(ctx),
        )
        if (!switch) return
        hdrSwitched = true
        hdrSurfaceTrial = true
        textureNow = false
        if (!isLive && e.positionMs > 0) resumeMs = e.positionMs
        launch(combo)
    }

    private fun armFrozenWatch(e: PlayerEngine) {
        frozenJob?.cancel()
        val detector = FrozenLiveDetector()
        frozenJob = scope.launch {
            while (true) {
                delay(2_000)
                if (engine !== e || !isLive) return@launch
                val now = System.currentTimeMillis()
                val checkFrames = e.hasVideo && e.view.isShown
                if (detector.feed(now, firstFrame && e.isPlaying, e.positionMs, e.renderedFrames(), checkFrames, e.bytesReceived(), e.timestampJumps())) {
                    val played = if (playedSinceMs == 0L) 0L else now - playedSinceMs
                    val afterSwitch = DisplayModeGate.lastSwitchMs > 0 && now - DisplayModeGate.lastSwitchMs < PlaybackPlanner.EARLY_FREEZE_MS
                    if (!afterSwitch && PlaybackPlanner.frozenMeansDecoder(played, combo.decoder) && fallbackAfter(PlayErrorKind.DECODER) != null) {
                        onError(PlayErrorKind.DECODER)
                        return@launch
                    }
                    reconnectLive(LiveRecoveryPolicy.Cause.FROZEN)
                    return@launch
                }
            }
        }
    }

    private fun armStall() {
        if (isLive && stallJob?.isActive != true) {
            stallJob = scope.launch {
                delay(STALL_MS)
                reconnectLive(LiveRecoveryPolicy.Cause.STALL)
            }
        }
    }

    private fun armBufferingWatch(e: PlayerEngine) {
        bufferingWatchJob?.cancel()
        bufferingWatchJob = scope.launch {
            var prev = ProgressMark(e.renderedFrames(), e.positionMs)
            while (true) {
                delay(BUFFERING_PROBE_MS)
                if (engine !== e || !firstFrame) return@launch
                val now = ProgressMark(e.renderedFrames(), e.positionMs)
                val moving = BufferingProgress.moved(prev, now)
                prev = now
                val st = _state.value
                if (moving) {
                    stallJob?.cancel()
                    if (st.buffering) _state.value = st.copy(buffering = false)
                } else if (!st.buffering && st.phase == Phase.PLAYING) {
                    if (isLive && maybeAutoSwitchOnStutter()) return@launch
                    _state.value = st.copy(buffering = true)
                    armStall()
                }
            }
        }
    }

    private fun armPictureWatchdog(e: PlayerEngine) {
        watchdog = scope.launch {
            delay(8_000)
            if (engine === e && !firstFrame && e.hasVideo) onError(PlayErrorKind.NO_PICTURE)
        }
    }

    private fun armStartup(e: PlayerEngine) {
        startupJob?.cancel()
        val preset = presetOverride ?: currentSettings().bufferPreset
        val step = when {
            !isLive -> STARTUP_VOD_MS
            preset == BufferPreset.STABLE -> STARTUP_SLOW_MS
            else -> STARTUP_MS
        }
        val maxWait = if (isLive) STARTUP_MAX_MS else STARTUP_VOD_MAX_MS
        startupJob = scope.launch {
            var last = e.startupProgress()
            var waited = 0L
            while (true) {
                delay(step)
                waited += step
                if (firstFrame || engine !== e) return@launch
                val p = e.startupProgress()
                if (p > last && waited < maxWait) {
                    last = p
                    continue
                }
                break
            }
            if (isLive && everPlayed) {
                reconnectLive(LiveRecoveryPolicy.Cause.STALL)
                return@launch
            }
            onError(PlayErrorKind.START_TIMEOUT)
        }
    }

    private fun fallbackAfter(kind: PlayErrorKind): Combo? {
        if (!PlaybackPlanner.shouldFallBack(kind, isLive = isLive)) return null
        val choice = currentSettings().engine
        val skipSame = if (kind == PlayErrorKind.START_TIMEOUT) {
            setOf(Combo(EngineKind.EXO, DecoderMode.SOFTWARE), Combo(EngineKind.VLC, DecoderMode.SOFTWARE))
        } else {
            emptySet()
        }
        return PlaybackPlanner.next(choice, tried + skipSame, hdr = hdrKind != null)
    }

    private fun armBlackPictureCheck(e: PlayerEngine) {
        blackJob = scope.launch {
            delay(3_000)
            var waits = 0
            while (DisplayModeGate.settling() && waits++ < 3) delay(DisplayModeGate.SETTLE_MS / 2)
            repeat(3) { i ->
                val px = FrameProbe.sample(e.view) ?: return@launch
                if (!FrameProbe.isBlack(px)) return@launch
                if (DisplayModeGate.settling()) return@launch
                if (i < 2) delay(1_500)
            }
            if (engine === e && e.hasVideo) onError(PlayErrorKind.NO_PICTURE)
        }
    }

    private fun onError(kind: PlayErrorKind, http: Int? = null) {
        if (hdrSurfaceTrial && kind == PlayErrorKind.NO_PICTURE) {
            hdrSurfaceTrial = false
            textureNow = true
            HdrOutput.rememberSurfaceBad(ctx)
            startupJob?.cancel()
            errorJob?.cancel()
            errorJob = scope.launch { launch(combo) }
            return
        }
        if (http != null) lastHttp = http
        val k = if (everPlayed && kind == PlayErrorKind.FORMAT && combo.engine == EngineKind.VLC) PlayErrorKind.NETWORK else kind
        if (isLive && everPlayed && PlaybackPlanner.shouldReconnectLive(k)) {
            reconnectLive(LiveRecoveryPolicy.Cause.ERROR)
            return
        }
        deviceProfile.network.onError()
        startupJob?.cancel()
        errorJob?.cancel()
        errorJob = scope.launch {
            if (k == PlayErrorKind.REFUSED && uaAttempt < 3) {
                uaAttempt++
                _notices.tryEmit(Notice.RETRYING)
                releaseEngine()
                delay(400)
                launch(combo)
                return@launch
            }
            val skipRetryForFormatSwitch = k == PlayErrorKind.BEHIND_LIVE && canAutoSwitchLiveFormat()
            val maxRetries = if (isLive) 1 else 2
            if (!skipRetryForFormatSwitch && PlaybackPlanner.shouldRetrySame(k) && sameRetries < maxRetries) {
                sameRetries++
                _notices.tryEmit(Notice.RETRYING)
                releaseEngine()
                delay(1_500)
                launch(combo)
                return@launch
            }
            if (tryAutoSwitchLiveFormat("live error ($k)", forceRelaunch = true)) return@launch
            val next = fallbackAfter(k)
            if (next != null) {
                _notices.tryEmit(
                    when {
                        next.engine == EngineKind.VLC -> Notice.USING_VLC
                        next.decoder == DecoderMode.SOFTWARE -> Notice.USING_SOFTWARE
                        else -> Notice.USING_EXO
                    },
                )
                launch(next)
                return@launch
            }
            releaseEngine()
            _state.value = _state.value.copy(phase = Phase.ERROR, error = k, errorHttp = lastHttp, buffering = false)
        }
    }

    private fun reconnectLive(cause: LiveRecoveryPolicy.Cause) {
        stallJob?.cancel()
        bufferingWatchJob?.cancel()
        frozenJob?.cancel()
        startupJob?.cancel()
        if (reconnectJob?.isActive == true) return
        if (!appForeground) return
        val now = System.currentTimeMillis()
        val vlcAllowed = currentSettings().engine != EngineChoice.EXO
        val wait = when (val d = recovery.onFailure(now, combo.engine, cause, vlcAllowed)) {
            LiveRecoveryPolicy.Decision.GiveUp -> {
                if (tryAutoSwitchLiveFormat("live recovery exhausted")) return
                releaseEngine()
                _state.value = _state.value.copy(phase = Phase.ERROR, error = PlayErrorKind.NETWORK, errorHttp = lastHttp, buffering = false)
                return
            }
            LiveRecoveryPolicy.Decision.SwitchToVlc -> {
                if (tryAutoSwitchLiveFormat("live recovery before VLC")) return
                channelKey?.let { liveEngineMemo.preferVlc(it) }
                _notices.tryEmit(Notice.USING_VLC)
                vlcBySession = true
                val target = Combo(EngineKind.VLC, combo.decoder)
                reconnectJob = scope.launch {
                    delay(500)
                    launch(target)
                }
                return
            }
            is LiveRecoveryPolicy.Decision.Reconnect -> d
        }
        _notices.tryEmit(Notice.RETRYING)
        reconnectJob = scope.launch {
            delay(wait.delayMs)
            firstFrame = false
            launchedAtNs = System.nanoTime()
            watchdog?.cancel()
            blackJob?.cancel()
            val e = engine
            if (e != null && e.reusable) {
                e.load(effectiveUrl(), 0L)
                armStartup(e)
            } else {
                launch(combo)
            }
        }
    }

    private fun cancelWatchers() {
        reconnectJob?.cancel()
        stallJob?.cancel()
        bufferingWatchJob?.cancel()
        frozenJob?.cancel()
        startupJob?.cancel()
        errorJob?.cancel()
        openJob?.cancel()
        audioOnlyJob?.cancel()
    }

    private fun releaseEngine() {
        audioOnlyJob?.cancel()
        surfaceWatchJob?.cancel()
        engine?.let { runCatching { it.release() } }
        engine = null
        launchedBuffer = null
        container.removeAllViews()
    }

    fun release() {
        eventsJob?.cancel()
        watchdog?.cancel()
        blackJob?.cancel()
        rememberJob?.cancel()
        adaptJob?.cancel()
        cancelWatchers()
        releaseEngine()
    }

    private companion object {
        const val TAG = "MirnahSession"
        const val AUDIO_ONLY_CONFIRM_MS = 1_500L
        const val STALL_MS = 12_000L
        const val BUFFERING_PROBE_MS = 1_000L
        const val SURFACE_REATTACH_MS = 2_000L
        const val SURFACE_POLL_MS = 250L
        const val SURFACE_WATCH_MAX_MS = 30_000L
        const val STARTUP_MS = 15_000L
        const val STARTUP_SLOW_MS = 25_000L
        const val STARTUP_MAX_MS = 90_000L
        const val STARTUP_VOD_MS = 25_000L
        const val STARTUP_VOD_MAX_MS = 120_000L
    }
}
