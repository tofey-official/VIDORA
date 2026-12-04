package com.tensei.ytxtube.mirnahplayer

import kotlinx.coroutines.CompletableDeferred
import org.videolan.libvlc.LibVLC
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

interface NativeLibraryGate {
    val ready: Boolean
    suspend fun await()
    fun preload() {}
}

internal class OneShotLoader(
    private val start: (Runnable) -> Unit = { r -> Thread(r, "mirnah-vlc-load").apply { isDaemon = true }.start() },
    private val block: () -> Unit,
) : NativeLibraryGate {
    private val done = CompletableDeferred<Unit>()
    private val started = AtomicBoolean(false)

    override val ready: Boolean get() = done.isCompleted

    override fun preload() {
        if (!started.compareAndSet(false, true)) return
        start(Runnable {
            try {
                runCatching(block)
            } finally {
                done.complete(Unit)
            }
        })
    }

    override suspend fun await() {
        preload()
        done.await()
    }
}

/**
 * Loads LibVLC native libraries off the main thread once so creating VlcEngine never triggers ANR.
 */
object VlcNatives : NativeLibraryGate by OneShotLoader(block = { LibVLC.loadLibraries() })

/**
 * Serializes blocking native LibVLC calls (stop, setVideoTrackEnabled, release) onto one daemon thread.
 */
class VlcCommandQueue(name: String) {
    private val executor: ExecutorService = Executors.newSingleThreadExecutor { r -> Thread(r, name).apply { isDaemon = true } }
    @Volatile private var closed = false

    fun post(block: () -> Unit) {
        if (closed) return
        try {
            executor.execute { runCatching(block) }
        } catch (_: RejectedExecutionException) {
        }
    }

    fun postAndWait(timeoutMs: Long, block: () -> Unit): Boolean {
        if (closed) return false
        val f = try {
            executor.submit { runCatching(block) }
        } catch (_: RejectedExecutionException) {
            return false
        }
        return runCatching { f.get(timeoutMs, TimeUnit.MILLISECONDS); true }.getOrDefault(false)
    }

    fun close(finalBlock: () -> Unit) {
        if (closed) return
        try {
            executor.execute { runCatching(finalBlock) }
        } catch (_: RejectedExecutionException) {
        }
        closed = true
        executor.shutdown()
    }
}

internal class VlcStateCache {
    data class Tracks(val list: List<Pair<Int, String>> = emptyList(), val selected: Int = -1)

    @Volatile var timeMs: Long = 0L
        private set
    @Volatile var lengthMs: Long = -1L
        private set
    @Volatile var playing: Boolean = false
        private set
    @Volatile var videoTracks: Int = 0
    @Volatile var audio: Tracks = Tracks()
    @Volatile var text: Tracks = Tracks()
    @Volatile var stats: EngineStats = EngineStats()
    @Volatile var lastAspect: Float = 0f
    @Volatile var startupMark: Long = 0L
        private set
    @Volatile private var lastBufferingPct: Float = 0f

    fun onLoad() {
        timeMs = 0L
        lengthMs = -1L
        playing = false
        videoTracks = 0
        audio = Tracks()
        text = Tracks()
        stats = EngineStats()
        lastAspect = 0f
        startupMark = 0L
        lastBufferingPct = 0f
    }

    fun onBuffering(pct: Float) {
        if (pct > lastBufferingPct && pct > 0f) {
            lastBufferingPct = pct
            startupMark++
        }
    }

    fun onTime(ms: Long) { timeMs = ms.coerceAtLeast(0L); startupMark++ }
    fun onLength(ms: Long) { lengthMs = if (ms > 0) ms else -1L; if (ms > 0) startupMark++ }
    fun onPlaying(isPlaying: Boolean) { playing = isPlaying; if (isPlaying) startupMark++ }
    fun onSeek(ms: Long) { timeMs = ms.coerceAtLeast(0L) }
    fun onVout(count: Int) { if (count > 0 && videoTracks == 0) videoTracks = 1; if (count > 0) startupMark++ }
}
