package com.yg.capturejpg.vpn

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.VpnService
import android.os.Build
import android.os.ParcelFileDescriptor
import com.yg.capturejpg.App
import com.yg.capturejpg.core.Prefs
import com.yg.capturejpg.core.Storage
import com.yg.capturejpg.mitm.CapturePolicy
import com.yg.capturejpg.ui.MainActivity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.io.FileInputStream
import java.io.FileOutputStream

/**
 * VPN 模式的核心服务。
 *
 * 结构（就是内置了一个极简 tun2socks）：
 *
 *   App ──(默认路由)──> TUN ──> 本服务读 IP 包
 *                                  │
 *                                  ├─ TCP：自建「虚拟连接」，读明文后
 *                                  │      ├─ 是 HTTPS → 用内置 CA 解密 → 解析 HTTP → 抓图
 *                                  │      └─ 已固定证书/被规则排除 → 原样转发
 *                                  └─ UDP：直接转发（DNS / QUIC）
 *
 * 为什么这个模式不需要 root：
 * - VPN 授权一次即可，系统会把流量交给我们的 TUN
 * - 证书只作用于我们自己冒充的连接，不需要写系统证书库
 *
 * 和 LSPosed 模式的差别：不注入目标进程、不需要重启目标 App、
 * 不依赖 Xposed 框架，卸载模块也不影响系统。
 */
class VpnCaptureService : VpnService() {

    companion object {
        const val ACTION_START = "com.yg.capturejpg.vpn.START"
        const val ACTION_STOP = "com.yg.capturejpg.vpn.STOP"

        private const val CH_ID = "xkw_vpn"
        private const val NOTI_ID = 4202

        private const val TUN_IP = "10.66.66.2"
        private const val TUN_DNS = "10.66.66.1"
        private const val MTU = 1500

        @Volatile var running = false
            private set

        /** 最近一次失败原因，给界面显示 */
        @Volatile var lastError = ""
            private set

        fun start(ctx: Context) {
            val i = Intent(ctx, VpnCaptureService::class.java).setAction(ACTION_START)
            runCatching {
                if (Build.VERSION.SDK_INT >= 26) ctx.startForegroundService(i) else ctx.startService(i)
            }
        }

        fun stop(ctx: Context) {
            runCatching { ctx.startService(Intent(ctx, VpnCaptureService::class.java).setAction(ACTION_STOP)) }
        }

        fun requestPermission(ctx: Context): Intent? = VpnService.prepare(ctx)
    }

    private var pfd: ParcelFileDescriptor? = null
    private var tunIn: FileInputStream? = null
    private var tunOut: FileOutputStream? = null
    private var writeLock: Any = Any()

