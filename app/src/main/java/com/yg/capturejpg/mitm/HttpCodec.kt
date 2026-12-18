package com.yg.capturejpg.mitm

import java.io.InputStream

/**
 * 统一字节来源。
 *
 * 三种抓包链路都用同一套 HTTP 解析：
 * - MITM 代理：TLS 解密后的 `SSLSocket.inputStream`
 * - 明文 HTTP：普通 socket 流
 */
interface ByteSource {
    /** 返回 -1 表示对端关闭 */
    fun read(buf: ByteArray, off: Int, len: Int): Int
}

fun InputStream.asSource(): ByteSource {
    val ins = this
    return object : ByteSource {
        override fun read(buf: ByteArray, off: Int, len: Int): Int = ins.read(buf, off, len)
    }
}

/**
 * 一个 HTTP 报文头。`raw` 是**原始字节**（含结束的空行），
 * 转发时可以原样写出，避免重新序列化时丢头/改大小写。
 */
class HttpHead(
    val raw: ByteArray,
    val startLine: String,
    val headers: List<Pair<String, String>>
) {
    fun h(name: String): String? =
        headers.firstOrNull { it.first.equals(name, ignoreCase = true) }?.second

    fun all(name: String): List<String> =
        headers.filter { it.first.equals(name, ignoreCase = true) }.map { it.second }

    val contentType: String? get() = h("Content-Type")
    val connectionClose: Boolean
        get() = (h("Connection") ?: h("Proxy-Connection"))?.contains("close", true) == true

    val chunked: Boolean get() = h("Transfer-Encoding")?.contains("chunked", true) == true

    /** -1 表示未声明 */
    val contentLength: Long
        get() = h("Content-Length")?.trim()?.toLongOrNull() ?: -1L

    val isResponse: Boolean get() = startLine.startsWith("HTTP/", ignoreCase = true)

    val method: String
        get() = if (isResponse) "" else startLine.substringBefore(' ').uppercase()

    val path: String
        get() {
            if (isResponse) return ""
            val t = startLine.split(' ').getOrNull(1) ?: "/"
            // 明文代理的绝对形式：GET http://host/path HTTP/1.1
            val noScheme = t.removePrefix("http://").removePrefix("https://")
            return if (noScheme != t) {
                val i = noScheme.indexOf('/')
                if (i >= 0) noScheme.substring(i) else "/"
            } else t
        }

    val host: String
        get() = h("Host")?.substringBefore(':')?.trim().orEmpty()

    val statusCode: Int
        get() {
            if (!isResponse) return 0
            val p = startLine.split(' ')
            return p.getOrNull(1)?.toIntOrNull() ?: 0
        }

    /** 该报文是否允许携带 body */
    fun expectsBody(methodOfRequest: String): Boolean {
        if (!isResponse) {
            return contentLength > 0 || chunked
        }
        val code = statusCode
        if (code in 100..199 || code == 204 || code == 304) return false
        if (methodOfRequest.equals("HEAD", true)) return false
        return true
    }
}

/** 读完一个 body 的结果 */
enum class BodyEnd { COMPLETE, TRUNCATED }

object HttpCodec {

    private const val MAX_HEAD = 64 * 1024

    /**
     * 读一个报文头（含结尾空行）。读不到任何字节返回 null。
     * 兼容只用 LF 的畸形实现。
     */
    fun readHead(src: ByteSource, sink: ((ByteArray, Int, Int) -> Unit)? = null): HttpHead? {
        val bout = java.io.ByteArrayOutputStream(512)
        var prev3 = 0
        var prev2 = 0
        var prev1 = 0
        val b = ByteArray(1)
        var got = 0
        while (true) {
            val n = src.read(b, 0, 1)
            if (n < 0) return if (got == 0) null else parse(bout, emptyRead = true)
            got++
            val v = b[0].toInt() and 0xFF
            bout.write(v)
            sink?.invoke(b, 0, 1)
            // CRLFCRLF 或 LFLF
            if (v == '\n'.code) {
                if (prev1 == '\n'.code) return parse(bout, emptyRead = false)
                if (prev1 == '\r'.code && prev2 == '\n'.code && prev3 == '\r'.code) {
                    return parse(bout, emptyRead = false)
                }
            }
            prev3 = prev2
            prev2 = prev1
            prev1 = v
            if (got > MAX_HEAD) return null
        }
    }

