package com.tensei.ytxtube.mirnahplayer

import android.content.Context
import android.net.Uri
import android.view.Surface
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.UnstableApi
import androidx.media3.database.StandaloneDatabaseProvider
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.HttpDataSource
import androidx.media3.datasource.cache.CacheDataSink
import androidx.media3.datasource.cache.CacheDataSource
import androidx.media3.datasource.cache.LeastRecentlyUsedCacheEvictor
import androidx.media3.datasource.cache.SimpleCache
import androidx.media3.exoplayer.Renderer
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.ForwardingAudioSink
import androidx.media3.exoplayer.upstream.DefaultLoadErrorHandlingPolicy
import androidx.media3.exoplayer.upstream.LoadErrorHandlingPolicy
import androidx.media3.exoplayer.video.MediaCodecVideoRenderer
import androidx.media3.extractor.DefaultExtractorsFactory
import androidx.media3.extractor.Extractor
import androidx.media3.extractor.ExtractorOutput
import androidx.media3.extractor.ExtractorsFactory
import androidx.media3.extractor.ForwardingExtractor
import androidx.media3.extractor.ForwardingExtractorOutput
import androidx.media3.extractor.ForwardingExtractorsFactory
import androidx.media3.extractor.ForwardingTrackOutput
import androidx.media3.extractor.TrackOutput
import androidx.media3.extractor.ts.DefaultTsPayloadReaderFactory
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.abs

class AudioJumpGate(private val thresholdUs: Long = 200_000L, private val expiryUs: Long = 5_000_000L) {
    private var pending = false
    private var lastUs = UNSET
    private var signalAtUs = UNSET

    fun onDiscontinuity() {
        pending = true
        signalAtUs = lastUs
    }

    fun onPosition(us: Long): Boolean {
        if (us == UNSET) return false
        val prev = lastUs
        lastUs = us
        if (!pending || prev == UNSET) return false
        if (us < prev - thresholdUs) {
            pending = false
            return true
        }
        if (signalAtUs != UNSET && us - signalAtUs > expiryUs) pending = false
        return false
    }

    fun reset() {
        pending = false
        lastUs = UNSET
        signalAtUs = UNSET
    }

    private companion object { const val UNSET = Long.MIN_VALUE }
}

internal object TimestampJumpLog {
    fun line(expectedUs: Long, actualUs: Long, n: Long, live: Boolean): String {
        val deltaMs = (actualUs - expectedUs) / 1_000
        val dir = if (deltaMs < 0) "back" else "forward"
        val s = abs(deltaMs) / 100 / 10.0
        return "${if (live) "live " else ""}timestamp jump $dir=${s}s n=$n engine=EXO -> keep playing"
    }
}

@UnstableApi
internal class JumpTolerantAudioSink(sink: AudioSink) : ForwardingAudioSink(sink) {
    private val gate = AudioJumpGate()
    private var listener: AudioSink.Listener? = null

    override fun setListener(listener: AudioSink.Listener) {
        this.listener = listener
        super.setListener(GateListener(listener))
    }

    override fun getCurrentPositionUs(sourceEnded: Boolean): Long {
        val p = super.getCurrentPositionUs(sourceEnded)
        if (gate.onPosition(p)) listener?.onPositionDiscontinuity()
        return p
    }

    override fun flush() {
        gate.reset()
        super.flush()
    }

    override fun reset() {
        gate.reset()
        super.reset()
    }

    private inner class GateListener(private val inner: AudioSink.Listener) : AudioSink.Listener {
        override fun onPositionDiscontinuity() { gate.onDiscontinuity(); inner.onPositionDiscontinuity() }
        override fun onPositionAdvancing(playoutStartSystemTimeMs: Long) = inner.onPositionAdvancing(playoutStartSystemTimeMs)
        override fun onUnderrun(bufferSize: Int, bufferSizeMs: Long, elapsedSinceLastFeedMs: Long) = inner.onUnderrun(bufferSize, bufferSizeMs, elapsedSinceLastFeedMs)
        override fun onSkipSilenceEnabledChanged(skipSilenceEnabled: Boolean) = inner.onSkipSilenceEnabledChanged(skipSilenceEnabled)
        override fun onOffloadBufferEmptying() = inner.onOffloadBufferEmptying()
        override fun onOffloadBufferFull() = inner.onOffloadBufferFull()
        override fun onAudioSinkError(audioSinkError: Exception) = inner.onAudioSinkError(audioSinkError)
        override fun onAudioCapabilitiesChanged() = inner.onAudioCapabilitiesChanged()
        override fun onAudioTrackInitialized(audioTrackConfig: AudioSink.AudioTrackConfig) = inner.onAudioTrackInitialized(audioTrackConfig)
        override fun onAudioTrackReleased(audioTrackConfig: AudioSink.AudioTrackConfig) = inner.onAudioTrackReleased(audioTrackConfig)
        override fun onSilenceSkipped() = inner.onSilenceSkipped()
        override fun onAudioSessionIdChanged(audioSessionId: Int) = inner.onAudioSessionIdChanged(audioSessionId)
    }
}

