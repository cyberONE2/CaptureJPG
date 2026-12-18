package com.yg.capturejpg.mitm

import com.yg.capturejpg.core.Settings
import java.net.InetSocketAddress
import java.net.Socket

/**
 * 解密后的 HTTP 转发 + 抓图引擎。
 *
 * 旧 MITM 实现（ProxyServer.forwardAndCapture）为什么只抓到一部分图：
 *
 * 1. **判定顺序错了**：先看 URL 后缀 / Content-Type，再看 magic。
 *    图床、CDN、`?id=` 形态的图片 URL 没有后缀，服务端又常常回
 *    `application/octet-stream`，于是整张图被判「不是图片」直接放过。
 * 2. **只处理 GET + 200 + 有 Content-Length 的响应**。
 *    视频/相册类 App 大量用 `Range` 请求（206）、用 chunked、
 *    或者干脆「一直发到关闭」。这些响应 `readBody` 返回 null，
 *    既没落盘，也没转发完成 —— 客户端还会卡住。
 * 3. **压缩响应没解压就嗅探**，gzip 过的 body 永远不像图片。
 * 4. **首次握手失败就永久拉黑域名**（pinnedHosts），
 *    只要有一个请求因为证书固定或瞬时抖动失败，
 *    这个域名后面所有图片都再也抓不到。
 * 5. 落盘同步执行在转发线程上，大图会让后面的响应排不上队而超时。
 *
 * 现在：
 * - 判定统一走 [CapturePolicy]（magic 优先）
 * - body 按 Content-Length / chunked / 读到关闭 三种方式完整搬运，
 *   转发永远写原始字节，抓图只在旁路解码
 * - 206 只接受 `Range: bytes=0-` 起始段
 * - 落盘走单线程队列
 */
