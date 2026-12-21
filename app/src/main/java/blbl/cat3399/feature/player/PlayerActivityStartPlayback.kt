package blbl.cat3399.feature.player

import android.content.Intent
import android.net.Uri
import android.view.View
import androidx.lifecycle.lifecycleScope
import androidx.media3.common.Player
import blbl.cat3399.core.api.BiliApi
import blbl.cat3399.core.api.video.VideoDetail
import blbl.cat3399.core.api.video.VideoPlayStream
import blbl.cat3399.core.ui.AppToast
import blbl.cat3399.core.log.AppLog
import blbl.cat3399.core.model.BangumiEpisode
import blbl.cat3399.core.model.BangumiSeasonDetail
import blbl.cat3399.core.model.VideoCard
import blbl.cat3399.core.net.BiliClient
import blbl.cat3399.core.util.parseBangumiRedirectUrl
import blbl.cat3399.core.util.pgcAccessBadgeTextOf
import blbl.cat3399.feature.my.BangumiDetailActivity
import blbl.cat3399.feature.player.engine.BlblPlayerEngine
import blbl.cat3399.feature.player.engine.ExoPlayerEngine
import blbl.cat3399.feature.player.engine.PlayerEngineKind
import blbl.cat3399.feature.player.engine.PlaybackSource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import blbl.cat3399.core.api.BiliApiException
import blbl.cat3399.core.prefs.AppPrefs
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicBoolean

private const val RISK_CONTROL_USER_HINT = "当前账号可能被风控,请尽量联系开发者!"
private const val STARTUP_ENHANCEMENT_FIRST_FRAME_POLL_COUNT = 600
private const val STARTUP_ENHANCEMENT_FIRST_FRAME_POLL_MS = 50L
internal const val PLAYBACK_ENDED_HINT = "播放结束 · 按确认重播"
private val riskControlUserHintShown = AtomicBoolean(false)

internal data class VodPageDuration(
    val cid: Long,
    val durationSec: Long,
)

internal fun resolveCurrentVodDurationMs(
    viewDurationSec: Long?,
    pageDurations: List<VodPageDuration>,
    cid: Long,
): Long? {
    val pageDuration =
        cid.takeIf { it > 0L }?.let { safeCid ->
            pageDurations.firstOrNull { it.cid == safeCid }?.durationSec
        }?.takeIf { it > 0L }
    if (pageDuration != null) return pageDuration * 1000L

    val onlyPageDuration = pageDurations.singleOrNull()?.durationSec?.takeIf { it > 0L }
    if (onlyPageDuration != null) return onlyPageDuration * 1000L

    if (pageDurations.size > 1) return null
    return viewDurationSec?.takeIf { it > 0L }?.times(1000L)
}

private suspend fun <T> runSuspendCatchingNonCancellation(block: suspend () -> T): Result<T> =
    try {
        Result.success(block())
    } catch (throwable: Throwable) {
        if (throwable is CancellationException) throw throwable
        Result.failure(throwable)
    }

private fun PlayerActivity.startPlaybackFailureMessage(throwable: Throwable): String {
    val apiError = throwable as? BiliApiException
    return when {
        apiError?.apiCode == -404 -> "当前视频暂时无法播放（接口返回 -404）"
        !throwable.message.isNullOrBlank() -> "加载播放信息失败：${throwable.message}"
        else -> "加载播放信息失败：未知错误"
    }
}

private fun PlayerActivity.finishAfterStartPlaybackFailure(throwable: Throwable) {
    if (!handlePlayUrlErrorIfNeeded(throwable)) {
        AppToast.showLong(this, startPlaybackFailureMessage(throwable))
    }
    if (!isFinishing) finish()
}

private fun resolveCurrentVodDurationMsFromDetail(detail: VideoDetail, cid: Long): Long? {
    val pageDurations =
        detail.pages.mapNotNull { page ->
            val durationSec = page.durationSec?.toLong()?.takeIf { it > 0L } ?: return@mapNotNull null
            VodPageDuration(cid = page.cid, durationSec = durationSec)
        }
    val viewDurationSec = detail.durationSec?.takeIf { it > 0L }
    return resolveCurrentVodDurationMs(
        viewDurationSec = viewDurationSec,
        pageDurations = pageDurations,
        cid = cid,
    )
}

private fun PlayerActivity.showPlaybackTitleHintIfFullscreen(rawTitle: String?): Boolean {
    if (osdMode != PlayerActivity.OsdMode.Hidden) return false
    val fallbackTitle =
        binding.tvTitle.text
            ?.toString()
            ?.trim()
            ?.takeIf { it.isNotBlank() && it != "-" }
            ?: currentMainTitle?.trim()?.takeIf { it.isNotBlank() && it != "-" }
            ?: return false
    val title = formatAutoNextHintTitle(rawTitle, fallbackTitle = fallbackTitle)
    showSeekHint("正在播放 $title", hold = false, hideDelayMs = PlayerActivity.PLAYBACK_TITLE_HINT_HIDE_DELAY_MS)
    return true
}

private suspend fun PlayerActivity.awaitFirstFrameForStartupEnhancements(
    engine: BlblPlayerEngine,
    playbackToken: Int,
): Boolean {
    trace?.log("enhance:awaitFirstFrame")
    repeat(STARTUP_ENHANCEMENT_FIRST_FRAME_POLL_COUNT) {
        if (playbackToken != autoResumeToken || player !== engine) return false
        if (traceFirstFrameLogged) return true
        delay(STARTUP_ENHANCEMENT_FIRST_FRAME_POLL_MS)
    }
    trace?.log("enhance:skip", "reason=first_frame_timeout")
    return false
}

private fun PlayerActivity.startPostFirstFrameEnhancements(
    engine: BlblPlayerEngine,
    playbackToken: Int,
    bvid: String,
    cid: Long,
) {
    startupEnhancementJob?.cancel()
    startupEnhancementJob =
        lifecycleScope.launch {
            try {
                if (!awaitFirstFrameForStartupEnhancements(engine, playbackToken)) return@launch
                trace?.log("enhance:start")
                val subtitleSkipReason =
                    when {
                        !engine.capabilities.subtitlesSupported -> "unsupported"
                        subtitleAvailabilityKnown -> "already_known"
                        else -> "defer_until_requested"
                    }
                trace?.log("subtitle:skip", "reason=$subtitleSkipReason")
                loadVideoShotAfterFirstFrame(bvid = bvid, cid = cid, playbackToken = playbackToken)
                trace?.log("enhance:done")
            } catch (throwable: Throwable) {
                if (throwable is CancellationException) throw throwable
                AppLog.w("Player", "startup enhancement failed bvid=$bvid cid=$cid", throwable)
            }
        }
}

