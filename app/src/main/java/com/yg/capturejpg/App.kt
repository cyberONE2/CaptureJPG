package com.yg.capturejpg

import android.app.Application
import android.content.Context
import android.os.Build
import com.yg.capturejpg.core.CrashLogger
import com.yg.capturejpg.core.Prefs
import com.yg.capturejpg.core.PrivilegeManager
import com.yg.capturejpg.core.StartupLog
import com.yg.capturejpg.core.SystemProxy

/**
 * Application。
 *
 * 特权方式只保留 root（Shizuku 相关代码已全部移除）。
 */
class App : Application() {

    companion object {
        lateinit var self: App
            private set

        lateinit var state: AppState
            private set

        /** 当前进程是否主进程 */
        @JvmStatic
        var isMainProcess: Boolean = false
            private set

        /** 当前进程名（避开 Application.getProcessName 的 JVM 签名） */
        @JvmStatic
        var curProcessName: String = ""
            private set
    }

    override fun attachBaseContext(base: Context) {
        super.attachBaseContext(base)

        runCatching {
            curProcessName = if (Build.VERSION.SDK_INT >= 28) getProcessName() else ""
        }
        isMainProcess = curProcessName.isEmpty() ||
                curProcessName == packageName ||
                !curProcessName.contains(":")
    }

    override fun onCreate() {
        super.onCreate()
        self = this

        CrashLogger.install(this)
        StartupLog.init(this)
        StartupLog.mark("App.onCreate 开始 | isMain=$isMainProcess")

        runCatching { SystemProxy.init(this) }

        state = try {
            Prefs.init(this)
            StartupLog.mark("Prefs 完成")
            AppState(this)
        } catch (t: Throwable) {
            StartupLog.mark("AppState 初始化失败：${t.message ?: t.javaClass.simpleName}")
            CrashLogger.record(t, "App.onCreate")
            AppState(this)
        }
        StartupLog.mark("AppState 完成")

        try {
            PrivilegeManager.init(this)
        } catch (t: Throwable) {
            StartupLog.mark("PrivilegeManager.init 失败：${t.message ?: t.javaClass.simpleName}")
            CrashLogger.record(t, "PrivilegeManager.init")
        }
        // 进程被系统重建时，如果上次的代理还指向本机死端口，先清掉再让服务重新设置。
        // 这是「划掉任务卡后代理没恢复导致部分 App 不能联网」的最后一道兜底。
        runCatching {
            Thread {
                runCatching {
                    if (GrabService.proxyRunning) return@runCatching
                    if (SystemProxy.isApplied()) {
                        // 上次是本应用设的代理，按记录的原始值还原
                        SystemProxy.restore()
                    } else {
                        // 老版本（2.3.1 及以前）没有落盘标记，升级后可能残留本应用的代理端口。
                        // 只在「本版本还没做过这次检查」时跑一次，避免每次冷启动都弹 su 授权框。
                        val code = try { packageManager.getPackageInfo(packageName, 0).versionCode } catch (t: Throwable) { 0 }
                        if (SystemProxy.legacyCheckedVersion != code) {
                            SystemProxy.legacyCheckedVersion = code
                            val cur = SystemProxy.currentValue()
                            val expected = "127.0.0.1:${Prefs.settings.value.proxyPort}"
                            if (SystemProxy.isLoopbackProxy(cur) && cur.trim() == expected) {
                                SystemProxy.forceClear()
                                App.state.appendLog("检测到残留的系统代理 $cur，已清除")
                            }
                        }
                    }
                }
            }.apply { isDaemon = true; name = "xkw-proxy-recover"; start() }
        }
        StartupLog.mark("App.onCreate 完成")
    }
}