    private fun parse(bout: java.io.ByteArrayOutputStream, emptyRead: Boolean): HttpHead? {
        val raw = bout.toByteArray()
        val text = String(raw, Charsets.ISO_8859_1)
        val lines = text.split('\n').map { it.trimEnd('\r') }
        val start = lines.firstOrNull()?.trim().orEmpty()
        if (start.isEmpty()) return if (emptyRead) null else HttpHead(raw, "", emptyList())
        val headers = ArrayList<Pair<String, String>>(lines.size)
        for (i in 1 until lines.size) {
            val line = lines[i]
            if (line.isEmpty()) break
            val idx = line.indexOf(':')
            if (idx <= 0) continue
            headers += line.substring(0, idx).trim() to line.substring(idx + 1).trim()
        }
        return HttpHead(raw, start, headers)
    }

    /**
     * 把 body 原样转发给 sink，同时把「去掉分块外壳后」的字节喂给 capture。
     *
     * **关键设计**：转发永远逐字节走原始线路（chunk 头、CRLF、trailer 全部原样），
     * 只在旁路解码一份给抓图用。这样不管服务端用 Content-Length、chunked 还是
     * 「一直发到关闭」，客户端收到的报文都合法，不会因为我们重新组装而错位。
     */
    fun pumpBody(
        src: ByteSource,
        head: HttpHead,
        methodOfRequest: String,
        sink: ((ByteArray, Int, Int) -> Unit)? = null,
        capture: ((ByteArray, Int, Int) -> Unit)? = null
    ): BodyEnd {
        if (!head.expectsBody(methodOfRequest)) return BodyEnd.COMPLETE

        // 1) Content-Length
        val cl = head.contentLength
        if (!head.chunked && cl >= 0) {
            var remain = cl
            val buf = ByteArray(16 * 1024)
            while (remain > 0) {
                val want = minOf(buf.size.toLong(), remain).toInt()
                val n = src.read(buf, 0, want)
                if (n < 0) return BodyEnd.TRUNCATED
                if (n == 0) continue
                sink?.invoke(buf, 0, n)
                capture?.invoke(buf, 0, n)
                remain -= n
            }
            return BodyEnd.COMPLETE
        }

        // 2) chunked
        if (head.chunked) {
            return pumpChunked(src, sink, capture)
        }

        // 3) 读到关闭
        val buf = ByteArray(16 * 1024)
        while (true) {
            val n = src.read(buf, 0, buf.size)
            if (n < 0) return BodyEnd.COMPLETE // 关闭即为结束
            if (n == 0) continue
            sink?.invoke(buf, 0, n)
            capture?.invoke(buf, 0, n)
        }
    }

    private fun pumpChunked(
        src: ByteSource,
        sink: ((ByteArray, Int, Int) -> Unit)?,
        capture: ((ByteArray, Int, Int) -> Unit)?
    ): BodyEnd {
        val buf = ByteArray(16 * 1024)
        while (true) {
            val line = readLine(src, sink, 8 * 1024) ?: return BodyEnd.TRUNCATED
            val size = line.substringBefore(';').trim().toIntOrNull(16)
                ?: return BodyEnd.TRUNCATED
            if (size < 0) return BodyEnd.TRUNCATED
            if (size == 0) {
                // trailer 直到空行；空行已经由 readLine 去掉行尾的 CR
                while (true) {
                    val t = readLine(src, sink, 8 * 1024) ?: return BodyEnd.COMPLETE
                    if (t.isEmpty()) return BodyEnd.COMPLETE
                }
            }
            var remain = size
            while (remain > 0) {
                val n = src.read(buf, 0, minOf(buf.size, remain))
                if (n < 0) return BodyEnd.TRUNCATED
                if (n == 0) continue
                sink?.invoke(buf, 0, n)
                capture?.invoke(buf, 0, n)
                remain -= n
            }
            // 数据块后的 CRLF 必须**读满 2 字节并原样转发**。
            // 之前只 read(buf,0,2) 一次：TLS / TCP 短读只回来 1 个字节时，
            // 转发的 chunked 帧就少了 "\n"，客户端解出的图片是坏的 → 图片不显示；
            // 同时抓图旁路拿到的是完整数据，于是表现为「能抓到、但 App 里图不显示」。
            if (!readExact(src, sink, buf, 2)) return BodyEnd.TRUNCATED
        }
    }

