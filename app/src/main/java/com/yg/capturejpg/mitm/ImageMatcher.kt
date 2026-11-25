package com.yg.capturejpg.mitm

import com.yg.capturejpg.core.HostFilter
import com.yg.capturejpg.core.Settings

/**
 * 判断一个响应是不是要抓的图片。
 * 不限应用：任何 App 的 jpg/png/webp 都能抓，靠域名黑白名单控制范围。
 */
object ImageMatcher {

    val IMAGE_EXT = listOf(".jpg", ".jpeg", ".png", ".webp")

    /** 宽/高小于这个值的历史图标、角标、占位图一律丢 */
    private const val MIN_SIDE = 160

    /** 明显不是内容的装饰资源 */
    private val NEGATIVE_HINTS = listOf(
        "logo", "icon", "avatar", "sprite", "banner", "favicon",
        "loading", "placeholder", "default_", "share", "qrcode", "erweima",
        "arrow", "btn_", "bg_", "shadow", "watermark_", "ad_",
        "splash", "skeleton", "empty_", "no_data", "nodata", "loading_"
    )

    fun isImagePath(path: String): Boolean {
        val p = path.substringBefore('?').lowercase()
        return IMAGE_EXT.any { p.endsWith(it) }
    }

    fun hostAllowed(host: String, settings: Settings): Boolean {
        val h = host.substringBefore(':').lowercase()
        val list = settings.customHosts
            .split(',', '，', ' ', '\n', ';')
            .map { it.trim().lowercase().removePrefix("http://").removePrefix("https://") }
            .filter { it.isNotEmpty() }

        fun hit() = list.any { h == it || h.endsWith(".$it") || h.contains(it) }

        return when (settings.hostFilter) {
            HostFilter.ALL -> true
            HostFilter.WHITELIST -> if (list.isEmpty()) true else hit()
            HostFilter.BLACKLIST -> if (list.isEmpty()) true else !hit()
        }
    }

    fun looksLikeThumbnail(path: String): Boolean {
        val p = path.lowercase()
        return NEGATIVE_HINTS.any { p.contains(it) }
    }

    /** 有些接口不带后缀，靠 content-type 区分 */
    fun contentTypeIsImage(ct: String?): Boolean =
        ct != null && ct.lowercase().trim().startsWith("image/")

    fun sizeOk(w: Int, h: Int, settings: Settings): Boolean {
        if (w <= 0 || h <= 0) return true
        val shortSide = minOf(w, h)
        return shortSide >= MIN_SIDE || !settings.skipThumbs
    }

    /** 从 URL 里取一个可读的短名，给日志用 */
    fun shortPath(url: String): String {
        val p = url.substringBefore('?')
        return if (p.length <= 70) p else p.takeLast(70)
    }
}
