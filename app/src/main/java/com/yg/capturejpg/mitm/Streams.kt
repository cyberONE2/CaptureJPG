package com.yg.capturejpg.mitm

import com.yg.capturejpg.vpn.TcpConn
import java.io.InputStream
import java.io.OutputStream
import java.net.Socket
import java.nio.ByteBuffer
import javax.net.ssl.SSLEngine
import javax.net.ssl.SSLEngineResult
import javax.net.ssl.SSLException

/** 字节出口：Socket、TLS 引擎、虚拟连接都实现它 */
interface ByteSink {
    fun write(buf: ByteArray, off: Int, len: Int)
    fun flush() {}
}

// ---------------- Socket ----------------

class SocketSource(private val sock: Socket) : ByteSource {
    private val ins: InputStream = sock.getInputStream()
    override fun read(buf: ByteArray, off: Int, len: Int): Int = ins.read(buf, off, len)
}

class SocketSink(private val sock: Socket) : ByteSink {
    private val out: OutputStream = sock.getOutputStream()
    override fun write(buf: ByteArray, off: Int, len: Int) = out.write(buf, off, len)
    override fun flush() = out.flush()
}

// ---------------- 虚拟连接（VPN 模式） ----------------

class ConnSource(private val conn: TcpConn) : ByteSource {
    override fun read(buf: ByteArray, off: Int, len: Int): Int = conn.read(buf, off, len)
}

class ConnSink(private val conn: TcpConn) : ByteSink {
    override fun write(buf: ByteArray, off: Int, len: Int) = conn.write(buf, off, len)
}

/**
 * 用 SSLEngine 把「自定义字节流」包成 TLS **服务端**（VPN 模式下 App 是客户端，
 * 我们冒充服务器）。VPN 里拿到的是虚拟 TCP 连接，不是 Socket，没法直接 createSocket，
 * 所以手动做握手与加解密：
 *
 *   App --(TLS 密文)--> TcpConn --unwrap--> 明文 HTTP
 *   明文 HTTP --wrap--> TcpConn（写回 App）
 */
