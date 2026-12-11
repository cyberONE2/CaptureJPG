package com.yg.capturejpg.mitm

import com.yg.capturejpg.core.ImageType
import com.yg.capturejpg.core.Prefs
import com.yg.capturejpg.core.SaveResult
import com.yg.capturejpg.core.Settings
import com.yg.capturejpg.core.Storage

/**
 * 「这条响应算不算要抓的图片」的唯一判定处。
 *
 * 旧实现的判定顺序是 **先看 URL 后缀 / Content-Type，再看 magic**：
 * 只要 URL 没后缀、服务端又没给 image 类型（大量 CDN、图床、`?id=123` 接口都是这样），
 * 整张图就被当成普通响应放过 —— 这就是「只能抓到部分图片链接」的直接原因。
 *
 * 现在的顺序改成：
 *   1. 先用 magic 嗅探（最可靠，13 个字节就够）
 *   2. 没有 magic 再看 Content-Type
 *   3. 最后才拿 URL 后缀 / 常见 CDN 图片参数做兜底
 *
 * 另外：
 * - 类型判定补上 AVIF（旧代码把 avif 误判成 HEIC，勾了 HEIC 才留）
 * - 缩略图过滤只在「路径命中 + 尺寸确实小」时才丢，不再只凭路径里有 `banner`/`ad_` 就丢
 * - gzip / deflate / br 先解码再嗅探（旧代码直接嗅探压缩流，永远不像图片）
 */
object CapturePolicy {

    data class Verdict(
        val capture: Boolean,
        val reason: String,
        val type: ImageType? = null
    )

    /** 明确的装饰资源路径（配合尺寸判定一起用） */
    private val HARD_PATH_HINTS = listOf(
        "favicon", "/sprite", "sprite_", "_sprite",
        "/loading.", "placeholder_", "no_data_", "nodata_",
        "skeleton_", "blank_", "empty_placeholder"
    )

    /** 图片 CDN 常见的「无后缀但一定是图」的参数 */
    private val IMAGE_QUERY_HINTS = listOf(
        "wx_fmt=", "imageview", "x-oss-process=image", "imagemogr2",
        "image/format", "format=webp", "format=jpg", "format=png",
        "image_mogr", "resize,", "thumbnail", "thumb=", "pic=", "img=",
        "imgurl=", "imageurl=", "media_type=image"
    )

    private val EXT_RE = Regex(
        "\\.(jpe?g|jfif|jpe|png|webp|gif|bmp|heic|heif|avif)([!@%_\\-~;?&/#]|$)",
        RegexOption.IGNORE_CASE
    )

    // ---------------- 类型嗅探 ----------------

    /** 用 magic 判断图片类型；不是图片返回 null */
    fun sniff(b: ByteArray): ImageType? {
        if (b.size < 12) return null
        val b0 = b[0].toInt() and 0xFF
        val b1 = b[1].toInt() and 0xFF
        val b2 = b[2].toInt() and 0xFF
        val b3 = b[3].toInt() and 0xFF

        // JPEG
        if (b0 == 0xFF && b1 == 0xD8 && b2 == 0xFF) return ImageType.JPG
        // PNG
        if (b0 == 0x89 && b1 == 0x50 && b2 == 0x4E && b3 == 0x47) return ImageType.PNG
        // GIF
        if (b0 == 0x47 && b1 == 0x49 && b2 == 0x46 && b3 == 0x38) return ImageType.GIF
        // BMP
        if (b0 == 0x42 && b1 == 0x4D) return ImageType.BMP
        // RIFF....WEBP
        if (b0 == 0x52 && b1 == 0x49 && b2 == 0x46 && b3 == 0x46 &&
            b.size >= 12 && b[8] == 'W'.code.toByte() && b[9] == 'E'.code.toByte() &&
            b[10] == 'B'.code.toByte() && b[11] == 'P'.code.toByte()
        ) return ImageType.WEBP
        // ISOBMFF: ....ftyp<brand>
        if (b4(b) == 0x66 && b4(b, 1) == 0x74 && b4(b, 2) == 0x79 && b4(b, 3) == 0x70) {
            if (b.size < 16) return null
            val brand = String(b, 8, 4, Charsets.US_ASCII).lowercase()
            return when {
                brand.startsWith("avif") || brand.startsWith("avis") -> ImageType.AVIF
                brand.startsWith("heic") || brand.startsWith("heix") ||
                    brand.startsWith("hevc") || brand.startsWith("mif1") ->
                    ImageType.HEIC
                else -> null
            }
        }
        return null
    }

    private fun b4(b: ByteArray, off: Int = 0): Int =
        if (b.size > 4 + off) b[4 + off].toInt() and 0xFF else -1

    fun pathLooksImage(path: String): Boolean {
        val p = path.substringBefore('#')
        if (EXT_RE.containsMatchIn(p)) return true
        val q = p.lowercase()
        if (IMAGE_QUERY_HINTS.any { q.contains(it) }) return true
        return false
    }