private suspend fun PlayerActivity.loadVideoShotAfterFirstFrame(
    bvid: String,
    cid: Long,
    playbackToken: Int,
) {
    if (BiliClient.prefs.playerVideoShotPreviewSize == AppPrefs.PLAYER_VIDEOSHOT_PREVIEW_SIZE_OFF) {
        trace?.log("videoShot:skip", "reason=pref_off")
        return
    }
    trace?.log("videoShot:start")
    val result =
        withContext(Dispatchers.IO) {
            runCatching {
                BiliApi.videoShot(
                    bvid = bvid,
                    cid = cid,
                    needJsonArrayIndex = true,
                ).let { VideoShot.fromVideoShot(it) }
            }.onFailure { t ->
                AppLog.w("Player", "load videoShot failed bvid=$bvid cid=$cid", t)
            }.getOrNull()
        }
    if (playbackToken != autoResumeToken || currentBvid != bvid || currentCid != cid) {
        trace?.log("videoShot:skip", "reason=stale")
        return
    }
    currentVideoShot = result
    videoShotImageCache = if (result != null) VideoShotImageCache() else null
    trace?.log("videoShot:done", "ok=${result != null}")
}

internal fun PlayerActivity.resetPlaybackStateForNewMedia(
    engine: BlblPlayerEngine,
    preservePartsList: Boolean,
    preserveAdoptedEngine: Boolean = false,
) {
    cancelPlayUrlAutoRefresh(reason = "new_media")
    traceFirstFrameLogged = false
    startupEnhancementJob?.cancel()
    startupEnhancementJob = null
    subtitleLoadJob?.cancel()
    subtitleLoadJob = null
    currentVideoDetail = null
    subtitleAvailabilityKnown = false
    subtitleAvailable = false
    subtitleConfig = null
    subtitleItems = emptyList()
    lastAvailableQns = emptyList()
    lastAvailableAudioIds = emptyList()
    session = session.copy(actualQn = 0)
    session = session.copy(actualAudioId = 0)
    currentViewDurationMs = null
    debug.reset()
    clearKeySeekPending()
    cancelDeferredKeySeekPreview()
    holdScrubPreviewPosMs = null
    scrubbing = false
    resetBufferingOverlayState()
    subtitleAvailabilityKnown = false
    subtitleAvailable = false
    subtitleConfig = null
    subtitleItems = emptyList()
    setUpQuickCardOwner(mid = 0L, name = null, avatar = null, followed = null)
    danmakuShield = null
    cancelDanmakuLoading(reason = "new_media")
    danmakuLoadedSegments.clear()
    danmakuSegmentItems.clear()
    binding.danmakuView.setDanmakus(emptyList())
    binding.danmakuView.notifySeek(0L)

    likeActionJob?.cancel()
    likeActionJob = null
    coinActionJob?.cancel()
    coinActionJob = null
    favDialogJob?.cancel()
    favDialogJob = null
    favApplyJob?.cancel()
    favApplyJob = null
    tripleActionJob?.cancel()
    tripleActionJob = null
    cancelLikeButtonHoldGesture(resetTriggered = true)
    socialStateFetchJob?.cancel()
    socialStateFetchJob = null
    socialStateFetchToken++
    actionLiked = false
    actionCoinCount = 0
    actionFavored = false
    updateActionButtonsUi()

    if (!preservePartsList) {
        partsListFetchJob?.cancel()
        partsListFetchJob = null
        partsListLoadMoreJob?.cancel()
        partsListLoadMoreJob = null
        partsListLoadMoreCallbacks.clear()
        partsListFetchToken++
        partsListSource = null
        partsListItems = emptyList()
        partsListUiCards = emptyList()
        partsListIndex = -1
        partsListContinuation = null
    }

    relatedVideosFetchJob?.cancel()
    relatedVideosFetchJob = null
    relatedVideosFetchToken++
    relatedVideosCache = null
    resetPlayerInfoPanelState()

    videoCommentsController?.resetForMedia()

    currentVideoShot = null
    videoShotFetchJob?.cancel()
    videoShotFetchJob = null
    videoShotImageCache?.clear()
    videoShotImageCache = null
    currentVideoContentWidth = null
    currentVideoContentHeight = null
    binding.videoShotPreview.spriteFrame = null
    binding.videoShotPreview.resetContentAspectRatio()
    hideVideoShotPreviewNow()

    binding.settingsPanel.visibility = View.GONE
    binding.commentsPanel.visibility = View.GONE
    binding.playerInfoPanel.visibility = View.GONE
    hideBottomCardPanel(finalizeOverlaySession = false)
    hideSponsorSubmitPanel(restorePlayback = false)
    menuRevealedPanelSessionActive = false
    val commentViews = binding.videoCommentsPanelContent()
    commentViews.recyclerComments.visibility = View.VISIBLE
    commentViews.recyclerCommentThread.visibility = View.GONE
    commentViews.rowCommentSort.visibility = View.VISIBLE
    commentViews.tvCommentsHint.visibility = View.GONE

    playbackConstraints = PlaybackConstraints()
    decodeFallbackAttemptCount = 0
    // 弱网恢复状态按视频重置：上一条视频的降档上限/恢复计数不能带进新视频。
    stallRecoveryAttempt = 0
    stallRecoveryLastAtMs = 0L
    networkRecoveryAttempt = 0
    networkRecoveryLastAtMs = 0L
    stallDowngradeCapQn = 0
    lastPickedDash = null
    seamlessQualitySwitchDisabledForPlayback = false
    pendingResolutionSuccessHintQn = null
    // 移交接管的引擎不能 stop：stop 后引擎回 IDLE，后面免 setSource 续播路径又跳过
    // prepare，只设 playWhenReady 永远播不起来（自动全屏不能播放的根因）。
    // 源不一致时后面会 setSource+prepare 重设，不需要先 stop。
    if (!preserveAdoptedEngine) {
        engine.stop()
    }
    (engine as? ExoPlayerEngine)?.exoPlayer?.let { applySubtitleEnabled(it) }
    applyPlaybackMode(engine)
    updateSubtitleButton()
    updateDanmakuButton()
    updateUpButton()
    (binding.recyclerSettings.adapter as? PlayerSettingsAdapter)?.let { refreshSettings(it) }
}

