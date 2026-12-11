package com.yg.capturejpg.vpn

import com.yg.capturejpg.App
import com.yg.capturejpg.core.Prefs
import com.yg.capturejpg.mitm.ByteSink
import com.yg.capturejpg.mitm.ByteSource
import com.yg.capturejpg.mitm.CertAuthority
import com.yg.capturejpg.mitm.ClientHello
import com.yg.capturejpg.mitm.ConnSink
import com.yg.capturejpg.mitm.ConnSource
import com.yg.capturejpg.mitm.HttpCodec
import com.yg.capturejpg.mitm.ImageMatcher
import com.yg.capturejpg.mitm.MitmEngine
import com.yg.capturejpg.mitm.SocketSink
import com.yg.capturejpg.mitm.SocketSource
import com.yg.capturejpg.mitm.TlsEngineStream
import com.yg.capturejpg.core.Settings
import java.net.InetSocketAddress
import java.net.Socket

/**
 * 处理一条虚拟 TCP 连接。
 *
 * 分支：
 * 1. 443 / 8443 → 先读 ClientHello 取 SNI
 *    - 域名在抓取范围内且能签证书 → 冒充服务端解密，交给 [MitmEngine] 抓图
 *    - 被规则排除 / 签发失败 / 已固定证书 → 盲转发（App 自己的 TLS 端到端）
 * 2. 其它端口 → 按明文 HTTP 处理
 *
 * 与旧代理方式相比的重要改进：
 * 握手失败**不再**把域名永久加入黑名单，
 * 而是在本次连接直接退化成盲转发，并累计失败次数（3 次才直通）。
 * 这样一次偶发握手失败不会导致这个域名以后所有图片都抓不到。
 */
