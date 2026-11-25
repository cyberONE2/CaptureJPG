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
import com.yg.capturejpg.core.Prefs
import com.yg.capturejpg.core.PrivilegeManager
import com.yg.capturejpg.core.Storage
import com.yg.capturejpg.mitm.CertSetup
import com.yg.capturejpg.mitm.ProxyServer
import com.yg.capturejpg.ui.MainActivity
import com.yg.capturejpg.ui.OverlayController
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/**
 * 抓包前台服务：起代理 -> 设系统代理 -> 拉起目标应用 -> 挂悬浮窗。
 * 停止时按相反顺序还原（清代理、关悬浮窗、关代理）。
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

        fun start(ctx: Context) {
            val i = Intent(ctx, GrabService::class.java).setAction(ACTION_START)
            if (Build.VERSION.SDK_INT >= 26) ctx.startForegroundService(i) else ctx.startService(i)
        }

        fun stop(ctx: Context) {
            val i = Intent(ctx, GrabService::class.java).setAction(ACTION_STOP)
            runCatching { ctx.startService(i) }
        }

        fun clearAll(ctx: Context) {
            val n = Storage.clearAll()
            App.state.setShots(Storage.all())
            App.state.resetStats()
            App.state.appendLog("已清空 $n 张图片")
        }

        /** 打开主界面并跳到指定页面 */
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
        startForeground(NOTI_ID, buildNotification("正在启动抓包…"))

        App.state.resetStats()

        // LSPosed 模块方式：不要代理、不要系统代理、不要证书，只需要悬浮窗和统计
        if (settings.captureMode == com.yg.capturejpg.core.CaptureMode.LSPOSED) {
            startLspMode(settings)
            return
        }
        // 开始抓包前按当前设置解析保存目录（并尝试把旧文件搬过去）
        Storage.switchToConfiguredDir(relocate = true)
        Storage.exportConfigForModule()
        App.state.setShots(Storage.all())
        App.state.appendLog("保存目录：${Storage.effectivePath()}")

        // 1) 特权
        scope.launch {
            val priv = PrivilegeManager.refresh()
            App.state.setPrivilege(priv)
            App.state.appendLog("特权：${priv.backend} / ${priv.detail}")

            // 2) 证书（HTTPS 才需要）
            if (settings.captureHttps) {
                val r = CertSetup.install(this@GrabService)
                App.state.appendLog("证书：${r.message}")
            }

            // 3) 代理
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

            // 4) 系统代理
            if (settings.useSystemProxy) {
                val ok = PrivilegeManager.setSystemProxy(settings.proxyPort)
                App.state.appendLog(if (ok) "系统代理已指向 127.0.0.1:${settings.proxyPort}"
                else "系统代理未设置成功（未获得 root），请手动设代理")
            }

            // 5) 悬浮窗
            if (hasOverlayPermission(this@GrabService)) {
                overlay = OverlayController(this@GrabService).also {
                    runCatching { it.show() }.onFailure { e ->
                        App.state.appendLog("悬浮窗失败：${e.message}")
                    }
                }
            } else {
                App.state.appendLog("没有悬浮窗权限，请在设置里开启「显示在其他应用上层」")
            }

            App.state.setRunning(true)
            updateNotification()

            // 6) 拉起目标应用（重启一次，保证新代理生效）；包名留空则不处理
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

    /**
     * LSPosed 模式：模块已在目标进程里工作，这里只做三件事
     * 1. 把当前设置写到共享 SharedPreferences（模块读它判断注入范围）
     * 2. 挂悬浮窗、维护统计
     * 3. 定期扫描目录，把模块写进来的图片收进列表
     */
    private fun startLspMode(settings: com.yg.capturejpg.core.Settings) {
        App.state.appendLog("抓包方式：LSPosed 模块")
        Storage.exportConfigForModule()
        App.state.appendLog("注入目标：${settings.lspTargets.ifBlank { "（未填写，模块不会注入任何应用）" }}")

        if (settings.lspTargets.isBlank()) {
            App.state.appendLog("⚠ 请到设置里填写要抓的应用包名，否则模块不会生效")
        }

        Storage.switchToConfiguredDir(relocate = true)
        App.state.setShots(Storage.all())

        // 悬浮窗
        if (hasOverlayPermission(this)) {
            overlay = OverlayController(this).also {
                runCatching { it.show() }.onFailure { e ->
                    App.state.appendLog("悬浮窗失败：${e.message}")
                }
            }
        }

        App.state.setRunning(true)
        updateNotification()

        // 定期扫描目录，收模块写入的图片
        scope.launch {
            while (App.state.running.value) {
                kotlinx.coroutines.delay(2500)
                runCatching {
                    // 把模块写的注入日志同步到运行日志
                    drainLspLog()
                    Storage.scanDirectory()
                    Storage.normalizeOrder()
                    val list = Storage.all()
                    val prev = App.state.shots.value.size
                    if (list.size != prev) {
                        App.state.setShots(list)
                        val added = list.size - prev
                        if (added > 0) {
                            repeat(added) { App.state.bumpCaptured(0) }
                            updateNotification()
                        }
                    }
                }
            }
        }

        // 拉起目标应用
        if (settings.autoLaunchTarget) {
            val first = settings.lspTargets
                .split(',', '，', ' ', '\n')
                .map { it.trim() }
                .firstOrNull { it.isNotBlank() }
            if (first != null) {
                scope.launch {
                    PrivilegeManager.forceStop(first)
                    kotlinx.coroutines.delay(400)
                    val ok = PrivilegeManager.launch(first)
                    App.state.appendLog(if (ok) "已拉起 $first" else "拉起 $first 失败，请手动打开")
                }
            }
        }
    }

    /** 上次读到的 LSP 日志末尾位置，避免重复灌 */
    private var lspLogPos = 0L

    /** 读取模块日志（_lsp.log）里新增的内容，灌进运行日志 */
    private fun drainLspLog() {
        runCatching {
            val f = java.io.File(Storage.effectivePath(), "_lsp.log")
            if (!f.exists()) return
            if (f.length() < lspLogPos) lspLogPos = 0L
            if (f.length() == lspLogPos) return
            java.io.RandomAccessFile(f, "r").use { raf ->
                raf.seek(lspLogPos)
                val buf = ByteArray((f.length() - lspLogPos).toInt().coerceAtMost(32 * 1024))
                val n = raf.read(buf)
                lspLogPos = raf.filePointer
                if (n > 0) {
                    String(buf, 0, n, Charsets.UTF_8)
                        .lineSequence()
                        .filter { it.isNotBlank() }
                        .forEach { App.state.appendLog("模块 · $it") }
                }
            }
        }
    }

    private fun hasOverlayPermission(ctx: Context): Boolean =
        if (Build.VERSION.SDK_INT >= 23) android.provider.Settings.canDrawOverlays(ctx) else true

    private fun stopAll() {
        runCatching { overlay?.hide() }
        overlay = null
        runCatching { proxy?.stop() }
        proxy = null
        if (Prefs.settings.value.useSystemProxy &&
            Prefs.settings.value.captureMode != com.yg.capturejpg.core.CaptureMode.LSPOSED
        ) {
            PrivilegeManager.clearSystemProxy()
        }

        App.state.setRunning(false)
        App.state.appendLog("抓包已停止，系统代理已还原")
        stopForeground(true)
        stopSelf()
    }

    override fun onDestroy() {
        runCatching { overlay?.hide() }
        runCatching { proxy?.stop() }
        scope.cancel()
        App.state.setRunning(false)
        super.onDestroy()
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
        return b.setContentTitle("学科网抓图")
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