class TlsEngineStream(
    private val src: ByteSource,
    private val sink: ByteSink,
    private val engine: SSLEngine,
    /** 握手前预先读到的字节（含 ClientHello），要先喂给引擎 */
    handshakeSeed: ByteArray? = null
) : ByteSource, ByteSink {

    private val session = engine.session
    private val packetSize = session.packetBufferSize + 2048
    private var netBuf: ByteBuffer = ByteBuffer.allocate(packetSize)
    private val appBuf: ByteBuffer = ByteBuffer.allocate(session.applicationBufferSize + 2048)
    private var pending: ByteBuffer? = null
    private var closed = false

    init {
        if (handshakeSeed != null && handshakeSeed.isNotEmpty()) {
            if (handshakeSeed.size > netBuf.capacity()) netBuf = ByteBuffer.allocate(handshakeSeed.size + 1024)
            netBuf.put(handshakeSeed)
        }
    }

    private fun grow(need: Int) {
        netBuf.flip()
        val cur = ByteArray(netBuf.remaining())
        netBuf.get(cur)
        netBuf = ByteBuffer.allocate(cur.size + need + 4096).also { it.put(cur) }
    }

    /** 从底层拉一批密文；false = 对端关闭 */
    private fun fill(): Boolean {
        if (!netBuf.hasRemaining()) grow(packetSize)
        val tmp = ByteArray(16 * 1024)
        val n = src.read(tmp, 0, tmp.size)
        if (n < 0) return false
        if (n == 0) return true
        if (n > netBuf.remaining()) grow(n)
        netBuf.put(tmp, 0, n)
        return true
    }

    /** 把引擎里「待发出的握手/告警数据」全部吐给对端 */
    private fun flushOut() {
        var guard = 0
        while (guard++ < 16) {
            val dst = ByteBuffer.allocate(packetSize)
            val r = engine.wrap(EMPTY, dst)
            dst.flip()
            if (dst.hasRemaining()) {
                val out = ByteArray(dst.remaining())
                dst.get(out)
                sink.write(out, 0, out.size)
            }
            if (r.bytesProduced() == 0) break
        }
        sink.flush()
    }

    private fun runTasks() {
        var t = engine.getDelegatedTask()
        while (t != null) {
            t.run()
            t = engine.getDelegatedTask()
        }
    }

    /** 服务端 TLS 握手 */
    fun handshake() {
        engine.beginHandshake()
        var guard = 0
        while (true) {
            if (guard++ > 400) throw SSLException("TLS 握手步骤过多")
            when (engine.handshakeStatus) {
                SSLEngineResult.HandshakeStatus.FINISHED,
                SSLEngineResult.HandshakeStatus.NOT_HANDSHAKING -> return
                SSLEngineResult.HandshakeStatus.NEED_TASK -> runTasks()
                SSLEngineResult.HandshakeStatus.NEED_WRAP -> flushOut()
                else -> {
                    netBuf.flip()
                    val has = netBuf.hasRemaining()
                    if (!has) {
                        netBuf.compact()
                        if (!fill()) throw SSLException("握手期间对端断开")
                        continue
                    }
                    appBuf.clear()
                    val r = engine.unwrap(netBuf, appBuf)
                    netBuf.compact()
                    when (r.status) {
                        SSLEngineResult.Status.BUFFER_UNDERFLOW -> {
                            if (!fill()) throw SSLException("握手期间对端断开")
                        }
                        SSLEngineResult.Status.CLOSED -> throw SSLException("握手被对方终止")
                        else -> {}
                    }
                    // 握手阶段解出的应用数据（极少见）留着
                    appBuf.flip()
                    if (appBuf.hasRemaining()) pending = copyOf(appBuf)
                }
            }
        }
    }

    override fun read(buf: ByteArray, off: Int, len: Int): Int {
        pending?.let { p ->
            if (p.hasRemaining()) {
                val n = minOf(len, p.remaining())
                p.get(buf, off, n)
                return n
            }
            pending = null
        }
        if (closed) return -1
        while (true) {
            var needFill = false
            netBuf.flip()
            if (!netBuf.hasRemaining()) {
                needFill = true
            } else {
                appBuf.clear()
                val r = try {
                    engine.unwrap(netBuf, appBuf)
                } catch (e: SSLException) {
                    closed = true
                    netBuf.compact()
                    return -1
                }
                netBuf.compact()
                if (engine.handshakeStatus == SSLEngineResult.HandshakeStatus.NEED_TASK) runTasks()
                if (engine.handshakeStatus == SSLEngineResult.HandshakeStatus.NEED_WRAP) flushOut()

                appBuf.flip()
                if (appBuf.hasRemaining()) {
                    val n = minOf(len, appBuf.remaining())
                    appBuf.get(buf, off, n)
                    if (appBuf.hasRemaining()) pending = copyOf(appBuf)
                    return n
                }
                when (r.status) {
                    SSLEngineResult.Status.CLOSED -> {
                        closed = true
                        return -1
                    }
                    SSLEngineResult.Status.BUFFER_UNDERFLOW -> needFill = true
                    else -> if (!netBuf.hasRemaining()) needFill = true
                }
            }
            if (needFill && !fill()) {
                // 对端正常关闭：发 close_notify 的回应
                runCatching { engine.closeInbound() }
                closed = true
                return -1
            }
        }
    }

    override fun write(buf: ByteArray, off: Int, len: Int) {
        if (closed || len <= 0) return
        var pos = off
        var remain = len
        var guard = 0
        while (remain > 0) {
            if (guard++ > 200) throw SSLException("wrap 步骤过多")
            if (engine.handshakeStatus == SSLEngineResult.HandshakeStatus.NEED_TASK) runTasks()
            val maxChunk = minOf(remain, 16 * 1024)
            val srcBuf = ByteBuffer.wrap(buf, pos, maxChunk)
            val dst = ByteBuffer.allocate(packetSize)
            val r = engine.wrap(srcBuf, dst)
            dst.flip()
            if (dst.hasRemaining()) {
                val out = ByteArray(dst.remaining())
                dst.get(out)
                sink.write(out, 0, out.size)
                sink.flush()
            }
            pos += r.bytesConsumed()
            remain -= r.bytesConsumed()
            when (r.status) {
                SSLEngineResult.Status.CLOSED -> {
                    closed = true
                    return
                }
                SSLEngineResult.Status.BUFFER_OVERFLOW -> continue
                else -> if (r.bytesConsumed() == 0) {
                    if (engine.handshakeStatus == SSLEngineResult.HandshakeStatus.NEED_WRAP) flushOut()
                    else throw SSLException("wrap 未前进")
                }
            }
        }
    }

    private fun copyOf(b: ByteBuffer): ByteBuffer {
        val c = ByteBuffer.allocate(b.remaining())
        c.put(b.duplicate())
        c.flip()
        return c
    }

    fun close() {
        if (closed) return
        closed = true
        runCatching {
            engine.closeOutbound()
            val dst = ByteBuffer.allocate(packetSize)
            engine.wrap(ByteBuffer.allocate(0), dst)
            dst.flip()
            if (dst.hasRemaining()) {
                val out = ByteArray(dst.remaining())
                dst.get(out)
                sink.write(out, 0, out.size)
                sink.flush()
            }
        }
    }

    companion object {
        private val EMPTY: ByteBuffer = ByteBuffer.allocate(0)
    }
}