    private var stack: TunStack? = null
    private var udp: UdpForwarder? = null
    private var overlay: com.yg.capturejpg.ui.OverlayController? = null
    /**
     * 中继线程池。
     *
     * 用有界队列 + 足够大的上限：每条连接一个阻塞线程（TLS 握手与 HTTP 解析都是阻塞式），
     * 但绝不能像 SynchronousQueue 那样一满就抛异常静默丢连接。
     */
    private val relayPool = java.util.concurrent.ThreadPoolExecutor(
        8, 256, 30, java.util.concurrent.TimeUnit.SECONDS,
        java.util.concurrent.LinkedBlockingQueue(512)
    ) { r -> Thread(r, "xkw-vpn-relay").apply { isDaemon = true } }.apply {
        allowCoreThreadTimeOut(true)
        rejectedExecutionHandler = java.util.concurrent.ThreadPoolExecutor.CallerRunsPolicy()
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var pumpJob: kotlinx.coroutines.Job? = null
    private var readJob: kotlinx.coroutines.Job? = null

    override fun onBind(intent: Intent?): android.os.IBinder? = null

    override fun onCreate() {
        super.onCreate()
        createChannel()
        Storage.init(this)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopVpn()
                return START_NOT_STICKY
            }
            else -> startVpn()
        }
        return START_STICKY
    }

    private fun startVpn() {
        if (pfd != null) return
        startForeground(NOTI_ID, buildNotification("正在建立 VPN…"))

        val settings = Prefs.settings.value
        // 切到 VPN 模式时，如果之前用代理方式留下过系统代理，先还原掉
        runCatching { if (com.yg.capturejpg.core.SystemProxy.isApplied()) com.yg.capturejpg.core.SystemProxy.restore() }
        Storage.switchToConfiguredDir(relocate = true)
        App.state.resetStats()
        CapturePolicy.resetStats()
        CapturePolicy.clearDropThrottle()
        App.state.setShots(Storage.all())

        val builder = Builder()
            .setSession("应用抓包JPG")
            .setMtu(MTU)
            .addAddress(TUN_IP, 32)
            .addRoute("0.0.0.0", 0)
            .addDnsServer(TUN_DNS)


        // 「只抓指定应用」：把这些包名加入白名单。
        //
        // 注意两个坑：
        // 1. addAllowedApplication 与 addDisallowedApplication **互斥**，
        //    混用会抛 UnsupportedOperationException，整个 establish() 直接失败。
        //    所以这里先用白名单，只有在白名单为空时才排除自己。
        // 2. 白名单模式下，本应用自己被排除在外（白名单里本就没有它），
        //    它的 socket 不会回到 TUN，死循环问题自然不存在。
        val allowed = settings.vpnApps.split(',', '，', ' ', '\n')
            .map { it.trim() }
            .filter { it.isNotEmpty() && it != packageName }

        if (allowed.isNotEmpty()) {
            var applied = 0
            for (pkg in allowed) {
                val r = runCatching { builder.addAllowedApplication(pkg) }
                if (r.isSuccess) applied++
                else App.state.appendLog("⚠ 包名无效或未安装：$pkg")
            }
            if (applied > 0) {
                App.state.appendLog("只抓这 $applied 个应用：${allowed.joinToString("、")}")
            } else {
                App.state.appendLog("⚠ 指定的应用都不可用，改为抓全部应用")
                excludeSelf(builder)
            }
        } else {
            excludeSelf(builder)
        }

        val fd = runCatching { builder.establish() }.getOrNull()
        if (fd == null) {
            lastError = "establish() 返回 null（授权被拒绝或已有其他 VPN 在运行）"
            App.state.appendLog("VPN 启动失败：$lastError")
            App.state.setRunning(false)
            if (Build.VERSION.SDK_INT >= 24) stopForeground(STOP_FOREGROUND_REMOVE) else @Suppress("DEPRECATION") stopForeground(true)
            stopSelf()
            return
        }

        pfd = fd
        tunIn = FileInputStream(fd.fileDescriptor)
        tunOut = FileOutputStream(fd.fileDescriptor)
        running = true
        lastError = ""

        val localIp = parseIpv4(TUN_IP)
        val dnsIp = parseIpv4(TUN_DNS)
        udp = UdpForwarder(
            ctx = this,
            stackProvider = { stack },
            localIp = localIp,
            virtualDnsIp = dnsIp,
            log = { line -> App.state.appendLog(line) }
        )
        val st = TunStack(
            localIp = localIp,
            emit = { buf, len -> writeToTun(buf, len) },
            onAccepted = { conn -> relayPool.execute { runRelay(conn) } },
            log = { line -> App.state.appendLog(line) },
            onUdp = { sIp, sPort, dIp, dPort, payload ->
                udp?.handleUdp(sIp, sPort, dIp, dPort, payload)
            }
        )
        stack = st

        readJob = scope.launch { readLoop() }
        pumpJob = scope.launch {
            while (running) {
                runCatching { st.pump() }
                delay(5)
            }
        }

        // 统计刷新：每隔 2 秒把 native/策略的计数同步给界面
        scope.launch {
            var lastCount = 0
            while (running) {
                delay(2000)
                val (n, _) = CapturePolicy.stats()
                if (n != lastCount) {
                    val delta = n - lastCount
                    lastCount = n
                    if (delta > 0) repeat(delta) { App.state.bumpCaptured(0) }
                    updateNotification()
                }
                runCatching {
                    Storage.scanDirectory()
                    Storage.normalizeOrder()
                    val list = Storage.all()
                    if (list.size != App.state.shots.value.size) App.state.setShots(list)
                }
            }
        }

        attachOverlay()
        App.state.appendLog("VPN 已建立：$TUN_IP/32 · 全部流量走本地隧道 · ${st.address()}")
        App.state.appendLog("抓取规则：${settings.hostFilter.label}${if (settings.customHosts.isBlank()) "" else "（${settings.customHosts.take(60)}）"}")
        App.state.setRunning(true)
        updateNotification()

        // 自动拉起目标应用
        if (settings.autoLaunchTarget && settings.targetPackage.isNotBlank()) {
            val pkg = settings.targetPackage.trim()
            scope.launch {
                delay(600)
                val i = packageManager.getLaunchIntentForPackage(pkg)
                if (i != null) {
                    i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    runCatching { startActivity(i) }
                    App.state.appendLog("已拉起 $pkg")
                } else {
                    App.state.appendLog("拉起 $pkg 失败，请手动打开")
                }
            }
        }
    }

    // ---------------- TUN 读写 ----------------

    private fun readLoop() {
        val buf = ByteArray(MTU + 4096)
        val ins = tunIn ?: return
        var failStreak = 0
        while (running) {
            val n = try {
                ins.read(buf)
            } catch (t: Throwable) {
                if (!running) break
                -1
            }
            if (n < 0) break
            if (n == 0) continue

            // TUN 读出的是完整 IP 报文；长度不足 20 的直接丢弃
            if (n < 20) continue
            val total = ((buf[2].toInt() and 0xFF) shl 8) or (buf[3].toInt() and 0xFF)
            if (total !in 20..n) {
                // IP 头长度字段不对：单包丢弃，不要中断整个读循环
                continue
            }

            try {
                stack?.handlePacket(buf, total)
                failStreak = 0
            } catch (t: Throwable) {
                failStreak++
                lastError = "解析报文失败：${t.javaClass.simpleName} ${t.message ?: ""}"
                if (failStreak >= 20) {
                    App.state.appendLog("连续 $failStreak 次解析失败，停止 VPN 以免持续断网")
                    stopVpn()
                    return
                }
            }
        }
        if (running) {
            App.state.appendLog("TUN 读端已关闭（VPN 可能被系统回收）")
            stopVpn()
        }
    }

    private fun writeToTun(buf: ByteArray, len: Int) {
        val out = tunOut ?: return
        synchronized(writeLock) {
            runCatching { out.write(buf, 0, len) }
        }
    }

    /** 全局模式下必须排除自己，否则本进程的 socket 会再次进 TUN 造成死循环 */
    private fun attachOverlay() {
        if (overlay != null) return
        val can = if (Build.VERSION.SDK_INT >= 23)
            android.provider.Settings.canDrawOverlays(this) else true
        if (!can) {
            App.state.appendLog("没有悬浮窗权限，请在设置里开启「显示在其他应用上层」")
            return
        }
        overlay = com.yg.capturejpg.ui.OverlayController(this).also {
            runCatching { it.show() }.onFailure { e ->
                App.state.appendLog("悬浮窗失败：${e.message}")
            }
        }
    }

    private fun excludeSelf(builder: Builder) {
        runCatching { builder.addDisallowedApplication(packageName) }.onFailure {
            App.state.appendLog("⚠ 无法把自己排除出 VPN：${it.message}")
        }
    }

    private fun parseIpv4(s: String): Int {
        val p = s.split('.')
        return ((p[0].toInt() and 0xFF) shl 24) or
            ((p[1].toInt() and 0xFF) shl 16) or
            ((p[2].toInt() and 0xFF) shl 8) or
            (p[3].toInt() and 0xFF)
    }

    // ---------------- 单连接中继 ----------------

    private fun runRelay(conn: TcpConn) {
        try {
            TunnelRelay(this, stack!!, conn).run()
        } catch (t: Throwable) {
            App.state.appendLog("连接 ${conn.key} 异常：${t.javaClass.simpleName} ${t.message ?: ""}")
        } finally {
            runCatching { stack?.remove(conn) }
        }
    }

    // ---------------- 启停 ----------------

    private fun stopVpn() {
        if (!running && pfd == null) {
            if (Build.VERSION.SDK_INT >= 24) stopForeground(STOP_FOREGROUND_REMOVE) else @Suppress("DEPRECATION") stopForeground(true)
            stopSelf()
            return
        }
        running = false
        runCatching { overlay?.hide() }
        overlay = null
        readJob?.cancel()
        pumpJob?.cancel()
        runCatching { stack?.shutdown() }
        stack = null
        runCatching { udp?.shutdown() }
        udp = null
        runCatching { tunIn?.close() }
        runCatching { tunOut?.close() }
        runCatching { pfd?.close() }
        pfd = null
        tunIn = null
        tunOut = null
        App.state.setRunning(false)
        App.state.appendLog("VPN 已停止，网络已还原")
        if (Build.VERSION.SDK_INT >= 24) stopForeground(STOP_FOREGROUND_REMOVE) else @Suppress("DEPRECATION") stopForeground(true)
        stopSelf()
    }

    override fun onRevoke() {
        App.state.appendLog("系统收回了 VPN 授权")
        stopVpn()
        super.onRevoke()
    }

    override fun onDestroy() {
        runCatching { overlay?.hide() }
        overlay = null
        running = false
        readJob?.cancel()
        pumpJob?.cancel()
        scope.cancel()
        relayPool.shutdownNow()
        runCatching { udp?.shutdown() }
        runCatching { stack?.shutdown() }
        runCatching { tunIn?.close() }
        runCatching { tunOut?.close() }
        runCatching { pfd?.close() }
        App.state.setRunning(false)
        super.onDestroy()
    }

    // ---------------- 通知 ----------------

    private fun createChannel() {
        if (Build.VERSION.SDK_INT >= 26) {
            val ch = NotificationChannel(CH_ID, "VPN 抓包", NotificationManager.IMPORTANCE_LOW)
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
            this, 1,
            Intent(this, VpnCaptureService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val b = if (Build.VERSION.SDK_INT >= 26) Notification.Builder(this, CH_ID)
        else @Suppress("DEPRECATION") Notification.Builder(this)
        return b.setContentTitle("应用抓包JPG · VPN")
            .setContentText(text)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setOngoing(true)
            .setContentIntent(open)
            .addAction(Notification.Action.Builder(android.R.drawable.ic_delete, "停止", stop).build())
            .build()
    }

    private fun updateNotification() {
        val s = App.state.stats.value
        val n = stack?.activeCount() ?: 0
        runCatching {
            (getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager)
                .notify(NOTI_ID, buildNotification("已抓 ${s.captured} 张 · 跳过 ${s.dropped} · 连接 $n"))
        }
    }

    /** 给界面用：当前系统 DNS，用于说明「DNS 走哪个服务器」 */
    fun systemDns(): List<String> = runCatching {
        val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val nets = cm.allNetworks
        val out = LinkedHashSet<String>()
        for (n in nets) {
            cm.getLinkProperties(n)?.dnsServers?.forEach { d ->
                d.hostAddress?.takeIf { it.contains(':').not() }?.let { out.add(it) }
            }
        }
        out.toList().take(3)
    }.getOrDefault(emptyList())
}