class MitmEngine(
    private val host: String,
    private val port: Int,
    private val clientOut: ByteSink,
    private val settingsProvider: () -> Settings,
    private val onLog: (String) -> Unit,
    private val onDropped: (String) -> Unit,
    private val onSaved: (Long) -> Unit,
    /** 连接真实服务器；返回 null 表示连接失败 */
    private val connector: (String, Int) -> Socket? = { h, p -> defaultConnect(h, p) }
) {

    companion object {
        /** 最多缓存多少响应体用于嗅探（超过就不抓，避免大视频占内存） */
        private const val MAX_SNIFF = 24 * 1024 * 1024

        /** 单条连接最多处理多少个请求 */
        private const val MAX_REQUESTS = 64

        fun defaultConnect(h: String, p: Int): Socket? = try {
            val s = Socket()
            s.connect(InetSocketAddress(h, p), 12_000)
            s.soTimeout = 30_000
            s
        } catch (t: Throwable) {
            null
        }
    }

    /**
     * @param src 解密后的客户端请求流
     * @param firstHead 已经读出来的第一个请求头（可为 null）
     */
    fun run(src: ByteSource, firstHead: HttpHead? = null) {
        var pending: HttpHead? = firstHead
        var count = 0
        while (true) {
            if (count++ > MAX_REQUESTS) break
            val head = pending ?: HttpCodec.readHead(src) ?: break
            pending = null
            if (head.startLine.isEmpty()) break

            val method = head.method
            // 客户端带 Expect: 100-continue 时会先等 100 再发请求体；
            // 这里必须先回 100，否则两边互等，直到 30 秒 socket 超时。
            if ((head.h("Expect") ?: "").contains("100-continue", true)) {
                val msg = "HTTP/1.1 100 Continue\r\n\r\n".toByteArray(Charsets.ISO_8859_1)
                clientOut.write(msg, 0, msg.size)
                clientOut.flush()
            }
            // 请求体（GET 通常没有）。整个读进内存，因为上报给上游时要
            // 重新成 Content-Length 形态（分块外壳已在 pumpBody 里去掉）。
            val reqBody = java.io.ByteArrayOutputStream()
            var reqOverflow = false
            val reqEnd = HttpCodec.pumpBody(
                src = src,
                head = head,
                methodOfRequest = method,
                sink = null,
                capture = { b, o, l ->
                    if (reqBody.size() + l <= 32 * 1024 * 1024) reqBody.write(b, o, l)
                    else reqOverflow = true
                }
            )
            if (reqEnd == BodyEnd.TRUNCATED) {
                onLog("请求体不完整：${head.path.take(60)}")
            }
            if (reqOverflow) {
                onLog("请求体超过 32MB，放弃转发：${head.path.take(60)}")
                return
            }

            if (!exchange(head, reqBody.toByteArray(), method)) return
            if (head.connectionClose) return
        }
    }

    /** 单个请求-响应往返；返回 false 表示连接该结束了 */
    private fun exchange(head: HttpHead, reqBody: ByteArray, method: String): Boolean {
        val s = settingsProvider()
        val remote = connector(host, port)
        if (remote == null) {
            val body = "502 Bad Gateway".toByteArray()
            val resp = buildString {
                append("HTTP/1.1 502 Bad Gateway\r\n")
                append("Content-Type: text/plain\r\n")
                append("Content-Length: ${body.size}\r\n")
                append("Connection: close\r\n\r\n")
            }.toByteArray(Charsets.ISO_8859_1)
            clientOut.write(resp, 0, resp.size)
            clientOut.write(body, 0, body.size)
            clientOut.flush()
            onLog("连接 $host:$port 失败，已回 502")
            return false
        }

        try {
            val upSink = SocketSink(remote)
            val rebuilt = rebuildRequest(head, reqBody.size)
            upSink.write(rebuilt, 0, rebuilt.size)
            if (reqBody.isNotEmpty()) upSink.write(reqBody, 0, reqBody.size)
            upSink.flush()

            val upSrc = SocketSource(remote)
            val firstResp = HttpCodec.readHead(upSrc)
            if (firstResp == null || firstResp.startLine.isEmpty()) {
                onLog("$host 没有返回响应头")
                return false
            }
            var respHead: HttpHead = firstResp
            // 1xx 中间响应（100 Continue / 103 Early Hints）原样转给客户端，
            // 然后继续读真正的最终响应；否则会把 1xx 当成最终响应，造成后面报文错位。
            while (respHead.statusCode in 100..199 && respHead.statusCode != 101) {
                clientOut.write(respHead.raw, 0, respHead.raw.size)
                clientOut.flush()
                val next = HttpCodec.readHead(upSrc)
                if (next == null || next.startLine.isEmpty()) {
                    onLog("$host 1xx 之后没有最终响应")
                    return false
                }
                respHead = next
            }

            // body 靠「读到关闭」定界的响应（没有 Content-Length 也不是 chunked）：
            // 必须告诉客户端 Connection: close，否则客户端会按 keep-alive 一直等下去。
            val closeDelimited = respHead.expectsBody(method) &&
                !respHead.chunked && respHead.contentLength < 0

            if (closeDelimited) {
                val closeHead = rebuildResponseHead(respHead, forceClose = true)
                clientOut.write(closeHead, 0, closeHead.size)
            } else {
                // 响应头先原样写回，页面不必等图片下载完
                clientOut.write(respHead.raw, 0, respHead.raw.size)
            }
            clientOut.flush()

            val wantCapture = shouldSniff(head, respHead, s)
            val collected = if (wantCapture) java.io.ByteArrayOutputStream(64 * 1024) else null

            val end = HttpCodec.pumpBody(
                src = upSrc,
                head = respHead,
                methodOfRequest = method,
                sink = { b, o, l ->
                    clientOut.write(b, o, l)
                    clientOut.flush()
                },
                capture = { b, o, l ->
                    val c = collected
                    if (c != null && c.size() < MAX_SNIFF) c.write(b, o, l)
                }
            )
            clientOut.flush()

            if (collected != null && collected.size() > 0) {
                val raw = collected.toByteArray()
                val verdict = CapturePolicy.judge(
                    host = host,
                    path = head.path,
                    contentType = respHead.contentType,
                    decoding = respHead.h("Content-Encoding"),
                    rawBody = raw,
                    settings = s
                )
                if (verdict.capture) {
                    val enc = respHead.h("Content-Encoding")
                    val body = if (enc.isNullOrBlank()) raw else BodyCodec.decode(raw, enc)
                    CapturePolicy.submit(
                        host = host,
                        path = head.path,
                        body = body,
                        settings = s,
                        onSaved = onSaved,
                        onDrop = onDropped,
                        onLog = onLog
                    )
                } else if (CapturePolicy.shouldLogDrop("mitm:" + verdict.reason.take(16))) {
                    onDropped("${verdict.reason} · ${head.path.take(50)}")
                }
            }

            if (end == BodyEnd.TRUNCATED) onLog("响应体被截断：${head.path.take(50)}")
            return !respHead.connectionClose && !closeDelimited && end != BodyEnd.TRUNCATED
        } catch (t: Throwable) {
            onLog("转发 $host${head.path.take(40)} 失败：${t.javaClass.simpleName} ${t.message ?: ""}")
            return false
        } finally {
            runCatching { remote.close() }
        }
    }

    /**
     * 是否值得缓存 body 做嗅探。
     *
     * 这里只做「便宜的初筛」：明显不是图片的（text、video、脚本、字体）直接跳过，
     * 剩下的全部先收着，最终由 CapturePolicy 用 magic 决定 —— 这样
     * `application/octet-stream` 和无后缀 URL 的图片不会被漏掉。
     */
    private fun shouldSniff(reqHead: HttpHead, respHead: HttpHead, s: Settings): Boolean {
        if (!s.captureEnabled) return false
        val code = respHead.statusCode
        if (code != 200 && code != 206) return false
        if (code == 206) {
            // 只接受从头开始的区间；中间段无法嗅探出完整图片
            val range = respHead.h("Content-Range") ?: return false
            if (!range.trim().startsWith("bytes 0-", true)) return false
        }
        if (reqHead.method.equals("HEAD", true)) return false
        val ct = (respHead.contentType ?: "").lowercase()
        if (ct.startsWith("text/") || ct.startsWith("video/") ||
            ct.startsWith("audio/") || ct.startsWith("font/") ||
            ct.contains("javascript") || ct.contains("json") ||
            ct.contains("css") || ct.contains("xml") ||
            ct.contains("event-stream")
        ) return false
        // 声明了 Content-Length 且远超上限时先掐掉，省一次拷贝
        val cl = respHead.contentLength
        if (cl > 0 && cl > s.maxBytes) return false
        return true
    }

    /** 重建响应头：用于把「读到关闭」的响应显式标成 Connection: close */
    private fun rebuildResponseHead(head: HttpHead, forceClose: Boolean): ByteArray {
        val sb = StringBuilder()
        sb.append(head.startLine).append("\r\n")
        for ((k, v) in head.headers) {
            if (forceClose && (k.equals("Connection", true) || k.equals("Keep-Alive", true))) {
                continue
            }
            sb.append("$k: $v\r\n")
        }
        if (forceClose) sb.append("Connection: close\r\n")
        sb.append("\r\n")
        return sb.toString().toByteArray(Charsets.ISO_8859_1)
    }

    private fun rebuildRequest(head: HttpHead, bodyLen: Int): ByteArray {
        val sb = StringBuilder()
        val parts = head.startLine.split(' ')
        val method = parts.getOrElse(0) { "GET" }
        var path = parts.getOrElse(1) { "/" }
        if (path.startsWith("http://") || path.startsWith("https://")) {
            val rest = path.substringAfter("://")
            val i = rest.indexOf('/')
            path = if (i >= 0) rest.substring(i) else "/"
        }
        sb.append("$method $path HTTP/1.1\r\n")
        var sawHost = false
        for ((k, v) in head.headers) {
            when {
                k.equals("Proxy-Connection", true) -> {}
                k.equals("Proxy-Authorization", true) -> {}
                // 原样保留客户端发来的 Host（可能带非默认端口），
                // 之前用去端口的主机名覆盖，非 443 的站点会拿到错误 Host 而失败
                k.equals("Host", true) -> { sb.append("Host: $v\r\n"); sawHost = true }
                // 请求体已经在本地去掉 chunk 外壳，下面会补 Content-Length
                k.equals("Transfer-Encoding", true) -> {}
                // 100 Continue 已经直接回给客户端了，不能再让服务器等一次
                k.equals("Expect", true) -> {}
                else -> sb.append("$k: $v\r\n")
            }
        }
        if (!sawHost) {
            val h = if (port == 80 || port == 443) host else "$host:$port"
            sb.append("Host: $h\r\n")
        }
        if (head.chunked) sb.append("Content-Length: $bodyLen\r\n")
        sb.append("\r\n")
        return sb.toString().toByteArray(Charsets.ISO_8859_1)
    }
}
