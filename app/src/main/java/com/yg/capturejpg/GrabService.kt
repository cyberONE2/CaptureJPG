package com.yg.capturejpg

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.IBinder
import com.yg.capturejpg.core.CaptureMode
import com.yg.capturejpg.core.Prefs
import com.yg.capturejpg.core.PrivilegeManager
import com.yg.capturejpg.core.Storage
import com.yg.capturejpg.core.SystemProxy
import com.yg.capturejpg.mitm.CertSetup
import com.yg.capturejpg.mitm.ProxyServer
import com.yg.capturejpg.ui.MainActivity
import com.yg.capturejpg.ui.OverlayController
import com.yg.capturejpg.vpn.VpnCaptureService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/**
 * 抓包控制服务。
 *
 * 两种模式的启动/停止都由这里统一收口：
 * - **VPN 方式**：转给 [VpnCaptureService]（真正干活的是它）
 * - **代理方式**：在这里起 [ProxyServer]，可选设系统代理、装 CA
 *
 * 悬浮窗与统计两边共用。
 */
class GrabService : Service() {

    companion object {
        const val ACTION_START = "com.yg.capturejpg.START"
        const val ACTION_STOP = "com.yg.capturejpg.STOP"
        const val ACTION_CLEAR = "com.yg.capturejpg.CLEAR"
        const val DEST_PREVIEW = "preview"
        const val DEST_EXPORT = "export"

        private const val CH_ID = "xkw_grab"
        private const val NOTI_ID = 4101

        /** 代理是否确实在跑（App 启动时的兜底恢复要判断这个） */
        @Volatile var proxyRunning = false
            private set

        /** 统一入口：按当前模式决定启哪个服务 */
        fun start(ctx: Context) {
            val mode = Prefs.settings.value.captureMode
            if (mode == CaptureMode.VPN) {
                VpnCaptureService.start(ctx)
                return
            }
            val i = Intent(ctx, GrabService::class.java).setAction(ACTION_START)
            if (Build.VERSION.SDK_INT >= 26) ctx.startForegroundService(i) else ctx.startService(i)
        }

        fun stop(ctx: Context) {
            VpnCaptureService.stop(ctx)
            val i = Intent(ctx, GrabService::class.java).setAction(ACTION_STOP)
            runCatching { ctx.startService(i) }
        }

        fun clearAll(ctx: Context) {
            val n = Storage.clearAll()
            App.state.setShots(Storage.all())
            App.state.resetStats()
            App.state.appendLog("已清空 $n 张图片")
        }

        fun openApp(ctx: Context, dest: String) {
            val i = Intent(ctx, MainActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                putExtra("dest", dest)
            }
            runCatching { ctx.startActivity(i) }
        }
    }

