package com.yg.capturejpg.vpn

import android.content.Context
import android.net.ConnectivityManager
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

/**
 * UDP 转发器（DNS 为主）。
 *
 * ⚠ 重要：VPN 模式下「断网」几乎都出在这里。设计上有三个硬性约束：
 *
 * 1. **不能把 VPN 自己的 DNS 当成上游**
 *    建立 VPN 后 `getLinkProperties(network).dnsServers` 会返回我们下发的
 *    虚拟地址 10.66.66.1 —— 如果把它当上游，就会把查询再发给自己，
 *    形成「自己问自己」的死循环，所有解析超时，整机断网。
 *    所以这里必须过滤掉：虚拟 DNS、本隧道网段、回环、以及任何私有网段。
 *
 * 2. **不能让 4 个线程串行等超时**
 *    旧实现是固定 4 线程池，每个查询依次试 N 个上游、每个等 5 秒。
 *    一个 App 首屏并发几十个域名时，后面的查询会排队几十秒 ——
 *    表现出来就是"打了 VPN 什么都要转半天"。改成每个会话独立线程 + 短超时。
 *
 * 3. **DNS 解析本质是「一问多答」的会话**
 *    同一个 socket 要能被后续查询复用，且回包要按 (srcIp,srcPort) 送回正确的 App。
 */
