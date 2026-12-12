package com.yg.capturejpg.vpn

import com.yg.capturejpg.App
import com.yg.capturejpg.core.Prefs
import com.yg.capturejpg.core.Settings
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
import java.net.InetSocketAddress
import java.net.Socket

/**
 * 处理一条虚拟 TCP 连接。
 *
 * 统一分流（不再按端口号猜协议）：
 *   1. 先读首字节嗅探
 *      - 0x16/0x14/0x15/0x17 → TLS：读 ClientHello 取 SNI
 *      - 字母（GET/POST/...）  → 明文 HTTP
 *      - 其它                 → 未知协议，原样透传
 *   2. TLS 且域名在抓取范围内、能签证书 → 冒充服务端解密，交给 [MitmEngine] 抓图
 *   3. 其余一律「盲转发」：App 自己做端到端 TLS，我们只搬字节
 *
 * **断网防护**（这几点决定了「挂了 VPN 还能不能上网」）：
 * - 任何分支都必须走到「要么转发、要么明确拒绝」，绝不允许把连接晾着
 * - 握手失败只影响本次连接，当次立刻退化为盲转发
 * - 上游连接全部按请求新建，不在外层预连（否则会多开一条、占满服务端队列）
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

        // 局域网 / 热点 / 回环：不走隧道逻辑，直接透传
        if (isPrivate(destIp)) {
            blindForward(null)
            return
        }
        if (!settings.captureEnabled) {
            blindForward(null)
            return
        }

        val src = ConnSource(conn)
        val first = ByteArray(1)
        val n = try {
            src.read(first, 0, 1)
        } catch (t: Throwable) {
            -1
        }
        if (n <= 0) {
            conn.abort()
            return
        }

        when (val b = first[0].toInt() and 0xFF) {
            0x16, 0x14, 0x15, 0x17 -> tlsPath(src, first, settings)
            else -> if (looksLikeHttp(b)) plainHttp(first) else blindForward(first)
        }
    }

    // ---------------- TLS ----------------

    private fun tlsPath(src: ByteSource, first: ByteArray, settings: Settings) {
        // 把首字节和后续数据凑成完整的 ClientHello
        val hello = readClientHello(src, first)
        if (hello == null || hello.size < 6) {
            conn.abort()
            return
        }

        val sni = runCatching { ClientHello.sni(hello, hello.size) }.getOrNull()
        val host = if (sni.isNullOrBlank()) ipLiteral else sni.trim().lowercase()

        // 不在抓取范围 / 已知固定证书：直接盲转发（App 自己的 TLS 端到端）
        if (!ImageMatcher.hostAllowed(host, settings) || isPinned(host, settings)) {
            blindForward(hello)
            return
        }
        // IP 字面量且没有 SNI：签不出有意义的证书，交给 App 自己握手
        if (host == ipLiteral && sni.isNullOrBlank()) {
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
                enabledProtocols = enabledProtocols.filter { it != "SSLv3" }.toTypedArray()
            }
            tls = TlsEngineStream(src, ConnSink(conn), engine, hello)
            tls.handshake()
        } catch (t: Throwable) {
            // 握手失败（多半是 App 校验证书）：本次立刻退化为盲转发，别让 App 卡死
            log("TLS 握手失败 $host：${t.message ?: t.javaClass.simpleName}，本次直通")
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

    /**
     * 首个字节已被读走，用 [PrefixedSource] 补回去。
     * 上游连接由 MitmEngine 按请求创建，这里不再预连 —— 预连会多开一条 TCP 并泄漏。
     */
    private fun plainHttp(prefix: ByteArray?) {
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
            ).run(PrefixedSource(prefix, conn))
        } catch (t: Throwable) {
            log("明文转发 $ipLiteral:$port 中断：${t.javaClass.simpleName}")
        } finally {
            conn.closeGracefully()
        }
    }

    /** 把嗅探时吃掉的字节补回给 MitmEngine */
    private class PrefixedSource(
        private var prefix: ByteArray?,
        private val conn: TcpConn
    ) : ByteSource {
        override fun read(buf: ByteArray, off: Int, len: Int): Int {
            val p = prefix
            if (p != null && p.isNotEmpty()) {
                val n = minOf(len, p.size)
                System.arraycopy(p, 0, buf, off, n)
                prefix = if (n == p.size) null else p.copyOfRange(n, p.size)
                return n
            }
            return conn.read(buf, off, len)
        }
    }

    // ---------------- 盲转发 ----------------

    /**
     * 不解析内容，原样双向转发。
     * seed 是已经读出来的字节（首字节 / ClientHello），要先补发给对端。
     */
    private fun blindForward(seed: ByteArray?) {
        val remote = connectRemote(ipLiteral, port) ?: run {
            // 连不上上游：明确复位，让 App 立刻得到失败而不是挂住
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

    companion object {
        private val fails = java.util.concurrent.ConcurrentHashMap<String, Int>()
    }

    private fun connectRemote(host: String, targetPort: Int): Socket? {
        return try {
            val s = Socket()
            s.connect(InetSocketAddress(host, targetPort), 10_000)
            s.soTimeout = 30_000
            s
        } catch (t: Throwable) {
            log("连接 $host:$targetPort 失败：${t.message ?: t.javaClass.simpleName}")
            null
        }
    }

    /** 读完整 ClientHello（首字节已经在 first 里） */
    private fun readClientHello(src: ByteSource, first: ByteArray): ByteArray? {
        val out = java.io.ByteArrayOutputStream(4096)
        out.write(first, 0, first.size)
        val buf = ByteArray(8192)
        var guard = 0
        while (out.size() < 16 * 1024 && guard++ < 6) {
            val data = out.toByteArray()
            if (data.size >= 5) {
                val recLen = ((data[3].toInt() and 0xFF) shl 8) or (data[4].toInt() and 0xFF)
                if (data.size >= 5 + recLen) return data
            }
            val n = src.read(buf, 0, buf.size)
            if (n < 0) return out.toByteArray().takeIf { it.isNotEmpty() }
            out.write(buf, 0, n)
        }
        return out.toByteArray()
    }

    private fun looksLikeHttp(b: Int): Boolean {
        // GET POST HEAD PUT DELETE OPTIONS CONNECT PATCH TRACE
        return when (b.toChar().uppercaseChar()) {
            'G', 'P', 'H', 'D', 'O', 'C', 'T', 'E' -> true
            else -> false
        }
    }

    private fun isPrivate(ip: Int): Boolean {
        val a = (ip ushr 24) and 0xFF
        val b = (ip ushr 16) and 0xFF
        // 注意：10.66.66.x 是本隧道网段，但那是我们自己发给自己的包，
        // 正常情况下不会出现在这里（本应用已排除出 VPN）。
        return a == 127 || a == 0 ||
            (a == 10) || (a == 172 && b in 16..31) || (a == 192 && b == 168) ||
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
}
