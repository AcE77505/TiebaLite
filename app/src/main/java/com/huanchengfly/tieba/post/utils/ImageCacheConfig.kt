package com.huanchengfly.tieba.post.utils

import android.content.Context

/**
 * Sketch 图片磁盘缓存上限配置。
 *
 * 用 SharedPreferences 而非 DataStore：`Application.createSketch()` 在启动期同步执行，
 * 拿不到挂起函数，必须同步读取。
 *
 * 总预算按 70% 下载缓存 + 30% 解码结果缓存拆分——
 * 下载缓存存的是原始字节流，复用于不同尺寸的解码请求，命中率更高。
 */
object ImageCacheConfig {
    const val DEFAULT_MAX_SIZE_MB = 256
    val OPTIONS_MB = listOf(100, 256, 512, 1024)

    private const val PREF_NAME = "tiebalite_cache_config"
    private const val KEY_MAX_SIZE_MB = "image_cache_max_size_mb"

    fun getMaxSizeMb(context: Context): Int = sanitize(
        context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .getInt(KEY_MAX_SIZE_MB, DEFAULT_MAX_SIZE_MB)
    )

    fun setMaxSizeMb(context: Context, sizeMb: Int) {
        context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .edit()
            .putInt(KEY_MAX_SIZE_MB, sanitize(sizeMb))
            .apply()
    }

    /** 只接受 [OPTIONS_MB] 里的值，异常值一律回退到默认值，避免脏配置把缓存设成 0。 */
    fun sanitize(sizeMb: Int): Int = if (sizeMb in OPTIONS_MB) sizeMb else DEFAULT_MAX_SIZE_MB

    fun formatLabel(sizeMb: Int): String =
        if (sizeMb >= 1024) "${sizeMb / 1024} GB" else "$sizeMb MB"

    fun downloadCacheBytes(totalMb: Int): Long =
        sanitize(totalMb) * 1024L * 1024L * 7L / 10L

    fun resultCacheBytes(totalMb: Int): Long =
        sanitize(totalMb) * 1024L * 1024L * 3L / 10L
}
