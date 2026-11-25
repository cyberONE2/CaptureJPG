package com.yg.capturejpg

import android.app.Application
import android.content.Context
import android.os.Build
import com.yg.capturejpg.core.CrashLogger
import com.yg.capturejpg.core.Prefs
import com.yg.capturejpg.core.PrivilegeManager
import com.yg.capturejpg.core.StartupLog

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
        StartupLog.mark("App.onCreate 完成")
    }
}
