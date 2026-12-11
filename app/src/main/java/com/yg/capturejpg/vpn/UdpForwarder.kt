package com.yg.capturejpg.vpn

import android.content.Context
import android.net.ConnectivityManager
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors

/**
 * 极简 UDP 转发（DNS 与少量 UDP 业务）。
 *
 * 为什么必须有：
 * VPN 接管全部流量后，App 的 DNS 查询会发到我们下发的虚拟 DNS 地址（10.66.66.1），
 * 如果我们不回包，所有域名解析都会超时 —— 表现就是「挂了 VPN 什么 App 都打不开」。
 *
 * 做法：
 * - 发往虚拟 DNS 地址的查询 → 转发到系统真实 DNS（优先 223.5.5.5 兜底）
 * - 其它 UDP → 尽力转发；转发不了就回 ICMP 端口不可达，让 App 改用 TCP
 *
 * QUIC（443/udp）故意不转发：我们没法解密，转发也抓不到图，
 * 回 ICMP 之后 App 会立刻降级成 TCP+TLS，反而能被抓到。
 */
class UdpForwarder(
    private val ctx: Context,
    private val stackProvider: () -> TunStack?,
    private val virtualDnsIp: Int,
    private val log: (String) -> Unit
) {

    private val pool = Executors.newFixedThreadPool(4) { r ->
        Thread(r, "xkw-vpn-udp").apply { isDaemon = true }
    }

    /** 会话 -> 对应的本地 UDP socket（保持源端口，便于对端识别） */
    private val sessions = ConcurrentHashMap<String, DatagramSocket>()

    private val upstreamDns: List<InetAddress> by lazy { systemDns() }

    private fun systemDns(): List<InetAddress> {
        val list = ArrayList<InetAddress>()
        runCatching {
            val cm = ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
            cm.allNetworks.forEach { n ->
                cm.getLinkProperties(n)?.dnsServers?.forEach { a ->
                    if (!a.isAnyLocalAddress && a.hostAddress?.contains(':') != true) list.add(a)
                }
            }
        }
        // 兜底：系统 DNS 拿不到时用公共 DNS
        if (list.isEmpty()) {
            runCatching { list.add(InetAddress.getByName("223.5.5.5")) }
            runCatching { list.add(InetAddress.getByName("119.29.29.29")) }
        }
        return list
    }

    fun handleUdp(srcIp: Int, srcPort: Int, dstIp: Int, dstPort: Int, payload: ByteArray) {
        // QUIC：不转发，直接拒绝，让 App 降级到 TCP（这才是我们抓得到的路径）
        if (dstPort == 443 && !payload.looksLikeDns()) {
            reject(srcIp, srcPort, dstIp, dstPort, payload)
            return
        }

        val key = "$srcPort-$dstIp-$dstPort"
        pool.execute {
            runCatching {
                var sock = sessions[key]
                if (sock == null) {
                    sock = DatagramSocket(null).apply {
                        reuseAddress = true
                        bind(InetSocketAddress(0))
                        soTimeout = 5000
                    }
                    sessions[key] = sock
                }
                sock.soTimeout = 5000

                if (dstIp == virtualDnsIp) {
                    // 虚拟 DNS → 依次问真实 DNS
                    var answer: ByteArray? = null
                    for (dns in upstreamDns) {
                        runCatching {
                            sock.send(DatagramPacket(payload, payload.size, dns, 53))
                            val buf = ByteArray(4096)
                            val resp = DatagramPacket(buf, buf.size)
                            sock.receive(resp)
                            if (resp.length > 0) {
                                answer = buf.copyOfRange(0, resp.length)
                                return@runCatching
                            }
                        }
                        if (answer != null) break
                    }
                    val a = answer
                    if (a != null) {
                        stackProvider()?.sendUdp(virtualDnsIp, 53, srcIp, srcPort, a)
                    } else {
                        log("DNS 查询 $(dstIp) 无响应（上游：${upstreamDns.joinToString { it.hostAddress ?: "" }}）")
                    }
                    return@runCatching
                }

                // 普通 UDP：直连转发一次，等一个回包
                val target = InetAddress.getByName(Ip.ipToString(dstIp))
                sock.send(DatagramPacket(payload, payload.size, target, dstPort))
                val buf = ByteArray(65535)
                val resp = DatagramPacket(buf, buf.size)
                sock.receive(resp)
                if (resp.length > 0) {
                    stackProvider()?.sendUdp(dstIp, dstPort, srcIp, srcPort,
                        buf.copyOfRange(0, resp.length))
                }
            }.onFailure { t ->
                if (t !is java.net.SocketTimeoutException) {
                    log("UDP $dstPort 转发失败：${t.javaClass.simpleName}")
                }
            }
        }
    }

    /** 回 ICMP 端口不可达：把原始 UDP 包原样交给协议栈 */
    private fun reject(srcIp: Int, srcPort: Int, dstIp: Int, dstPort: Int, payload: ByteArray) {
        val orig = Ip.buildUdp(srcIp, dstIp, srcPort, dstPort, payload)
        val view = Ip.parseIp(orig, orig.size) ?: return
        stackProvider()?.rejectUdp(orig, view)
    }

    private fun ByteArray.looksLikeDns(): Boolean =
        size > 12 && (this[2].toInt() and 0x80) == 0

    fun shutdown() {
        sessions.values.forEach { runCatching { it.close() } }
        sessions.clear()
        pool.shutdownNow()
    }
}