    private fun pathLooksDecorative(path: String): Boolean {
        val p = path.lowercase()
        return HARD_PATH_HINTS.any { p.contains(it) }
    }

    // ---------------- 主判定 ----------------

    fun judge(
        host: String,
        path: String,
        contentType: String?,
        decoding: String?,
        rawBody: ByteArray,
        settings: Settings
    ): Verdict {
        if (!settings.captureEnabled) return Verdict(false, "抓包总开关已关闭")
        if (rawBody.isEmpty()) return Verdict(false, "响应体为空")

        // 压缩过的响应先解开，否则 magic 永远对不上
        val body = BodyCodec.decode(rawBody, decoding)
        if (body.size < 16) return Verdict(false, "响应体过小 ${body.size}B")

        val magic = sniff(body)
        val ct = (contentType ?: "").lowercase().trim()
        val ctImage = ct.startsWith("image/")
        val pathImage = pathLooksImage(path)

        // 关键修改：magic 命中就认为是图片，不再要求 URL 有后缀
        if (magic == null && !ctImage && !pathImage) {
            return Verdict(false, "不是图片（ct=$ct）")
        }

        if (!ImageMatcher.hostAllowed(host, settings)) {
            return Verdict(false, "域名被规则排除：$host")
        }

        // 类型过滤（能嗅出类型就按类型，嗅不出就放行，避免无后缀图被误杀）
        if (magic != null && !settings.enabledTypes.contains(magic)) {
            return Verdict(false, "类型 ${magic.label} 未勾选")
        }

        if (body.size.toLong() < settings.minBytes) {
            return Verdict(false, "体积 ${body.size / 1024}KB 小于下限 ${settings.minSizeKb}KB")
        }
        if (body.size.toLong() > settings.maxBytes) {
            return Verdict(false, "体积 ${body.size / 1024}KB 超过上限 ${settings.maxSizeMb}MB")
        }

        val dim = dims(body)
        if (settings.skipThumbs) {
            if (pathLooksDecorative(path)) {
                return Verdict(false, "装饰资源：${path.take(50)}")
            }
            if (dim != null && minOf(dim.first, dim.second) in 1..159) {
                return Verdict(false, "尺寸 ${dim.first}×${dim.second} 太小")
            }
        }
        return Verdict(true, "命中", magic)
    }

    /**
     * 读图片尺寸（只解头部，不做像素解码）。
     * 解析失败 / 格式损坏时返回 null —— 调用方必须把 null 当作「尺寸未知」放行，
     * 而不是当作「太小」丢掉，否则一张稍微畸形的图会让整个判断链抛异常。
     */
    private fun dims(body: ByteArray): Pair<Int, Int>? = runCatching {
        val o = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
        android.graphics.BitmapFactory.decodeByteArray(body, 0, body.size, o)
        if (o.outWidth > 0 && o.outHeight > 0) o.outWidth to o.outHeight else null
    }.getOrNull()

    // ---------------- 落盘（异步，避免卡住转发） ----------------

    private val saver = java.util.concurrent.Executors.newSingleThreadExecutor { r ->
        Thread(r, "xkw-save").apply { isDaemon = true }
    }

    private val dropLogAt = java.util.concurrent.ConcurrentHashMap<String, Long>()
    private var savedCount = 0
    private var savedBytes = 0L

    /** 全局抓取计数（VPN 与代理共用） */
    fun stats(): Pair<Int, Long> = synchronized(this) { savedCount to savedBytes }

    fun resetStats() = synchronized(this) {
        savedCount = 0; savedBytes = 0L
    }

    // 命中后排队落盘。必须在拿到 body 之后立刻调用，因为转发用的缓冲区会被复用。
    fun submit(
        host: String,
        path: String,
        body: ByteArray,
        settings: Settings,
        onSaved: (Long) -> Unit,
        onDrop: (String) -> Unit,
        onLog: (String) -> Unit
    ) {
        val copy = body.copyOf()
        saver.execute {
            val r = Storage.save(copy, host, path, settings)
            when (r) {
                is SaveResult.Saved -> {
                    synchronized(this) {
                        savedCount++
                        savedBytes += r.shot.bytes
                    }
                    onSaved(r.shot.bytes)
                    onLog("抓到 ${r.shot.dim} ${r.shot.sizeLabel} ← https://$host${path.take(80)}")
                }
                is SaveResult.Duplicate -> {
                    if (shouldLogDrop("dup:$host")) onDrop("内容重复：${r.firstFile}")
                }
            }
        }
    }

    /** 丢弃日志限流：同一原因 3 秒内只报一次，避免刷屏把有用日志挤掉 */
    fun shouldLogDrop(key: String): Boolean {
        val now = System.currentTimeMillis()
        val last = dropLogAt[key]
        if (last != null && now - last < 3000) return false
        dropLogAt[key] = now
        return true
    }

    fun clearDropThrottle() = dropLogAt.clear()

    /** 打开「所有类型」时给 UI 用的默认值 */
    fun defaultTypes(): String = ImageType.entries.joinToString(",") { it.name }

    fun currentSettings(): Settings = Prefs.settings.value
}