internal fun PlayerActivity.startPlayback(
    bvid: String?,
    cidExtra: Long?,
    epIdExtra: Long?,
    aidExtra: Long?,
    seasonIdExtra: Long? = null,
    initialTitle: String?,
    startedFromList: PlayerVideoListKind? = null,
    showTitleHint: Boolean = false,
) {
    val engine = player ?: return
    val pendingSeekMs = pendingStartPositionMs
    val pendingPlayWhenReady = pendingStartPlayWhenReady
    pendingStartPositionMs = null
    pendingStartPlayWhenReady = null
    // 移交上下文只对首次 startPlayback 有效，消费掉避免切集后误判免加载。
    val handoff = adoptedHandoff
    adoptedHandoff = null
    val prevBvid = currentBvid.trim()
    val prevAid = currentAid?.takeIf { it > 0 }
    val safeBvid = bvid?.trim().orEmpty()
    val safeAid = aidExtra?.takeIf { it > 0 }
    val startFromList = startedFromList
    if (safeBvid.isBlank() && safeAid == null) return

    clearPlaybackEndedHint()
    val sameMedia =
        (safeBvid.isNotBlank() && safeBvid == prevBvid) ||
            (safeBvid.isBlank() && safeAid != null && safeAid == prevAid)
    if (!sameMedia) {
        currentMainTitle = null
    }

    cancelPendingAutoResume(reason = "new_media")
    autoResumeToken++
    autoResumeCancelledByUser = false
    clearAutoNextState(reason = "new_media", resetUserCancellation = true)
    cancelPendingAutoSkip(reason = "new_media", markIgnored = false)
    autoSkipFetchJob?.cancel()
    autoSkipFetchJob = null
    autoSkipSegments = emptyList()
    autoSkipHandledSegmentIds.clear()
    autoSkipPending = null
    binding.seekProgress.clearSegments()
    binding.progressPersistentBottom.clearSegments()
    autoSkipMarkersDirty = true
    autoSkipMarkersDurationMs = -1L
    autoSkipMarkersShown = false
    autoSkipToken++
    stopReportProgressLoop(flush = false, reason = "new_media")
    reportToken++
    lastReportAtMs = 0L
    lastReportedProgressSec = -1L

    loadJob?.cancel()
    loadJob = null

    currentBvid = safeBvid
    currentEpId = epIdExtra
    currentAid = safeAid
    currentSeasonId =
        seasonIdExtra?.takeIf { it > 0L }
            ?: parseBangumiSeasonIdFromSource(pageListSource)
    currentCid = -1L
    currentVideoIsPortrait = null
    if (isPgcLikePlayback()) {
        session = session.copy(preferredQn = BiliClient.prefs.playerPreferredQnPgc, targetQn = 0)
    }

    trace =
        PlayerActivity.PlaybackTrace(
            buildString {
                val token = safeBvid.takeLast(8).ifBlank { safeAid?.toString(16) ?: "unknown" }
                append(token)
                append('-')
                append((System.currentTimeMillis() and 0xFFFF).toString(16))
            },
    )

    binding.tvOnline.text = "-人正在观看"
    binding.tvViewCount.text = "-"
    binding.llViewMeta.visibility = View.VISIBLE
    binding.tvPubdate.text = ""
    binding.tvPubdate.visibility = View.GONE
    resetPlaybackStateForNewMedia(
        engine = engine,
        preservePartsList = startFromList == PlayerVideoListKind.PARTS,
        preserveAdoptedEngine = handoff != null,
    )
    updateTopTitleUi(placeholder = initialTitle)
    var titleHintShown = false
    if (showTitleHint) {
        titleHintShown = showPlaybackTitleHintIfFullscreen(initialTitle)
    }

    updatePlaylistControls()
    maybeWarmUpAutoNextTarget()

    val handler =
        playbackUncaughtHandler
            ?: CoroutineExceptionHandler { _, throwable ->
                AppLog.e("Player", "uncaught", throwable)
                AppToast.showLong(this@startPlayback, "播放失败：${throwable.message}")
                finish()
            }

    loadJob =
        lifecycleScope.launch(handler) {
            val startupJobs = mutableListOf<Job>()
            try {
                trace?.log("view:start")
                // playurl 只需要 bvid/cid，cid 已知时与详情请求并行发，不要串行等详情回来
                // 才开始请求播放地址——详情慢一点，起播就整体慢一截。
                // 竖屏单独清晰度与普通不同时保持串行：挑选清晰度依赖详情里的方向信息，
                // 并行可能在方向确定前就按普通偏好挑完。
                val earlyPlayJob =
                    if (cidExtra != null && cidExtra > 0L && epIdExtra == null && safeBvid.isNotBlank() &&
                        BiliClient.prefs.playerPreferredQnPortrait == BiliClient.prefs.playerPreferredQn
                    ) {
                        async {
                            runSuspendCatchingNonCancellation {
                                val (qn, fnval) = playUrlParamsForSession()
                                trace?.log("playurl:start", "qn=$qn fnval=$fnval early=1")
                                playbackConstraints = PlaybackConstraints()
                                decodeFallbackAttemptCount = 0
                                lastPickedDash = null
                                loadPlayableWithTryLookFallback(
                                    bvid = safeBvid,
                                    aid = safeAid,
                                    cid = cidExtra,
                                    epId = null,
                                    qn = qn,
                                    fnval = fnval,
                                    constraints = playbackConstraints,
                                ).also { trace?.log("playurl:done", "early=1") }
                            }
                        }.also(startupJobs::add)
                    } else {
                        null
                    }
                val detailJob =
                    async(Dispatchers.IO) {
                        runCatching {
                            if (safeBvid.isNotBlank()) {
                                BiliApi.videoDetail(safeBvid)
                            } else {
                                BiliApi.videoDetail(safeAid ?: 0L)
                            }
                        }.getOrNull()
                    }
                val detail = detailJob.await() ?: error("view detail missing")
                currentVideoDetail = detail
                val chapterCid = currentCid.takeIf { it > 0L } ?: detail.pages.firstOrNull()?.cid ?: 0L
                loadVideoChapters(bvid = safeBvid.ifBlank { detail.bvid.orEmpty() }, cid = chapterCid)
                trace?.log("view:done")

                val bangumiRedirect = parseBangumiRedirectUrl(detail.redirectUrl.orEmpty())
                val isAlreadyPgc =
                    currentEpId != null ||
                        pageListSource?.trim().orEmpty().startsWith("Bangumi:")
                if (bangumiRedirect != null && !isAlreadyPgc) {
                    // 并行预发的 playurl 对番剧重定向无用，取消掉避免白占请求与回调。
                    earlyPlayJob?.cancel()
                    startActivity(
                        Intent(this@startPlayback, BangumiDetailActivity::class.java)
                            .putExtra(BangumiDetailActivity.EXTRA_IS_DRAMA, false)
                            .apply {
                                bangumiRedirect.epId?.let { epId ->
                                    putExtra(BangumiDetailActivity.EXTRA_EP_ID, epId)
                                    putExtra(BangumiDetailActivity.EXTRA_CONTINUE_EP_ID, epId)
                                }
                                bangumiRedirect.seasonId?.let { seasonId ->
                                    putExtra(BangumiDetailActivity.EXTRA_SEASON_ID, seasonId)
                                }
                            },
                    )
                    finish()
                    return@launch
                }

                detail.title?.trim()?.takeIf { it.isNotBlank() }?.let { currentMainTitle = it }
                updateTopTitleUi(placeholder = initialTitle)
                if (showTitleHint && !titleHintShown) {
                    titleHintShown = showPlaybackTitleHintIfFullscreen(initialTitle ?: currentMainTitle)
                }
                applyUpInfo(detail)
                applyTitleMeta(detail)
                applyPlayerInfoVideoDetail(detail)

                val resolvedBvid =
                    detail.bvid.trim().takeIf { it.isNotBlank() }
                        ?: safeBvid
                if (resolvedBvid.isNotBlank()) currentBvid = resolvedBvid

                val cid = cidExtra ?: detail.cid?.takeIf { it > 0 } ?: error("cid missing")
                val aid = detail.aid?.takeIf { it > 0 }
                currentAid = currentAid ?: aid ?: safeAid
                currentCid = cid
                currentViewDurationMs = resolveCurrentVodDurationMsFromDetail(detail = detail, cid = cid)
                refreshActionButtonStatesFromServer(bvid = resolvedBvid, aid = currentAid)
                if (isCommentsPanelVisible() && !isCommentThreadVisible()) ensureCommentsLoaded()
                AppLog.i("Player", "start bvid=$resolvedBvid cid=$cid")
                trace?.log("cid:resolved", "cid=$cid aid=${aid ?: -1} duration=${currentViewDurationMs ?: -1}ms")

                if (startFromList != PlayerVideoListKind.PARTS || partsListItems.isEmpty() || partsListIndex !in partsListItems.indices) {
                    refreshPartsListFromDetail(detail, bvid = resolvedBvid)
                    updateTopTitleUi(placeholder = initialTitle)
                    if (showTitleHint && !titleHintShown) {
                        titleHintShown = showPlaybackTitleHintIfFullscreen(initialTitle ?: currentMainTitle)
                    }
                }
                if (startFromList == PlayerVideoListKind.PAGE) {
                    updatePageListIndexForCurrentMedia(bvid = resolvedBvid, aid = currentAid, cid = cid)
                }
                updatePlaylistControls()
                refreshPlayerInfoPanelContent()
                syncPlayerInfoPanelVisibility()

                requestOnlineWatchingText(bvid = resolvedBvid, cid = cid)
                applyPerVideoPreferredQn(detail, cid = cid)

                val playJob =
                    earlyPlayJob
                        ?: async {
                            runSuspendCatchingNonCancellation {
                                val (qn, fnval) = playUrlParamsForSession()
                                trace?.log("playurl:start", "qn=$qn fnval=$fnval")
                                playbackConstraints = PlaybackConstraints()
                                decodeFallbackAttemptCount = 0
                                lastPickedDash = null
                                loadPlayableWithTryLookFallback(
                                    bvid = resolvedBvid,
                                    aid = currentAid,
                                    cid = cid,
                                    epId = currentEpId,
                                    qn = qn,
                                    fnval = fnval,
                                    constraints = playbackConstraints,
                                ).also { trace?.log("playurl:done") }
                            }
                        }.also(startupJobs::add)
                val dmJob =
                    async(Dispatchers.IO) {
                        trace?.log("danmakuMeta:start")
                        prepareDanmakuMeta(cid, currentAid ?: aid, trace)
                            .also { trace?.log("danmakuMeta:done", "segTotal=${it.segmentTotal} segMs=${it.segmentSizeMs}") }
                    }.also(startupJobs::add)
                val subtitleSupported = engine.capabilities.subtitlesSupported
                val subJob =
                    if (subtitleSupported && session.subtitleEnabled) {
                        async(Dispatchers.IO) {
                            trace?.log("subtitle:start", "reason=start_enabled")
                            prepareSubtitleConfig(detail, resolvedBvid, cid, currentAid, trace)
                                .also { trace?.log("subtitle:done", "reason=start_enabled ok=${it != null}") }
                        }
                            .also(startupJobs::add)
                    } else {
                        null
                    }

                trace?.log("playurl:await")
                val (playStream, playable) = playJob.await().getOrThrow()
                trace?.log("playurl:awaitDone")
                playStream.durationMs?.let { durationMs ->
                    currentViewDurationMs = durationMs
                    trace?.log("duration:playurl", "duration=${durationMs}ms")
                }
                showRiskControlBypassHintIfNeeded(playStream)
                val initialResume =
                    if (pendingSeekMs == null) {
                        resolveInitialAutoResume(
                            playStream = playStream,
                            bvid = resolvedBvid,
                            cid = cid,
                            playbackToken = autoResumeToken,
                        )
                    } else {
                        null
                    }
                val initialPositionMs = pendingSeekMs?.coerceAtLeast(0L) ?: initialResume?.positionMs
                trace?.log(
                    "player:initialPosition",
                    "position=${initialPositionMs ?: -1L}ms source=${initialResume?.source ?: if (pendingSeekMs != null) "engine_switch" else "none"}",
                )
                lastAvailableQns = parseDashVideoQnList(playStream)
                lastAvailableAudioIds = parseDashAudioIdList(playStream, constraints = playbackConstraints)
                logPlayUrlTrackSummary(source = "start", stream = playStream, constraints = playbackConstraints)
                if (subtitleSupported && session.subtitleEnabled) {
                    trace?.log("subtitle:await", "reason=start_enabled")
                    // 字幕配置不能无限期阻塞起播：超时就先无字幕起播，
                    // 否则字幕接口慢时全屏长时间黑屏转圈，看起来像不会自动播放。
                    subtitleConfig =
                        subJob?.let { job ->
                            kotlinx.coroutines.withTimeoutOrNull(2_500L) { job.await() }
                        }
                    trace?.log("subtitle:awaitDone", "reason=start_enabled ok=${subtitleConfig != null}")
                    subtitleAvailabilityKnown = true
                    subtitleAvailable = subtitleConfig != null
                } else if (!subtitleSupported) {
                    subtitleConfig = null
                    subtitleAvailabilityKnown = true
                    subtitleAvailable = false
                }
                (binding.recyclerSettings.adapter as? PlayerSettingsAdapter)?.let { refreshSettings(it) }
                // 元数据回来后再刷一次 OSD 按钮可见性：接管移交时画面先续播、
                // 元数据后到，清晰度/字幕等按钮不能停留在元数据未就绪时的状态。
                applyOsdButtonsVisibility()
                (engine as? ExoPlayerEngine)?.exoPlayer?.let { applySubtitleEnabled(it) }

                trace?.log("player:setSource:start", "kind=${engine.kind.prefValue}")
                if (engine.kind == PlayerEngineKind.IjkPlayer && playable !is Playable.Dash) {
                    startupJobs.forEach { it.cancel() }
                    AppToast.showLong(this@startPlayback, "IjkPlayer 内核仅支持 DASH（音视频分离）流，请切回 ExoPlayer")
                    return@launch
                }
                // 移交接管且媒体源与小窗一致（同 cid/清晰度/编码/音频轨、无字幕要挂）时，
                // 引擎里已经是这个源且缓冲还在，跳过 setSource+prepare 直接续播；
                // 不一致（全屏偏好更高清晰度、要挂字幕等）仍在同一引擎上重设源，靠共享缓存加速。
                val reuseAdoptedSource =
                    handoff != null &&
                        handoff.cid == cid &&
                        subtitleConfig == null &&
                        when (playable) {
                            is Playable.Dash ->
                                playable.qn == handoff.qn &&
                                    playable.codecid == handoff.codecid &&
                                    playable.audioId == handoff.audioId
                            is Playable.VideoOnly ->
                                playable.qn == handoff.qn && playable.codecid == handoff.codecid
                            is Playable.Progressive -> handoff.qn == 0
                        }
                if (reuseAdoptedSource) {
                    trace?.log(
                        "player:handoffReuseSource",
                        "cid=$cid qn=${handoff?.qn} pos=${engine.currentPosition} buffered=${engine.bufferedPosition}",
                    )
                }
                // 接管移交引擎时进度以引擎当前位置为准：initialPositionMs 是点全屏瞬间的
                // 小窗进度，元数据请求期间引擎一直在播（自动全屏早期移交时甚至还没 seek
                // 到续播点），拿旧值 setSource/seek 会把进度倒回几秒，小窗与全屏就此不同步。
                val effectiveInitialPositionMs =
                    if (handoff != null) engine.currentPosition.coerceAtLeast(0L) else initialPositionMs
                when (playable) {
                    is Playable.Dash -> {
                        lastPickedDash = playable
                        debug.cdnHost = runCatching { Uri.parse(playable.videoUrl).host }.getOrNull()
                        logPickedPlayable(source = "start", playable = playable)
                        if (!reuseAdoptedSource) {
                            engine.setSource(
                                PlaybackSource.Vod(
                                    playable = playable,
                                    subtitle = subtitleConfig,
                                    durationMs = currentViewDurationMs,
                                    initialPositionMs = effectiveInitialPositionMs,
                                    seamlessQualitySwitchEnabled = session.seamlessQualitySwitchEnabled && !seamlessQualitySwitchDisabledForPlayback,
                                ),
                            )
                        }
                        applyResolutionFallbackIfNeeded(requestedQn = session.targetQn, actualQn = playable.qn)
                        applyAudioFallbackIfNeeded(requestedAudioId = session.targetAudioId, actualAudioId = playable.audioId)
                    }

                    is Playable.VideoOnly -> {
                        lastPickedDash = null
                        session = session.copy(actualAudioId = 0)
                        (binding.recyclerSettings.adapter as? PlayerSettingsAdapter)?.let { refreshSettings(it) }
                        debug.cdnHost = runCatching { Uri.parse(playable.videoUrl).host }.getOrNull()
                        logPickedPlayable(source = "start", playable = playable)
                        if (!reuseAdoptedSource) {
                            engine.setSource(
                                PlaybackSource.Vod(
                                    playable = playable,
                                    subtitle = subtitleConfig,
                                    durationMs = currentViewDurationMs,
                                    initialPositionMs = effectiveInitialPositionMs,
                                    seamlessQualitySwitchEnabled = session.seamlessQualitySwitchEnabled && !seamlessQualitySwitchDisabledForPlayback,
                                ),
                            )
                        }
                        applyResolutionFallbackIfNeeded(requestedQn = session.targetQn, actualQn = playable.qn)
                    }

                    is Playable.Progressive -> {
                        lastPickedDash = null
                        session = session.copy(actualAudioId = 0)
                        (binding.recyclerSettings.adapter as? PlayerSettingsAdapter)?.let { refreshSettings(it) }
                        debug.cdnHost = runCatching { Uri.parse(playable.url).host }.getOrNull()
                        logPickedPlayable(source = "start", playable = playable)
                        if (!reuseAdoptedSource) {
                            engine.setSource(
                                PlaybackSource.Vod(
                                    playable = playable,
                                    subtitle = subtitleConfig,
                                    durationMs = currentViewDurationMs,
                                    initialPositionMs = effectiveInitialPositionMs,
                                    seamlessQualitySwitchEnabled = session.seamlessQualitySwitchEnabled && !seamlessQualitySwitchDisabledForPlayback,
                                ),
                            )
                        }
                    }
                }
                trace?.log("player:setSource:done")
                schedulePlayUrlAutoRefresh(playable, reason = "start_playback")
                if (reuseAdoptedSource) {
                    // 引擎已在播同一源：不 prepare，只在目标进度与当前位置差太多时才 seek，
                    // 避免无谓的缓冲中断。initialPositionMs 来自小窗进度时通常与当前位置接近。
                    // 防御：引擎若被任何路径 stop 回 IDLE，必须重新 prepare，否则 playWhenReady 无效。
                    if (engine.playbackState == Player.STATE_IDLE) {
                        trace?.log("player:handoffReprepare", "reason=engine_idle")
                        engine.prepare()
                    }
                    // 小窗已播完的引擎移交进来停在 ENDED，只设 playWhenReady 不会重播。
                    if (engine.playbackState == Player.STATE_ENDED) {
                        engine.seekTo(0L)
                    }
                    val targetPositionMs = effectiveInitialPositionMs?.takeIf { it > 0L }
                    if (targetPositionMs != null &&
                        kotlin.math.abs(targetPositionMs - engine.currentPosition) > 1_500L
                    ) {
                        engine.seekTo(targetPositionMs)
                    }
                } else {
                    trace?.log("player:prepare")
                    engine.prepare()
                }
                trace?.log("player:playWhenReady")
                engine.playWhenReady = pendingPlayWhenReady ?: true
                updateSubtitleButton()
                initialResume?.let { resume ->
                    scheduleInitialAutoResumeHint(
                        engine = engine,
                        initialResume = resume,
                        playbackToken = autoResumeToken,
                    )
                }
                maybeStartAutoSkipSegments(
                    playStream = playStream,
                    bvid = resolvedBvid,
                    cid = cid,
                    playbackToken = autoSkipToken,
                )
                startPostFirstFrameEnhancements(
                    engine = engine,
                    playbackToken = autoResumeToken,
                    bvid = resolvedBvid,
                    cid = cid,
                )

                trace?.log("danmakuMeta:await")
                val dmMeta = dmJob.await()
                trace?.log("danmakuMeta:awaitDone")
                applyDanmakuMeta(dmMeta)
                requestDanmakuSegmentsForPosition(engine.currentPosition.coerceAtLeast(0L), immediate = true)
            } catch (throwable: Throwable) {
                if (throwable is CancellationException) return@launch
                startupJobs.forEach { it.cancel() }
                AppLog.e("Player", "start failed", throwable)
                finishAfterStartPlaybackFailure(throwable)
            }
        }
}