    private var proxy: ProxyServer? = null
    private var overlay: OverlayController? = null
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        Storage.init(this)
        createChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> { stopAll(); return START_NOT_STICKY }
            ACTION_CLEAR -> { clearAll(this); return START_STICKY }
            else -> startAll()
        }
        return START_STICKY
    }

    private fun startAll() {
        val settings = Prefs.settings.value
        // VPN 模式完全由 VpnCaptureService 负责（含悬浮窗），这里什么都不做。
        // 不要再 attachOverlay 后 stopSelf：onDestroy 会把悬浮窗一起收掉。
        if (settings.captureMode == CaptureMode.VPN) {
            App.state.appendLog("VPN 模式由 VPN 服务接管")
            stopSelf()
            return
        }

        startForeground(NOTI_ID, buildNotification("正在启动代理…"))
        App.state.resetStats()

        Storage.switchToConfiguredDir(relocate = true)
        App.state.setShots(Storage.all())
        App.state.appendLog("保存目录：${Storage.effectivePath()}")

        scope.launch {
            val priv = PrivilegeManager.refresh()
            App.state.setPrivilege(priv)
            App.state.appendLog("特权：${priv.backend} / ${priv.detail}")

            // 证书（HTTPS 才需要）
            if (settings.captureHttps) {
                val r = CertSetup.install(this@GrabService)
                App.state.appendLog("证书：${r.message}")
            }

            if (proxy == null) {
                proxy = ProxyServer(
                    port = settings.proxyPort,
                    onCaptured = { bytes ->
                        App.state.bumpCaptured(bytes)
                        App.state.setShots(Storage.all())
                        updateNotification()
                    },
                    onDrop = { reason -> App.state.bumpDropped(reason) },
                    onLog = { line -> App.state.appendLog(line) }
                )
            }
            runCatching { proxy?.start() }.onFailure {
                App.state.appendLog("代理启动失败：${it.message}")
                stopAll(); return@launch
            }

            if (settings.useSystemProxy) {
                val ok = PrivilegeManager.setSystemProxy(settings.proxyPort)
                App.state.appendLog(
                    if (ok) "系统代理已指向 127.0.0.1:${settings.proxyPort}（已记录原值，停止时会还原）"
                    else "系统代理未设置成功（未获得 root），请手动设代理"
                )
                if (!ok) {
                    App.state.appendLog("提示：如果系统里已经残留了 127.0.0.1:${settings.proxyPort} 代理，可到「设置 → 修复系统代理」清掉")
                }
            }

            attachOverlay()
            proxyRunning = true
            App.state.setRunning(true)
            updateNotification()

            if (settings.autoLaunchTarget && settings.targetPackage.isNotBlank()) {
                PrivilegeManager.forceStop(settings.targetPackage)
                kotlinx.coroutines.delay(400)
                val launched = PrivilegeManager.launch(settings.targetPackage)
                App.state.appendLog(
                    if (launched) "已拉起 ${settings.targetPackage}"
                    else "拉起 ${settings.targetPackage} 失败，请手动打开"
                )
            }
        }
    }

    private fun attachOverlay() {
        if (overlay != null) return
        if (hasOverlayPermission(this)) {
            overlay = OverlayController(this).also {
                runCatching { it.show() }.onFailure { e ->
                    App.state.appendLog("悬浮窗失败：${e.message}")
                }
            }
        } else {
            App.state.appendLog("没有悬浮窗权限，请在设置里开启「显示在其他应用上层」")
        }
    }

    private fun hasOverlayPermission(ctx: Context): Boolean =
        if (Build.VERSION.SDK_INT >= 23) android.provider.Settings.canDrawOverlays(ctx) else true

    private fun stopAll() {
        runCatching { overlay?.hide() }
        overlay = null
        runCatching { proxy?.stop() }
        proxy = null
        proxyRunning = false

        // 只要本应用动过系统代理就必须还原 —— 不能用「当前 useSystemProxy 是否为 true」
        // 来当条件：用户可能中途把这个开关关了，而代理还留在系统里。
        restoreSystemProxyIfNeeded()

        App.state.setRunning(false)
        App.state.appendLog("抓包已停止")
        if (Build.VERSION.SDK_INT >= 24) stopForeground(STOP_FOREGROUND_REMOVE) else @Suppress("DEPRECATION") stopForeground(true)
        stopSelf()
    }

    override fun onDestroy() {
        runCatching { overlay?.hide() }
        runCatching { proxy?.stop() }
        proxyRunning = false
        // 进程被系统回收前最后一道还原（如果 stop 正常走过，这里已经是空操作）
        restoreSystemProxyIfNeeded()
        scope.cancel()
        super.onDestroy()
    }

    /** 从最近任务里划掉 App 时也要还原代理 */
    override fun onTaskRemoved(rootIntent: Intent?) {
        // 任务卡被划掉时走到这里：立刻停代理 + 还原系统代理
        proxyRunning = false
        runCatching { proxy?.stop() }
        proxy = null
        restoreSystemProxyIfNeeded()
        // 任务被划掉后服务本身也停掉，避免留下半死不活的状态
        stopSelf()
        super.onTaskRemoved(rootIntent)
    }

    private fun restoreSystemProxyIfNeeded() {
        runCatching {
            // 只在「确认是本应用设过代理」时才还原。
            // 不能凭 isLoopbackProxy() 就清 —— 用户可能同时开着 Clash / v2ray 等
            // 自己的 127.0.0.1 代理，那种情况清掉会误伤。
            if (SystemProxy.isApplied()) {
                SystemProxy.restore()
                App.state.appendLog("系统代理已还原")
            }
        }
    }

    // ---------------- 通知 ----------------

    private fun createChannel() {
        if (Build.VERSION.SDK_INT >= 26) {
            val ch = NotificationChannel(CH_ID, "抓包服务", NotificationManager.IMPORTANCE_LOW)
            ch.setShowBadge(false)
            (getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager).createNotificationChannel(ch)
        }
    }

    private fun buildNotification(text: String): Notification {
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val stop = PendingIntent.getService(
            this, 1, Intent(this, GrabService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val b = if (Build.VERSION.SDK_INT >= 26)
            Notification.Builder(this, CH_ID)
        else @Suppress("DEPRECATION") Notification.Builder(this)
        return b.setContentTitle("应用抓包JPG")
            .setContentText(text)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setOngoing(true)
            .setContentIntent(open)
            .addAction(Notification.Action.Builder(android.R.drawable.ic_delete, "停止", stop).build())
            .build()
    }

    private fun updateNotification() {
        val s = App.state.stats.value
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        runCatching {
            nm.notify(NOTI_ID, buildNotification("已抓 ${s.captured} 张 · 跳过 ${s.dropped}"))
        }
    }
}
