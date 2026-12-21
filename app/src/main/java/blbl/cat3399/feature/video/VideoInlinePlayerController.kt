package blbl.cat3399.feature.video

import android.graphics.Matrix
import android.graphics.SurfaceTexture
import android.graphics.Typeface
import android.view.Gravity
import android.view.Surface
import android.view.TextureView
import android.view.View
import android.widget.LinearLayout
import android.widget.SeekBar
import android.os.SystemClock
import android.widget.TextView
import androidx.lifecycle.Lifecycle
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.analytics.AnalyticsListener
import blbl.cat3399.R
import blbl.cat3399.core.api.BiliApi
import blbl.cat3399.core.api.video.VideoPlayKind
import blbl.cat3399.core.api.video.VideoPlayRequest
import blbl.cat3399.core.api.video.VideoPlayStream
import blbl.cat3399.core.api.video.VideoTrack
import blbl.cat3399.core.model.Danmaku
import blbl.cat3399.core.model.DanmakuShield
import blbl.cat3399.core.model.DanmakuShieldLocalRules
import blbl.cat3399.core.log.AppLog
import blbl.cat3399.core.net.BiliClient
import blbl.cat3399.core.prefs.AppPrefs
import blbl.cat3399.core.ui.AppToast
import blbl.cat3399.core.ui.BaseActivity
import blbl.cat3399.core.ui.popup.AppPopup
import blbl.cat3399.core.ui.popup.PopupAction
import blbl.cat3399.core.ui.popup.PopupActionRole
import blbl.cat3399.core.ui.popup.PopupHandle
import blbl.cat3399.core.util.Format
import blbl.cat3399.feature.player.DashAudioKind
import blbl.cat3399.feature.player.DashSegmentBase
import blbl.cat3399.feature.player.DashTrackInfo
import blbl.cat3399.feature.player.Playable
import blbl.cat3399.feature.player.danmaku.DanmakuConfig
import blbl.cat3399.feature.player.resolveInitialResumePosition
import blbl.cat3399.feature.player.resumeCandidateOf
import blbl.cat3399.feature.player.engine.BlblPlayerEngine
import blbl.cat3399.feature.player.engine.ExoPlayerEngine
import blbl.cat3399.feature.player.engine.IjkPlayerEngine
import blbl.cat3399.feature.player.engine.PlaybackSource
import blbl.cat3399.feature.player.engine.PlayerEngineHandoff
import blbl.cat3399.feature.player.danmaku.DanmakuFontWeight
import blbl.cat3399.feature.player.danmaku.DanmakuLaneDensity
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Locale
import kotlin.math.roundToInt

