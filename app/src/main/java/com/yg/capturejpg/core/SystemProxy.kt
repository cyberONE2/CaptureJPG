package com.yg.capturejpg.core

import android.content.Context
import android.content.SharedPreferences
import com.yg.capturejpg.App

/**
 * 系统全局 HTTP 代理的「可恢复」管理。
 *
 * 背景：代理解密方式需要 `settings put global http_proxy 127.0.0.1:<port>`。
 * 这行设置会**持久化**在 Android 的 settings 数据库里，重启也不会自己消失。
 * 一旦代理进程停了（用户点停止、划掉任务卡、被系统杀进程），
 * 全局代理仍指向一个没人监听的本地端口 —— 所有走系统代理的 App（微信、小程序等）
 * 都会连接被拒，表现就是「整机/某几个 App 不能联网」。
 *
 * 所以这里把「我改过代理」这件事落盘：
 * 1. 设置前先记下原始值（通常是空 / null），并打上「由本应用设置」的标记
 * 2. 任何退出路径（停止、onDestroy、onTaskRemoved、下次启动的兜底）
 *    都调用 [restore]：把原始值写回去、没有原始值就删掉该设置
 * 3. 重复调用安全（幂等），没有标记时什么都不做
 *
 * 注意：所有读写都走 root shell（`settings` 命令），因为普通应用无权改 global 设置。
 */
object SystemProxy {

    private const val PREF = "xkw_proxy_state"
    private const val KEY_APPLIED = "applied_by_us"
    private const val KEY_ORIGINAL = "original_value"
    private const val KEY_PORT = "applied_port"

    private lateinit var sp: SharedPreferences

    /** 旧版本残留检查：每个 versionCode 只做一次，避免每次冷启动都弹 su 框 */
    var legacyCheckedVersion: Int
        get() {
            ensureInit()
            return sp.getInt("legacy_checked_version", 0)
        }
        set(v) {
            ensureInit()
            sp.edit().putInt("legacy_checked_version", v).apply()
        }

    fun init(ctx: Context) {
        sp = ctx.applicationContext.getSharedPreferences(PREF, Context.MODE_PRIVATE)
    }

    private fun ensureInit() {
        if (!::sp.isInitialized) {
            // 万一调用方没 init，退回用 App 全局 context
            init(App.self)
        }
    }

    /** 本应用当前是否「改过系统代理且还没恢复」 */
    fun isApplied(): Boolean {
        ensureInit()
        return sp.getBoolean(KEY_APPLIED, false)
    }

    /** 上次由本应用设置的端口（0 = 没有） */
    fun appliedPort(): Int {
        ensureInit()
        return sp.getInt(KEY_PORT, 0)
    }

    /** 当前系统里的代理值（读 `settings get global http_proxy`） */
    fun currentValue(): String = runRoot("settings get global http_proxy").trim()

    /**
     * 把系统代理指向 127.0.0.1:port，并记住原始值以便恢复。
     * 返回 true 表示设置成功且系统读回来确实是我们写的值。
     */
    fun apply(port: Int): Boolean {
        ensureInit()
        // 只在第一次改的时候记录原始值；重复启动不要把自己的地址当成原始值
        if (!isApplied()) {
            val orig = sanitizeOriginal(currentValue())
            sp.edit()
                .putBoolean(KEY_APPLIED, true)
                .putString(KEY_ORIGINAL, orig)
                .putInt(KEY_PORT, port)
                .apply()
        } else {
            sp.edit().putInt(KEY_PORT, port).apply()
        }

        val out = runRoot(
            "settings put global http_proxy 127.0.0.1:$port; settings get global http_proxy"
        )
        val ok = out.contains(":$port")
        if (!ok) {
            // 没设成功就不要留下标记，免得以后误删用户的原始代理
            clearState()
            return false
        }
        // 再挂一个 root 侧的看门狗：即使 App 被强行杀进程（划掉任务卡、强行停止），
        // 它也会在发现本进程消失后把系统代理清掉，避免手机永久断网。
        installWatchdog(port)
        return true
    }

