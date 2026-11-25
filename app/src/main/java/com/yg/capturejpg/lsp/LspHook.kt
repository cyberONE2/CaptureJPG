package com.yg.capturejpg.lsp

import android.content.Context
import de.robv.android.xposed.IXposedHookLoadPackage
import de.robv.android.xposed.IXposedHookZygoteInit
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.XposedHelpers
import de.robv.android.xposed.callbacks.XC_LoadPackage

/**
 * LSPosed 模块入口。
 *
 * 原理：在目标 App 进程里 hook OkHttp / Glide / InputStream，拿到**已经解好协议、
 * 已经解好 HTTPS** 的图片字节。所以 HTTP/1.1、HTTP/2、QUIC 一视同仁，
 * 也不受证书固定影响。
 *
 * 注入范围：LSPosed 管理器里勾选的应用。
 * 开关：读主 App 的设置判断当前是否选了「LSPosed 方式」。
 *
 * 多个 hook 点，任何一个生效就能抓到：
 * 1. okhttp3.ResponseBody.bytes()   —— OkHttp 最常用入口
 * 2. okhttp3.ResponseBody.source()  —— 有些库直接拿流
 * 3. okhttp3.Response.body()        —— 拿到 Response 后能补上 URL
 * 4. Glide / Picasso 的图片加载     —— 兜底
 * 5. java.io.File / BitmapFactory   —— 最后兜底，图片最终都要落成字节
 */
class LspHook : IXposedHookLoadPackage, IXposedHookZygoteInit {