internal class VideoInlinePlayerController(
    private val activity: BaseActivity,
    private val scope: CoroutineScope,
    private val headerAdapter: VideoDetailHeaderAdapter,
    private val onOpenFullscreen: () -> Unit,
    private val onOpenQuality: () -> Unit,
    private val onOpenPlaylist: () -> Unit,
    private val onOpenSettings: () -> Unit,
) {
    private var engine: BlblPlayerEngine? = null
    private var exoPlayer: ExoPlayer? = null
    private var currentPlayable: Playable? = null
    private var usingIjkFallback: Boolean = false
    private var playbackJob: Job? = null
    private var danmakuJob: Job? = null
    private var preparedCid: Long? = null
    private var durationMs: Long = 0L
    private var dragging = false
    private var attachedViews: InlinePlayerViews? = null
    private var attachedEngine: BlblPlayerEngine? = null
    private var ijkVideoWidth: Int = 0
    private var ijkVideoHeight: Int = 0
    private var lastBvid: String = ""
    private var lastAid: Long? = null
    private var lastCid: Long? = null
    private var lastAutoPlay: Boolean = true
    private var candidateUrls: List<String> = emptyList()
    private var releasedForBackground: Boolean = false
    private var backgroundResumePositionMs: Long = 0L
    private var backgroundResumeAutoPlay: Boolean = false
    private var pendingExternalPositionMs: Long? = null
    private var pendingExternalPlayWhenReady: Boolean? = null
    private var firstFrameRendered: Boolean = false

    // 引擎移交状态：true 表示引擎已交给全屏播放器（或暂存在移交持有者里），
    // 详情页 onPause 不能再 release 它，onResume 优先认领回来而不是重新加载。
    private var engineHandedOff: Boolean = false
    private var engineListener: BlblPlayerEngine.Listener? = null
    private var listenerEngine: BlblPlayerEngine? = null
    // AnalyticsListener 匿名对象捕获了 controller（进而 activity），移交/释放引擎时必须摘掉，
    // 否则全屏播放期间详情页被引擎强引用无法回收，回调还会写回已移交的详情页状态。
    private var analyticsListener: AnalyticsListener? = null
    private var analyticsEngine: ExoPlayerEngine? = null

    // 自动全屏按 cid 去重：记录最近一次已布防的 cid，同视频的换清晰度/后台恢复重载不再布防，
    // 否则用户退出全屏回详情页（onResume 会重载内嵌播放器）会被反复拉回全屏。
    private var lastAutoFullscreenCid: Long? = null
    private var autoFullscreenPending: Boolean = false
    private var watchdogJob: Job? = null
    private var lastStartPositionMs: Long = 0L
    private var lastStream: VideoPlayStream? = null
    private var lastVideoTrack: VideoTrack? = null
    private var lastPlaybackQn: Int = InlinePlaybackQualityPolicy.FALLBACK_QN
    private var lastQualityLabel: String = InlinePlaybackQualityPolicy.FALLBACK_LABEL
    private var lastResolutionText: String = "未知"
    private var lastCodecText: String = "AVC"
    private var lastFrameRateText: String = "未知"
    private var lastHasHardwareAvc: Boolean = false
    private var actualDecoderName: String? = null
    private var lastPlaybackPositionMs: Long = 0L
    private var lastPlaybackAdvanceAtMs: Long = 0L
    private var stallRetryCount: Int = 0
    private var stallRetryBasePositionMs: Long = -1L
    private var stallRetryJob: Job? = null
    private var quickActionsHideJob: Job? = null
    private var reportProgressJob: Job? = null
    private var reportToken: Int = 0
    private var lastReportedProgressSec: Long = -1L
    private var lastReportAtMs: Long = 0L
    private val progressRunnable =
        object : Runnable {
            override fun run() {
                updateProgress()
                activity.window?.decorView?.postDelayed(this, 500L)
            }
        }

    fun prepare(
        bvid: String,
        aid: Long?,
        cid: Long?,
        autoPlay: Boolean,
        startPositionMs: Long = 0L,
        forceReload: Boolean = false,
        qnOverride: Int? = null,
    ) {
        val safeCid = cid?.takeIf { it > 0L } ?: return
        if (engineHandedOff) {
            // 引擎还在全屏侧/移交持有者里：同视频优先认领回来免重载，
            // 切到别的视频则丢弃旧引擎，不能让它一直占着解码器。
            val previousCid = lastCid
            if (forceReload.not() && safeCid == previousCid && tryReclaimHandoff()) {
                if (autoPlay) engine?.play()
                return
            }
            previousCid?.let { PlayerEngineHandoff.discardIfCid(it, reason = "inline_prepare_other") }
            engineHandedOff = false
        }
        lastBvid = bvid.trim()
        lastAid = aid?.takeIf { it > 0L }
        lastCid = safeCid
        lastAutoPlay = autoPlay
        firstFrameRendered = false
        lastPlaybackPositionMs = startPositionMs
        lastPlaybackAdvanceAtMs = SystemClock.elapsedRealtime()
        stallRetryCount = 0
        stallRetryBasePositionMs = -1L
        reportToken++
        reportProgressJob?.cancel()
        reportProgressJob = null
        lastReportedProgressSec = -1L
        lastReportAtMs = 0L
        stallRetryJob?.cancel()
        stallRetryJob = null
        if (forceReload.not() && preparedCid == safeCid && engine != null && usingIjkFallback.not()) {
            if (autoPlay) engine?.play()
            return
        }
        // 只对新视频布防自动全屏；开关关着时也记下 cid，避免中途打开开关后当前视频被补触发。
        if (safeCid != lastAutoFullscreenCid) {
            lastAutoFullscreenCid = safeCid
            autoFullscreenPending = BiliClient.prefs.playerAutoFullscreenEnabled
        }
        val useIjkPrimary = BiliClient.prefs.playerEngineKind == AppPrefs.PLAYER_ENGINE_IJK
        usingIjkFallback = useIjkPrimary
        if (useIjkPrimary) ensureIjkEngine() else ensureExoEngine()
        attachViews()
        playbackJob?.cancel()
        preparedCid = null
        showLoading(true)
        val capability = InlinePlaybackQualityPolicy.detect()
        lastHasHardwareAvc = capability.hasHardwareAvcDecoder
        lastPlaybackQn = qnOverride ?: InlinePlaybackQualityPolicy.selectInlineQn(BiliClient.prefs.playerPreferredQn, capability)
        actualDecoderName = null
        lastQualityLabel = InlinePlaybackQualityPolicy.qualityLabel(lastPlaybackQn)
        playbackJob =
            scope.launch {
                try {
                    val stream =
                        withContext(Dispatchers.IO) {
                            BiliApi.playUrl(
                                VideoPlayRequest(
                                    kind = VideoPlayKind.UGC,
                                    bvid = lastBvid.takeIf { it.isNotBlank() },
                                    aid = lastAid,
                                    cid = safeCid,
                                    qn = lastPlaybackQn,
                                    fnval = 4048,
                                    tryLook = false,
                                    preferCodec = "AVC",
                                ),
                            )
                        }
                    lastStream = stream
                    val dashVideo =
                        stream.dash?.videos?.firstOrNull { it.urls.isNotEmpty() && it.qn == lastPlaybackQn }
                            ?: stream.dash?.videos?.firstOrNull { it.urls.isNotEmpty() }
                    val dashAudio =
                        stream.dash?.audios?.firstOrNull { it.urls.isNotEmpty() && it.id == BiliClient.prefs.playerPreferredAudioId }
                            ?: stream.dash?.audios?.firstOrNull { it.urls.isNotEmpty() }
                    val progressive = stream.progressive.firstOrNull { it.urls.isNotEmpty() }
                    if (dashVideo == null && progressive == null) error("没有可用播放地址")
                    lastVideoTrack = dashVideo
                    lastQualityLabel =
                        stream.supportFormats.firstOrNull { it.quality == lastPlaybackQn }?.label?.trim()?.takeIf { it.isNotBlank() }
                            ?: InlinePlaybackQualityPolicy.qualityLabel(lastPlaybackQn)
                    val trackInfo = lastVideoTrack?.info
                    lastResolutionText =
                        if ((trackInfo?.width ?: 0) > 0 && (trackInfo?.height ?: 0) > 0) {
                            "${trackInfo?.width}x${trackInfo?.height}"
                        } else {
                            "未知"
                        }
                    lastCodecText = trackInfo?.codecs?.trim()?.takeIf { it.isNotBlank() }
                        ?: trackInfo?.mimeType?.trim()?.takeIf { it.isNotBlank() }
                        ?: "AVC"
                    lastFrameRateText = trackInfo?.frameRate?.trim()?.takeIf { it.isNotBlank() } ?: "未知"
                    durationMs = stream.durationMs ?: stream.dash?.durationMs ?: progressive?.lengthMs ?: 0L
                    val remoteResumeMs =
                        if (startPositionMs <= 0L && BiliClient.prefs.playerAutoResumeEnabled) {
                            stream.resume
                                ?.takeIf { resume -> resume.lastCid == null || resume.lastCid == safeCid }
                                ?.let { resume -> resumeCandidateOf(resume, "inline_playurl") }
                                ?.let { candidate -> resolveInitialResumePosition(candidate, durationMs)?.positionMs }
                        } else {
                            null
                        }
                    val effectiveStartPositionMs = if (startPositionMs > 0L) startPositionMs else remoteResumeMs ?: 0L
                    if (remoteResumeMs != null) {
                        AppToast.show(activity, "已从上次进度继续")
                    }
                    candidateUrls =
                        if (dashVideo != null) {
                            dashVideo.urls.map { it.trim() }.filter { it.isNotBlank() }.distinct()
                        } else {
                            progressive?.urls.orEmpty().map { it.trim() }.filter { it.isNotBlank() }.distinct()
                        }
                    firstFrameRendered = false
                    lastStartPositionMs = effectiveStartPositionMs
                    lastPlaybackPositionMs = effectiveStartPositionMs
                    lastPlaybackAdvanceAtMs = SystemClock.elapsedRealtime()
                    stallRetryCount = 0
                    stallRetryBasePositionMs = -1L
                    stallRetryJob?.cancel()
                    stallRetryJob = null
                    val initialUrl = candidateUrls.firstOrNull() ?: error("没有可用播放地址")
                    AppLog.i(
                        "InlinePlayer",
                        "prepare qn=$lastPlaybackQn candidates=${candidateUrls.size} audio=${dashAudio?.id ?: 0} dash=${dashVideo != null}/${dashAudio != null} resume=${effectiveStartPositionMs}ms",
                    )
                    val views = attachViews() ?: return@launch
                    val playable = buildInlinePlayable(dashVideo, dashAudio, progressive)
                        ?: error("无法构建内嵌播放源")
                    currentPlayable = playable
                    val activeEngine = engine ?: return@launch
                    activeEngine.setSource(
                        PlaybackSource.Vod(
                            playable = playable,
                            subtitle = null,
                            durationMs = durationMs,
                            initialPositionMs = effectiveStartPositionMs,
                            seamlessQualitySwitchEnabled = false,
                        ),
                    )
                    activeEngine.prepare()
                    // 倍速记忆与全屏共用同一设置，小窗新建引擎也要应用，否则设置里改的倍速小窗不生效。
                    activeEngine.setPlaybackSpeed(BiliClient.prefs.playerSpeed)
                    activeEngine.playWhenReady = autoPlay
                    if (autoPlay) activeEngine.play()
                    preparedCid = safeCid
                    applyPendingExternalState(activeEngine)
                    // controls 先置可见再触发自动全屏：移交成功会提前 return 跳过后面的
                    // UI 初始化，退出全屏认领回来时全屏/清晰度等按钮不能是消失状态。
                    views.controls.visibility = View.VISIBLE
                    // 自动全屏不等首帧：媒体源已设好就立即移交进全屏，缓冲在全屏页继续，
                    // 省掉小窗先加载渲染、再跳全屏重载的那一段。首帧回调里仍保留兜底触发。
                    maybeAutoFullscreen()
                    if (engineHandedOff) return@launch
                    views.playerView.visibility = if (exoPlayer != null) View.VISIBLE else View.GONE
                    views.ijkSurface.visibility = if (engine is IjkPlayerEngine) View.VISIBLE else View.GONE
                    views.coverImage.visibility = View.VISIBLE
                    views.coverImage.bringToFront()
                    views.loading.bringToFront()
                    views.quickActions.bringToFront()
                    views.controls.bringToFront()
                    views.coverPlay.bringToFront()
                    quickActionsHideJob?.cancel()
                    views.quickActions.visibility = View.GONE
                    views.controls.visibility = View.VISIBLE
                    updateOsdLabels(views)
                    views.coverPlay.visibility = View.GONE
                    views.danmakuView.visibility =
                        if (BiliClient.prefs.danmakuEnabled) View.VISIBLE else View.GONE
                    loadDanmaku(safeCid, durationMs)
                    scheduleFirstFrameRetry(autoPlay)
                    scheduleProgress()
                    startInlineProgressReporting()
                } catch (t: Throwable) {
                    if (t is CancellationException) throw t
                    AppToast.show(activity, t.message ?: "内嵌播放器加载失败")
                } finally {
                    showLoading(false)
                }
            }
    }
    fun toggle() {
        val player = engine
        if (player == null) {
            prepare(lastBvid, lastAid, lastCid, autoPlay = true)
            return
        }
        if (preparedCid == null) {
            prepare(lastBvid, lastAid, lastCid, autoPlay = true)
            return
        }
        if (player.isPlaying) {
            player.pause()
            reportInlineProgressNow("pause_toggle")
        } else {
            player.play()
        }
        updateProgress()
    }

    fun toggleOsd(): Boolean {
        val views = attachedViews ?: return false
        if (views.quickActions.visibility == View.VISIBLE) {
            quickActionsHideJob?.cancel()
            views.quickActions.visibility = View.GONE
        } else {
            showQuickActionsTemporarily()
        }
        return true
    }

    private fun showQuickActionsTemporarily() {
        val views = attachedViews ?: return
        quickActionsHideJob?.cancel()
        views.quickActions.visibility = View.VISIBLE
        views.quickActions.bringToFront()
        quickActionsHideJob =
            scope.launch {
                delay(5_000L)
                views.quickActions.visibility = View.GONE
            }
    }

    fun adjustVolume(delta: Float): Boolean {
        val player = engine ?: return false
        player.volume = (player.volume + delta).coerceIn(0f, 1f)
        val views = attachedViews
        if (views != null) updateOsdLabels(views)
        AppToast.show(activity, "音量 ${(player.volume * 100f).roundToInt()}%")
        return true
    }

    fun currentPositionMs(): Long = engine?.currentPosition?.coerceAtLeast(0L) ?: 0L

    fun showVideoStats() {
        showVideoStatsPanel()
    }

    fun seekBy(deltaMs: Long) {
        val player = engine
        if (player == null || preparedCid == null) {
            val target = (deltaMs * 1000L).coerceAtLeast(0L)
            prepare(lastBvid, lastAid, lastCid, autoPlay = true, startPositionMs = target)
            return
        }
        val target = (player.currentPosition + deltaMs).coerceAtLeast(0L)
        player.seekTo(target)
        attachedViews?.danmakuView?.notifySeek(target)
        reportInlineProgressNow("seek")
        updateProgress()
    }

    fun reloadForQuality() {
        val cid = lastCid ?: return
        val position = engine?.currentPosition?.coerceAtLeast(0L) ?: 0L
        val wasPlaying = engine?.isPlaying ?: lastAutoPlay
        reportInlineProgressNow("quality_reload")
        prepare(lastBvid, lastAid, cid, autoPlay = wasPlaying, startPositionMs = position, forceReload = true)
    }

    fun pause() {
        engine?.pause()
        reportInlineProgressNow("pause")
        activity.window?.decorView?.removeCallbacks(progressRunnable)
    }

    fun onResume() {
        if (engine != null) {
            attachViews()
            scheduleProgress()
        }
    }

    fun releaseForBackground() {
        // 引擎已移交全屏时详情页 onPause 不能动它，否则全屏刚接管就被释放。
        if (engineHandedOff) return
        if (preparedCid == null && engine == null) return
        backgroundResumePositionMs = currentPositionMs()
        backgroundResumeAutoPlay = engine?.isPlaying == true
        reportInlineProgressNow("background")
        releasedForBackground = true
        release()
    }

    /** 全屏播放器返回时，把全屏进度和播放状态同步回内嵌窗口。 */
    fun syncExternalState(
        positionMs: Long,
        playWhenReady: Boolean?,
    ) {
        if (positionMs >= 0L) {
            backgroundResumePositionMs = positionMs
            pendingExternalPositionMs = positionMs
        }
        if (playWhenReady != null) {
            backgroundResumeAutoPlay = playWhenReady
            pendingExternalPlayWhenReady = playWhenReady
        }
        engine?.let { player ->
            if (preparedCid != null) applyPendingExternalState(player)
        }
    }

    private fun applyPendingExternalState(
        player: BlblPlayerEngine,
        fallbackPlayWhenReady: Boolean? = null,
    ) {
        val position = pendingExternalPositionMs
        if (position != null) {
            // 认领的是全屏交还的同一引擎时，引擎当前位置才是最新进度；结果回调的
            // positionMs 是 finish 瞬间的值，无条件 seek 会把进度倒回退出动画那几秒。
            // 只在差得多时才校正（引擎被重建/进度确实对不上时）。
            if (kotlin.math.abs(position - player.currentPosition) > 1_500L) {
                player.seekTo(position)
            }
            lastPlaybackPositionMs = player.currentPosition.coerceAtLeast(0L)
            pendingExternalPositionMs = null
        }
        // 结果回调的播放状态优先；回调没到/被 cid 校验拦下时用移交 Entry 保存的意图兜底，
        // 否则退出清理 pause 过的引擎认领回来会一直停在暂停。
        val playWhenReady = pendingExternalPlayWhenReady ?: fallbackPlayWhenReady
        if (playWhenReady != null) {
            player.playWhenReady = playWhenReady
            if (playWhenReady) player.play() else player.pause()
            pendingExternalPlayWhenReady = null
        }
        if (position != null) updateProgress()
    }

    fun resumeAfterBackground() {
        if (engineHandedOff) {
            // 从全屏返回：优先认领交还的引擎直接续播，认领失败（被释放/对不上）才重新加载。
            if (tryReclaimHandoff()) return
            engineHandedOff = false
            releasedForBackground = false
            val cid = lastCid ?: return
            // 认领失败要重载新引擎前，先清掉同 cid 的暂存旧引擎，
            // 否则双引擎同时占硬件解码器，新引擎会报硬解异常切软解。
            PlayerEngineHandoff.discardIfCid(cid, reason = "inline_resume_reload")
            if (cid <= 0L || lastBvid.isBlank()) return
            prepare(
                bvid = lastBvid,
                aid = lastAid,
                cid = cid,
                autoPlay = backgroundResumeAutoPlay,
                startPositionMs = backgroundResumePositionMs,
                forceReload = true,
            )
            return
        }
        if (releasedForBackground.not()) return
        releasedForBackground = false
        val cid = lastCid ?: return
        if (cid <= 0L || lastBvid.isBlank()) return
        prepare(
            bvid = lastBvid,
            aid = lastAid,
            cid = cid,
            autoPlay = backgroundResumeAutoPlay,
            startPositionMs = backgroundResumePositionMs,
            forceReload = true,
        )
    }

    fun release() {
        if (engineHandedOff) {
            // 详情页销毁时引擎若还暂存在移交持有者里没人认领，释放掉防泄漏；
            // 已被全屏认领的引擎不在持有者里，discardIfCid 不会误伤。
            lastCid?.let { PlayerEngineHandoff.discardIfCid(it, reason = "inline_release") }
            engineHandedOff = false
        }
        reportInlineProgressNow("release")
        reportProgressJob?.cancel()
        reportProgressJob = null
        reportToken++
        playbackJob?.cancel()
        danmakuJob?.cancel()
        watchdogJob?.cancel()
        stallRetryJob?.cancel()
        stallRetryJob = null
        quickActionsHideJob?.cancel()
        quickActionsHideJob = null
        watchdogJob = null
        activity.window?.decorView?.removeCallbacks(progressRunnable)
        detachEngineListener()
        detachAnalyticsListener()
        attachedViews?.playerView?.player = null
        engine?.release()
        engine = null
        exoPlayer = null
        preparedCid = null
        attachedViews = null
        attachedEngine = null
    }
    private fun ensureExoEngine(): ExoPlayerEngine {
        val existing = engine
        if (existing is ExoPlayerEngine) {
            exoPlayer = existing.exoPlayer
            return existing
        }
        releaseActiveEngine()
        val created = ExoPlayerEngine(activity)
        exoPlayer = created.exoPlayer
        installAnalyticsListener(created)
        installEngineListener(created)
        engine = created
        return created
    }

    private fun installAnalyticsListener(target: ExoPlayerEngine) {
        detachAnalyticsListener()
        val listener =
            object : AnalyticsListener {
                override fun onVideoDecoderInitialized(
                    eventTime: AnalyticsListener.EventTime,
                    decoderName: String,
                    initializedTimestampMs: Long,
                    initializationDurationMs: Long,
                ) {
                    actualDecoderName = decoderName
                }
            }
        analyticsListener = listener
        analyticsEngine = target
        target.exoPlayer.addAnalyticsListener(listener)
    }

    private fun detachAnalyticsListener() {
        val target = analyticsEngine ?: return
        analyticsListener?.let { target.exoPlayer.removeAnalyticsListener(it) }
        analyticsListener = null
        analyticsEngine = null
    }

    private fun ensureIjkEngine(): IjkPlayerEngine {
        val existing = engine
        if (existing is IjkPlayerEngine) return existing
        releaseActiveEngine()
        val created = IjkPlayerEngine(activity, forceSoftwareDecode = true)
        installEngineListener(created)
        engine = created
        exoPlayer = null
        return created
    }

    private fun detachEngineListener() {
        val target = listenerEngine ?: return
        engineListener?.let { target.removeListener(it) }
        engineListener = null
        listenerEngine = null
    }

    private fun installEngineListener(target: BlblPlayerEngine) {
        detachEngineListener()
        val listener =
            object : BlblPlayerEngine.Listener {
                override fun onPlayerError(error: Throwable) {
                    AppLog.e("InlinePlayer", "playerError engine=${target.kind}", error)
                    if (target === engine && target is ExoPlayerEngine && usingIjkFallback.not()) {
                        switchToIjkFallback(target)
                    }
                }

                override fun onRenderedFirstFrame() {
                    if (target !== engine) return
                    firstFrameRendered = true
                    watchdogJob?.cancel()
                    // 首帧渲染即「视频加载好」：Exo/Ijk 两条引擎都走这个统一回调，在此触发自动全屏。
                    maybeAutoFullscreen()
                    val views = attachedViews ?: return
                    views.coverImage.visibility = View.GONE
                    views.loading.visibility = View.GONE
                }

                override fun onIsPlayingChanged(isPlaying: Boolean) {
                    updateProgress()
                    // 开始播放时补一次重绘，驱动弹幕引擎启动（否则 setDanmakus 之后的首次 invalidate
                    // 发生在未播放状态，引擎不会被 startIfNeeded 拉起）。
                    if (isPlaying) attachedViews?.danmakuView?.requestRender()
                }

                override fun onPlaybackStateChanged(playbackState: Int) {
                    updateProgress()
                }

                override fun onPositionDiscontinuity(newPositionMs: Long) {
                    attachedViews?.danmakuView?.notifySeek(newPositionMs)
                }

                override fun onVideoSizeChanged(width: Int, height: Int) {
                    if (target !== engine || width <= 0 || height <= 0) return
                    ijkVideoWidth = width
                    ijkVideoHeight = height
                    attachedViews?.let { applyIjkAspect(it) }
                }
            }
        engineListener = listener
        listenerEngine = target
        target.addListener(listener)
    }

    /**
     * 进全屏前把内嵌引擎移交出去，全屏接管同一实例续播，不再重新加载。
     * 只有 Exo 引擎且媒体源已设好时才移交；其余情况返回 false 走原路径。
     */
    fun handoffEngineForFullscreen(): Boolean {
        val activeEngine = engine as? ExoPlayerEngine ?: return false
        val cid = preparedCid?.takeIf { it > 0L } ?: return false
        val playable = currentPlayable ?: return false
        val (qn, codecid, audioId) =
            when (playable) {
                is Playable.Dash -> Triple(playable.qn, playable.codecid, playable.audioId)
                is Playable.VideoOnly -> Triple(playable.qn, playable.codecid, 0)
                is Playable.Progressive -> Triple(0, 0, 0)
            }
        // 先摘监听和渲染面再移交：移交瞬间同一引擎不能同时挂两个 Surface，
        // 详情页监听也不能在全屏播放期间继续收到回调。
        detachEngineListener()
        detachAnalyticsListener()
        attachedViews?.playerView?.player = null
        attachedEngine = null
        playbackJob?.cancel()
        watchdogJob?.cancel()
        stallRetryJob?.cancel()
        reportProgressJob?.cancel()
        reportProgressJob = null
        activity.window?.decorView?.removeCallbacks(progressRunnable)
        PlayerEngineHandoff.deposit(
            PlayerEngineHandoff.Entry(
                engine = activeEngine,
                bvid = lastBvid,
                aid = lastAid,
                cid = cid,
                qn = qn,
                codecid = codecid,
                audioId = audioId,
                playable = playable,
                fromInline = true,
                playWhenReady = activeEngine.isPlaying || activeEngine.playWhenReady,
            ),
        )
        engine = null
        exoPlayer = null
        engineHandedOff = true
        AppLog.i("InlinePlayer", "engine handed off to fullscreen cid=$cid qn=$qn")
        return true
    }

    /** 从全屏返回时认领交还的引擎，直接绑回小窗续播。 */
    private fun tryReclaimHandoff(): Boolean {
        val cid = lastCid?.takeIf { it > 0L } ?: return false
        val entry = PlayerEngineHandoff.claim(bvid = lastBvid, aid = lastAid, cid = cid) ?: return false
        val reclaimed = entry.engine
        engine = reclaimed
        exoPlayer = (reclaimed as? ExoPlayerEngine)?.exoPlayer
        usingIjkFallback = reclaimed is IjkPlayerEngine
        currentPlayable = entry.playable ?: currentPlayable
        preparedCid = cid
        firstFrameRendered = true
        engineHandedOff = false
        releasedForBackground = false
        installEngineListener(reclaimed)
        (reclaimed as? ExoPlayerEngine)?.let { installAnalyticsListener(it) }
        attachViews()
        attachedViews?.coverImage?.visibility = View.GONE
        attachedViews?.loading?.visibility = View.GONE
        // 恢复小窗 OSD：自动全屏在 prepare 阶段就移交，controls 可见性那段 UI 初始化
        // 被提前 return 跳过，认领时不补的话全屏/清晰度等按钮会一直消失。
        attachedViews?.let { views ->
            views.controls.visibility = View.VISIBLE
            views.controls.bringToFront()
            views.quickActions.visibility = View.GONE
            views.quickActions.bringToFront()
            views.danmakuView.visibility =
                if (BiliClient.prefs.danmakuEnabled) View.VISIBLE else View.GONE
            views.coverPlay.visibility = if (reclaimed.isPlaying) View.GONE else View.VISIBLE
            views.coverPlay.bringToFront()
            updateOsdLabels(views)
        }
        attachedViews?.danmakuView?.notifySeek(reclaimed.currentPosition.coerceAtLeast(0L))
        // 防御：交还的引擎若被 stop 回 IDLE，先 prepare 再恢复播放状态，否则小窗播不起来。
        if (reclaimed.playbackState == Player.STATE_IDLE) {
            reclaimed.prepare()
        }
        // 全屏返回的进度/播放状态以结果回调为准；引擎本身已在正确位置时 seek 是无操作量级。
        applyPendingExternalState(reclaimed, fallbackPlayWhenReady = entry.playWhenReady)
        scheduleProgress()
        startInlineProgressReporting()
        AppLog.i(
            "InlinePlayer",
            "engine reclaimed from fullscreen cid=$cid pos=${reclaimed.currentPosition} buffered=${reclaimed.bufferedPosition}",
        )
        return true
    }

    /**
     * 全屏内切到其它视频（合集/分P/推荐）后退出：把小窗身份切到新视频并认领交还的引擎续播。
     * 必须在详情页 onResume 的 resumeAfterBackground 之前调用（结果回调先于 onResume），
     * 否则认领校验拿旧 bvid/cid 对新引擎，校验失败会把引擎释放掉、小窗重载旧视频。
     * 认领失败（Ijk 等未移交）则按新视频重新加载，进度与播放意图沿用全屏回传值。
     */
    fun adoptFullscreenReturn(
        bvid: String,
        aid: Long?,
        cid: Long,
        positionMs: Long,
        playWhenReady: Boolean?,
    ) {
        // 用户刚从全屏退出：新 cid 记为已布防且不待触发，避免自动全屏把人立刻拉回去。
        // 之后在详情页手动切集走 prepare 的新 cid 布防规则，不受影响。
        lastAutoFullscreenCid = cid
        autoFullscreenPending = false
        lastBvid = bvid.trim()
        lastAid = aid?.takeIf { it > 0L }
        lastCid = cid
        lastAutoPlay = playWhenReady ?: lastAutoPlay
        if (positionMs >= 0L) {
            backgroundResumePositionMs = positionMs
            pendingExternalPositionMs = positionMs
        }
        if (playWhenReady != null) {
            backgroundResumeAutoPlay = playWhenReady
            pendingExternalPlayWhenReady = playWhenReady
        }
        // 分P/合集直达全屏时小窗引擎可能已被 releaseForBackground 释放、engineHandedOff 为 false，
        // 两种情形都直接尝试认领交还引擎；认领成功内部会清 engineHandedOff/releasedForBackground。
        if (tryReclaimHandoff()) {
            // 弹幕与时长还是旧视频的：按新 cid 重新加载弹幕，时长以引擎实际值为准。
            engine?.duration?.takeIf { it > 0L }?.let { durationMs = it }
            loadDanmaku(cid, durationMs)
            return
        }
        engineHandedOff = false
        releasedForBackground = false
        // 认领失败要重载新引擎前清掉同 cid 暂存旧引擎，避免双引擎抢硬件解码器误报硬解异常。
        PlayerEngineHandoff.discardIfCid(cid, reason = "inline_adopt_reload")
        if (lastBvid.isBlank() && lastAid == null) return
        prepare(
            bvid = lastBvid,
            aid = lastAid,
            cid = cid,
            autoPlay = playWhenReady ?: true,
            startPositionMs = positionMs.coerceAtLeast(0L),
            forceReload = true,
        )
    }

    private fun maybeAutoFullscreen() {
        if (autoFullscreenPending.not()) return
        // 先消费再判断：用户已手动进全屏（详情页不在前台）时直接放弃本次触发，
        // 避免首帧回调迟到时再叠开一个全屏播放器。
        autoFullscreenPending = false
        if (BiliClient.prefs.playerAutoFullscreenEnabled.not()) return
        if (activity.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED).not()) return
        onOpenFullscreen()
    }

    private fun switchToIjkFallback(from: ExoPlayerEngine) {
        if (usingIjkFallback) return
        val playable = currentPlayable as? Playable.Dash ?: return
        val cid = lastCid?.takeIf { it > 0L } ?: return
        val position = from.currentPosition.coerceAtLeast(0L)
        usingIjkFallback = true
        AppLog.w("InlinePlayer", "switch to IjkPlayer fallback position=$position")
        AppToast.show(activity, "硬解异常，切换 IjkPlayer 软解")
        releaseActiveEngine()
        val ijk = ensureIjkEngine()
        attachViews()
        ijk.setSource(
            PlaybackSource.Vod(
                playable = playable,
                subtitle = null,
                durationMs = durationMs,
                initialPositionMs = position,
                seamlessQualitySwitchEnabled = false,
            ),
        )
        ijk.prepare()
        ijk.playWhenReady = lastAutoPlay
        if (lastAutoPlay) ijk.play()
        preparedCid = cid
        // Ijk 引擎不做移交，但自动全屏同样提前触发，全屏侧走原重建路径+共享缓存。
        maybeAutoFullscreen()
        lastPlaybackPositionMs = position
        lastPlaybackAdvanceAtMs = SystemClock.elapsedRealtime()
        stallRetryCount = 0
        stallRetryBasePositionMs = -1L
        scheduleProgress()
    }

    private fun releaseActiveEngine() {
        detachEngineListener()
        detachAnalyticsListener()
        attachedViews?.playerView?.player = null
        (engine as? IjkPlayerEngine)?.setVideoSurface(null)
        engine?.release()
        engine = null
        exoPlayer = null
        attachedEngine = null
    }

    private fun restartCurrentPlayable(position: Long, autoPlay: Boolean) {
        val playable = currentPlayable ?: return
        val activeEngine = engine ?: return
        activeEngine.setSource(
            PlaybackSource.Vod(
                playable = playable,
                subtitle = null,
                durationMs = durationMs,
                initialPositionMs = position.coerceAtLeast(0L),
                seamlessQualitySwitchEnabled = false,
            ),
        )
        activeEngine.prepare()
        activeEngine.playWhenReady = autoPlay
        if (autoPlay) activeEngine.play()
        lastPlaybackPositionMs = position
        lastPlaybackAdvanceAtMs = SystemClock.elapsedRealtime()
    }

    private fun scheduleFirstFrameRetry(autoPlay: Boolean) {
        watchdogJob?.cancel()
        watchdogJob =
            scope.launch {
                delay(8_000L)
                if (firstFrameRendered) return@launch
                val activeEngine = engine ?: return@launch
                if (activeEngine is ExoPlayerEngine && usingIjkFallback.not()) {
                    switchToIjkFallback(activeEngine)
                } else {
                    restartCurrentPlayable(activeEngine.currentPosition, autoPlay)
                    scheduleFirstFrameRetry(autoPlay)
                }
            }
    }

    private fun attachViews(): InlinePlayerViews? {
        val views = headerAdapter.inlinePlayerViews() ?: return null
        if (attachedViews?.playerView === views.playerView && attachedEngine === engine) return views
        attachedViews = views
        attachedEngine = engine
        views.playerView.player = exoPlayer
        views.playerView.visibility = if (exoPlayer != null) View.VISIBLE else View.GONE
        views.ijkSurface.visibility = if (engine is IjkPlayerEngine) View.VISIBLE else View.GONE
        bindIjkSurface(views)
        views.playerView.setOnClickListener { showQuickActionsTemporarily() }
        views.ijkSurface.setOnClickListener { showQuickActionsTemporarily() }
        views.playerView.isClickable = true
        views.ijkSurface.isClickable = true
        views.coverImage.setOnClickListener { showQuickActionsTemporarily() }
        views.btnPlay.setOnClickListener { toggle() }
        views.btnQuality.setOnClickListener { onOpenQuality() }
        views.btnFullscreen.setOnClickListener { onOpenFullscreen() }
        views.btnVolume.setOnClickListener { showQuickActionsTemporarily(); showVolumePanel() }
        views.btnSpeed.setOnClickListener { showQuickActionsTemporarily(); showSpeedPicker() }
        views.btnDanmaku.setOnClickListener { showQuickActionsTemporarily(); toggleDanmaku() }
        views.btnSettings.setOnClickListener { showQuickActionsTemporarily(); onOpenSettings() }
        views.btnPlaylist.setOnClickListener { showQuickActionsTemporarily(); onOpenPlaylist() }
        views.btnStats.setOnClickListener { showQuickActionsTemporarily(); showVideoStatsPanel() }
        views.quickActions.bringToFront()
        updateOsdLabels(views)
        views.seekBar.setOnSeekBarChangeListener(
            object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) = Unit

                override fun onStartTrackingTouch(seekBar: SeekBar?) {
                    dragging = true
                }

                override fun onStopTrackingTouch(seekBar: SeekBar?) {
                    dragging = false
                    val total = durationMs.takeIf { it > 0L } ?: return
                    val target = total * (seekBar?.progress ?: 0) / 1000L
                    engine?.seekTo(target)
                    views.danmakuView.notifySeek(target)
                }
            },
        )
        views.danmakuView.setPositionProvider { engine?.currentPosition ?: 0L }
        views.danmakuView.setIsPlayingProvider { engine?.isPlaying == true }
        views.danmakuView.setPlaybackSpeedProvider { engine?.playbackSpeed ?: 1f }
        views.danmakuView.setConfigProvider { danmakuConfig() }
        return views
    }

    private fun bindIjkSurface(views: InlinePlayerViews) {
        val surfaceView = views.ijkSurface
        surfaceView.surfaceTextureListener =
            object : TextureView.SurfaceTextureListener {
                override fun onSurfaceTextureAvailable(surface: SurfaceTexture, width: Int, height: Int) {
                    (engine as? IjkPlayerEngine)?.setVideoSurface(Surface(surface))
                }

                override fun onSurfaceTextureSizeChanged(surface: SurfaceTexture, width: Int, height: Int) {
                    applyIjkAspect(views)
                }

                override fun onSurfaceTextureDestroyed(surface: SurfaceTexture): Boolean {
                    (engine as? IjkPlayerEngine)?.setVideoSurface(null)
                    return true
                }

                override fun onSurfaceTextureUpdated(surface: SurfaceTexture) = Unit
            }
        if (surfaceView.isAvailable) {
            (engine as? IjkPlayerEngine)?.setVideoSurface(Surface(surfaceView.surfaceTexture))
            applyIjkAspect(views)
        }
    }

    private fun applyIjkAspect(views: InlinePlayerViews) {
        val viewWidth = views.ijkSurface.width
        val viewHeight = views.ijkSurface.height
        if (viewWidth <= 0 || viewHeight <= 0 || ijkVideoWidth <= 0 || ijkVideoHeight <= 0) return
        val scale = minOf(viewWidth.toFloat() / ijkVideoWidth, viewHeight.toFloat() / ijkVideoHeight)
        val dx = (viewWidth - ijkVideoWidth * scale) / 2f
        val dy = (viewHeight - ijkVideoHeight * scale) / 2f
        val matrix = Matrix().apply {
            setScale(scale, scale)
            postTranslate(dx, dy)
        }
        views.ijkSurface.setTransform(matrix)
    }

    private fun scheduleProgress() {
        val decor = activity.window?.decorView ?: return
        decor.removeCallbacks(progressRunnable)
        decor.post(progressRunnable)
    }

    private fun updateProgress() {
        val player = engine ?: return
        val views = attachViews() ?: return
        val total = player.duration.takeIf { it > 0L } ?: durationMs
        if (total > 0L) {
            if (dragging.not()) {
                views.seekBar.progress =
                    ((player.currentPosition.coerceAtLeast(0L) * 1000L) / total).toInt()
            }
            views.time.text =
                "${Format.clock(player.currentPosition.coerceAtLeast(0L) / 1000L)} / ${Format.clock(total / 1000L)}"
        }
        views.btnPlay.setImageResource(
            if (player.isPlaying) R.drawable.ic_player_pause else R.drawable.ic_player_play,
        )
        val now = SystemClock.elapsedRealtime()
        val position = player.currentPosition.coerceAtLeast(0L)
        if (position > lastPlaybackPositionMs + 250L) {
            lastPlaybackPositionMs = position
            lastPlaybackAdvanceAtMs = now
            // 不要一有进度就清零卡顿重试计数：弱网下每次重试都能播几秒再卡，
            // 清零等于重试上限永远用不完，会反复重取/切内核。稳定推进满 30 秒才清零。
            if (stallRetryBasePositionMs < 0L || position > stallRetryBasePositionMs + 30_000L) {
                stallRetryCount = 0
                stallRetryBasePositionMs = -1L
            }
        } else if (lastPlaybackAdvanceAtMs <= 0L) {
            lastPlaybackAdvanceAtMs = now
        }
        val stallThresholdMs = 15_000L
        val stalled =
            firstFrameRendered &&
                preparedCid != null &&
                playbackJob?.isActive != true &&
                dragging.not() &&
                player.playWhenReady &&
                player.playbackState == Player.STATE_BUFFERING &&
                now - lastPlaybackAdvanceAtMs >= stallThresholdMs
        if (stalled) scheduleStallRetry()
        views.coverPlay.visibility = if (player.isPlaying) View.GONE else View.VISIBLE
        views.loading.visibility =
            if (firstFrameRendered.not()) View.VISIBLE else if (player.playbackState == Player.STATE_BUFFERING) View.VISIBLE else View.GONE
        updateOsdLabels(views)
    }

    private fun scheduleStallRetry() {
        if (stallRetryJob?.isActive == true) return
        if (stallRetryCount >= 4) return
        val activeEngine = engine ?: return
        val position = activeEngine.currentPosition.coerceAtLeast(0L)
        stallRetryCount += 1
        if (stallRetryBasePositionMs < 0L) stallRetryBasePositionMs = position
        stallRetryJob =
            scope.launch {
                delay(800L)
                if (engine !== activeEngine) return@launch
                AppLog.w("InlinePlayer", "playback stalled position=$position retry=$stallRetryCount engine=${activeEngine.kind}")
                if (activeEngine is ExoPlayerEngine && stallRetryCount >= 2 && usingIjkFallback.not()) {
                    switchToIjkFallback(activeEngine)
                    return@launch
                }
                restartCurrentPlayable(position, lastAutoPlay)
                scheduleFirstFrameRetry(lastAutoPlay)
            }
    }

    private fun startInlineProgressReporting() {
        reportProgressJob?.cancel()
        if (lastAid == null || lastCid == null) return
        val token = reportToken
        reportProgressJob =
            scope.launch {
                delay(5_000L)
                while (isActive && token == reportToken) {
                    reportInlineProgress(force = false)
                    delay(15_000L)
                }
            }
    }

    private suspend fun reportInlineProgress(force: Boolean) {
        val aid = lastAid?.takeIf { it > 0L } ?: return
        val cid = lastCid?.takeIf { it > 0L } ?: return
        val activeEngine = engine ?: return
        if (BiliClient.cookies.hasSessData().not()) return
        if (BiliClient.cookies.getCookieValue("bili_jct").orEmpty().trim().isBlank()) return
        val progressSec = (activeEngine.currentPosition.coerceAtLeast(0L) / 1000L)
        val now = SystemClock.elapsedRealtime()
        if (force.not()) {
            if (now - lastReportAtMs < 14_000L) return
            if (progressSec == lastReportedProgressSec) return
        }
        runCatching {
            BiliApi.historyReport(aid = aid, cid = cid, progressSec = progressSec, platform = "android")
        }.onSuccess {
            lastReportAtMs = now
            lastReportedProgressSec = progressSec
            AppLog.d("InlinePlayer", "historyReport ok sec=$progressSec force=$force")
        }.onFailure {
            AppLog.w("InlinePlayer", "historyReport failed sec=$progressSec force=$force", it)
        }
    }

    private fun reportInlineProgressNow(reason: String) {
        val aid = lastAid?.takeIf { it > 0L } ?: return
        val cid = lastCid?.takeIf { it > 0L } ?: return
        val position = engine?.currentPosition?.coerceAtLeast(0L) ?: return
        scope.launch {
            runCatching {
                BiliApi.historyReport(
                    aid = aid,
                    cid = cid,
                    progressSec = position / 1000L,
                    platform = "android",
                )
            }.onFailure {
                AppLog.w("InlinePlayer", "historyReport flush failed reason=$reason", it)
            }
        }
    }

    private fun loadDanmaku(cid: Long, totalDurationMs: Long) {
        danmakuJob?.cancel()
        val views = headerAdapter.inlinePlayerViews() ?: return
        if (BiliClient.prefs.danmakuEnabled.not()) {
            views.danmakuView.setDanmakus(emptyList())
            views.danmakuView.visibility = View.GONE
            return
        }
        views.danmakuView.visibility = View.VISIBLE
        danmakuJob =
            scope.launch {
                val segmentCount =
                    ((totalDurationMs.coerceAtLeast(1L) / 360_000L) + 1L).toInt().coerceIn(1, 2)
                // 内嵌播放器没有独立的会话级设置，直接复用 App 全局弹幕配置，
                // 与全屏播放器保持同一套屏蔽规则（等级 / 关键词 / 正则 / 屏蔽用户）。
                val shield = buildInlineDanmakuShield()
                val all = ArrayList<Danmaku>()
                for (segment in 1..segmentCount) {
                    runCatching { BiliApi.dmSeg(cid, segment) }.getOrNull()?.let { list ->
                        all.addAll(if (shield == null) list else list.filter(shield::allow))
                    }
                }
                withContext(Dispatchers.Main) {
                    val current = headerAdapter.inlinePlayerViews() ?: return@withContext
                    AppLog.d("InlineDanmaku", "set cid=$cid loaded=${all.size}")
                    current.danmakuView.setDanmakus(all.sortedBy { it.timeMs })
                    current.danmakuView.notifySeek(engine?.currentPosition ?: 0L)
                }
            }
    }
    /** 用 App 全局弹幕配置构造内嵌播放器的屏蔽规则。 */
    private fun buildInlineDanmakuShield(): DanmakuShield {
        val prefs = BiliClient.prefs
        return DanmakuShield(
            allowScroll = prefs.danmakuAllowScroll,
            allowTop = prefs.danmakuAllowTop,
            allowBottom = prefs.danmakuAllowBottom,
            allowColor = prefs.danmakuAllowColor,
            allowSpecial = prefs.danmakuAllowSpecial,
            aiEnabled = prefs.danmakuAiShieldEnabled,
            aiLevel = prefs.danmakuAiShieldLevel,
            minLevel = prefs.danmakuMinLevel,
            keywords = DanmakuShieldLocalRules.mergeKeywords(local = prefs.danmakuLocalKeywords),
            regexes = DanmakuShieldLocalRules.compileRegexes(prefs.danmakuLocalRegexes),
            blockedUserMidHashes = prefs.danmakuBlockedMidHashes,
        )
    }

    /** 本地屏蔽规则变化后重新拉取并过滤当前内嵌弹幕。 */
    fun reloadDanmaku() {
        val cid = lastCid ?: return
        loadDanmaku(cid, durationMs)
    }

    private fun danmakuConfig(): DanmakuConfig {
        val prefs = BiliClient.prefs
        return DanmakuConfig(
            enabled = prefs.danmakuEnabled,
            opacity = prefs.danmakuOpacity,
            textSizeSp = prefs.danmakuTextSizeSp,
            fontWeight = DanmakuFontWeight.fromPrefValue(prefs.danmakuFontWeight),
            strokeWidthPx = prefs.danmakuStrokeWidthPx,
            speedLevel = prefs.danmakuSpeed,
            area = prefs.danmakuArea,
            laneDensity = DanmakuLaneDensity.fromPrefValue(prefs.danmakuLaneDensity),
            showHighLikeIcon = prefs.danmakuShowHighLikeIcon,
        )
    }

    private fun updateOsdLabels(views: InlinePlayerViews) {
        val player = engine
        views.btnVolume.text = "音量 ${((player?.volume ?: 1f) * 100f).roundToInt()}%"
        views.btnSpeed.text = formatSpeed(player?.playbackSpeed ?: 1f)
        views.btnDanmaku.text = if (BiliClient.prefs.danmakuEnabled) "弹幕开" else "弹幕关"
        views.btnQuality.text =
            "画质 ${InlinePlaybackQualityPolicy.shortQualityLabel(lastQualityLabel)}"
    }

    private fun formatSpeed(speed: Float): String =
        if (speed % 1f == 0f) "${speed.toInt()}x" else String.format(Locale.US, "%.2fx", speed)

    fun toggleDanmaku(): Boolean {
        val enabled = BiliClient.prefs.danmakuEnabled.not()
        BiliClient.prefs.danmakuEnabled = enabled
        val views = headerAdapter.inlinePlayerViews() ?: return false
        if (enabled) {
            views.danmakuView.visibility = View.VISIBLE
            lastCid?.let { loadDanmaku(it, durationMs) }
        } else {
            danmakuJob?.cancel()
            danmakuJob = null
            views.danmakuView.setDanmakus(emptyList())
            views.danmakuView.visibility = View.GONE
        }
        updateOsdLabels(views)
        AppToast.show(activity, if (enabled) "弹幕已开启" else "弹幕已关闭")
        return true
    }

    private fun showVolumePanel() {
        val player = engine ?: return
        val initial = (player.volume.coerceIn(0f, 1f) * 100f).roundToInt()
        AppPopup.custom(
            context = activity,
            title = "音量",
            cancelable = true,
            actions = listOf(PopupAction(role = PopupActionRole.POSITIVE, text = "关闭")),
            preferredActionRole = PopupActionRole.POSITIVE,
        ) { dialogContext ->
            val box = LinearLayout(dialogContext).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER_HORIZONTAL
                val pad = (20f * resources.displayMetrics.density).roundToInt()
                setPadding(pad, pad / 2, pad, pad / 2)
            }
            val label = TextView(dialogContext).apply {
                text = "音量 $initial%"
                textSize = 16f
                gravity = Gravity.CENTER
            }
            val seekBar = SeekBar(dialogContext).apply {
                max = 100
                progress = initial
                setOnSeekBarChangeListener(
                    object : SeekBar.OnSeekBarChangeListener {
                        override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                            player.volume = progress.coerceIn(0, 100) / 100f
                            label.text = "音量 ${progress.coerceIn(0, 100)}%"
                            attachedViews?.let { updateOsdLabels(it) }
                        }

                        override fun onStartTrackingTouch(seekBar: SeekBar?) = Unit
                        override fun onStopTrackingTouch(seekBar: SeekBar?) = Unit
                    },
                )
            }
            box.addView(label, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
            box.addView(seekBar, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
            box
        }
    }

    private fun showSpeedPicker() {
        val player = engine ?: return
        val speeds = listOf(0.5f, 0.75f, 1f, 1.25f, 1.5f, 2f)
        val current = player.playbackSpeed
        val checked = speeds.indexOfFirst { kotlin.math.abs(it - current) < 0.01f }.takeIf { it >= 0 } ?: 2
        AppPopup.singleChoice(
            context = activity,
            title = "播放倍速",
            items = speeds.map { formatSpeed(it) },
            checkedIndex = checked,
        ) { index, _ ->
            val speed = speeds.getOrNull(index) ?: return@singleChoice
            player.setPlaybackSpeed(speed)
            // 与全屏一致写回倍速记忆，移交/重进后倍速不丢。
            BiliClient.prefs.playerSpeed = speed
            updateProgress()
            AppToast.show(activity, "播放速度：${formatSpeed(speed)}")
        }
    }

    private fun showVideoStatsPanel() {
        var statsText: TextView? = null
        val refresh = object : Runnable {
            override fun run() {
                val textView = statsText ?: return
                textView.text = buildVideoStatsText()
                textView.postDelayed(this, 500L)
            }
        }
        AppPopup.custom(
            context = activity,
            title = "视频数据",
            cancelable = true,
            actions = listOf(PopupAction(role = PopupActionRole.POSITIVE, text = "关闭")),
            preferredActionRole = PopupActionRole.POSITIVE,
            onModalAttached = { statsText?.post(refresh) },
            onDismiss = { statsText?.removeCallbacks(refresh) },
        ) { dialogContext ->
            TextView(dialogContext).apply {
                typeface = Typeface.MONOSPACE
                textSize = 12f
                setTextIsSelectable(true)
                val pad = (20f * resources.displayMetrics.density).roundToInt()
                setPadding(pad, pad / 2, pad, pad / 2)
                text = buildVideoStatsText()
                statsText = this
            }
        }
    }

    private fun buildVideoStatsText(): String {
        val player = engine
        val width = lastVideoTrack?.info?.width ?: 0
        val height = lastVideoTrack?.info?.height ?: 0
        val resolution = if (width > 0 && height > 0) "${width}x${height}" else lastResolutionText
        val codec = lastCodecText.ifBlank { "未知" }
        val state = when (player?.playbackState) {
            Player.STATE_BUFFERING -> "缓冲中"
            Player.STATE_READY -> if (player.isPlaying) "播放中" else "就绪/暂停"
            Player.STATE_ENDED -> "播放结束"
            Player.STATE_IDLE -> "空闲"
            else -> "未知"
        }
        val total = player?.duration?.takeIf { it > 0L } ?: durationMs
        val current = player?.currentPosition?.coerceAtLeast(0L) ?: 0L
        val buffered = player?.bufferedPosition?.coerceAtLeast(0L) ?: 0L
        val bufferedPercent =
            player?.bufferedPosition?.takeIf { it > 0L }?.let { bp ->
                val total = player.duration
                if (total > 0L) ((bp * 100L) / total).toInt().coerceIn(0, 100) else 0
            } ?: 0
        val host = candidateUrls.firstOrNull()
            ?.let { runCatching { java.net.URI(it).host }.getOrNull() }
            ?.takeIf { it.isNotBlank() }
            ?: "未知"
        val hardware = if (lastHasHardwareAvc) "是" else "否"
        val speed = player?.playbackSpeed ?: 1f
        val volume = ((player?.volume ?: 1f) * 100f).roundToInt()
        return buildString {
            appendLine("分辨率：$resolution")
            appendLine("编码：$codec")
            appendLine("帧率：${lastFrameRateText}")
            appendLine("状态：$state")
            appendLine("当前/总时长：${Format.clock(current / 1000L)} / ${Format.clock(total / 1000L)}")
            appendLine("缓冲位置：${Format.clock(buffered / 1000L)}")
            appendLine("缓冲进度：$bufferedPercent%")
            appendLine("画质：${InlinePlaybackQualityPolicy.shortQualityLabel(lastQualityLabel)} (qn=$lastPlaybackQn)")
            appendLine("硬件 AVC：$hardware")
            appendLine("倍速：${formatSpeed(speed)}")
            appendLine("音量：$volume%")
            append("CDN：$host")
        }
    }

    private fun showLoading(show: Boolean) {
        headerAdapter.inlinePlayerViews()?.loading?.visibility =
            if (show) View.VISIBLE else View.GONE
    }
    private fun buildInlinePlayable(
        video: VideoTrack?,
        audio: blbl.cat3399.core.api.video.AudioTrack?,
        progressive: blbl.cat3399.core.api.video.VideoProgressiveStream?,
    ): Playable? {
        if (video != null) {
            val videoInfo = dashTrackInfoOf(video.info) ?: return null
            val videoUrls = video.urls.map { it.trim() }.filter { it.isNotBlank() }.distinct()
            if (videoUrls.isEmpty()) return null
            val representation =
                Playable.DashVideoRepresentation(
                    videoUrl = videoUrls.first(),
                    videoUrlCandidates = videoUrls,
                    videoMediaRequestProfile = video.mediaRequestProfile,
                    videoTrackInfo = videoInfo,
                    qn = video.qn,
                    codecid = video.codecid,
                    isDolbyVision = video.isDolbyVision,
                )
            if (audio != null) {
                val audioInfo = dashTrackInfoOf(audio.info) ?: return null
                val audioUrls = audio.urls.map { it.trim() }.filter { it.isNotBlank() }.distinct()
                if (audioUrls.isEmpty()) return null
                return Playable.Dash(
                    videoUrl = videoUrls.first(),
                    audioUrl = audioUrls.first(),
                    videoUrlCandidates = videoUrls,
                    audioUrlCandidates = audioUrls,
                    videoMediaRequestProfile = video.mediaRequestProfile,
                    audioMediaRequestProfile = audio.mediaRequestProfile,
                    videoTrackInfo = videoInfo,
                    audioTrackInfo = audioInfo,
                    qn = video.qn,
                    codecid = video.codecid,
                    audioId = audio.id,
                    audioKind =
                        when (audio.kind) {
                            blbl.cat3399.core.api.video.VideoAudioKind.DOLBY -> DashAudioKind.DOLBY
                            blbl.cat3399.core.api.video.VideoAudioKind.FLAC -> DashAudioKind.FLAC
                            else -> DashAudioKind.NORMAL
                        },
                    isDolbyVision = video.isDolbyVision,
                    videoRepresentations = listOf(representation),
                )
            }
            return Playable.VideoOnly(
                videoUrl = videoUrls.first(),
                videoUrlCandidates = videoUrls,
                videoMediaRequestProfile = video.mediaRequestProfile,
                qn = video.qn,
                codecid = video.codecid,
                isDolbyVision = video.isDolbyVision,
            )
        }
        if (progressive != null) {
            val urls = progressive.urls.map { it.trim() }.filter { it.isNotBlank() }.distinct()
            if (urls.isNotEmpty()) {
                return Playable.Progressive(
                    url = urls.first(),
                    urlCandidates = urls,
                    mediaRequestProfile = progressive.mediaRequestProfile,
                )
            }
        }
        return null
    }

    private fun dashTrackInfoOf(info: blbl.cat3399.core.api.video.VideoTrackInfo): DashTrackInfo? {
        val base = info.segmentBase ?: return null
        return DashTrackInfo(
            mimeType = info.mimeType,
            codecs = info.codecs,
            bandwidth = info.bandwidth,
            width = info.width,
            height = info.height,
            frameRate = info.frameRate,
            segmentBase = DashSegmentBase(initialization = base.initialization, indexRange = base.indexRange),
        )
    }


}
