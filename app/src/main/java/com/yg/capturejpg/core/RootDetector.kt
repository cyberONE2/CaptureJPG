package com.yg.capturejpg.core

import android.os.Build
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader

/**
 * 多种 root 方案检测：Magisk / KernelSU / APatch / SuperSU 系 / 通用 su。
 * 设计成「证据列表」，不只是一个布尔值，方便在界面上给用户看清楚到底是哪一路 root。
 */
object RootDetector {

    data class Finding(val suite: String, val detail: String, val hit: Boolean)

    data class Report(
        val rooted: Boolean,
        val shellUid: Int,
        val findings: List<Finding>
    )

    private val SU_PATHS = listOf(
        "/system/bin/su", "/system/xbin/su", "/sbin/su", "/su/bin/su",
        "/system/sd/xbin/su", "/system/bin/failsafe/su", "/data/local/su",
        "/data/local/bin/su", "/data/local/xbin/su", "/vendor/bin/su",
        "/debug_ramdisk/su", "/system/bin/ksu", "/data/adb/ksu/bin/su"
    )

    fun detect(): Report {
        val findings = mutableListOf<Finding>()

        // 1) su 可执行文件路径
        val foundSu = SU_PATHS.filter { File(it).exists() }
        findings += Finding("通用 su", if (foundSu.isEmpty()) "未发现 su 可执行文件" else foundSu.joinToString(), foundSu.isNotEmpty())

        // 2) which su
        val which = runShell("which su || command -v su", asRoot = false)
        findings += Finding("PATH 中的 su", which.ifBlank { "PATH 内没有 su" }, which.isNotBlank())

        // 3) Magisk
        val magiskPaths = listOf(
            "/sbin/.magisk", "/data/adb/magisk", "/data/adb/modules",
            "/cache/.disable_magisk", "/dev/.magisk.unblock"
        ).filter { File(it).exists() }
        val magiskPkg = pkgInstalled("com.topjohnwu.magisk")
        findings += Finding(
            "Magisk",
            buildString {
                if (magiskPaths.isNotEmpty()) append("路径 " + magiskPaths.joinToString())
                if (magiskPkg) { if (isNotEmpty()) append("；") ; append("已安装 Magisk 管理器") }
                if (isEmpty()) append("未发现 Magisk 痕迹")
            },
            magiskPaths.isNotEmpty() || magiskPkg
        )

        // 4) KernelSU
        val ksuPaths = listOf("/data/adb/ksu", "/data/adb/ksud", "/data/adb/ksu/bin").filter { File(it).exists() }
        val ksuPkg = pkgInstalled("me.weishu.kernelsu")
        val ksuKernel = runShell("uname -r | grep -i -E 'kernelsu|ksu'", asRoot = false).isNotBlank()
        findings += Finding(
            "KernelSU",
            buildString {
                if (ksuPaths.isNotEmpty()) append("路径 " + ksuPaths.joinToString())
                if (ksuPkg) { if (isNotEmpty()) append("；") ; append("已安装 KernelSU 管理器") }
                if (ksuKernel) { if (isNotEmpty()) append("；") ; append("内核版本串含 KernelSU") }
                if (isEmpty()) append("未发现 KernelSU 痕迹")
            },
            ksuPaths.isNotEmpty() || ksuPkg || ksuKernel
        )

        // 5) APatch
        val apPaths = listOf("/data/adb/ap", "/data/adb/apd").filter { File(it).exists() }
        val apPkg = pkgInstalled("me.bmax.apatch")
        findings += Finding(
            "APatch",
            buildString {
                if (apPaths.isNotEmpty()) append("路径 " + apPaths.joinToString())
                if (apPkg) { if (isNotEmpty()) append("；") ; append("已安装 APatch 管理器") }
                if (isEmpty()) append("未发现 APatch 痕迹")
            },
            apPaths.isNotEmpty() || apPkg
        )

        // 6) test-keys / adb root 痕迹
        val tags = Build.TAGS ?: ""
        findings += Finding("系统签名", "Build.TAGS=$tags", tags.contains("test-keys"))

        // 7) 真正去要一次 root shell
        val idOut = runShell("id", asRoot = true)
        val uid = Regex("uid=(\\d+)").find(idOut)?.groupValues?.get(1)?.toIntOrNull() ?: -1
        findings += Finding("root shell", if (uid == 0) "su -c id 返回 uid=0" else "su -c id 未拿到 uid=0（${idOut.take(60).ifBlank { "无输出" }}）", uid == 0)

        val rooted = uid == 0 || findings.count { it.hit } >= 2
        return Report(rooted, uid, findings)
    }

    private fun pkgInstalled(pkg: String): Boolean = try {
        val p = Runtime.getRuntime().exec(arrayOf("pm", "path", pkg))
        val out = p.inputStream.bufferedReader().readText()
        out.contains("package:")
    } catch (t: Throwable) {
        false
    }

    /** 用 Runtime 走一遍 su，取 stdout；失败返回空串。 */
    fun runShell(cmd: String, asRoot: Boolean): String = try {
        val full = if (asRoot) arrayOf("su", "-c", cmd) else arrayOf("sh", "-c", cmd)
        val p = Runtime.getRuntime().exec(full)
        val out = BufferedReader(InputStreamReader(p.inputStream)).use { it.readText() }
        p.waitFor()
        out.trim()
    } catch (t: Throwable) {
        ""
    }
}
