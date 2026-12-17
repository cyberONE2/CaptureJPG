package com.yg.capturejpg.core

import android.content.Context
import android.content.SharedPreferences
import com.yg.capturejpg.App

/**
 * 系统全局 HTTP 代理的「可恢复」管理（支持多用户 / 应用分身）。
 *
 * 背景：代理解密方式需要 `settings put global http_proxy 127.0.0.1:<port>`。
 * 这行设置会**持久化**在 Android 的 settings 数据库里，重启也不会自己消失。
 * 一旦代理进程停了（用户点停止、划掉任务卡、被系统杀进程），
 * 全局代理仍指向一个没人监听的本地端口 —— 所有走系统代理的 App（微信、小程序等）
 * 都会连接被拒，表现就是「整机/某几个 App 不能联网」。
 *
 * 多用户：Android 的 `global http_proxy` 是按用户隔离的。小米「应用双开 / 应用分身」
 * 里的 App 运行在独立用户（通常是 999）中，只给 user 0 写代理时，分身里的 App
 * 根本不会走本地代理，也就抓不到任何图片。所以这里会枚举系统里的全部用户，
 * 逐个写入，退出时再逐个恢复原始值。
 *
 * 所以这里把「我改过哪些用户的代理」这件事落盘：
 * 1. 设置前先记下每个用户的原始值（通常是空 / null）
 * 2. 任何退出路径（停止、onDestroy、onTaskRemoved、下次启动的兜底）
 *    都调用 [restore]：把原始值写回去、没有原始值就删掉该设置
 * 3. 重复调用安全（幂等），没有标记时什么都不做
 *
 * 注意：所有读写都走 root shell（`settings` 命令），因为普通应用无权改 global 设置。
 */
object SystemProxy {

    private const val PREF = "xkw_proxy_state"
    private const val KEY_APPLIED = "applied_by_us"
    private const val KEY_ORIGINAL = "original_value" // 兼容旧版本：user 0 的原始值
    private const val KEY_PORT = "applied_port"
    private const val KEY_USERS = "applied_users"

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

    /** 上次由本应用写过代理的用户（至少包含 0；旧版本只有 0） */
    fun appliedUsers(): List<Int> {
        ensureInit()
        val raw = sp.getString(KEY_USERS, "").orEmpty()
        val list = raw.split(',').mapNotNull { it.trim().toIntOrNull() }.distinct().sorted()
        return if (list.isEmpty()) listOf(0) else list
    }

    private fun origKey(user: Int): String = "orig_user_$user"

    private fun origFor(user: Int): String {
        val v = sp.getString(origKey(user), null)
        if (v != null) return v
        // 旧版本只记了 user 0 的原始值
        return if (user == 0) sp.getString(KEY_ORIGINAL, "").orEmpty() else ""
    }

    /**
     * 当前系统代理值。
     * 默认读 user 0；`user` 传其它值时读对应用户（用于诊断 / 分身用户）。
     */
    fun currentValue(user: Int = 0): String {
        val out = if (user == 0) {
            runRoot("settings get global http_proxy")
        } else {
            runRoot("settings --user $user get global http_proxy 2>/dev/null")
        }
        return out.trim()
    }

    /** 枚举系统里所有用户 ID（包含 0 和分身 / 工作资料用户） */
    fun listUsers(): List<Int> {
        val out = runRoot("dumpsys user 2>/dev/null; pm list users 2>/dev/null; cmd user list 2>/dev/null")
        val ids = Regex("UserInfo\\{(\\d+):").findAll(out)
            .map { it.groupValues[1].toIntOrNull() }
            .filterNotNull()
            .toMutableSet()
        // dumpsys user 里形如 "UserInfo{999:Clone}: ..."
        Regex("UserInfo\\{(\\d+):").findAll(out).forEach { m ->
            m.groupValues[1].toIntOrNull()?.let { ids.add(it) }
        }
        // cmd user list 的输出形态（"0:..."）
        Regex("(?m)^\\s*(\\d+):").findAll(out).forEach { m ->
            m.groupValues[1].toIntOrNull()?.let { ids.add(it) }
        }
        ids.add(0)
        // MIUI 的应用双开 / 应用分身跑在独立用户上（常见 999），有的 ROM 不在
        // `pm list users` 里列出它，这里在只发现主用户时探测一次已知的克隆用户 id
        if (ids.size == 1) {
            val probe = runRoot(
                "for u in 999 998; do " +
                    "pm list packages --user \$u 2>/dev/null | grep -q '^package:' && echo UID=\$u; " +
                    "done"
            )
            Regex("UID=(\\d+)").findAll(probe).forEach { m ->
                m.groupValues[1].toIntOrNull()?.let { ids.add(it) }
            }
        }
        return ids.sorted()
    }

