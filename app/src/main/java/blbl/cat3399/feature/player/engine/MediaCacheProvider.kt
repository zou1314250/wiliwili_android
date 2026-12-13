@file:androidx.annotation.OptIn(markerClass = [androidx.media3.common.util.UnstableApi::class])

package blbl.cat3399.feature.player.engine

import android.content.Context
import androidx.media3.database.StandaloneDatabaseProvider
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.cache.CacheDataSource
import androidx.media3.datasource.cache.CacheKeyFactory
import androidx.media3.datasource.cache.LeastRecentlyUsedCacheEvictor
import androidx.media3.datasource.cache.SimpleCache
import blbl.cat3399.core.log.AppLog
import java.io.File

/**
 * 点播媒体共享磁盘缓存：小窗、全屏、切集、冷启动共用同一实例，
 * 已缓冲过的数据直接命中，不再重复下载。
 *
 * 为什么单独做单例：SimpleCache 对同一目录只能有一个实例，
 * 多实例并发写会损坏缓存索引。
 *
 * 缓存 key 只取 URL path：B 站 CDN 地址每次 playurl 下发的 host 与签名 query 都不同，
 * 但 path 里带 cid/轨道标识是稳定的；用完整 URL 做 key 永远命中不了。
 * CDN failover 在缓存层之下换 host，字节内容一致，存到同一 key 下是正确的。
 */
internal object MediaCacheProvider {
    private const val MAX_CACHE_BYTES: Long = 512L * 1024L * 1024L

    @Volatile
    private var cache: SimpleCache? = null

    private val keyFactory =
        CacheKeyFactory { dataSpec ->
            val path = dataSpec.uri.path?.trim().orEmpty()
            if (path.isNotBlank()) path else dataSpec.uri.toString()
        }

    private fun obtain(context: Context): SimpleCache? {
        cache?.let { return it }
        return synchronized(this) {
            cache ?: runCatching {
                val dir = File(context.applicationContext.cacheDir, "media_cache")
                SimpleCache(
                    dir,
                    LeastRecentlyUsedCacheEvictor(MAX_CACHE_BYTES),
                    StandaloneDatabaseProvider(context.applicationContext),
                )
            }.onFailure { throwable ->
                // 缓存建不起来不能影响播放，降级为无缓存直连。
                AppLog.w("MediaCache", "init failed, playback continues without cache", throwable)
            }.getOrNull()?.also { cache = it }
        }
    }

    /** 把上游数据源工厂包一层缓存；缓存不可用时原样返回上游。 */
    fun wrap(context: Context, upstreamFactory: DataSource.Factory): DataSource.Factory {
        val simpleCache = obtain(context) ?: return upstreamFactory
        return CacheDataSource.Factory()
            .setCache(simpleCache)
            .setUpstreamDataSourceFactory(upstreamFactory)
            .setCacheKeyFactory(keyFactory)
            // 缓存读写出错时回退网络，避免缓存损坏导致播不了。
            .setFlags(CacheDataSource.FLAG_IGNORE_CACHE_ON_ERROR)
    }
}
