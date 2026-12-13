package blbl.cat3399.feature.player.engine

import android.os.SystemClock
import blbl.cat3399.core.log.AppLog
import blbl.cat3399.feature.player.Playable

/**
 * 引擎移交持有者：详情页小窗与全屏播放器之间传递同一个引擎实例，
 * 避免切换时丢弃已缓冲数据、重新请求 playurl 重新缓冲。
 *
 * 约定：
 * - 同一时刻最多暂存一个引擎；新移交会释放旧的未认领引擎。
 * - 认领必须 bvid/aid 与 cid 同时对上，对不上就释放暂存引擎并回退原路径，
 *   绝不让错误视频的引擎被接管。
 * - 暂存有过期时间：用户退出后没人认领（例如详情页已被销毁），
 *   引擎不能无限期占着解码器和缓冲。
 * - 只移交 ExoPlayer 引擎。IjkPlayer 的 Surface 切换与插件生命周期更脆弱，
 *   继续走原重建路径，靠共享缓存兜底速度。
 */
internal object PlayerEngineHandoff {
    /** 暂存引擎的媒体上下文，认领方用它校验是否同一视频、同一清晰度。 */
    internal data class Entry(
        val engine: BlblPlayerEngine,
        val bvid: String,
        val aid: Long?,
        val cid: Long,
        /** 当前源的清晰度/编码/音频轨，用于判断全屏侧是否可免 setSource 直接续播。 */
        val qn: Int,
        val codecid: Int,
        val audioId: Int,
        val playable: Playable?,
        /** true=详情页小窗移交进全屏；false=全屏退出时交还。 */
        val fromInline: Boolean,
        /**
         * 移交瞬间的播放意图（用户没手动暂停时为 true）。
         * 退出清理会先 pause 引擎，认领方不能只看引擎当前状态判断该不该续播，
         * 必须以移交时保存的意图为准；用户手动暂停时为 false，认领后保持暂停。
         */
        val playWhenReady: Boolean = true,
        val depositedAtElapsedMs: Long = SystemClock.elapsedRealtime(),
    )

    private const val EXPIRY_MS: Long = 10 * 60 * 1000L

    private var pending: Entry? = null

    @Synchronized
    fun deposit(entry: Entry) {
        val old = pending
        pending = entry
        if (old != null && old.engine !== entry.engine) {
            AppLog.w("EngineHandoff", "deposit replaces stale entry cid=${old.cid} fromInline=${old.fromInline}")
            runCatching { old.engine.release() }
        }
        AppLog.i(
            "EngineHandoff",
            "deposit cid=${entry.cid} qn=${entry.qn} codecid=${entry.codecid} audioId=${entry.audioId} " +
                "fromInline=${entry.fromInline} pos=${entry.engine.currentPosition} buffered=${entry.engine.bufferedPosition}",
        )
    }

    /**
     * 认领暂存引擎。媒体对不上或已过期时释放暂存引擎并返回 null，调用方回退原路径。
     * [requiredKind] 非空时引擎类型也必须一致（全屏侧引擎切换重进时不能接管旧类型引擎）。
     */
    @Synchronized
    fun claim(
        bvid: String,
        aid: Long?,
        cid: Long,
        requiredKind: PlayerEngineKind? = null,
    ): Entry? {
        val entry = pending ?: return null
        pending = null
        val expired = SystemClock.elapsedRealtime() - entry.depositedAtElapsedMs > EXPIRY_MS
        val mediaMatches =
            entry.cid == cid &&
                (
                    (bvid.isNotBlank() && entry.bvid.isNotBlank() && entry.bvid == bvid) ||
                        (aid != null && aid > 0L && entry.aid == aid)
                    )
        val kindMatches = requiredKind == null || entry.engine.kind == requiredKind
        if (expired || !mediaMatches || !kindMatches) {
            AppLog.w(
                "EngineHandoff",
                "claim rejected entryCid=${entry.cid} wantCid=$cid expired=$expired mediaMatches=$mediaMatches kindMatches=$kindMatches",
            )
            runCatching { entry.engine.release() }
            return null
        }
        AppLog.i(
            "EngineHandoff",
            "claim ok cid=$cid fromInline=${entry.fromInline} pos=${entry.engine.currentPosition} buffered=${entry.engine.bufferedPosition}",
        )
        return entry
    }

    /** 丢弃暂存引擎（详情页销毁、切到其它视频时清理，避免泄漏）。 */
    @Synchronized
    fun discard(reason: String) {
        val entry = pending ?: return
        pending = null
        AppLog.i("EngineHandoff", "discard cid=${entry.cid} reason=$reason")
        runCatching { entry.engine.release() }
    }

    /** 仅当暂存引擎属于指定 cid 时丢弃，避免误删别人刚移交的引擎。 */
    @Synchronized
    fun discardIfCid(cid: Long, reason: String) {
        val entry = pending ?: return
        if (entry.cid != cid) return
        pending = null
        AppLog.i("EngineHandoff", "discardIfCid cid=$cid reason=$reason")
        runCatching { entry.engine.release() }
    }
}