@UnstableApi
internal class HostSurfaceVideoRenderer(builder: Builder) : MediaCodecVideoRenderer(builder) {
    private val outputs = VideoOutputPolicy.Tracker()

    override fun handleMessage(messageType: Int, message: Any?) {
        if (messageType == Renderer.MSG_SET_VIDEO_OUTPUT) outputs.onOutput((message as? Surface)?.isValid == true)
        super.handleMessage(messageType, message)
    }

    override fun codecNeedsSetOutputSurfaceWorkaround(name: String): Boolean =
        super.codecNeedsSetOutputSurfaceWorkaround(name) || outputs.refusePlaceholder
}

@UnstableApi
object LiveCaptions {
    const val TS_FLAGS: Int =
        DefaultTsPayloadReaderFactory.FLAG_ALLOW_NON_IDR_KEYFRAMES or
            DefaultTsPayloadReaderFactory.FLAG_DETECT_ACCESS_UNITS or
            DefaultTsPayloadReaderFactory.FLAG_ENABLE_HDMV_DTS_AUDIO_STREAMS

    val CLOSED_CAPTION_FORMATS: List<Format> = listOf(
        Format.Builder().setSampleMimeType(MimeTypes.APPLICATION_CEA608).setAccessibilityChannel(1).build(),
    )

    fun extractorsFactory(probe: CcProbe = CcProbe()): ExtractorsFactory = ProbingFactory(
        DefaultExtractorsFactory()
            .setTsExtractorFlags(TS_FLAGS)
            .setTsSubtitleFormats(CLOSED_CAPTION_FORMATS)
            .setConstantBitrateSeekingEnabled(true),
        probe,
    )

    private fun isCc(mime: String?) = mime == MimeTypes.APPLICATION_CEA608 || mime == MimeTypes.APPLICATION_CEA708

    fun key(mime: String?, channel: Int) = "$mime/$channel"

    class CcProbe {
        private val seen = ConcurrentHashMap.newKeySet<String>()
        fun markSeen(mime: String?, channel: Int) { seen.add(key(mime, channel)) }
        fun clear() = seen.clear()
        fun hasData(mime: String?, channel: Int) = key(mime, channel) in seen
        fun isVisible(mime: String?, channel: Int) = !isCc(mime) || hasData(mime, channel)
    }

    private class ProbingFactory(private val inner: ExtractorsFactory, private val probe: CcProbe) : ForwardingExtractorsFactory(inner) {
        override fun createExtractors(): Array<Extractor> = wrap(inner.createExtractors())
        override fun createExtractors(uri: Uri, responseHeaders: Map<String, List<String>>): Array<Extractor> =
            wrap(inner.createExtractors(uri, responseHeaders))
        override fun experimentalSetTextTrackTranscodingEnabled(textTrackTranscodingEnabled: Boolean): ExtractorsFactory {
            super.experimentalSetTextTrackTranscodingEnabled(textTrackTranscodingEnabled); return this
        }
        override fun setSubtitleParserFactory(subtitleParserFactory: androidx.media3.extractor.text.SubtitleParser.Factory): ExtractorsFactory {
            super.setSubtitleParserFactory(subtitleParserFactory); return this
        }
        override fun experimentalSetCodecsToParseWithinGopSampleDependencies(codecsToParseWithinGopSampleDependencies: Int): ExtractorsFactory {
            super.experimentalSetCodecsToParseWithinGopSampleDependencies(codecsToParseWithinGopSampleDependencies); return this
        }
        override fun setParseHagcMetadata(parseHagcMetadata: Boolean): ExtractorsFactory {
            super.setParseHagcMetadata(parseHagcMetadata); return this
        }
        private fun wrap(list: Array<Extractor>): Array<Extractor> = Array(list.size) { ProbingExtractor(list[it], probe) }
    }