    companion object {
        private const val TAG = "CaptureJPG-LSP"
        private const val SELF_PKG = "com.yg.capturejpg"
        private const val PREFS_FILE = "xkw_grab_prefs"

        @Volatile private var enabledCache: Boolean? = null
        @Volatile private var enabledAt = 0L
        @Volatile private var saveDirCache: String? = null
        @Volatile private var saveDirAt = 0L

        /** 当前请求的 URL 放在 ThreadLocal 里，Response 阶段再取 */
        val currentUrl = ThreadLocal<String>()

        /** 模块日志：写 XposedBridge，同时落盘给主 App 显示 */
        fun log(msg: String) {
            XposedBridge.log("[$TAG] $msg")
            runCatching { appendLspLog(msg) }
        }

        private const val LSP_LOG = "/storage/emulated/0/Download/JPGGrab/_lsp.log"

        private fun appendLspLog(msg: String) {
            val t = java.text.SimpleDateFormat("MM-dd HH:mm:ss", java.util.Locale.US)
                .format(java.util.Date())
            val line = "$t  $msg\n"
            // 依次尝试：公共目录 → 目标 App 的 cache（总有一个能写）
            runCatching {
                val f = java.io.File(LSP_LOG)
                if (f.exists() && f.length() > 64 * 1024) f.delete()
                f.parentFile?.mkdirs()
                f.appendText(line)
                return
            }
            runCatching {
                val ctx = currentApp() ?: return
                java.io.File(ctx.cacheDir, "_lsp.log").appendText(line)
            }
        }

        fun currentApp(): Context? = runCatching {
            val at = Class.forName("android.app.ActivityThread")
            at.getMethod("currentApplication").invoke(null) as? Context
        }.getOrNull()

        fun su(cmd: String): String = runCatching {
            val p = Runtime.getRuntime().exec(arrayOf("su", "-c", cmd))
            val out = p.inputStream.bufferedReader().readText()
            p.waitFor()
            out
        }.getOrDefault("")

        /**
         * 是否启用抓图。
         *
         * 早期实现靠 su 读主 App 的 shared_prefs 判断，但：
         * - 目标进程里 su 是异步授权，第一次调用必然拿不到内容
         * - 每次判断都弹 root 提示，体验极差
         * 结果就是永远返回 false，模块从不注入。
         *
         * 现在改成：**LSPosed 里勾选即视为启用**（这是标准 Xposed 语义）。
         * 主 App 只要写了开关文件就抓图；文件不存在也抓（默认开），
         * 让用户能用主 App 的「停止」按钮控制写入。
         */
        fun isEnabled(): Boolean = true

        /** 保存目录：直接写公共 Download/JPGGrab，主 App 的扫描逻辑会收进来 */
        /** 默认目录；实际以配置文件里的 saveDir 为准 */
        private const val DEFAULT_SAVE_DIR = "/storage/emulated/0/Download/JPGGrab"

        /** 主 App 可能把这个配置文件写在任意目录，这里列出所有候选 */
        private fun configCandidates(): List<java.io.File> = listOf(
            java.io.File(DEFAULT_SAVE_DIR, "_lsp_config.txt"),
            java.io.File("/storage/emulated/0/Download/JPGGrab/_lsp_config.txt"),
            java.io.File("/storage/emulated/0/Download/_lsp_config.txt"),
            java.io.File("/sdcard/Download/JPGGrab/_lsp_config.txt")
        )

        /** 找到第一个存在的配置文件 */
        private fun findConfig(): java.io.File? =
            configCandidates().firstOrNull { it.exists() && it.length() > 0 }

        /** 保存目录：优先用配置里写的，其次是默认 */
        @Volatile private var resolvedDir: String? = null

        fun saveDir(): String {
            resolvedDir?.let { return it }
            val d = runCatching {
                findConfig()?.readLines()
                    ?.firstOrNull { it.startsWith("saveDir=") }
                    ?.substringAfter('=')
                    ?.trim()
                    ?.takeIf { it.isNotBlank() }
            }.getOrNull() ?: DEFAULT_SAVE_DIR
            resolvedDir = d
            return d
        }

        /** 读主 App 导出的配置文件（key=value），这是最直接的来源 */
        private fun readFromConfigFile(): Cfg? = runCatching {
            val f = findConfig() ?: return@runCatching null
            val m = f.readLines()
                .mapNotNull { line ->
                    val i = line.indexOf('=')
                    if (i <= 0) null else line.substring(0, i).trim() to line.substring(i + 1).trim()
                }
                .toMap()
            val maxBytes = m["maxBytes"]?.toLongOrNull() ?: return@runCatching null
            val minBytes = m["minBytes"]?.toLongOrNull() ?: return@runCatching null
            val enabled = m["captureEnabled"]?.toBooleanStrictOrNull() ?: true
            val skipThumbs = m["skipThumbs"]?.toBooleanStrictOrNull() ?: true
            val types = (m["imageTypes"] ?: "")
                .split(',', '，')
                .map { it.trim().uppercase() }
                .filter { it.isNotEmpty() }
                .toSet()
                .ifEmpty { setOf("JPG", "PNG") }
            log("配置(文件)：上限 ${maxBytes / 1024}KB 最小 ${minBytes / 1024}KB 类型=${types.joinToString("/")} 启用=$enabled")
            Cfg(maxBytes, minBytes, skipThumbs, enabled, types)
        }.getOrNull()

        /** 主 App 导出的配置，缓存 10 秒 */
        class Cfg(
            val maxBytes: Long,
            val minBytes: Long,
            val skipThumbs: Boolean,
            val enabled: Boolean,
            /** 要抓的图片类型（大写：JPG/PNG/WEBP/GIF/HEIC/BMP） */
            val types: Set<String> = setOf("JPG", "PNG")
        )

        @Volatile private var cfgCache: Cfg? = null
        @Volatile private var cfgAt = 0L

        /** 是否已经成功 hook 到 OkHttp 的任意类，成功后不再重试 */
        @Volatile var okHttpHooked = false

        /** Java 层去重：内容哈希集合 */
        private val savedHashes = java.util.Collections.synchronizedSet(mutableSetOf<Long>())

        /** 判断并登记内容哈希；返回 true 表示是新内容 */
        fun markNewContent(bytes: ByteArray): Boolean {
            var h = -0x340d631b7bdddcdbL  // FNV offset
            for (b in bytes) {
                h = h xor (b.toLong() and 0xFF)
                h *= 0x100000001b3L
            }
            h = h xor bytes.size.toLong()
            return savedHashes.add(h)
        }

        /**
         * 通过 XSharedPreferences 直接读主 App 的 SharedPreferences。
         *
         * 这是最可靠的通道：LSPosed 会把本模块的 prefs 文件权限放开，
         * 目标 App 进程里的模块代码可以直接读，不受存储权限影响。
         * 需要 manifest 里 xposedsharedprefs=true。
         */
        private fun readFromXSp(): Cfg? = runCatching {
            val cls = Class.forName("de.robv.android.xposed.XSharedPreferences")
            val ctor = cls.getConstructor(String::class.java)
            val sp = ctor.newInstance("xkw_grab_prefs")
            cls.getMethod("reload").invoke(sp)
            val maxMb = cls.getMethod("getInt", String::class.java, Int::class.java)
                .invoke(sp, "maxSizeMb", 2) as Int
            val minKb = cls.getMethod("getInt", String::class.java, Int::class.java)
                .invoke(sp, "minSizeKb", 8) as Int
            val enabled = cls.getMethod("getBoolean", String::class.java, Boolean::class.java)
                .invoke(sp, "captureEnabled", true) as Boolean
            val skipThumbs = cls.getMethod("getBoolean", String::class.java, Boolean::class.java)
                .invoke(sp, "skipThumbs", true) as Boolean
            val maxBytes = if (maxMb <= 0) Long.MAX_VALUE else maxMb.toLong() * 1024 * 1024
            val minBytes = minKb.coerceAtLeast(0).toLong() * 1024
            val typeStr = runCatching {
                cls.getMethod("getString", String::class.java, String::class.java)
                    .invoke(sp, "imageTypes", "JPG,PNG") as? String
            }.getOrNull().orEmpty()
            val types = typeStr.split(',', '，')
                .map { it.trim().uppercase() }
                .filter { it.isNotEmpty() }
                .toSet()
                .ifEmpty { setOf("JPG", "PNG") }
            log("配置(XSP)：上限 ${maxMb}MB 最小 ${minKb}KB 类型=${types.joinToString("/")} 启用=$enabled")
            Cfg(maxBytes, minBytes, skipThumbs, enabled, types)
        }.onFailure {
            log("XSharedPreferences 不可用：${it.javaClass.simpleName}")
        }.getOrNull()

        /**
         * 兜底：用 root 直接读主 App 的 prefs.xml。
         * XSharedPreferences 在部分 LSPosed 版本上读 MODE_PRIVATE 的 prefs 会失败，
         * 这条路一定能拿到真实值。su 会弹授权，所以结果缓存 30 秒。
         */
        private fun readFromSuPrefs(): Cfg? = runCatching {
            val xml = su("cat /data/data/$SELF_PKG/shared_prefs/$PREFS_FILE.xml 2>/dev/null")
            if (xml.isBlank()) return@runCatching null

            fun intOf(key: String): Int? =
                Regex("name=\"$key\"[^>]*value=\"(-?\\d+)\"")
                    .find(xml)?.groupValues?.get(1)?.toIntOrNull()
                    ?: Regex("name=\"$key\"[^>]*>\\s*(-?\\d+)\\s*<")
                        .find(xml)?.groupValues?.get(1)?.toIntOrNull()

            fun boolOf(key: String): Boolean? =
                Regex("name=\"$key\"[^>]*value=\"(true|false)\"")
                    .find(xml)?.groupValues?.get(1)?.toBooleanStrictOrNull()

            val maxMb = intOf("maxSizeMb") ?: return@runCatching null
            val minKb = intOf("minSizeKb") ?: 8
            val enabled = boolOf("captureEnabled") ?: true
            val skipThumbs = boolOf("skipThumbs") ?: true
            val maxBytes = if (maxMb <= 0) Long.MAX_VALUE else maxMb.toLong() * 1024 * 1024
            val minBytes = minKb.coerceAtLeast(0).toLong() * 1024
            log("配置(su)：上限 ${maxMb}MB 最小 ${minKb}KB 启用=$enabled")
            Cfg(maxBytes, minBytes, skipThumbs, enabled)
        }.onFailure {
            log("su 读 prefs 失败：${it.javaClass.simpleName}")
        }.getOrNull()

        fun cfg(): Cfg {
            val now = System.currentTimeMillis()
            cfgCache?.let { if (now - cfgAt < 10_000) return it }

            // ① 先用主 App 直接导出的配置文件（值最新，不受 LSPosed 快照延迟影响）
            readFromConfigFile()?.let {
                cfgCache = it
                cfgAt = now
                return it
            }

            // ② 再用 XSharedPreferences
            readFromXSp()?.let {
                cfgCache = it
                cfgAt = now
                return it
            }

            // ③ 最后用 root 直读 prefs.xml
            readFromSuPrefs()?.let {
                cfgCache = it
                cfgAt = now
                return it
            }

            // ② 兜底：读主 App 导出的配置文件
            val fallback = Cfg(2L * 1024 * 1024, 8L * 1024, true, true)
            val parsed = runCatching {
                val f = findConfig()
                if (f == null) {
                    log("配置：未找到 _lsp_config.txt（已试 ${configCandidates().size} 个路径），用默认（上限 2MB / 最小 8KB）")
                    return@runCatching fallback
                }
                val m = f.readLines()
                    .mapNotNull { line ->
                        val i = line.indexOf('=')
                        if (i <= 0) null else line.substring(0, i) to line.substring(i + 1)
                    }
                    .toMap()
                Cfg(
                    maxBytes = m["maxBytes"]?.toLongOrNull() ?: fallback.maxBytes,
                    minBytes = m["minBytes"]?.toLongOrNull() ?: fallback.minBytes,
                    skipThumbs = m["skipThumbs"]?.toBooleanStrictOrNull() ?: fallback.skipThumbs,
                    enabled = m["captureEnabled"]?.toBooleanStrictOrNull() ?: true
                )
            }.getOrDefault(fallback)
            log("配置：来自 ${findConfig()?.absolutePath} 上限 ${parsed.maxBytes / 1024}KB 最小 ${parsed.minBytes / 1024}KB 启用=${parsed.enabled}")
            cfgCache = parsed
            cfgAt = now
            return parsed
        }
    }

