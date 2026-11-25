package com.yg.capturejpg.core

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * 特权后端：仅 root。
 *
 * Shizuku 相关实现已整体移除（用户要求）。现在只通过 `su -c` 执行特权命令。
 */
enum class PrivBackend { NONE, ROOT }

data class PrivState(
    val backend: PrivBackend = PrivBackend.NONE,
    val detail: String = "未检测",
    val rootReport: RootDetector.Report? = null
) {
    val canRunShell: Boolean get() = backend != PrivBackend.NONE
    val label: String
        get() = when (backend) {
            PrivBackend.ROOT -> "Root"
            PrivBackend.NONE -> "无特权"
        }
}

object PrivilegeManager {

    private lateinit var ctx: Context
    var state: PrivState = PrivState()
        private set

    fun init(c: Context) {
        ctx = c.applicationContext
    }

    /** 探测当前可用的特权后端 */
    suspend fun refresh(): PrivState = withContext(Dispatchers.IO) {
        val report = runCatching { RootDetector.detect() }.getOrNull()
        val rootOk = report?.rooted == true

        val next = if (rootOk) {
            PrivState(
                backend = PrivBackend.ROOT,
                detail = "su 已就绪（uid=0），可设置系统代理 / 装根证书",
                rootReport = report
            )
        } else {
            PrivState(
                backend = PrivBackend.NONE,
                detail = buildString {
                    append("未拿到 root 权限。")
                    if (report != null) {
                        append("检测证据 ${report.findings.count { it.hit }} 条：")
                        append(
                            report.findings.filter { it.hit }
                                .joinToString("、") { it.suite }
                                .ifBlank { "无命中项" }
                        )
                    }
                },
                rootReport = report
            )
        }
        state = next
        next
    }

    /** 深度诊断：查 root、Shizuku 残留目录、provider 注册情况 */
    fun deepDiagnose(): String = buildString {
        fun sh(cmd: String): String = runCatching { shell(cmd) }.getOrDefault("")
        appendLine("=== 深度诊断 ===")
        appendLine("[uid]")
        appendLine("  " + sh("id").ifBlank { "  无 su 输出（未获得 root）" })
        appendLine("[root 检测]")
        state.rootReport?.findings?.forEach {
            appendLine("  ${if (it.hit) "●" else "○"} ${it.suite}：${it.detail}")
        }
        appendLine("[系统代理]")
        appendLine("  " + sh("settings get global http_proxy").ifBlank { "  读不到" })
        appendLine("[保存目录]")
        appendLine("  " + Storage.effectivePath())
        appendLine("[证书]")
        appendLine("  " + (if (com.yg.capturejpg.mitm.CertSetup.isInstalled()) "已安装" else "未安装"))
    }

    /** 执行一条 shell 命令（root） */
    fun shell(cmd: String): String = when (state.backend) {
        PrivBackend.ROOT -> RootDetector.runShell(cmd, asRoot = true)
        PrivBackend.NONE -> ""
    }

    fun shellOrNull(cmd: String): String? = shell(cmd).takeIf { it.isNotBlank() }

    // ---------------- 具体特权动作 ----------------

    fun setSystemProxy(port: Int): Boolean {
        val out = shell("settings put global http_proxy 127.0.0.1:$port; settings get global http_proxy")
        return out.contains(":$port")
    }

    fun clearSystemProxy(): Boolean {
        val out = shell("settings put global http_proxy :0; settings get global http_proxy")
        return out.isBlank() || out.contains(":0") || out.contains("null")
    }

    fun forceStop(pkg: String): Boolean =
        shell("am force-stop $pkg && echo OK").contains("OK")

    fun launch(pkg: String): Boolean =
        shell("monkey -p $pkg -c android.intent.category.LAUNCHER 1 >/dev/null 2>&1 && echo OK").contains("OK")
}