internal fun PlayerActivity.updatePageListIndexForCurrentMedia(
    bvid: String,
    aid: Long?,
    cid: Long?,
) {
    val list = pageListItems
    if (list.isEmpty()) return
    val idx = pickPlaylistIndexForCurrentMedia(list, bvid = bvid, aid = aid, cid = cid)
    if (idx !in list.indices) return
    if (idx == pageListIndex) return
    pageListIndex = idx.coerceIn(0, list.lastIndex)
    pageListToken?.let { PlayerPlaylistStore.updateIndex(it, pageListIndex) }
}

internal suspend fun PlayerActivity.refreshPartsListFromDetail(detail: VideoDetail, bvid: String) {
    val safeBvid = bvid.trim()
    val aid = currentAid ?: detail.aid?.takeIf { it > 0 }
    val cid = currentCid.takeIf { it > 0 }
    partsListLoadMoreJob?.cancel()
    partsListLoadMoreJob = null
    partsListLoadMoreCallbacks.clear()

    if (isPgcLikePlayback()) {
        val existing = partsListItems
        if (existing.isNotEmpty()) {
            val idx = pickPlaylistIndexForCurrentMedia(existing, bvid = safeBvid, aid = aid, cid = cid)
            if (idx in existing.indices) {
                partsListIndex = idx
                return
            }
        }

        partsListSource = null
        partsListItems = emptyList()
        partsListUiCards = emptyList()
        partsListIndex = -1
        partsListContinuation = null

        val reused =
            tryApplyPgcPartsListFromBangumiPageList(
                requestBvid = safeBvid,
                requestAid = aid,
                requestCid = cid,
            )
        if (!reused) {
            schedulePgcPartsListFetch(
                requestBvid = safeBvid,
                requestAid = aid,
                requestCid = cid,
                requestEpId = currentEpId?.takeIf { it > 0L },
                requestSeasonId = currentSeasonId?.takeIf { it > 0L },
            )
        }
        return
    }

    partsListSource = null
    partsListItems = emptyList()
    partsListUiCards = emptyList()
    partsListIndex = -1
    partsListContinuation = null

    if (safeBvid.isBlank()) return

    val parsedMulti = parseMultiPagePlaylistFromDetailWithUiCards(detail, bvid = safeBvid, aid = aid)
    if (parsedMulti.items.size > 1) {
        val idx = pickPlaylistIndexForCurrentMedia(parsedMulti.items, bvid = safeBvid, aid = aid, cid = cid)
        val safeIndex = idx.takeIf { it in parsedMulti.items.indices } ?: 0
        applyPartsList(parsed = parsedMulti, index = safeIndex, source = "MultiPage")
        return
    }

    val ugcSeason = detail.ugcSeason ?: return
    val seasonId = ugcSeason.id?.takeIf { it > 0 } ?: return
    val totalFromView = ugcSeason.epCount?.takeIf { it > 0 }
    val mid = ugcSeason.ownerMid?.takeIf { it > 0 }

    val parsedFromView = parseUgcSeasonPlaylistFromDetailWithUiCards(ugcSeason)
    val idxFromView = pickPlaylistIndexForCurrentMedia(parsedFromView.items, bvid = safeBvid, aid = aid, cid = cid)
    if (idxFromView >= 0) {
        val continuation =
            mid?.let { ownerMid ->
                val hasMore = totalFromView?.let { parsedFromView.items.size < it } ?: parsedFromView.items.isNotEmpty()
                buildUgcSeasonPartsContinuation(
                    seedCards = parsedFromView.uiCards,
                    mid = ownerMid,
                    seasonId = seasonId,
                    nextPage = 1,
                    hasMore = hasMore,
                )
            }
        applyPartsList(parsed = parsedFromView, index = idxFromView, source = "UgcSeason", continuation = continuation)
        return
    }

    val safeMid = mid ?: return

    val archivesPage =
        withContext(Dispatchers.IO) {
            runCatching { BiliApi.ugcSeasonArchives(mid = safeMid, seasonId = seasonId, pageSize = 200) }.getOrNull()
        } ?: return

    val parsedFromApi = parseVideoCardsToPlaylistParsed(archivesPage.items, ::videoCardToPlaylistItem)
    val idxFromApi = pickPlaylistIndexForCurrentMedia(parsedFromApi.items, bvid = safeBvid, aid = aid, cid = cid)
    if (idxFromApi >= 0) {
        val totalFromApi = archivesPage.totalCount
        val continuation =
            buildUgcSeasonPartsContinuation(
                seedCards = parsedFromApi.uiCards,
                mid = safeMid,
                seasonId = seasonId,
                nextPage = 2,
                hasMore = totalFromApi?.let { parsedFromApi.items.size < it } ?: (parsedFromApi.items.size >= 200),
            )
        applyPartsList(parsed = parsedFromApi, index = idxFromApi, source = "UgcSeason", continuation = continuation)
    }
}

