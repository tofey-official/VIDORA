package com.tensei.ytxtube

import android.content.Context
import com.tensei.ytxtube.mirnahplayer.MirnahDeviceProfile
import com.tensei.ytxtube.mirnahplayer.MirnahNetworkMonitor
import com.tensei.ytxtube.mirnahplayer.MirnahPlaybackSession
import com.tensei.ytxtube.mirnahplayer.MirnahPlayerPrefs
import com.tensei.ytxtube.mirnahplayer.PrefsChannelPlaybackMemory
import java.lang.ref.WeakReference

/**
 * Live IPTV playlist context passed when opening a channel from Mirnah so the
 * player supports instant next/previous zapping and the quick channel drawer.
 */
data class MirnahLiveContext(
    val xt: XtreamClient,
    val categories: List<XtCategory>,
    val channelsByCategory: Map<String, List<XtLive>>,
    val allChannels: List<XtLive>,
    val currentCategoryId: String?,
)

/**
 * Series episode list context passed when playing an episode so autoplay / next
 * advances smoothly to the following episode and the player can list all episodes.
 */
data class MirnahSeriesContext(
    val xt: XtreamClient,
    val series: XtSeries,
    val episodes: List<XtEpisode>,
)

/**
 * Movie catalog context passed when playing a VOD movie so the player can display
 * random movie suggestions below the video and open them directly.
 */
data class MirnahVodContext(
    val xt: XtreamClient,
    val movies: List<XtMovie>,
    val categoryNames: Map<String, String> = emptyMap(),
)

/**
 * Process-wide Mirnah adaptive/memory singletons initialized lazily from [YTXTubeApplication].
 */
object MirnahEngineHost {
    @Volatile private var initialized = false
    lateinit var network: MirnahNetworkMonitor
        private set
    lateinit var deviceProfile: MirnahDeviceProfile
        private set
    lateinit var channelMemory: PrefsChannelPlaybackMemory
        private set

    @Volatile private var activeSessionRef: WeakReference<MirnahPlaybackSession>? = null

    fun init(context: Context) {
        if (initialized) return
        synchronized(this) {
            if (initialized) return
            val appCtx = context.applicationContext
            MirnahPlayerPrefs.init(appCtx)
            network = MirnahNetworkMonitor(appCtx)
            deviceProfile = MirnahDeviceProfile(appCtx, network)
            channelMemory = PrefsChannelPlaybackMemory(appCtx)
            network.start {
                val s = activeSessionRef?.get() ?: return@start
                android.os.Handler(android.os.Looper.getMainLooper()).post {
                    s.onNetworkBack()
                }
            }
            initialized = true
        }
    }

    fun registerSession(session: MirnahPlaybackSession) {
        init(YTXTubeApplication.appContext)
        activeSessionRef = WeakReference(session)
    }
}