/**
 * 从 TLS ClientHello 里取 SNI。
 *
 * 必须在解密前就知道目标域名，否则签不出对得上域名的证书。
 */
object ClientHello {

    fun sni(data: ByteArray, len: Int): String? {
        var p = 0
        while (p + 5 <= len) {
            val type = data[p].toInt() and 0xFF
            if (type != 0x16) return null
            val recLen = ((data[p + 3].toInt() and 0xFF) shl 8) or (data[p + 4].toInt() and 0xFF)
            val recStart = p + 5
            if (recStart + recLen > len) return null
            val end = recStart + recLen
            var q = recStart
            while (q + 4 <= end) {
                val hsType = data[q].toInt() and 0xFF
                val hsLen = ((data[q + 1].toInt() and 0xFF) shl 16) or
                    ((data[q + 2].toInt() and 0xFF) shl 8) or (data[q + 3].toInt() and 0xFF)
                if (hsType == 0x01) {
                    val body = q + 4
                    return parseClientHello(data, body, minOf(hsLen, end - body))
                }
                q += 4 + hsLen
            }
            p = end
        }
        return null
    }

    private fun parseClientHello(b: ByteArray, start: Int, len: Int): String? {
        var p = start
        val end = start + len
        if (p + 34 > end) return null
        p += 34
        if (p >= end) return null
        val sessionLen = b[p].toInt() and 0xFF
        p += 1 + sessionLen
        if (p + 2 > end) return null
        val csLen = ((b[p].toInt() and 0xFF) shl 8) or (b[p + 1].toInt() and 0xFF)
        p += 2 + csLen
        if (p + 1 > end) return null
        val cmLen = b[p].toInt() and 0xFF
        p += 1 + cmLen
        if (p + 2 > end) return null
        val extLen = ((b[p].toInt() and 0xFF) shl 8) or (b[p + 1].toInt() and 0xFF)
        p += 2
        val extEnd = minOf(end, p + extLen)
        while (p + 4 <= extEnd) {
            val et = ((b[p].toInt() and 0xFF) shl 8) or (b[p + 1].toInt() and 0xFF)
            val el = ((b[p + 2].toInt() and 0xFF) shl 8) or (b[p + 3].toInt() and 0xFF)
            val body = p + 4
            if (body + el > extEnd) return null
            if (et == 0x0000) {
                if (body + 2 > extEnd) return null
                val listLen = ((b[body].toInt() and 0xFF) shl 8) or (b[body + 1].toInt() and 0xFF)
                var q = body + 2
                val qEnd = minOf(extEnd, q + listLen)
                while (q + 3 <= qEnd) {
                    val nameType = b[q].toInt() and 0xFF
                    val nl = ((b[q + 1].toInt() and 0xFF) shl 8) or (b[q + 2].toInt() and 0xFF)
                    q += 3
                    if (q + nl > qEnd) break
                    if (nameType == 0) return String(b, q, nl, Charsets.US_ASCII)
                    q += nl
                }
            }
            p = body + el
        }
        return null
    }
}