    /** 精确读满 count 个字节，再一次性转发给 sink */
    private fun readExact(
        src: ByteSource,
        sink: ((ByteArray, Int, Int) -> Unit)?,
        buf: ByteArray,
        count: Int
    ): Boolean {
        var got = 0
        while (got < count) {
            val n = src.read(buf, got, count - got)
            if (n < 0) return false
            if (n == 0) continue
            got += n
        }
        sink?.invoke(buf, 0, got)
        return true
    }

    /**
     * 读一行（含行尾），原始字节同样转给 sink。
     * 返回值不含行尾的 CR/LF —— 之前把 "\r" 留在返回值里，导致
     * 「空行」判断永远为假，chunked 结束后的 trailer 会一直读到超时。
     */
    fun readLine(
        src: ByteSource,
        sink: ((ByteArray, Int, Int) -> Unit)?,
        maxLen: Int = 64 * 1024
    ): String? {
        val sb = StringBuilder(64)
        val b = ByteArray(1)
        var first = true
        while (true) {
            val n = src.read(b, 0, 1)
            if (n < 0) return if (first) null else sb.toString().trimEnd('\r')
            first = false
            val v = b[0].toInt() and 0xFF
            sink?.invoke(b, 0, 1)
            if (v == '\n'.code) return sb.toString().trimEnd('\r')
            sb.append(v.toChar())
            if (sb.length > maxLen) return sb.toString()
        }
    }
}

/** gzip/deflate 解压，只在抓图判定时用，不影响转发内容 */
object BodyCodec {

    private const val MAX_OUT = 128 * 1024 * 1024

    fun decode(data: ByteArray, encoding: String?): ByteArray {
        if (data.isEmpty()) return data
        val enc = (encoding ?: "").lowercase()
        return when {
            enc.contains("gzip") -> inflate(data, java.util.zip.GZIPInputStream::class.java)
            enc.contains("deflate") -> inflate(data, java.util.zip.InflaterInputStream::class.java)
            enc.contains("br") || enc.contains("zstd") -> data // 解不了，交给 magic 嗅探
            // 没有声明但有 gzip 魔数（部分服务端会漏写头）
            data.size > 2 && (data[0].toInt() and 0xFF) == 0x1F && (data[1].toInt() and 0xFF) == 0x8B ->
                inflate(data, java.util.zip.GZIPInputStream::class.java)
            else -> data
        }
    }

    private fun inflate(data: ByteArray, cls: Class<*>): ByteArray = runCatching {
        val out = java.io.ByteArrayOutputStream(minOf(data.size * 4, 4 * 1024 * 1024))
        val raw = java.io.ByteArrayInputStream(data)
        val ins = if (cls == java.util.zip.GZIPInputStream::class.java)
            java.util.zip.GZIPInputStream(raw) else java.util.zip.InflaterInputStream(raw)
        ins.use { stream ->
            val buf = ByteArray(16 * 1024)
            while (true) {
                val n = stream.read(buf)
                if (n < 0) break
                out.write(buf, 0, n)
                if (out.size() > MAX_OUT) break
            }
        }
        out.toByteArray()
    }.getOrDefault(data)
}