private fun PlayerActivity.buildUgcSeasonPartsContinuation(
    seedCards: List<VideoCard>,
    mid: Long,
    seasonId: Long,
    nextPage: Int,
    hasMore: Boolean,
): PlayerPlaylistContinuation? {
    return buildFreshVideoCardPlaylistContinuation(
        seedCards = seedCards,
        nextCursor = nextPage.coerceAtLeast(1),
        hasMore = hasMore,
        playlistItemFactory = { card ->
            PlayerPlaylistItem(
                bvid = card.bvid,
                cid = card.cid,
                aid = card.aid,
                title = card.title,
            )
        },
    ) { pageNum ->
        val safePageNum = pageNum.coerceAtLeast(1)
        val archivesPage = BiliApi.ugcSeasonArchives(mid = mid, seasonId = seasonId, pageNum = safePageNum, pageSize = 200)
        val parsed = parseVideoCardsToPlaylistParsed(archivesPage.items, ::videoCardToPlaylistItem)
        val totalCount = archivesPage.totalCount
        val hasNext = totalCount?.let { safePageNum * 200 < it } ?: (parsed.uiCards.size >= 200)
        VideoCardPlaylistPage(
            cards = parsed.uiCards,
            nextCursor = safePageNum + 1,
            hasMore = hasNext,
            canAdvance = hasNext && parsed.uiCards.isNotEmpty(),
        )
    }
}