    /**
     * 看门狗：由 root shell 在后台跑一个循环，盯住当前 App 进程的 pid。
     * 进程一消失（被系统杀、被强停、被划掉），立刻恢复系统代理。
     *
     * 用 marker 文件里的 token 防止「旧看门狗误清掉新会话的代理」：
     * 每次 apply 都会覆盖 marker，旧看门狗发现内容不是自己的就退出。
     */
    private fun installWatchdog(port: Int) {
        val marker = "/data/local/tmp/xkw_proxy_watch"
        val token = java.util.UUID.randomUUID().toString().take(8)
        val pid = android.os.Process.myPid()
        val mark = "$pid:$token"
        val orig = sp.getString(KEY_ORIGINAL, "").orEmpty()

        // 恢复命令（两种情况：没有原始值 -> 删除；有原始值 -> 写回）
        val restoreCmd = if (orig.isBlank()) {
            "settings delete global http_proxy 2>/dev/null; " +
                "settings put global http_proxy :0 2>/dev/null; " +
                "settings delete global http_proxy 2>/dev/null"
        } else {
            "settings put global http_proxy $orig 2>/dev/null"
        }

        // 把脚本写成文件再执行：避免多层引号在 su -c 里被转义吃掉。
        // 脚本逻辑：
        //   循环：marker 还在 && 内容是本会话的 mark && 本进程还活着 -> 睡 3 秒
        //   退出循环后：如果 marker 仍属于本会话，说明是进程被杀（不是正常 stop），
        //              立即恢复系统代理。
        val script = buildString {
            append("MARKER=").append(marker).append('\n')
            append("MARK='").append(mark).append("'\n")
            append("PID=").append(pid).append('\n')
            append("while [ -f \"\$MARKER\" ] && [ \"\$(cat \"\$MARKER\" 2>/dev/null)\" = \"\$MARK\" ] && kill -0 \"\$PID\" 2>/dev/null; do sleep 3; done").append('\n')
            append("if [ -f \"\$MARKER\" ] && [ \"\$(cat \"\$MARKER\" 2>/dev/null)\" = \"\$MARK\" ]; then").append('\n')
            append("  ").append(restoreCmd).append('\n')
            append("  rm -f \"\$MARKER\"").append('\n')
            append("fi").append('\n')
        }
        val path = "/data/local/tmp/xkw_proxy_watch.sh"
        runRoot(
            "mkdir -p /data/local/tmp; " +
                "printf '%s' " + shellQuote(script) + " > " + path + "; " +
                "chmod 700 " + path + "; " +
                "printf '%s' " + shellQuote(mark) + " > " + marker + "; " +
                "nohup sh " + path + " </dev/null >/dev/null 2>&1 &"
        )
    }

    /** 用单引号安全包裹一段文本（内部单引号替换为 '\''） */
    private fun shellQuote(s: String): String =
        "'" + s.replace("'", "'\\''") + "'"

    /**
     * 恢复系统代理到本应用修改前的状态。
     *
     * 即使 `useSystemProxy` 设置已经被关掉、或服务是被杀掉的，
     * 只要落盘标记还在，这里就会尝试恢复。
     */
    fun restore(): Boolean {
        ensureInit()
        if (!isApplied()) return false

        // 先让看门狗自行退出，免得它稍后又把代理写回去
        runCatching { runRoot("rm -f /data/local/tmp/xkw_proxy_watch") }

        val orig = sp.getString(KEY_ORIGINAL, "").orEmpty()
        val cmds: String
        if (orig.isBlank()) {
            // 原始值就是「没有代理」：删掉这个设置（再补一下 :0，兼容老 ROM 的读取方式）
            cmds = "settings delete global http_proxy 2>/dev/null; " +
                "settings put global http_proxy :0 2>/dev/null; " +
                "settings delete global http_proxy 2>/dev/null; " +
                "echo DONE; settings get global http_proxy"
        } else {
            cmds = "settings put global http_proxy '$orig'; " +
                "echo DONE; settings get global http_proxy"
        }
        val out = runRoot(cmds)
        val done = out.contains("DONE")
        if (done) clearState()
        return done
    }

    /** 供「立即修复网络」按钮调用：强制清掉，不依赖本应用原来的标记 */
    fun forceClear(): Boolean {
        // 先让看门狗退出（否则它可能稍后又把代理写回去）
        runCatching { runRoot("rm -f /data/local/tmp/xkw_proxy_watch") }
        val out = runRoot(
            "settings delete global http_proxy 2>/dev/null; " +
                "settings put global http_proxy :0 2>/dev/null; " +
                "settings delete global http_proxy 2>/dev/null; " +
                "echo DONE; settings get global http_proxy"
        )
        val ok = out.contains("DONE")
        if (ok) clearState()
        return ok
    }

    /** 当前系统代理是否仍指向某个本机回环端口（可能是一个已经死掉的代理） */
    fun isLoopbackProxy(value: String = currentValue()): Boolean {
        val v = value.trim()
        if (v.isBlank() || v == "null" || v == ":0") return false
        return v.startsWith("127.0.0.1:") || v.startsWith("localhost:") ||
            v.startsWith("[::1]:")
    }

    private fun clearState() {
        ensureInit()
        sp.edit()
            .remove(KEY_APPLIED)
            .remove(KEY_ORIGINAL)
            .remove(KEY_PORT)
            .apply()
        // 让看门狗自行退出
        runCatching { runRoot("rm -f /data/local/tmp/xkw_proxy_watch") }
    }

    /** 原始代理值只允许安全字符，避免把来自设置的字符串拼进 shell 时被注入 */
    private fun sanitizeOriginal(v: String): String {
        val t = v.trim()
        if (t.isBlank() || t == "null" || t == ":0") return ""
        if (!Regex("^[A-Za-z0-9._:\\-\\[\\]%]+$").matches(t)) return ""
        // 不能把我们自己的地址记成「原始值」
        if (t.startsWith("127.0.0.1:") || t.startsWith("localhost:")) return ""
        return t
    }

    /**
     * 直接以 root 跑 shell（不依赖 PrivilegeManager.state 是否已经刷新）。
     * 进程被杀后重新启动时，state 可能还是 NONE，但 su 其实是可用的。
     */
    private fun runRoot(cmd: String): String = RootDetector.runShell(cmd, asRoot = true)
}