    /**
     * 把系统代理指向 127.0.0.1:port，并记住每个用户的原始值以便恢复。
     * 返回 true 表示 user 0 设置成功且系统读回来确实是我们写的值。
     */
    fun apply(port: Int): Boolean {
        ensureInit()
        val users = listUsers()
        val wasApplied = isApplied()
        val prevUsers = if (wasApplied) appliedUsers() else emptyList()

        // 记录每个用户第一次被我们修改前的原始值
        for (u in users) {
            if (!wasApplied || !prevUsers.contains(u)) {
                val orig = sanitizeOriginal(currentValue(u))
                sp.edit().putString(origKey(u), orig).apply()
            }
        }
        sp.edit()
            .putBoolean(KEY_APPLIED, true)
            .putInt(KEY_PORT, port)
            .putString(KEY_USERS, users.joinToString(","))
            .apply()

        // 逐个用户写入；user 0 用不带 --user 的老命令，兼容所有 ROM
        var user0Ok = false
        val okUsers = mutableListOf<Int>()
        for (u in users) {
            val out = if (u == 0) {
                runRoot("settings put global http_proxy 127.0.0.1:$port; settings get global http_proxy")
            } else {
                runRoot(
                    "settings --user $u put global http_proxy 127.0.0.1:$port 2>/dev/null; " +
                        "settings --user $u get global http_proxy 2>/dev/null"
                )
            }
            val ok = out.contains(":$port")
            if (ok && u == 0) user0Ok = true
            if (ok) okUsers.add(u)
        }
        if (!user0Ok) {
            // 没设成功就不要留下标记，免得以后误删用户的原始代理
            clearState()
            return false
        }

        // 再挂一个 root 侧的看门狗：即使 App 被强行杀进程（划掉任务卡、强行停止），
        // 它也会在发现本进程消失后把系统代理清掉，避免手机永久断网。
        installWatchdog(port, users)
        return true
    }

    /** 实际写入成功的用户（供日志显示） */
    fun verifiedUsers(port: Int): List<Int> {
        return listUsers().filter { u ->
            val v = currentValue(u)
            v.contains(":$port")
        }
    }

    /**
     * 看门狗：由 root shell 在后台跑一个循环，盯住当前 App 进程的 pid。
     * 进程一消失（被系统杀、被强停、被划掉），立刻恢复所有用户的系统代理。
     *
     * 用 marker 文件里的 token 防止「旧看门狗误清掉新会话的代理」：
     * 每次 apply 都会覆盖 marker，旧看门狗发现内容不是自己的就退出。
     */
    private fun installWatchdog(port: Int, users: List<Int>) {
        val marker = "/data/local/tmp/xkw_proxy_watch"
        val token = java.util.UUID.randomUUID().toString().take(8)
        val pid = android.os.Process.myPid()
        val mark = "$pid:$token"

        // 恢复命令（每个用户：没有原始值 -> 删除；有原始值 -> 写回）
        val restoreCmd = users.joinToString("; ") { u ->
            val orig = origFor(u)
            val prefix = if (u == 0) "settings" else "settings --user $u"
            if (orig.isBlank()) {
                "$prefix delete global http_proxy 2>/dev/null; " +
                    "$prefix put global http_proxy :0 2>/dev/null; " +
                    "$prefix delete global http_proxy 2>/dev/null"
            } else {
                "$prefix put global http_proxy '$orig' 2>/dev/null"
            }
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
     * 恢复所有用户的系统代理到本应用修改前的状态。
     *
     * 即使 `useSystemProxy` 设置已经被关掉、或服务是被杀掉的，
     * 只要落盘标记还在，这里就会尝试恢复。
     */
    fun restore(): Boolean {
        ensureInit()
        if (!isApplied()) return false

        // 先让看门狗自行退出，免得它稍后又把代理写回去
        runCatching { runRoot("rm -f /data/local/tmp/xkw_proxy_watch") }

        val users = appliedUsers()
        var allDone = true
        for (u in users) {
            val orig = origFor(u)
            val prefix = if (u == 0) "settings" else "settings --user $u"
            val cmds: String
            if (orig.isBlank()) {
                // 原始值就是「没有代理」：删掉这个设置（再补一下 :0，兼容老 ROM 的读取方式）
                cmds = "$prefix delete global http_proxy 2>/dev/null; " +
                    "$prefix put global http_proxy :0 2>/dev/null; " +
                    "$prefix delete global http_proxy 2>/dev/null; " +
                    "echo DONE; $prefix get global http_proxy 2>/dev/null"
            } else {
                cmds = "$prefix put global http_proxy '$orig'; " +
                    "echo DONE; $prefix get global http_proxy 2>/dev/null"
            }
            val out = runRoot(cmds)
            if (!out.contains("DONE")) allDone = false
        }
        if (allDone) clearState()
        return allDone
    }

    /** 供「立即修复网络」按钮调用：强制清掉所有用户，不依赖本应用原来的标记 */
    fun forceClear(): Boolean {
        // 先让看门狗退出（否则它可能稍后又把代理写回去）
        runCatching { runRoot("rm -f /data/local/tmp/xkw_proxy_watch") }
        val users = (listUsers() + appliedUsers()).distinct().sorted()
        var allDone = true
        for (u in users) {
            val prefix = if (u == 0) "settings" else "settings --user $u"
            val out = runRoot(
                "$prefix delete global http_proxy 2>/dev/null; " +
                    "$prefix put global http_proxy :0 2>/dev/null; " +
                    "$prefix delete global http_proxy 2>/dev/null; " +
                    "echo DONE; $prefix get global http_proxy 2>/dev/null"
            )
            if (!out.contains("DONE")) allDone = false
        }
        if (allDone) clearState()
        return allDone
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
        val ed = sp.edit()
            .remove(KEY_APPLIED)
            .remove(KEY_ORIGINAL)
            .remove(KEY_PORT)
            .remove(KEY_USERS)
        // 清掉每个用户的原始值
        sp.all.keys.filter { it.startsWith("orig_user_") }.forEach { ed.remove(it) }
        ed.apply()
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