private fun videoCardToPlaylistItem(card: VideoCard): PlayerPlaylistItem =
    PlayerPlaylistItem(
        bvid = card.bvid,
        cid = card.cid,
        aid = card.aid,
        title = card.title,
    )

private fun PlayerActivity.tryApplyPgcPartsListFromBangumiPageList(
    requestBvid: String,
    requestAid: Long?,
    requestCid: Long?,
): Boolean {
    val src = pageListSource?.trim().orEmpty()
    if (!src.startsWith("Bangumi:")) return false
    val items = pageListItems
    if (items.isEmpty()) return false

    val idxFromCurrent = pickPlaylistIndexForCurrentMedia(items, bvid = requestBvid, aid = requestAid, cid = requestCid)
    val idx =
        when {
            idxFromCurrent in items.indices -> idxFromCurrent
            pageListIndex in items.indices -> pageListIndex
            else -> 0
        }
    val uiCards =
        pageListUiCards
            .takeIf { it.isNotEmpty() && it.size == items.size }
            ?: emptyList()
    applyPartsList(parsed = PlaylistParsed(items = items, uiCards = uiCards), index = idx, source = src)
    return partsListItems.isNotEmpty() && partsListIndex in partsListItems.indices
}

private data class PgcPartsListResolved(
    val seasonId: Long,
    val parsed: PlaylistParsed,
    val index: Int,
    val source: String,
)