class TunnelRelay(
    private val ctx: android.content.Context,
    private val stack: TunStack,
    private val conn: TcpConn
) {

    private val destIp = conn.key.dstIp
    private val ipLiteral = Ip.ipToString(destIp)
    private val port = conn.key.dstPort

    private fun log(s: String) = App.state.appendLog(s)

    fun run() {
        val settings = Prefs.settings.value
        val tlsPort = port == 443 || port == 8443

        if (!settings.captureEnabled) {
            blindForward(null)
            return
        }
        // 目标 IP 是私有网段（局域网/热点）时不抓，原样转发
        if (isPrivate(destIp)) {
            blindForward(null)
            return
        }

        if (!tlsPort) {
            plainHttp()
            return
        }

        val src = ConnSource(conn)
        val hello = readClientHello(src)
        if (hello == null || hello.size < 5) {
            return
        }
        if ((hello[0].toInt() and 0xFF) != 0x16) {
            // 不是 TLS：当明文 HTTP 处理（有些站点 443 上是明文，极少见但便宜）
            blindForward(hello)
            return
        }

        val sni = runCatching { ClientHello.sni(hello, hello.size) }.getOrNull()
        val host = when {
            sni.isNullOrBlank() -> ipLiteral
            else -> sni.trim().lowercase()
        }

        if (!ImageMatcher.hostAllowed(host, settings) || isPinned(host, settings)) {
            blindForward(hello)
            return
        }

        val sctx = CertAuthority.contextFor(host)
        if (sctx == null) {
            blindForward(hello)
            return
        }

        val tls: TlsEngineStream
        try {
            val engine = sctx.createSSLEngine(host, port).apply {
                useClientMode = false
                enabledProtocols = enabledProtocols
                    .filter { it != "SSLv3" }
                    .toTypedArray()
            }
            tls = TlsEngineStream(src, ConnSink(conn), engine, hello)
            tls.handshake()
        } catch (t: Throwable) {
            log("握手失败 $host：${t.message ?: t.javaClass.simpleName}（本次改为直通）")
            noteFail(host)
            blindForward(hello)
            return
        }
        clearFail(host)

        try {
            MitmEngine(
                host = host,
                port = port,
                clientOut = tls,
                settingsProvider = { Prefs.settings.value },
                onLog = { line -> log(line) },
                onDropped = { reason -> App.state.bumpDropped(reason) },
                onSaved = { bytes -> App.state.bumpCaptured(bytes) },
                connector = { h, p -> connectRemote(h, p) }
            ).run(tls)
        } catch (t: Throwable) {
            log("解密转发 $host 中断：${t.javaClass.simpleName} ${t.message ?: ""}")
        } finally {
            runCatching { tls.close() }
            conn.closeGracefully()
        }
    }

    // ---------------- 明文 HTTP ----------------

    private fun plainHttp() {
        val remote = connectRemote(ipLiteral, port) ?: return
        try {
            MitmEngine(
                host = ipLiteral,
                port = port,
                clientOut = ConnSink(conn),
                settingsProvider = { Prefs.settings.value },
                onLog = { line -> log(line) },
                onDropped = { reason -> App.state.bumpDropped(reason) },
                onSaved = { bytes -> App.state.bumpCaptured(bytes) },
                connector = { h, p -> connectRemote(h, p) }
            ).run(ConnSource(conn))
        } catch (t: Throwable) {
            log("明文转发 $ipLiteral:$port 中断：${t.javaClass.simpleName}")
        } finally {
            runCatching { remote.close() }
        }
    }

    // ---------------- 盲转发 ----------------

    /**
     * 不解析内容、原样双向转发（App 自己做端到端 TLS）。
     * seed 是已经读出来的 ClientHello 等字节，要先补发给对端。
     */
    private fun blindForward(seed: ByteArray?) {
        val remote = connectRemote(ipLiteral, port) ?: run {
            conn.abort()
            return
        }
        try {
            val upSink = SocketSink(remote)
            if (seed != null && seed.isNotEmpty()) {
                upSink.write(seed, 0, seed.size)
                upSink.flush()
            }
            val up = Thread {
                try {
                    val src = ConnSource(conn)
                    val buf = ByteArray(16 * 1024)
                    while (true) {
                        val n = src.read(buf, 0, buf.size)
                        if (n < 0) break
                        upSink.write(buf, 0, n)
                        upSink.flush()
                    }
                } catch (_: Throwable) {
                } finally {
                    runCatching { remote.close() }
                }
            }.apply { isDaemon = true; start() }

            val down = SocketSource(remote)
            val buf = ByteArray(16 * 1024)
            while (true) {
                val n = down.read(buf, 0, buf.size)
                if (n < 0) break
                conn.write(buf, 0, n)
            }
            conn.closeGracefully()
            up.interrupt()
        } catch (_: Throwable) {
        } finally {
            runCatching { remote.close() }
        }
    }

    // ---------------- 工具 ----------------

    private fun connectRemote(host: String, targetPort: Int): Socket? {
        // 系统 DNS 解析：本应用已被排除出 VPN，不会递归回 TUN
        return try {
            val s = Socket()
            s.connect(InetSocketAddress(host, targetPort), 12_000)
            s.soTimeout = 30_000
            s
        } catch (t: Throwable) {
            log("连接 $host:$targetPort 失败：${t.message ?: t.javaClass.simpleName}")
            null
        }
    }

    /** 读 ClientHello：够一条完整握手记录就返回 */
    private fun readClientHello(src: ByteSource): ByteArray? {
        val out = java.io.ByteArrayOutputStream(2048)
        val buf = ByteArray(8192)
        var guard = 0
        while (out.size() < 16 * 1024 && guard++ < 6) {
            val n = src.read(buf, 0, buf.size)
            if (n < 0) break
            out.write(buf, 0, n)
            val data = out.toByteArray()
            if (data.isEmpty()) break
            if ((data[0].toInt() and 0xFF) != 0x16) return data
            if (data.size >= 5) {
                val recLen = ((data[3].toInt() and 0xFF) shl 8) or (data[4].toInt() and 0xFF)
                if (data.size >= 5 + recLen) {
                    // 再读一点，确保能看到完整 ClientHello（可能跨记录）
                    return data
                }
            }
        }
        return out.toByteArray().takeIf { it.isNotEmpty() }
    }

    private fun isPrivate(ip: Int): Boolean {
        val a = (ip ushr 24) and 0xFF
        val b = (ip ushr 16) and 0xFF
        return a == 10 || a == 127 ||
            (a == 172 && b in 16..31) ||
            (a == 192 && b == 168) ||
            (a == 169 && b == 254)
    }

    private fun isPinned(host: String, s: Settings): Boolean =
        s.pinnedHosts.split(',', '，', '\n', ' ')
            .map { it.trim() }
            .any { it.isNotEmpty() && host.endsWith(it, true) }

    private fun noteFail(host: String) {
        if (host.matches(Regex("^\\d+\\.\\d+\\.\\d+\\.\\d+$"))) return
        val n = (fails[host] ?: 0) + 1
        fails[host] = n
        if (n >= 3) {
            val cur = Prefs.settings.value
            val list = cur.pinnedHosts.split(',', '，', '\n', ' ')
                .map { it.trim() }.filter { it.isNotEmpty() }
            if (list.none { host.endsWith(it, true) }) {
                Prefs.update { it.copy(pinnedHosts = (list + host).distinct().joinToString(",")) }
                log("$host 连续 3 次握手失败，已加入直通名单")
            }
        }
    }

    private fun clearFail(host: String) {
        fails.remove(host)
    }

    companion object {
        private val fails = java.util.concurrent.ConcurrentHashMap<String, Int>()
    }
}
