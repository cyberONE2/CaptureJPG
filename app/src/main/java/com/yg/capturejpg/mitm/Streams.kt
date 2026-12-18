package com.yg.capturejpg.mitm

import java.io.InputStream
import java.io.OutputStream
import java.net.Socket

/** 字节出口：Socket、抓包引擎都实现它 */
interface ByteSink {
    fun write(buf: ByteArray, off: Int, len: Int)
    fun flush() {}
}

// ---------------- Socket ----------------

class SocketSource(private val sock: Socket) : ByteSource {
    // 加一层缓冲：HTTP 头 / chunk size 行是逐字节读的，
    // 直接走 SSLSocket 的话每个字节一次 native 调用，图片多时明显拖慢。
    private val ins: InputStream = sock.getInputStream().buffered(16 * 1024)
    override fun read(buf: ByteArray, off: Int, len: Int): Int = ins.read(buf, off, len)
}

class SocketSink(private val sock: Socket) : ByteSink {
    private val out: OutputStream = sock.getOutputStream()
    override fun write(buf: ByteArray, off: Int, len: Int) = out.write(buf, off, len)
    override fun flush() = out.flush()
}