class UdpForwarder(
    private val ctx: Context,
    private val stackProvider: () -> TunStack?,
    private val localIp: Int,
    private val virtualDnsIp: Int,
    private val log: (String) -> Unit
) {

    private val sessions = ConcurrentHashMap<String, Session>()
    private val executor = Executors.newCachedThreadPool { r ->
        Thread(r, "xkw-vpn-udp").apply { isDaemon = true }
    }

    /** 上游 DNS：启动时算一次，之后每 30 秒允许刷新一次 */
    @Volatile private var upstreamCache: List<InetAddress> = emptyList()
    @Volatile private var upstreamAt = 0L

    private val queryCount = AtomicInteger()
    private val failCount = AtomicInteger()

    private class Session(
        val srcIp: Int,
        val srcPort: Int,
        val dstIp: Int,
        val dstPort: Int
    ) {
        @Volatile var sock: DatagramSocket? = null
        @Volatile var lastAt = System.currentTimeMillis()
    }

    // ---------------- 上游 DNS ----------------

    /**
     * 取真实上游 DNS。
     *
     * **必须排除**：虚拟 DNS 地址、本隧道网段（10.66.66.0/24）、回环、
     * 以及任何私有地址 —— 这些要么是我们自己，要么是局域网，都不是可用上游。
     */
    private fun upstreamDns(): List<InetAddress> {
        val now = System.currentTimeMillis()
        upstreamCache.let { if (it.isNotEmpty() && now - upstreamAt < 30_000) return it }

        val out = ArrayList<InetAddress>()
        val seen = HashSet<String>()

        fun accept(a: InetAddress?) {
            if (a == null) return
            val h = a.hostAddress ?: return
            if (h.contains(':')) return                 // 只要 IPv4
            if (a.isAnyLocalAddress || a.isLoopbackAddress || a.isLinkLocalAddress) return
            val raw = ipToInt(h)
            if (raw == 0) return
            if (raw == virtualDnsIp || raw == localIp) return
            // 排除本隧道网段 10.66.66.0/24
            if ((raw ushr 8) == (virtualDnsIp ushr 8)) return
            // 排除一切私有网段：它们不可能是运营商 DNS
            if (isPrivate(raw)) return
            if (seen.add(h)) out.add(a)
        }

        runCatching {
            val cm = ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
            // 优先用「底层网络」（VPN 之外的物理网络）的 DNS
            val active = cm.activeNetwork
            if (active != null) {
                cm.getLinkProperties(active)?.dnsServers?.forEach { accept(it) }
            }
            if (out.isEmpty()) {
                @Suppress("DEPRECATION")
                cm.allNetworks.forEach { n ->
                    runCatching { cm.getLinkProperties(n)?.dnsServers?.forEach { accept(it) } }
                }
            }
        }

        // 兜底：系统 DNS 全被过滤掉时用公共 DNS（已验证可直连）
        if (out.isEmpty()) {
            for (ip in listOf("223.5.5.5", "119.29.29.29", "114.114.114.114")) {
                runCatching { out.add(InetAddress.getByName(ip)) }
            }
            log("上游 DNS 全部被过滤，改用公共 DNS：${out.joinToString { it.hostAddress ?: "" }}")
        }

        upstreamCache = out
        upstreamAt = now
        return out
    }

    private fun isPrivate(ip: Int): Boolean {
        val a = (ip ushr 24) and 0xFF
        val b = (ip ushr 16) and 0xFF
        return a == 10 || a == 127 || a == 0 ||
            (a == 172 && b in 16..31) ||
            (a == 192 && b == 168) ||
            (a == 169 && b == 254) ||
            (a == 100 && b in 64..127)   // CGNAT
    }

    private fun ipToInt(h: String): Int = runCatching {
        val p = h.split('.')
        if (p.size != 4) return 0
        ((p[0].toInt() and 0xFF) shl 24) or ((p[1].toInt() and 0xFF) shl 16) or
            ((p[2].toInt() and 0xFF) shl 8) or (p[3].toInt() and 0xFF)
    }.getOrDefault(0)

    // ---------------- 入口 ----------------

    fun handleUdp(srcIp: Int, srcPort: Int, dstIp: Int, dstPort: Int, payload: ByteArray) {
        queryCount.incrementAndGet()

        // QUIC（443/udp）：不转发，回 ICMP 让 App 降级到可抓的 TCP
        if (dstPort == 443) {
            reject(srcIp, srcPort, dstIp, dstPort, payload)
            return
        }

        val key = "$srcIp:$srcPort->$dstIp:$dstPort"

        // 复用同一会话的 socket（DNS 会连发多个查询）
        var session = sessions[key]
        if (session == null || System.currentTimeMillis() - session.lastAt > 30_000) {
            session?.let { runCatching { it.sock?.close() } }
            session = Session(srcIp, srcPort, dstIp, dstPort)
            sessions[key] = session
        }
        session.lastAt = System.currentTimeMillis()
        val s = session

        executor.execute {
            runCatching { forward(s, payload) }.onFailure { t ->
                failCount.incrementAndGet()
                if (t !is java.net.SocketTimeoutException) {
                    log("UDP 转发失败 ${Ip.ipToString(s.dstIp)}:${s.dstPort} ${t.javaClass.simpleName}")
                }
                // 转发不了就明确拒绝，让 App 立刻走 TCP，而不是干等超时
                reject(srcIp, srcPort, dstIp, dstPort, payload)
            }
        }
    }

    private fun forward(session: Session, payload: ByteArray) {
        val sock = session.sock ?: DatagramSocket(null).apply {
            reuseAddress = true
            bind(InetSocketAddress(0))
            soTimeout = 2000
        }.also { session.sock = it }

        val isDns = session.dstIp == virtualDnsIp || session.dstPort == 53
        val targets: List<Pair<InetAddress, Int>> = if (isDns) {
            upstreamDns().map { it to 53 }.ifEmpty { listOf(ipLiteral("223.5.5.5") to 53) }
        } else {
            listOf(InetAddress.getByName(Ip.ipToString(session.dstIp)) to session.dstPort)
        }

        // 并行发往所有上游，取最先回来的答案（避免串行等超时）
        val latch = java.util.concurrent.CountDownLatch(1)
        val answer = java.util.concurrent.atomic.AtomicReference<Pair<InetAddress, ByteArray>>()
        val fanout = minOf(targets.size, 3)

        for (i in 0 until fanout) {
            val (addr, p) = targets[i]
            val t = Thread {
                val tmp = runCatching { DatagramSocket().apply { soTimeout = 2000 } }.getOrNull() ?: return@Thread
                try {
                    tmp.send(DatagramPacket(payload, payload.size, addr, p))
                    val buf = ByteArray(4096)
                    val resp = DatagramPacket(buf, buf.size)
                    tmp.receive(resp)
                    if (resp.length > 0 && answer.compareAndSet(null, addr to buf.copyOfRange(0, resp.length))) {
                        latch.countDown()
                    }
                } catch (_: Throwable) {
                } finally {
                    runCatching { tmp.close() }
                }
            }
            t.isDaemon = true
            t.start()
        }

        // 最多等 2.2 秒（DNS 正常在 200ms 内）
        latch.await(2200, java.util.concurrent.TimeUnit.MILLISECONDS)
        val a = answer.get()
        if (a == null) {
            failCount.incrementAndGet()
            log("DNS 无响应：${Ip.ipToString(session.dstIp)}:${session.dstPort} 上游=${targets.joinToString { it.first.hostAddress ?: "" }}")
            reject(session.srcIp, session.srcPort, session.dstIp, session.dstPort, payload)
            return
        }

        val data = a.second
        // 回给 App 时，源地址必须是 App 以为的那个目的地址
        val replySrcIp = if (isDns) virtualDnsIp else session.dstIp
        val replySrcPort = if (isDns) 53 else session.dstPort
        stackProvider()?.sendUdp(replySrcIp, replySrcPort, session.srcIp, session.srcPort, data)
    }

    private fun ipLiteral(s: String): InetAddress = InetAddress.getByName(s)

    private fun reject(srcIp: Int, srcPort: Int, dstIp: Int, dstPort: Int, payload: ByteArray) {
        val orig = Ip.buildUdp(srcIp, dstIp, srcPort, dstPort, payload)
        val view = Ip.parseIp(orig, orig.size) ?: return
        stackProvider()?.rejectUdp(orig, view)
    }

    fun stats(): Pair<Int, Int> = queryCount.get() to failCount.get()

    fun shutdown() {
        sessions.values.forEach { runCatching { it.sock?.close() } }
        sessions.clear()
        executor.shutdownNow()
    }
}
