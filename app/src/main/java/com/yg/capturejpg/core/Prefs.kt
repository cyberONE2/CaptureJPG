package com.yg.capturejpg.core

import android.content.Context
import android.content.SharedPreferences
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** 抓包保存格式 */
enum class SaveFormat(val label: String) {
    JPG("JPG（原样，无法编码时转 PNG）"),
    PNG("PNG（无损重编码）"),
    WEBP("WebP（体积最小）")
}

/** 抓包方式 */
enum class CaptureMode(val label: String, val desc: String) {
    VPN(
        "VPN 方式",
        "系统级 VPN 接管流量，内置 CA 解密 HTTPS 后抓图。只需授权一次 VPN，不需要 root / LSPosed。"
    ),
    PROXY(
        "代理方式（MITM）",
        "起本地代理 + 设系统代理，抓 HTTP/1.1 与常规 HTTPS。需 root 自动设代理（或手动配置）。"
    )
}

/** 过滤规则：抓所有软件，还是只抓指定域名 */
/** 抓哪些格式的图片（可多选） */
enum class ImageType(val label: String, val ext: String, val magic: String) {
    JPG("JPG", "jpg", "jpeg"),
    PNG("PNG", "png", "png"),
    WEBP("WebP", "webp", "webp"),
    GIF("GIF", "gif", "gif"),
    HEIC("HEIC", "heic", "heic"),
    AVIF("AVIF", "avif", "avif"),
    BMP("BMP", "bmp", "bmp")
}

enum class HostFilter(val label: String) {
    ALL("所有应用"),
    WHITELIST("白名单：只抓下面填写的域名"),
    BLACKLIST("黑名单：除了下面填写的域名都抓")
}

enum class PdfPageMode(val label: String) {
    FIT_WIDTH("按图片比例（A4 宽自动）"),
    ONE_PER_A4("每页一张，居中留白"),
    COMPACT("紧凑拼接（按图片真实比例连续排）"),
    IMAGE_SIZE("按图片大小（每页 = 一张图的长宽）")
}

data class Settings(
    // 抓包方式
    val captureMode: CaptureMode = CaptureMode.VPN,
    /** 旧版 LSPosed 模式的注入列表（仅用于迁移提示，功能已移除） */
    val lspTargets: String = "",
    val lspWriteToDisk: Boolean = true,
    // 抓包
    val captureEnabled: Boolean = true,
    val format: SaveFormat = SaveFormat.JPG,
    /** 单张体积上限，单位 MB（0 = 不限） */
    val maxSizeMb: Int = 2,
    /** 最小体积，单位 KB（小于则丢弃，0 = 不过滤） */
    val minSizeKb: Int = 8,
    val hostFilter: HostFilter = HostFilter.ALL,
    val customHosts: String = "",
    /** 要抓的图片类型，逗号分隔的 ImageType 名；空 = 全抓 */
    val imageTypes: String = "JPG,PNG",
    val skipThumbs: Boolean = true,
    /** 只抓这个包名的应用；留空表示所有应用都抓 */
    val targetPackage: String = "",
    val autoLaunchTarget: Boolean = true,
    /** 保存根目录（相对外部存储根），默认 Download/JPGGrab */
    val saveDir: String = "Download/JPGGrab",
    // VPN
    /** VPN 模式下是否只抓指定应用的流量（填包名，逗号分隔；空 = 全部应用） */
    val vpnApps: String = "",
    // 代理
    val proxyPort: Int = 8899,
    val useSystemProxy: Boolean = true,
    val captureHttps: Boolean = true,
    // 预览
    /** 网格列数：2 或 3 */
    val previewColumns: Int = 3,
    // PDF
    val pdfName: String = "",
    val pdfPageMode: PdfPageMode = PdfPageMode.FIT_WIDTH,
    val pdfMarginMm: Int = 6,
    // 运行时：握手失败（疑似证书固定）的域名，命中后直接走隧道不再解密
    val pinnedHosts: String = ""
) {
    val maxBytes: Long
        get() = if (maxSizeMb <= 0) Long.MAX_VALUE else maxSizeMb.toLong() * 1024 * 1024

    val minBytes: Long
        get() = minSizeKb.coerceAtLeast(0).toLong() * 1024

    /** 解析出要抓的图片类型集合；空则全抓 */
    val enabledTypes: Set<ImageType>
        get() {
            val names = imageTypes.split(',', '，', ' ')
                .map { it.trim().uppercase() }
                .filter { it.isNotEmpty() }
            if (names.isEmpty()) return ImageType.entries.toSet()
            val set = names.mapNotNull { n -> ImageType.entries.firstOrNull { it.name == n } }.toSet()
            return if (set.isEmpty()) ImageType.entries.toSet() else set
        }
}