    private class ProbingExtractor(delegate: Extractor, private val probe: CcProbe) : ForwardingExtractor(delegate) {
        override fun init(output: ExtractorOutput) = super.init(object : ForwardingExtractorOutput(output) {
            override fun track(id: Int, type: Int): TrackOutput {
                val t = super.track(id, type)
                return if (type == C.TRACK_TYPE_TEXT) object : ForwardingTrackOutput(t) {
                    var fmt: Format? = null
                    override fun format(format: Format) { fmt = format; super.format(format) }
                    override fun sampleMetadata(timeUs: Long, flags: Int, size: Int, offset: Int, cryptoData: TrackOutput.CryptoData?) {
                        fmt?.takeIf { size > 0 && isCc(it.sampleMimeType) }?.let { probe.markSeen(it.sampleMimeType, it.accessibilityChannel) }
                        super.sampleMetadata(timeUs, flags, size, offset, cryptoData)
                    }
                } else t
            }
        })
    }

    fun ccLabel(sampleMimeType: String?, accessibilityChannel: Int): String? = when (sampleMimeType) {
        MimeTypes.APPLICATION_CEA608 -> if (accessibilityChannel > 0) "CC$accessibilityChannel" else "CC"
        MimeTypes.APPLICATION_CEA708 -> if (accessibilityChannel > 0) "CC $accessibilityChannel (708)" else "CC (708)"
        else -> null
    }
}

/**
 * Retry policy for Mirnah/Xtream streams: retries fast on transient edge proxy/EOF drops
 * while failing fast on 404/410 and letting session-level UA fallback handle 401/403/407.
 */
@UnstableApi
internal class MirnahIptvLoadErrorPolicy : DefaultLoadErrorHandlingPolicy(10) {
    override fun getRetryDelayMsFor(errorInfo: LoadErrorHandlingPolicy.LoadErrorInfo): Long {
        val ex = errorInfo.exception
        if (ex is HttpDataSource.InvalidResponseCodeException) {
            when (ex.responseCode) {
                404, 410 -> return C.TIME_UNSET
                401, 403, 407, 458 -> if (errorInfo.errorCount > 2) return C.TIME_UNSET
                500, 502, 503 -> if (errorInfo.errorCount > 4) return C.TIME_UNSET
            }
        }
        return (500L * errorInfo.errorCount).coerceAtMost(2_500L)
    }

    override fun getMinimumLoadableRetryCount(dataType: Int): Int = 10
}

/**
 * Compact 256 MB LRU disk cache for VOD/Series so partial header reads and seek
 * windows survive transient server TCP resets without restarting from byte 0.
 */
@UnstableApi
object MirnahVodCache {
    private const val MAX_BYTES = 256L * 1024L * 1024L

    @Volatile private var cache: SimpleCache? = null
    @Volatile private var db: StandaloneDatabaseProvider? = null

    @Synchronized
    private fun get(context: Context): SimpleCache? {
        cache?.let { return it }
        return runCatching {
            val appCtx = context.applicationContext
            val provider = db ?: StandaloneDatabaseProvider(appCtx).also { db = it }
            SimpleCache(
                File(appCtx.cacheDir, "mirnah_vod_cache"),
                LeastRecentlyUsedCacheEvictor(MAX_BYTES),
                provider,
            ).also { cache = it }
        }.getOrNull()
    }

    fun wrap(context: Context, upstream: DataSource.Factory): DataSource.Factory {
        val simple = get(context) ?: return upstream
        return CacheDataSource.Factory()
            .setCache(simple)
            .setUpstreamDataSourceFactory(upstream)
            .setCacheWriteDataSinkFactory(
                CacheDataSink.Factory()
                    .setCache(simple)
                    .setFragmentSize(2L * 1024L * 1024L),
            )
            .setFlags(CacheDataSource.FLAG_IGNORE_CACHE_ON_ERROR)
    }

    @Synchronized
    fun release() {
        runCatching { cache?.release() }
        cache = null
        db = null
    }
}
