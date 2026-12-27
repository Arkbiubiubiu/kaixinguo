package com.hongguotv.pad

import android.content.Context
import coil.ImageLoader
import coil.disk.DiskCache
import coil.memory.MemoryCache
import coil.request.CachePolicy
import coil.request.ImageRequest
import java.io.File
import java.util.concurrent.atomic.AtomicLong

/**
 * 全局图片加载器：200MB 磁盘缓存 + 20% 可用内存内存缓存，忽略上游偶发 no-cache 头导致重进页面重下封面。
 * 同时提供列表封面预热（只写磁盘缓存，不占内存缓存，避免挤掉当前正在显示的封面）。
 */
object KxgImageLoaderFactory {
    fun init(context: Context) {
        val appContext = context.applicationContext
        coil.Coil.setImageLoader(
            ImageLoader.Builder(appContext)
            .components {
                add(coil.intercept.Interceptor { chain ->
                    val req = chain.request
                    val raw = req.data as? String
                    val mapped = raw?.let(Api::imgProxy)
                    val newReq = if (mapped != null && mapped != raw) req.newBuilder().data(mapped).build() else req
                    chain.proceed(newReq)
                })
            }
            .memoryCache {
                MemoryCache.Builder(appContext).maxSizePercent(0.20).build()
            }
            .diskCache {
                DiskCache.Builder()
                    .directory(File(appContext.cacheDir, "coil_covers"))
                    .maxSizeBytes(200L * 1024 * 1024)
                    .build()
            }
            .respectCacheHeaders(false)
            .build(),
        )
    }
}

object CoilWarmup {
    private val generation = AtomicLong(0L)

    fun start(context: Context, items: List<SeriesCard>) {
        val gen = generation.incrementAndGet()
        val appContext = context.applicationContext
        val loader = coil.Coil.imageLoader(appContext)
        items.take(24).forEachIndexed { index, card ->
            val url = Api.imgProxy(card.cover)
            if (url.isBlank()) return@forEachIndexed
            // 不在主线程做 runBlocking delay，直接交给图片加载器线程池排队
            if (generation.get() != gen) return
            runCatching {
                loader.enqueue(
                    ImageRequest.Builder(appContext)
                        .data(url)
                        .memoryCachePolicy(CachePolicy.DISABLED)
                        .networkCachePolicy(CachePolicy.ENABLED)
                        .build(),
                )
            }
        }
    }
}

fun warmCovers(items: List<SeriesCard>) {
    if (items.isEmpty()) return
    val ctx = Store.appContext
    val loader = coil.Coil.imageLoader(ctx)
    items.take(20).forEach { card ->
        val url = Api.imgProxy(card.cover)
        if (url.isBlank()) return@forEach
        runCatching {
            loader.enqueue(
                ImageRequest.Builder(ctx)
                    .data(url)
                    .memoryCachePolicy(CachePolicy.DISABLED)
                    .build(),
            )
        }
    }
}
