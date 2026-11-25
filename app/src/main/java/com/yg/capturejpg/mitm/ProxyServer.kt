package com.yg.capturejpg.mitm

import com.yg.capturejpg.App
import com.yg.capturejpg.core.Prefs
import com.yg.capturejpg.core.Settings
import com.yg.capturejpg.core.Storage
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.KeyStore
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicLong
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory
import javax.net.ssl.TrustManagerFactory

/**
 * 本机 MITM 代理。把任意 App 通过 HTTP(S) 拿到的图片截下来。
 *
 * 结构：
 *   客户端 --(系统代理 127.0.0.1:port)--> 本代理 --(真实 TLS)--> 目标服务器
 * HTTPS 请求先 CONNECT，代理回 200 后用内置证书重握手解密，取响应体，
 * 命中图片规则就落盘，然后原样回给客户端（不破坏页面渲染）。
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

    // 已废弃的固定单证书实现保留字段会被移除；改为按域名动态签发
    private val clientFactory: SSLSocketFactory by lazy {
        val ctx = SSLContext.getInstance("TLS")
        ctx.init(null, null, null)
        ctx.socketFactory
    }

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
            raw.soTimeout = 20_000
            // 关键：读请求头必须用未缓冲流，否则会把随后的 TLS ClientHello 一起读走，
            // 导致中间人握手拿不到首包而失败。
            val rawIn = raw.getInputStream()
            val head = readHead(rawIn) ?: return
            val firstLine = head.lineSequence().firstOrNull() ?: return
            val parts = firstLine.split(' ')
            if (parts.size < 2) return
            val method = parts[0].uppercase()
            val target = parts[1]

            if (method == "CONNECT") {
                handleConnect(raw, rawIn, target)
            } else {
                handlePlain(raw, BufferedInputStream(rawIn), head, method, target)
            }
        } catch (t: Throwable) {
            onLog("连接处理失败：${t.javaClass.simpleName} ${t.message ?: ""}")
        } finally {
            runCatching { raw.close() }
        }
    }

    /** HTTPS：隧道 + 中间人解密 */
    private fun handleConnect(client: Socket, clientInRaw: java.io.InputStream, target: String) {
        val host = target.substringBefore(':')
        val port = target.substringAfter(':', "443").toIntOrNull() ?: 443
        val out = client.getOutputStream()
        val settings = Prefs.settings.value

        val isPinned = settings.pinnedHosts.split(',').any { it.trim() == host }
        if (!settings.captureHttps || isPinned || hostingBlocked(host, settings)) {
            // 不解密，纯隧道
            out.write("HTTP/1.1 200 Connection Established\r\n\r\n".toByteArray())
            out.flush()
            tunnelOnly(client, clientInRaw, host, port)
            return
        }

        out.write("HTTP/1.1 200 Connection Established\r\n\r\n".toByteArray())
        out.flush()

        // 按域名取对应的 SSLContext（内部缓存，首次访问时才签发）
        val sctx = CertAuthority.contextFor(host)
        if (sctx == null) {
            onLog("无法为 $host 签发证书，改走隧道")
            tunnelOnly(client, clientInRaw, host, port)
            return
        }
        val sslSocket = (sctx.socketFactory.createSocket(client, host, port, true) as SSLSocket).apply {
            useClientMode = false
            runCatching {
                enabledProtocols = enabledProtocols.filter { it != "SSLv3" }.toTypedArray()
            }
        }
        try {
            sslSocket.startHandshake()
        } catch (t: Throwable) {
            onLog("握手失败 $host（可能要证书固定）：${t.message ?: t.javaClass.simpleName}")
            markPinned(host)
            return
        }
        val tin = BufferedInputStream(sslSocket.inputStream)
        val tout = BufferedOutputStream(sslSocket.outputStream)
        while (true) {
            val head = readHead(tin) ?: return
            if (!forwardAndCapture(host, port, head, tin, tout, secure = true)) return
        }
    }

    /** HTTP 明文 */
    private fun handlePlain(
        client: Socket,
        clientIn: BufferedInputStream,
        head: String,
        method: String,
        target: String
    ) {
        val m = Regex("^http://([^/:]+)(?::(\\d+))?(/.*)?$").find(target)
        if (m == null) {
            client.getOutputStream().write("HTTP/1.1 400 Bad Request\r\n\r\n".toByteArray())
            return
        }
        val host = m.groupValues[1]
        val port = m.groupValues[2].toIntOrNull() ?: 80
        val out = BufferedOutputStream(client.getOutputStream())
        forwardAndCapture(host, port, head, clientIn, out, secure = false, firstLineRewrite = true)
    }

    /** 记录证书固定的域名：下次直接走隧道，避免反复失败把页面卡死 */
    private fun markPinned(host: String) {
        val cur = Prefs.settings.value.pinnedHosts
        if (cur.split(',').any { it.trim() == host }) return
        val next = (cur.split(',').map { it.trim() }.filter { it.isNotEmpty() } + host).joinToString(",")
        Prefs.update { it.copy(pinnedHosts = next) }
        onLog("已把 $host 记入直通列表（下次不再尝试解密）")
    }

    private fun hostingBlocked(host: String, settings: Settings): Boolean =
        !ImageMatcher.hostAllowed(host, settings)

    /**
     * 读一个请求，转发到真实服务器，把响应读完整（图片必须完整才能落盘），
     * 命中规则就保存，然后把响应原样写给客户端。
     */
    private fun forwardAndCapture(
        host: String,
        port: Int,
        head: String,
        clientIn: InputStream,
        clientOut: OutputStream,
        secure: Boolean,
        firstLineRewrite: Boolean = false
    ): Boolean {
        val settings = Prefs.settings.value
        val scheme = if (secure) "https" else "http"
        val headerLines = head.lineSequence().toList()
        val reqLine = headerLines.firstOrNull() ?: return false
        val headers = parseHeaders(headerLines.drop(1))

        val path = if (firstLineRewrite) {
            Regex("^http://[^/]+(/.*)?$").find(reqLine.split(' ').getOrElse(1) { "/" })
                ?.groupValues?.get(1).orEmpty().ifBlank { "/" }
        } else {
            reqLine.split(' ').getOrElse(1) { "/" }
        }

        // 请求体（GET 类图片请求通常是 null）
        val reqBody = readBody(clientIn, headers)

        val remote = connectRemote(host, port, secure) ?: run {
            clientOut.write("HTTP/1.1 502 Bad Gateway\r\nContent-Length: 0\r\n\r\n".toByteArray())
            clientOut.flush()
            return true
        }

        try {
            val rout = remote.getOutputStream()
            val rebuilt = buildString {
                append(if (firstLineRewrite) "${reqLine.split(' ')[0]} $path HTTP/1.1" else reqLine)
                append("\r\n")
                for ((k, v) in headers) {
                    if (k.equals("proxy-connection", true)) continue
                    append("$k: $v\r\n")
                }
                if (headers.none { it.first.equals("Host", true) }) append("Host: $host\r\n")
                append("\r\n")
            }
            rout.write(rebuilt.toByteArray())
            if (reqBody != null) rout.write(reqBody)
            rout.flush()

            val rin = BufferedInputStream(remote.getInputStream())
            val statusLine = readLine(rin) ?: return true
            val respHeaders = mutableListOf<Pair<String, String>>()
            while (true) {
                val line = readLine(rin) ?: break
                if (line.isEmpty()) break
                val idx = line.indexOf(':')
                if (idx > 0) respHeaders += line.substring(0, idx).trim() to line.substring(idx + 1).trim()
            }

            var body = readBody(rin, respHeaders)
            val noLength = respHeaders.none {
                it.first.equals("Content-Length", true) || it.first.equals("Transfer-Encoding", true)
            }
            val reqIsGet = reqLine.startsWith("GET ", ignoreCase = true)
            if (body == null && noLength && reqIsGet && statusLine.contains(" 200")) {
                // 服务器用「读到关闭为止」的方式给响应体，这里一次性读完再自己补长度
                val buf = ByteArrayOutputStream()
                val tmp = ByteArray(16 * 1024)
                while (true) {
                    val n = rin.read(tmp)
                    if (n < 0) break
                    buf.write(tmp, 0, n)
                    if (buf.size() > 64 * 1024 * 1024) break
                }
                body = buf.toByteArray()
            }
            val ct = respHeaders.firstOrNull { it.first.equals("Content-Type", true) }?.second

            if (body != null) {
                if (shouldCapture(host, path, ct, body, settings)) {
                    saveBody(host, path, body, settings, scheme)
                }
            }

            // 回写给客户端
            clientOut.write((statusLine + "\r\n").toByteArray())
            for ((k, v) in respHeaders) {
                if (k.equals("Content-Length", true) && body != null) continue
                if (k.equals("Transfer-Encoding", true) && body != null) continue
                clientOut.write("$k: $v\r\n".toByteArray())
            }
            if (body != null) {
                clientOut.write("Content-Length: ${body.size}\r\n".toByteArray())
                clientOut.write("\r\n".toByteArray())
                clientOut.write(body)
            } else {
                clientOut.write("\r\n".toByteArray())
            }
            clientOut.flush()
            return true
        } catch (t: Throwable) {
            onLog("转发 $host$path 失败：${t.message ?: t.javaClass.simpleName}")
            return false
        } finally {
            runCatching { remote.close() }
        }
    }

    private fun connectRemote(host: String, port: Int, secure: Boolean): Socket? = try {
        val plain = Socket()
        plain.connect(InetSocketAddress(host, port), 12_000)
        plain.soTimeout = 20_000
        if (secure) {
            (clientFactory.createSocket(plain, host, port, true) as SSLSocket).apply {
                startHandshake()
            }
        } else plain
    } catch (t: Throwable) {
        onLog("连接 $host:$port 失败：${t.message ?: t.javaClass.simpleName}")
        null
    }

    private fun tunnelOnly(client: Socket, clientIn: java.io.InputStream, host: String, port: Int) {
        val remote = try { Socket(host, port) } catch (t: Throwable) { return }
        val t = Thread {
            try {
                remote.getInputStream().copyTo(client.getOutputStream())
            } catch (_: Throwable) {} finally { runCatching { client.close() } }
        }
        t.isDaemon = true
        t.start()
        try {
            clientIn.copyTo(remote.getOutputStream())
        } catch (_: Throwable) {} finally { runCatching { remote.close() } }
    }

    // ---------------- 抓取判定 ----------------

    private fun shouldCapture(host: String, path: String, ct: String?, body: ByteArray, s: Settings): Boolean {
        if (!s.captureEnabled) return false
        if (body.isEmpty()) return false
        if (s.minBytes > 0 && body.size.toLong() < s.minBytes) {
            onDrop("体积 ${body.size / 1024} KB 小于最小阈值 ${s.minSizeKb} KB")
            return false
        }
        val looksImage = ImageMatcher.contentTypeIsImage(ct) || ImageMatcher.isImagePath(path)
        if (!looksImage) return false

        // 类型过滤：只保留用户勾选的格式
        val type = sniffType(body)
        if (type != null && !s.enabledTypes.any { it.name == type }) {
            onDrop("类型 $type 未勾选")
            return false
        }
        if (!ImageMatcher.hostAllowed(host, s)) {
            onDrop("域名不在白名单：$host")
            return false
        }
        if (s.skipThumbs && ImageMatcher.looksLikeThumbnail(path)) {
            onDrop("疑似图标/水印资源：${path.take(60)}")
            return false
        }
        // 尺寸校验
        val dim = decodeDim(body)
        if (dim != null && !ImageMatcher.sizeOk(dim.first, dim.second, s)) {
            onDrop("尺寸 ${dim.first}×${dim.second} 太小，判定为装饰图")
            return false
        }
        return true
    }

    /** 按 magic number 识别类型，返回 ImageType 名 */
    private fun sniffType(b: ByteArray): String? {
        if (b.size < 12) return null
        if (b[0] == 0xFF.toByte() && b[1] == 0xD8.toByte()) return "JPG"
        if (b[0] == 0x89.toByte() && b[1] == 0x50.toByte() &&
            b[2] == 0x4E.toByte() && b[3] == 0x47.toByte()) return "PNG"
        if (b[0] == 'R'.code.toByte() && b[1] == 'I'.code.toByte() &&
            b[8] == 'W'.code.toByte() && b[9] == 'E'.code.toByte()) return "WEBP"
        if (b[0] == 'G'.code.toByte() && b[1] == 'I'.code.toByte() &&
            b[2] == 'F'.code.toByte()) return "GIF"
        if (b[4] == 'f'.code.toByte() && b[5] == 't'.code.toByte() &&
            b[6] == 'y'.code.toByte() && b[7] == 'p'.code.toByte()) return "HEIC"
        if (b[0] == 'B'.code.toByte() && b[1] == 'M'.code.toByte()) return "BMP"
        return null
    }

    private fun decodeDim(body: ByteArray): Pair<Int, Int>? {
        val o = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
        runCatching { android.graphics.BitmapFactory.decodeByteArray(body, 0, body.size, o) }
        return if (o.outWidth > 0) o.outWidth to o.outHeight else null
    }

    private fun saveBody(host: String, path: String, body: ByteArray, s: Settings, scheme: String) {
        when (val r = Storage.save(body, host, path, s)) {
            is com.yg.capturejpg.core.SaveResult.Saved -> {
                val shot = r.shot
                totalBytes.addAndGet(shot.bytes)
                onCaptured(shot.bytes)
                onLog("抓到 ${shot.dim} ${shot.sizeLabel}  ← $scheme://$host${path.take(90)}")
                refreshAll()
            }
            is com.yg.capturejpg.core.SaveResult.Duplicate -> {
                // 内容完全一样，不重复落盘，但要让用户知道为什么没新增
                onDrop("内容与 ${r.firstFile} 相同，已去重")
            }
        }
    }

    private fun refreshAll() {
        runCatching { App.state.setShots(Storage.all()) }
    }

    // ---------------- HTTP 基础解析 ----------------

    private fun readHead(input: InputStream): String? {
        val sb = StringBuilder()
        var prev = -1
        while (true) {
            val b = input.read()
            if (b < 0) return if (sb.isEmpty()) null else sb.toString()
            sb.append(b.toChar())
            if (prev == '\r'.code && b == '\n'.code && sb.endsWith("\r\n\r\n")) {
                return sb.toString().dropLast(2)
            }
            if (sb.length > 128 * 1024) return null
            prev = b
        }
    }

    private fun readLine(input: InputStream): String? {
        val sb = StringBuilder()
        while (true) {
            val b = input.read()
            if (b < 0) return if (sb.isEmpty()) null else sb.toString()
            if (b == '\n'.code) return sb.toString().trimEnd('\r')
            sb.append(b.toChar())
        }
    }

    private fun parseHeaders(lines: List<String>): List<Pair<String, String>> =
        lines.mapNotNull {
            val i = it.indexOf(':')
            if (i <= 0) null else it.substring(0, i).trim() to it.substring(i + 1).trim()
        }

    private fun readBody(input: InputStream, headers: List<Pair<String, String>>): ByteArray? {
        val te = headers.firstOrNull { it.first.equals("Transfer-Encoding", true) }?.second
        if (te != null && te.contains("chunked", true)) {
            return readChunked(input)
        }
        val len = headers.firstOrNull { it.first.equals("Content-Length", true) }
            ?.second?.toLongOrNull() ?: return null
        if (len <= 0) return ByteArray(0)
        if (len > 64L * 1024 * 1024) return null
        val buf = ByteArrayOutputStream(len.toInt())
        var remain = len
        val chunk = ByteArray(16 * 1024)
        while (remain > 0) {
            val n = input.read(chunk, 0, minOf(chunk.size.toLong(), remain).toInt())
            if (n < 0) break
            buf.write(chunk, 0, n)
            remain -= n
        }
        return buf.toByteArray()
    }

    private fun readChunked(input: InputStream): ByteArray? {
        val out = ByteArrayOutputStream()
        while (true) {
            val line = readLine(input) ?: return out.toByteArray()
            val size = line.substringBefore(';').trim().toIntOrNull(16) ?: return out.toByteArray()
            if (size == 0) {
                // 吃掉 trailer
                while (true) {
                    val t = readLine(input) ?: break
                    if (t.isEmpty()) break
                }
                return out.toByteArray()
            }
            val buf = ByteArray(size)
            var read = 0
            while (read < size) {
                val n = input.read(buf, read, size - read)
                if (n < 0) return out.toByteArray()
                read += n
            }
            out.write(buf)
            readLine(input) // CRLF
            if (out.size() > 64 * 1024 * 1024) return out.toByteArray()
        }
    }

    // ---------------- 证书 ----------------
    // 证书由 CertAuthority 按域名动态签发，这里不再持有固定 keystore。
}
