package com.yg.capturejpg.mitm

import com.yg.capturejpg.core.Settings
import java.net.InetSocketAddress
import java.net.Socket

/**
 * 解密后的 HTTP 转发 + 抓图引擎。VPN 模式与 MITM 代理共用这一份，行为一致。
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
            // 请求体（GET 通常没有）
            val reqBody = java.io.ByteArrayOutputStream()
            val reqEnd = HttpCodec.pumpBody(
                src = src,
                head = head,
                methodOfRequest = method,
                sink = null,
                capture = { b, o, l -> if (reqBody.size() < 4 * 1024 * 1024) reqBody.write(b, o, l) }
            )
            if (reqEnd == BodyEnd.TRUNCATED) {
                onLog("请求体不完整：${head.path.take(60)}")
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
            val rebuilt = rebuildRequest(head)
            upSink.write(rebuilt, 0, rebuilt.size)
            if (reqBody.isNotEmpty()) upSink.write(reqBody, 0, reqBody.size)
            upSink.flush()

            val upSrc = SocketSource(remote)
            val respHead = HttpCodec.readHead(upSrc)
            if (respHead == null || respHead.startLine.isEmpty()) {
                onLog("$host 没有返回响应头")
                return false
            }

            // 响应头先原样写回，页面不必等图片下载完
            clientOut.write(respHead.raw, 0, respHead.raw.size)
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
            return !respHead.connectionClose && end != BodyEnd.TRUNCATED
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

    private fun rebuildRequest(head: HttpHead): ByteArray {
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
                k.equals("Host", true) -> { sb.append("Host: $host\r\n"); sawHost = true }
                else -> sb.append("$k: $v\r\n")
            }
        }
        if (!sawHost) sb.append("Host: $host\r\n")
        sb.append("\r\n")
        return sb.toString().toByteArray(Charsets.ISO_8859_1)
    }
}