/**
 * 设置仓库：每次写入立即落盘（自动保存），并推给 UI。
 * 界面不需要“保存”按钮 —— 任何改动立刻写进 SharedPreferences。
 */
object Prefs {

    private const val FILE = "xkw_grab_prefs"
    private lateinit var sp: SharedPreferences

    private val _settings = MutableStateFlow(Settings())
    val settings: StateFlow<Settings> = _settings.asStateFlow()

    fun init(ctx: Context) {
        sp = ctx.applicationContext.getSharedPreferences(FILE, Context.MODE_PRIVATE)
        _settings.value = load()
    }

    private fun load(): Settings {
        val d = Settings()
        return Settings(
            captureMode = enumOf(sp.getString("captureMode", null), d.captureMode),
            vpnApps = sp.getString("vpnApps", d.vpnApps) ?: d.vpnApps,
            lspTargets = sp.getString("lspTargets", d.lspTargets) ?: d.lspTargets,
            lspWriteToDisk = sp.getBoolean("lspWriteToDisk", d.lspWriteToDisk),
            captureEnabled = sp.getBoolean("captureEnabled", d.captureEnabled),
            format = enumOf(sp.getString("format", null), d.format),
            maxSizeMb = sp.getInt("maxSizeMb", d.maxSizeMb),
            minSizeKb = sp.getInt("minSizeKb", d.minSizeKb),
            hostFilter = enumOf(sp.getString("hostFilter", null), d.hostFilter),
            customHosts = sp.getString("customHosts", d.customHosts) ?: d.customHosts,
            imageTypes = sp.getString("imageTypes", d.imageTypes) ?: d.imageTypes,
            skipThumbs = sp.getBoolean("skipThumbs", d.skipThumbs),
            targetPackage = sp.getString("targetPackage", d.targetPackage) ?: d.targetPackage,
            autoLaunchTarget = sp.getBoolean("autoLaunchTarget", d.autoLaunchTarget),
            saveDir = sp.getString("saveDir", d.saveDir) ?: d.saveDir,
            proxyPort = sp.getInt("proxyPort", d.proxyPort),
            useSystemProxy = sp.getBoolean("useSystemProxy", d.useSystemProxy),
            captureHttps = sp.getBoolean("captureHttps", d.captureHttps),
            previewColumns = sp.getInt("previewColumns", d.previewColumns).coerceIn(2, 3),
            pdfName = sp.getString("pdfName", d.pdfName) ?: d.pdfName,
            pdfPageMode = enumOf(sp.getString("pdfPageMode", null), d.pdfPageMode),
            pdfMarginMm = sp.getInt("pdfMarginMm", d.pdfMarginMm),
            pinnedHosts = sp.getString("pinnedHosts", d.pinnedHosts) ?: d.pinnedHosts
        )
    }

    private inline fun <reified T : Enum<T>> enumOf(name: String?, def: T): T =
        runCatching { enumValueOf<T>(name ?: "") }.getOrDefault(def)

    fun update(block: (Settings) -> Settings) {
        val next = block(_settings.value)
        _settings.value = next
        persist(next)
    }

    private fun persist(s: Settings) {
        sp.edit()
            .putString("captureMode", s.captureMode.name)
            .putString("vpnApps", s.vpnApps)
            .putString("lspTargets", s.lspTargets)
            .putBoolean("lspWriteToDisk", s.lspWriteToDisk)
            .putBoolean("captureEnabled", s.captureEnabled)
            .putString("format", s.format.name)
            .putInt("maxSizeMb", s.maxSizeMb)
            .putInt("minSizeKb", s.minSizeKb)
            .putString("hostFilter", s.hostFilter.name)
            .putString("customHosts", s.customHosts)
            .putString("imageTypes", s.imageTypes)
            .putBoolean("skipThumbs", s.skipThumbs)
            .putString("targetPackage", s.targetPackage)
            .putBoolean("autoLaunchTarget", s.autoLaunchTarget)
            .putString("saveDir", s.saveDir)
            .putInt("proxyPort", s.proxyPort)
            .putBoolean("useSystemProxy", s.useSystemProxy)
            .putBoolean("captureHttps", s.captureHttps)
            .putInt("previewColumns", s.previewColumns)
            .putString("pdfName", s.pdfName)
            .putString("pdfPageMode", s.pdfPageMode.name)
            .putInt("pdfMarginMm", s.pdfMarginMm)
            .putString("pinnedHosts", s.pinnedHosts)
            .apply()
    }
}