private fun PlayerActivity.schedulePgcPartsListFetch(
    requestBvid: String,
    requestAid: Long?,
    requestCid: Long?,
    requestEpId: Long?,
    requestSeasonId: Long?,
) {
    val safeEpId = requestEpId?.takeIf { it > 0L }
    val safeSeasonId = requestSeasonId?.takeIf { it > 0L }
    if (safeEpId == null && safeSeasonId == null) return

    partsListFetchJob?.cancel()
    val token = ++partsListFetchToken
    partsListFetchJob =
        lifecycleScope.launch {
            try {
                val detail =
                    withContext(Dispatchers.IO) {
                        if (safeSeasonId != null) {
                            BiliApi.bangumiSeasonDetail(seasonId = safeSeasonId)
                        } else {
                            BiliApi.bangumiSeasonDetailByEpId(epId = safeEpId ?: 0L)
                        }
                    }
                if (token != partsListFetchToken) return@launch
                if (safeEpId != null && currentEpId != safeEpId) return@launch

                val resolved =
                    resolvePgcPartsListFromSeasonDetail(
                        detail = detail,
                        requestEpId = safeEpId,
                        requestBvid = requestBvid,
                        requestAid = requestAid,
                        requestCid = requestCid,
                    ) ?: return@launch

                if (token != partsListFetchToken) return@launch
                if (safeEpId != null && currentEpId != safeEpId) return@launch

                if (resolved.seasonId > 0L) {
                    if (currentSeasonId == null || currentSeasonId == 0L) {
                        currentSeasonId = resolved.seasonId
                    }
                }

                applyPartsList(parsed = resolved.parsed, index = resolved.index, source = resolved.source)
                updatePlaylistControls()
                notifyPartsListPanelChanged()
            } catch (t: Throwable) {
                if (t is CancellationException) return@launch
                if (token != partsListFetchToken) return@launch
                if (safeEpId != null && currentEpId != safeEpId) return@launch
                AppLog.w("Player", "pgc:partsList:load_failed", t)
                val e = t as? BiliApiException
                val msg = e?.apiMessage?.takeIf { it.isNotBlank() } ?: (t.message ?: "加载剧集列表失败")
                if (isBottomCardPanelVisible() && bottomCardPanelKind == PlayerVideoListKind.PARTS) {
                    AppToast.show(this@schedulePgcPartsListFetch, msg)
                }
            } finally {
                if (token == partsListFetchToken) partsListFetchJob = null
                if (token == partsListFetchToken) notifyPartsListPanelChanged()
            }
        }
    notifyPartsListPanelChanged()
}

private fun PlayerActivity.resolvePgcPartsListFromSeasonDetail(
    detail: BangumiSeasonDetail,
    requestEpId: Long?,
    requestBvid: String,
    requestAid: Long?,
    requestCid: Long?,
): PgcPartsListResolved? {
    val seasonId = detail.seasonId.takeIf { it > 0L } ?: return null

    val extras =
        buildList {
            detail.extraSections.forEach { section -> addAll(section.episodes) }
        }
    val inExtras = requestEpId != null && extras.any { it.epId == requestEpId }
    val useExtras = inExtras && extras.isNotEmpty()
    val picked = if (useExtras) extras else detail.episodes
    val listKind = if (useExtras) "extra" else "main"
    if (picked.isEmpty()) return null

    val items = ArrayList<PlayerPlaylistItem>(picked.size)
    val cards = ArrayList<VideoCard>(picked.size)
    for (i in picked.indices) {
        val ep = picked[i]
        val cid = ep.cid?.takeIf { it > 0L } ?: continue
        val bvid = ep.bvid?.trim().orEmpty()
        val aid = ep.aid?.takeIf { it > 0L }
        val epId = ep.epId.takeIf { it > 0L }
        if (bvid.isBlank() && aid == null) continue

        val card =
            bangumiEpToPartsVideoCard(
                ep = ep,
                defaultIndex = i,
                isExtrasList = useExtras,
            )
        items.add(
            PlayerPlaylistItem(
                bvid = bvid,
                cid = cid,
                epId = epId,
                aid = aid,
                title = card.title,
                seasonId = seasonId,
            ),
        )
        cards.add(card)
    }
    if (items.isEmpty()) return null

    val idxFromMedia = pickPlaylistIndexForCurrentMedia(items, bvid = requestBvid, aid = requestAid, cid = requestCid)
    val idxFromEpId = requestEpId?.let { id -> items.indexOfFirst { it.epId == id } } ?: -1
    val index =
        when {
            idxFromMedia in items.indices -> idxFromMedia
            idxFromEpId in items.indices -> idxFromEpId
            else -> 0
        }

    return PgcPartsListResolved(
        seasonId = seasonId,
        parsed = PlaylistParsed(items = items, uiCards = cards),
        index = index.coerceIn(0, items.lastIndex),
        source = "Bangumi:$seasonId:$listKind",
    )
}

private val PGC_EP_INDEX_ONLY_REGEX = Regex("^\\d+(?:\\.\\d+)?$")
private val PGC_EP_NUMBER_REGEX = Regex("\\d+(?:\\.\\d+)?")

private fun parsePgcEpisodeNumber(raw: String?): Double? {
    val s = raw?.trim().orEmpty()
    if (s.isBlank()) return null
    s.toDoubleOrNull()?.let { return it }
    val match = PGC_EP_NUMBER_REGEX.find(s) ?: return null
    return match.value.toDoubleOrNull()
}

private fun formatPgcEpisodeNumber(number: Double): String {
    val asLong = number.toLong()
    if (number == asLong.toDouble()) return asLong.toString()
    return number.toString()
}

