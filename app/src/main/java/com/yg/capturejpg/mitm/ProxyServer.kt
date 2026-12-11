package com.yg.capturejpg.mitm

import com.yg.capturejpg.core.Prefs
import com.yg.capturejpg.core.Settings
import java.io.IOException
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicLong
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory

/**
 * 本机 MITM 代理（免 root 也能用，只是需要手动设代理）。
 *
 *   App --(代理 127.0.0.1:port)--> 本代理 --(真实 TLS)--> 服务器
 *
 * HTTPS 先 CONNECT，回 200 后按 CONNECT 里的域名动态签发证书解密；
 * 解密后的报文交给 [MitmEngine] 处理（与 VPN 模式共用同一套逻辑）。
 *
 * 与旧版的差别（都是「只能抓到部分图片」的直接原因）：
 * - 不再「握手失败就永久拉黑域名」，改成**有限次失败后才直通**，
 *   并且直通是「按本次连接」生效，不会因为一次抖动把整站拉黑
 * - 支持 chunked / 读到关闭 / Range(206) 三类响应
 * - 抓图判定用 magic，不看 URL 后缀
 * - 落盘异步，不阻塞转发
 */
class ProxyServer(
    private val port: Int,
    private val onCaptured: (bytes: Long) -> Unit,
    private val onDrop: (reason: String) -> Unit,
    private val onLog: (String) -> Unit
) {

    @Volatile private var running = false
    private var serverSocket: ServerSocket? = null
    private val pool = Executors.newCachedThreadPool { r ->
        Thread(r, "xkw-mitm").apply { isDaemon = true }
    }

    private val totalBytes = AtomicLong(0)

    /** 连真实服务器用：信任系统 CA（我们自己不当客户端做校验） */
    private val clientFactory: SSLSocketFactory by lazy {
        val ctx = SSLContext.getInstance("TLS")
        ctx.init(null, null, null)
        ctx.socketFactory
    }

    /** 失败计数：同一域名连续失败 3 次才永久直通 */
    private val failCount = java.util.concurrent.ConcurrentHashMap<String, Int>()

    fun start() {
        if (running) return
        running = true
        serverSocket = ServerSocket().apply {
            reuseAddress = true
            bind(InetSocketAddress("127.0.0.1", port))
        }
        onLog("代理已启动 127.0.0.1:$port")
        pool.execute {
            while (running) {
                try {
                    val client = serverSocket?.accept() ?: break
                    pool.execute { handleClient(client) }
                } catch (e: IOException) {
                    if (running) onLog("accept 异常：${e.message}")
                }
            }
        }
    }

    fun stop() {
        running = false
        runCatching { serverSocket?.close() }
        serverSocket = null
        pool.shutdownNow()
        onLog("代理已停止")
    }

    val bytesTotal: Long get() = totalBytes.get()

    // ---------------- 连接处理 ----------------

    private fun handleClient(raw: Socket) {
        try {
            raw.soTimeout = 30_000
            val rawIn = raw.getInputStream()
            // 读请求头必须用未缓冲流：否则会把随后的 TLS ClientHello 一起读走
            val head = HttpCodec.readHead(rawIn.asSource()) ?: return
            val parts = head.startLine.split(' ')
            if (parts.size < 2) return
            val method = parts[0].uppercase()

            if (method == "CONNECT") {
                handleConnect(raw, rawIn, parts[1])
            } else {
                // 明文 HTTP：绝对 URL 形式
                val target = parts[1]
                if (!target.startsWith("http://")) {
                    raw.getOutputStream().write("HTTP/1.1 400 Bad Request\r\n\r\n".toByteArray())
                    return
                }
                val rest = target.removePrefix("http://")
                val hostPort = rest.substringBefore('/')
                val host = hostPort.substringBefore(':')
                val p = hostPort.substringAfter(':', "80").toIntOrNull() ?: 80
                val engine = MitmEngine(
                    host = host, port = p,
                    clientOut = SocketSink(raw),
                    settingsProvider = { Prefs.settings.value },
                    onLog = onLog,
                    onDropped = onDrop,
                    onSaved = { bytes ->
                        totalBytes.addAndGet(bytes)
                        onCaptured(bytes)
                    },
                    connector = { h, pp -> connectRemote(h, pp, false) }
                )
                engine.run(rawIn.asSource(), head)
            }
        } catch (t: Throwable) {
            if (t !is java.net.SocketException) {
                onLog("连接处理失败：${t.javaClass.simpleName} ${t.message ?: ""}")
            }
        } finally {
            runCatching { raw.close() }
        }
    }

    /** HTTPS：CONNECT 隧道 + 中间人解密 */
    private fun handleConnect(client: Socket, clientIn: java.io.InputStream, target: String) {
        val host = target.substringBefore(':').substringBefore(']').let {
            // IPv6 字面量：形如 [::1]:443
            if (target.startsWith("[")) target.substringAfter('[').substringBefore(']') else it
        }
        val port = if (target.startsWith("[")) {
            target.substringAfter("]:").toIntOrNull() ?: 443
        } else {
            target.substringAfter(':', "443").toIntOrNull() ?: 443
        }
        val out = client.getOutputStream()
        val settings = Prefs.settings.value

        val bypass = !settings.captureHttps ||
            !ImageMatcher.hostAllowed(host, settings) ||
            (failCount[host] ?: 0) >= 3 ||
            settings.pinnedHosts.split(',', '，', '\n', ' ')
                .filter { it.isNotBlank() }
                .any { host.endsWith(it.trim(), true) }

        if (bypass) {
            out.write("HTTP/1.1 200 Connection Established\r\n\r\n".toByteArray())
            out.flush()
            tunnelOnly(client, clientIn, host, port)
            return
        }

        out.write("HTTP/1.1 200 Connection Established\r\n\r\n".toByteArray())
        out.flush()

        val sctx = CertAuthority.contextFor(host)
        if (sctx == null) {
            onLog("无法为 $host 签发证书，改走隧道")
            tunnelOnly(client, clientIn, host, port)
            return
        }
        val sslSocket = runCatching {
            (sctx.socketFactory.createSocket(client, host, port, true) as SSLSocket).apply {
                useClientMode = false
                enabledProtocols = enabledProtocols.filter { it != "SSLv3" }.toTypedArray()
            }
        }.getOrNull()
        if (sslSocket == null) {
            tunnelOnly(client, clientIn, host, port)
            return
        }
        try {
            sslSocket.startHandshake()
        } catch (t: Throwable) {
            onLog("握手失败 $host（可能证书固定）：${t.message ?: t.javaClass.simpleName}")
            bumpFail(host)
            return
        }
        failCount.remove(host)

        try {
            val engine = MitmEngine(
                host = host, port = port,
                clientOut = SocketSink(sslSocket),
                settingsProvider = { Prefs.settings.value },
                onLog = onLog,
                onDropped = onDrop,
                onSaved = { bytes ->
                    totalBytes.addAndGet(bytes)
                    onCaptured(bytes)
                },
                connector = { h, p -> connectRemote(h, p, true) }
            )
            engine.run(SocketSource(sslSocket))
        } catch (t: Throwable) {
            onLog("解密转发 $host 中断：${t.message ?: t.javaClass.simpleName}")
        } finally {
            runCatching { sslSocket.close() }
        }
    }

    /** 失败次数累加；触发 3 次才进直通名单（避免一次抖动就永久漏抓） */
    private fun bumpFail(host: String) {
        val n = (failCount[host] ?: 0) + 1
        failCount[host] = n
        if (n >= 3) {
            val cur = Prefs.settings.value
            val list = cur.pinnedHosts.split(',', '，', '\n', ' ')
                .map { it.trim() }.filter { it.isNotEmpty() }
            if (list.none { host.endsWith(it, true) }) {
                Prefs.update { it.copy(pinnedHosts = (list + host).distinct().joinToString(",")) }
                onLog("$host 连续 3 次握手失败，已加入直通名单（该域名不再解密）")
            }
        } else {
            onLog("$host 握手失败（第 $n 次），仍会继续尝试解密")
        }
    }

    private fun connectRemote(host: String, port: Int, secure: Boolean): Socket? = try {
        val plain = Socket()
        plain.connect(InetSocketAddress(host, port), 12_000)
        plain.soTimeout = 30_000
        if (secure) {
            (clientFactory.createSocket(plain, host, port, true) as SSLSocket).apply {
                startHandshake()
            }
        } else plain
    } catch (t: Throwable) {
        onLog("连接 $host:$port 失败：${t.message ?: t.javaClass.simpleName}")
        null
    }

    /** 纯隧道：不解密 */
    private fun tunnelOnly(client: Socket, clientIn: java.io.InputStream, host: String, port: Int) {
        val remote = try { Socket(host, port) } catch (t: Throwable) {
            onLog("隧道连接 $host:$port 失败：${t.message}")
            return
        }
        val t = Thread {
            try {
                remote.getInputStream().copyTo(client.getOutputStream())
            } catch (_: Throwable) {
            } finally {
                runCatching { client.close() }
            }
        }
        t.isDaemon = true
        t.start()
        try {
            clientIn.copyTo(remote.getOutputStream())
        } catch (_: Throwable) {
        } finally {
            runCatching { remote.close() }
        }
    }

    fun settingsSnapshot(): Settings = Prefs.settings.value
}
