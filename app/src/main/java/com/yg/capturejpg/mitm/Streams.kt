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
    private val ins: InputStream = sock.getInputStream()
    override fun read(buf: ByteArray, off: Int, len: Int): Int = ins.read(buf, off, len)
}

class SocketSink(private val sock: Socket) : ByteSink {
    private val out: OutputStream = sock.getOutputStream()
    override fun write(buf: ByteArray, off: Int, len: Int) = out.write(buf, off, len)
    override fun flush() = out.flush()
}