    override fun initZygote(startupParam: IXposedHookZygoteInit.StartupParam) {
        log("模块已加载（zygote）")
    }

    /**
     * 每次 handleLoadPackage 都记录包名，方便确认「LSPosed 到底把模块投给了哪些 App」。
     * 如果目标 App 从没出现在日志里，就是作用域没勾它 —— 代码再怎么改都没用。
     */
    private fun traceLoaded(pkg: String) {
        runCatching {
            val f = java.io.File(LSP_LOG)
            f.parentFile?.mkdirs()
            val t = java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.US)
                .format(java.util.Date())
            f.appendText("$t  [加载] $pkg\n")
        }
    }

    override fun handleLoadPackage(lpparam: XC_LoadPackage.LoadPackageParam) {
        val pkg = lpparam.packageName
        // 先记录，再过滤：这样能看出 LSPosed 把模块投给了哪些进程
        if (pkg != "android") traceLoaded(pkg)
        if (pkg == SELF_PKG || pkg == "android") return
        // MIUI 的若干系统进程会加载别的 App 包，注入它们没有意义且污染日志
        if (pkg.startsWith("com.miui.contentcatcher") ||
            pkg.startsWith("com.miuix.") ||
            pkg.startsWith("com.miui.") && pkg.contains("catcher")
        ) {
            log("跳过 MIUI 系统进程：$pkg")
            return
        }

        log("=== 开始注入 $pkg ===")
        log("进程：${lpparam.processName}")

        // 主方案：native 层 hook SSL_read / SSL_write
        // 这一层是所有 HTTPS 流量的必经之路，HTTP/2 和证书固定都不影响
        val cfg = cfg()
        val ok = NativeSslHook.start(
            saveDir = saveDir(),
            minBytes = cfg.minBytes,
            maxBytes = cfg.maxBytes,
            enabled = cfg.enabled
        ) { bytes ->
            log("抓到 ${bytes}B（native）")
        }

        if (ok) {
            log("native SSL hook 已启动")
            // 每 5 秒把最新配置同步给 native（用户可能中途改设置）
            scheduleConfigSync()
            log(NativeSslHook.status().lineSequence().joinToString(" | "))
        } else {
            log("⚠ native SSL hook 启动失败：${NativeSslHook.lastError}")
            log("降级到 Java 层 hook")
            // 兜底：Java 层 hook（覆盖 OkHttp / BitmapFactory）
            hookOkHttp(lpparam)
            hookBitmapFactory(lpparam)
            scheduleRetry(lpparam, 0)
        }
        log("=== $pkg 注入完成 ===")
    }

    /** 定期把最新配置同步到 native，保证改设置后立即生效 */
    private fun scheduleConfigSync() {
        runCatching {
            android.os.Handler(android.os.Looper.getMainLooper()).postDelayed(object : Runnable {
                override fun run() {
                    runCatching {
                        val c = cfg()
                        NativeSslHook.updateConfig(saveDir(), c.minBytes, c.maxBytes, c.enabled)
                    }
                    android.os.Handler(android.os.Looper.getMainLooper())
                        .postDelayed(this, 5000)
                }
            }, 5000)
        }
    }

    /** 延迟重试 hook：OkHttp 可能在 Application.onCreate 之后才被加载 */
    private fun scheduleRetry(
        lpparam: XC_LoadPackage.LoadPackageParam,
        attempt: Int
    ) {
        if (attempt >= 6) return
        runCatching {
            android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({
                runCatching {
                    if (okHttpHooked) return@runCatching
                    hookOkHttp(lpparam)
                    if (okHttpHooked) log("延迟第 ${attempt + 1} 次重试成功")
                }
                scheduleRetry(lpparam, attempt + 1)
            }, 500L * (attempt + 1))
        }
    }

    /**
     * 加载目标类。
     *
     * 不用 XposedHelpers.findClass：它内部对类名做字符串处理，
     * 遇到 `okhttp3.ResponseBody` 这种会把 `.` 当成内部类分隔符，
     * 拼出 `okhttp3$ResponseBody` 去查，必然 ClassNotFoundException。
     * 日志里看到的 `okhttp3$ResponseBody 未找到` 就是这个问题。
     */
    private fun loadClass(name: String, cl: ClassLoader): Class<*> =
        Class.forName(name, false, cl)

    /**
     * 在「目标 ClassLoader + 正在运行的 App 的所有 ClassLoader」里找类。
     *
     * 有些 App 用插件化/热修复，OkHttp 被放在动态加载的 dex 里，
     * 用 lpparam.classLoader 找不到。这里遍历当前进程里所有已存在的 ClassLoader 兜底。
     */
    private fun findClassAnywhere(name: String, primary: ClassLoader): Class<*>? {
        runCatching { return Class.forName(name, false, primary) }
        // 兜底：扫所有 ClassLoader
        runCatching {
            val cl = findAppClassLoader(primary)
            if (cl != null && cl !== primary) {
                return Class.forName(name, false, cl)
            }
        }
        return null
    }

    /** 从 ActivityThread 里取当前 App 的 ClassLoader */
    private fun findAppClassLoader(fallback: ClassLoader): ClassLoader? = runCatching {
        val at = Class.forName("android.app.ActivityThread")
        val current = at.getMethod("currentActivityThread").invoke(null)
        val getCl = at.getDeclaredMethod("getClassLoader").apply { isAccessible = true }
        getCl.invoke(current) as? ClassLoader
    }.getOrNull() ?: fallback

    /** 一次性尝试多个候选类名，返回第一个成功的 */
    private fun loadFirst(names: List<String>, cl: ClassLoader): Class<*>? {
        for (n in names) {
            runCatching { return loadClass(n, cl) }
        }
        return null
    }

    // ---------------- OkHttp ----------------

    private fun hookOkHttp(lpparam: XC_LoadPackage.LoadPackageParam) {
        val cl = lpparam.classLoader
        var hooked = 0

        for (className in listOf("okhttp3.ResponseBody", "com.squareup.okhttp.ResponseBody")) {
            runCatching {
                val cls = findClassAnywhere(className, cl) ?: error("未找到 $className")

                // 最可靠：bytes() 返回完整字节数组
                XposedBridge.hookAllMethods(cls, "bytes", object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        runCatching { handleBytes(param.result as? ByteArray) }
                    }
                })

                // string()：少数库把图片当文本读（少见但便宜）
                XposedBridge.hookAllMethods(cls, "string", object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        // 文本不参与图片判断
                    }
                })

                // source()：有些库用 bufferedSource 直接读
                XposedBridge.hookAllMethods(cls, "source", object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        runCatching {
                            val src = param.result ?: return@runCatching
                            val bytes = XposedHelpers.callMethod(src, "readByteArray") as? ByteArray
                            handleBytes(bytes)
                        }
                    }
                })

                hooked++
                okHttpHooked = true
                log("已 hook $className")
            }.onFailure { log("$className 未找到：${it.message}") }
        }

        // 拦截 Response：把 URL 记进 ThreadLocal，给 bytes() 阶段用
        for (className in listOf("okhttp3.Response", "com.squareup.okhttp.Response")) {
            runCatching {
                val cls = findClassAnywhere(className, cl) ?: error("未找到 $className")
                XposedBridge.hookAllMethods(cls, "body", object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        runCatching {
                            val request = XposedHelpers.callMethod(param.thisObject, "request")
                            val url = XposedHelpers.callMethod(request, "url").toString()
                            currentUrl.set(url)
                        }
                    }
                })
                hooked++
                log("已 hook $className.body()")
            }.onFailure { /* 可选 */ }
        }

        if (hooked == 0) {
            log("⚠ ${lpparam.packageName} 没有找到任何 OkHttp 类（可能不用 OkHttp，或类名被混淆）")
        } else {
            log("${lpparam.packageName} OkHttp 相关 hook 点：$hooked 个")
        }
    }

    // ---------------- Glide / 图片库 ----------------

    private fun hookGlide(lpparam: XC_LoadPackage.LoadPackageParam) {
        val cl = lpparam.classLoader
        runCatching {
            // Glide 的 final Bitmap 回调：拿到 Bitmap 说明已经解码，反推不了原始字节，
            // 这里只用于统计，不落盘
            val cls = loadClass("com.bumptech.glide.request.target.CustomTarget", cl)
            XposedBridge.hookAllMethods(cls, "onResourceReady", object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    // 只做标记，实际字节由 OkHttp hook 负责
                }
            })
        }
    }

    // ---------------- 兜底：BitmapFactory ----------------

    /**
     * 有些 App 直接拿 InputStream 交给 BitmapFactory，绕过了 OkHttp 的 bytes()。
     * 这里 hook decodeStream，把流读一份出来（用 mark/reset 不破坏原流程）。
     */
    private fun hookBitmapFactory(lpparam: XC_LoadPackage.LoadPackageParam) {
        runCatching {
            val cls = loadClass("android.graphics.BitmapFactory", lpparam.classLoader)
            XposedBridge.hookAllMethods(cls, "decodeStream", object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    runCatching {
                        val raw = param.args?.getOrNull(0) as? java.io.InputStream ?: return@runCatching
                        // 用 BufferedInputStream 包一层，保证 mark/reset 一定可用
                        val ins = if (raw.markSupported()) raw
                        else java.io.BufferedInputStream(raw, 64 * 1024).also {
                            param.args[0] = it
                        }
                        ins.mark(8 * 1024 * 1024)
                        val buf = java.io.ByteArrayOutputStream()
                        val tmp = ByteArray(8192)
                        var total = 0
                        while (total < 8 * 1024 * 1024) {
                            val n = ins.read(tmp)
                            if (n < 0) break
                            buf.write(tmp, 0, n)
                            total += n
                        }
                        ins.reset()
                        handleBytes(buf.toByteArray())
                    }
                }
            })
            log("已 hook BitmapFactory.decodeStream")
        }.onFailure { log("BitmapFactory decodeStream hook 失败：${it.message}") }

        // decodeByteArray：很多库先把字节读完再解码，这个入口更常见
        runCatching {
            val cls = loadClass("android.graphics.BitmapFactory", lpparam.classLoader)
            XposedBridge.hookAllMethods(cls, "decodeByteArray", object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    runCatching {
                        val data = param.args?.getOrNull(0) as? ByteArray ?: return@runCatching
                        handleBytes(data)
                    }
                }
            })
            log("已 hook BitmapFactory.decodeByteArray")
        }.onFailure { log("decodeByteArray hook 失败：${it.message}") }

        // decodeFile：图片缓存到本地后再解码
        runCatching {
            val cls = loadClass("android.graphics.BitmapFactory", lpparam.classLoader)
            XposedBridge.hookAllMethods(cls, "decodeFile", object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    runCatching {
                        val path = param.args?.getOrNull(0) as? String ?: return@runCatching
                        if (!path.contains("cache", true) && !path.contains("image", true)) return@runCatching
                        val f = java.io.File(path)
                        if (f.exists() && f.length() in 4096..(16L * 1024 * 1024)) {
                            handleBytes(f.readBytes())
                        }
                    }
                }
            })
            log("已 hook BitmapFactory.decodeFile")
        }.onFailure { log("decodeFile hook 失败：${it.message}") }

        // 通用兜底：hook Okio 的 readByteArray（OkHttp / Glide 都用 Okio 读字节）
        runCatching {
            val cls = loadClass("okio.Buffer", lpparam.classLoader)
            XposedBridge.hookAllMethods(cls, "readByteArray", object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    runCatching { handleBytes(param.result as? ByteArray) }
                }
            })
            log("已 hook okio.Buffer.readByteArray")
        }.onFailure { log("okio.Buffer 未找到：${it.message}") }
    }

    // ---------------- 判定与落盘 ----------------

    private fun handleBytes(bytes: ByteArray?) {
        if (bytes == null) return
        if (bytes.size < 512) {
            log("跳过：${bytes.size}B 太小（<512）")
            return
        }
        if (!isImage(bytes)) {
            log("跳过：${bytes.size}B 不是图片")
            return
        }

        val c = cfg()
        if (!c.enabled) {
            log("抓图已关闭，跳过 ${bytes.size}B")
            return
        }

        // 类型过滤
        val type = imageTypeName(bytes)
        if (type != null && !c.types.contains(type)) {
            log("拦截 ${bytes.size}B：类型 $type 未勾选（勾选的是 ${c.types.joinToString("/")}）")
            return
        }

        // 最小体积过滤（设置里的「最小体积 KB」）
        if (c.minBytes > 0 && bytes.size < c.minBytes) {
            log("跳过 ${bytes.size}B < 最小 ${c.minBytes}B")
            return
        }

        // 最大体积过滤（设置里的「单张上限 MB」）
        if (c.maxBytes != Long.MAX_VALUE && bytes.size > c.maxBytes) {
            log("跳过 ${bytes.size}B > 上限 ${c.maxBytes}B（超限不压缩，直接丢弃）")
            return
        }

        deliver(bytes, currentUrl.get().orEmpty())
    }

    /** 返回图片类型名（JPG/PNG/WEBP/GIF/HEIC/BMP），无法识别返回 null */
    private fun imageTypeName(b: ByteArray): String? {
        if (b.size < 12) return null
        if (b[0] == 0xFF.toByte() && b[1] == 0xD8.toByte()) return "JPG"
        if (b[0] == 0x89.toByte() && b[1] == 0x50.toByte() &&
            b[2] == 0x4E.toByte() && b[3] == 0x47.toByte()) return "PNG"
        if (b[0] == 'R'.code.toByte() && b[1] == 'I'.code.toByte() &&
            b[2] == 'F'.code.toByte() && b[3] == 'F'.code.toByte() &&
            b[8] == 'W'.code.toByte() && b[9] == 'E'.code.toByte()) return "WEBP"
        if (b[0] == 'G'.code.toByte() && b[1] == 'I'.code.toByte() &&
            b[2] == 'F'.code.toByte()) return "GIF"
        if (b[4] == 'f'.code.toByte() && b[5] == 't'.code.toByte() &&
            b[6] == 'y'.code.toByte() && b[7] == 'p'.code.toByte()) return "HEIC"
        if (b[0] == 'B'.code.toByte() && b[1] == 'M'.code.toByte()) return "BMP"
        return null
    }

    /** 只靠 magic number 判断，不依赖 Content-Type（很多请求没有） */
    private fun isImage(b: ByteArray): Boolean {
        if (b.size < 12) return false
        // JPEG
        if (b[0] == 0xFF.toByte() && b[1] == 0xD8.toByte() && b[2] == 0xFF.toByte()) return true
        // PNG
        if (b[0] == 0x89.toByte() && b[1] == 0x50.toByte() &&
            b[2] == 0x4E.toByte() && b[3] == 0x47.toByte() &&
            b[4] == 0x0D.toByte() && b[5] == 0x0A.toByte()
        ) return true
        // WebP
        if (b[0] == 0x52.toByte() && b[1] == 0x49.toByte() && b[2] == 0x46.toByte() &&
            b[3] == 0x46.toByte() && b[8] == 0x57.toByte() && b[9] == 0x45.toByte() &&
            b[10] == 0x42.toByte() && b[11] == 0x50.toByte()
        ) return true
        // GIF
        if (b[0] == 0x47.toByte() && b[1] == 0x49.toByte() && b[2] == 0x46.toByte() &&
            b[3] == 0x38.toByte()
        ) return true
        // HEIF (ftyp)
        if (b.size > 12 && b[4] == 0x66.toByte() && b[5] == 0x74.toByte() &&
            b[6] == 0x79.toByte() && b[7] == 0x70.toByte()
        ) {
            val brand = String(b, 8, 4, Charsets.US_ASCII)
            if (brand.startsWith("heic") || brand.startsWith("heix") ||
                brand.startsWith("mif1") || brand.startsWith("msf1")
            ) return true
        }
        return false
    }

    private fun deliver(bytes: ByteArray, url: String) {
        runCatching {
            // 内容去重：同一张图反复请求只留一份
            if (!markNewContent(bytes)) {
                log("跳过 ${bytes.size}B：内容重复")
                return@runCatching
            }

            val ctx = currentApp() ?: return@runCatching

            val ext = when {
                bytes[0] == 0xFF.toByte() -> "jpg"
                bytes[1] == 0x50.toByte() -> "png"
                bytes[0] == 0x47.toByte() -> "gif"
                bytes.size > 12 && bytes[8] == 0x57.toByte() -> "webp"
                else -> "jpg"
            }

            val stamp = System.currentTimeMillis()
            val name = String.format("%d_lsp_%s.%s", stamp, shortName(url), ext)

            val dir = java.io.File(saveDir())
            var ok = false
            runCatching {
                dir.mkdirs()
                java.io.File(dir, name).writeBytes(bytes)
                ok = true
            }
            // 目标进程可能没有外部存储写权限，退回它自己的 cache
            if (!ok) {
                runCatching {
                    val alt = java.io.File(ctx.cacheDir, name)
                    alt.writeBytes(bytes)
                    ok = true
                }
            }
            val c2 = cfg()
            log(
                if (ok) "抓到 ${bytes.size}B → $dir/$name（过滤区间 ${c2.minBytes / 1024}KB~${if (c2.maxBytes == Long.MAX_VALUE) "不限" else "${c2.maxBytes / 1024}KB"}）"
                else "写入失败 ${bytes.size}B"
            )
        }.onFailure { log("落盘失败：${it.message}") }
    }

    private fun currentApp(): Context? = runCatching {
        val at = Class.forName("android.app.ActivityThread")
        at.getMethod("currentApplication").invoke(null) as? Context
    }.getOrNull()

    private fun shortName(url: String): String {
        if (url.isBlank()) return "img"
        return url.substringBefore('?').substringAfterLast('/', "")
            .substringBeforeLast('.', "")
            .replace(Regex("[^A-Za-z0-9_-]"), "")
            .take(16)
            .ifBlank { "img" }
    }
}