private fun bangumiEpToPartsVideoCard(
    ep: BangumiEpisode,
    defaultIndex: Int,
    isExtrasList: Boolean,
): VideoCard {
    val rawTitle = ep.title.trim().takeIf { it.isNotBlank() } ?: "-"
    val episodeNumberText =
        when {
            PGC_EP_INDEX_ONLY_REGEX.matches(rawTitle) -> rawTitle
            else -> parsePgcEpisodeNumber(rawTitle)?.let { formatPgcEpisodeNumber(it) }
        } ?: parsePgcEpisodeNumber(ep.longTitle)?.let { formatPgcEpisodeNumber(it) }
            ?: (defaultIndex + 1).toString()

    val longTitle = ep.longTitle.trim().takeIf { it.isNotBlank() }
    val fallbackTitle =
        if (PGC_EP_INDEX_ONLY_REGEX.matches(rawTitle)) {
            "第${rawTitle}话"
        } else {
            rawTitle
        }
    val title = longTitle ?: fallbackTitle.takeIf { it.isNotBlank() } ?: "第${defaultIndex + 1}集"

    return VideoCard(
        bvid = ep.bvid.orEmpty(),
        cid = ep.cid,
        aid = ep.aid,
        epId = ep.epId,
        title = title,
        coverUrl = ep.coverUrl.orEmpty(),
        durationSec = 0,
        ownerName = "",
        ownerFace = null,
        ownerMid = null,
        view = null,
        danmaku = null,
        pubDate = null,
        pubDateText = null,
        coverLeftBottomText = episodeNumberText.takeIf { !isExtrasList },
        accessBadgeText = pgcAccessBadgeTextOf(ep.badge),
    )
}

private fun PlayerActivity.applyPartsList(
    parsed: PlaylistParsed,
    index: Int,
    source: String,
    continuation: PlayerPlaylistContinuation? = null,
) {
    val items = parsed.items
    if (items.isEmpty() || index !in items.indices) return
    val uiCards =
        parsed.uiCards
            .takeIf { it.isNotEmpty() && it.size == items.size }
            ?: emptyList()
    partsListSource = source
    partsListItems = items
    partsListUiCards = uiCards
    partsListIndex = index
    partsListContinuation = continuation
}

internal fun PlayerActivity.clearPlaybackEndedHint() {
    if (binding.tvSeekHint.text?.toString() != PLAYBACK_ENDED_HINT) return
    seekHintJob?.cancel()
    binding.tvSeekHint.visibility = View.GONE
}

internal fun PlayerActivity.handlePlaybackEnded(engine: BlblPlayerEngine) {
    val endedKey = "$currentBvid|$currentCid|${engine.currentPosition}"
    if (lastHandledEndedPlaybackKey == endedKey) return
    val now = android.os.SystemClock.uptimeMillis()
    if (now - lastEndedActionAtMs < 350) return
    lastHandledEndedPlaybackKey = endedKey
    lastEndedActionAtMs = now
    scheduleAutoScreenOffAfterEnded()

    val mode = resolvedPlaybackMode()

    when (mode) {
        AppPrefs.PLAYER_PLAYBACK_MODE_NONE -> {
            clearAutoNextState(reason = "ended_pause", resetUserCancellation = false)
            setControlsVisible(true)
            showSeekHint(PLAYBACK_ENDED_HINT, hold = true)
        }

        AppPrefs.PLAYER_PLAYBACK_MODE_LOOP_ONE -> {
            dismissAutoNextHint()
            binding.tvSeekHint.visibility = View.GONE
            restartCurrentPlaybackFromBeginning(engine = engine, showControls = false, showHint = false)
        }

        AppPrefs.PLAYER_PLAYBACK_MODE_EXIT -> {
            clearAutoNextState(reason = "ended_exit", resetUserCancellation = false)
            finish()
        }

        AppPrefs.PLAYER_PLAYBACK_MODE_PAGE_LIST,
        AppPrefs.PLAYER_PLAYBACK_MODE_PARTS_LIST,
        AppPrefs.PLAYER_PLAYBACK_MODE_PARTS_LIST_THEN_RECOMMEND,
        AppPrefs.PLAYER_PLAYBACK_MODE_RECOMMEND,
        -> {
            if (autoNextCancelledByUser) {
                trace?.log("autonext:ended", "action=stay mode=$mode")
                return
            }

            // When any OSD/panels are visible, do NOT auto-next and do NOT show the hint.
            // We only show "即将播放 ..." and start the auto-next countdown window after the UI is fully closed.
            if (isAutoNextUiBlocked()) {
                armAutoNextAfterEnded(reason = "ended_ui_blocked")
                pauseAutoNextAfterEnded(reason = "ended_ui_blocked")
                trace?.log("autonext:ended", "action=defer mode=$mode reason=ui_blocked")
                return
            }

            // If the hint was already shown during playback, keep the old behavior: transition immediately.
            // Otherwise, show it now and delay by the auto-next countdown window so BACK can cancel.
            if (autoNextHintVisible) {
                val target = autoNextPending ?: resolveAutoNextTargetByPlaybackMode(preloadRecommendation = false)
                if (target != null) {
                    trace?.log("autonext:ended", "action=play mode=$mode target=${target.javaClass.simpleName}")
                    playAutoNextTarget(target)
                } else {
                    playNextByPlaybackMode(userInitiated = false)
                }
                return
            }

            armAutoNextAfterEnded(reason = "ended_no_hint")
            maybeStartAutoNextAfterEndedCountdown()
        }

        else -> Unit
    }
}

internal fun PlayerActivity.applyPerVideoPreferredQn(detail: VideoDetail, cid: Long) {
    val prefs = BiliClient.prefs

    val dim = detail.pages.firstOrNull { it.cid == cid }?.dimension ?: detail.dimension

    val width = dim?.width ?: 0
    val height = dim?.height ?: 0
    val rotate = dim?.rotate ?: 0
    val (effectiveW, effectiveH) =
        if (rotate == 1) {
            height to width
        } else {
            width to height
        }

    val isPortraitVideo = (effectiveW > 0 && effectiveH > 0 && effectiveH > effectiveW)
    currentVideoIsPortrait = isPortraitVideo
    val preferredQn =
        when {
            isPgcLikePlayback() -> prefs.playerPreferredQnPgc
            isPortraitVideo -> prefs.playerPreferredQnPortrait
            else -> prefs.playerPreferredQn
        }
    if (session.preferredQn != preferredQn) {
        session = session.copy(preferredQn = preferredQn)
    }
}

internal fun PlayerActivity.handlePlayUrlErrorIfNeeded(t: Throwable): Boolean {
    val e = t as? BiliApiException ?: return false
    if (!isRiskControl(e)) return false
    showRiskControlUserHintOnce()
    return true
}

internal fun PlayerActivity.showRiskControlBypassHintIfNeeded(stream: VideoPlayStream) {
    if (stream.riskControl?.bypassed != true) return
    showRiskControlUserHintOnce()
}

internal fun PlayerActivity.isRiskControl(e: BiliApiException): Boolean {
    if (e.apiCode == -412 || e.apiCode == -352) return true
    val m = e.apiMessage
    return m.contains("风控") || m.contains("拦截") || m.contains("风险")
}

private fun PlayerActivity.showRiskControlUserHintOnce() {
    if (!riskControlUserHintShown.compareAndSet(false, true)) return
    AppToast.showLong(this, RISK_CONTROL_USER_HINT)
}
