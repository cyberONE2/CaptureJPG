package com.yg.capturejpg.vpn

/**
 * IPv4 / TCP / UDP / ICMP 报文构造与解析。
 *
 * 只做 VPN 抓包需要的最小集合：IPv4 无选项、TCP 固定 20 或 24 字节头（带 MSS 选项）、
 * UDP 固定 8 字节头、ICMP 只发「端口不可达」。
 *
 * 为什么 TUN 里必须自己拼包：
 * Android 的 TUN 设备拿到的是裸 IP 报文（无 pseudo-header），
 * 写回去的报文会被当成「从网线上收到」，**校验和错了内核会直接丢掉**，
 * 所以 IP 头和 TCP/UDP 头的校验和都必须自己算对。
 */
object Ip {

    const val PROTO_ICMP = 1
    const val PROTO_TCP = 6
    const val PROTO_UDP = 17

    // TCP 标志位
    const val FIN = 0x01
    const val SYN = 0x02
    const val RST = 0x04
    const val PSH = 0x08
    const val ACK = 0x10

    const val TCP_HDR = 20
    const val UDP_HDR = 8

    /** 我们把 MTU 设成 1500，MSS 留足余量（TLS 记录 + TCP 选项） */
    const val MSS = 1380

    /** 广告给对端的接收窗口 */
    const val RCV_WINDOW = 65535

    // ---------------- 校验和 ----------------

    private fun sum16(buf: ByteArray, off: Int, len: Int, initial: Int): Int {
        var s = initial
        var i = off
        val end = off + len
        while (i + 1 < end) {
            s += ((buf[i].toInt() and 0xFF) shl 8) or (buf[i + 1].toInt() and 0xFF)
            i += 2
        }
        if (i < end) s += (buf[i].toInt() and 0xFF) shl 8
        // 折叠进位
        while ((s ushr 16) != 0) s = (s and 0xFFFF) + (s ushr 16)
        return s
    }

    private fun fold(s: Int): Int {
        var v = s
        while ((v ushr 16) != 0) v = (v and 0xFFFF) + (v ushr 16)
        return v.inv() and 0xFFFF
    }

    private fun pseudoSum(srcIp: Int, dstIp: Int, proto: Int, len: Int): Int =
        ((srcIp ushr 16) and 0xFFFF) + (srcIp and 0xFFFF) +
            ((dstIp ushr 16) and 0xFFFF) + (dstIp and 0xFFFF) +
            proto + len

    // ---------------- IPv4 头 ----------------

    private fun writeIp(buf: ByteArray, totalLen: Int, proto: Int, srcIp: Int, dstIp: Int) {
        buf[0] = 0x45                         // version 4, IHL 5
        buf[1] = 0                            // TOS
        buf[2] = ((totalLen ushr 8) and 0xFF).toByte()
        buf[3] = (totalLen and 0xFF).toByte()
        buf[4] = 0                            // id 高
        buf[5] = 0                            // id 低（TUN 内部，0 即可）
        buf[6] = 0x40                         // flags: DF
        buf[7] = 0
        buf[8] = 64                           // TTL
        buf[9] = proto.toByte()
        buf[10] = 0                           // 校验和占位
        buf[11] = 0
        putInt(buf, 12, srcIp)
        putInt(buf, 16, dstIp)
        val chk = fold(sum16(buf, 0, 20, 0))
        buf[10] = ((chk ushr 8) and 0xFF).toByte()
        buf[11] = (chk and 0xFF).toByte()
    }

    private fun putInt(b: ByteArray, off: Int, v: Int) {
        b[off] = ((v ushr 24) and 0xFF).toByte()
        b[off + 1] = ((v ushr 16) and 0xFF).toByte()
        b[off + 2] = ((v ushr 8) and 0xFF).toByte()
        b[off + 3] = (v and 0xFF).toByte()
    }

    fun readInt(b: ByteArray, off: Int): Int =
        ((b[off].toInt() and 0xFF) shl 24) or
            ((b[off + 1].toInt() and 0xFF) shl 16) or
            ((b[off + 2].toInt() and 0xFF) shl 8) or
            (b[off + 3].toInt() and 0xFF)

    fun ipToString(ip: Int): String =
        "${(ip ushr 24) and 0xFF}.${(ip ushr 16) and 0xFF}.${(ip ushr 8) and 0xFF}.${ip and 0xFF}"

    // ---------------- TCP ----------------

    /**
     * @param seq 线上序列号（已取模到 32 位）
     * @param ack 线上确认号
     * @param mss 大于 0 时在头部带上 MSS 选项（仅 SYN / SYN-ACK 需要）
     */
    fun buildTcp(
        srcIp: Int,
        dstIp: Int,
        srcPort: Int,
        dstPort: Int,
        seq: Long,
        ack: Long,
        flags: Int,
        window: Int,
        payload: ByteArray?,
        payloadOff: Int = 0,
        payloadLen: Int = -1,
        mss: Int = 0
    ): ByteArray {
        val dataLen = when {
            payload == null -> 0
            payloadLen >= 0 -> payloadLen
            else -> payload.size - payloadOff
        }
        val optLen = if (mss > 0) 4 else 0
        val tcpHdr = TCP_HDR + optLen
        val total = 20 + tcpHdr + dataLen
        val out = ByteArray(total)

        writeIp(out, total, PROTO_TCP, srcIp, dstIp)

        var p = 20
        out[p++] = ((srcPort ushr 8) and 0xFF).toByte()
        out[p++] = (srcPort and 0xFF).toByte()
        out[p++] = ((dstPort ushr 8) and 0xFF).toByte()
        out[p++] = (dstPort and 0xFF).toByte()
        putInt(out, p, (seq and 0xFFFFFFFFL).toInt()); p += 4
        putInt(out, p, (ack and 0xFFFFFFFFL).toInt()); p += 4
        out[p++] = (((tcpHdr / 4) shl 4)).toByte()   // 数据偏移（4 字节为单位）
        out[p++] = (flags and 0xFF).toByte()
        out[p++] = ((window ushr 8) and 0xFF).toByte()
        out[p++] = (window and 0xFF).toByte()
        out[p++] = 0                                  // 校验和占位
        out[p++] = 0
        out[p++] = 0                                  // 紧急指针
        out[p] = 0
        p++                                       // 校验和占位由下面回填
        if (mss > 0) {
            out[p++] = 2                          // kind = MSS
            out[p++] = 4                          // len
            out[p++] = ((mss ushr 8) and 0xFF).toByte()
            out[p++] = (mss and 0xFF).toByte()
        }
        if (dataLen > 0 && payload != null) {
            System.arraycopy(payload, payloadOff, out, 20 + tcpHdr, dataLen)
        }

        val chk = fold(sum16(out, 20, tcpHdr + dataLen, pseudoSum(srcIp, dstIp, PROTO_TCP, tcpHdr + dataLen)))
        out[20 + 16] = ((chk ushr 8) and 0xFF).toByte()
        out[20 + 17] = (chk and 0xFF).toByte()
        return out
    }

    // ---------------- UDP ----------------

    fun buildUdp(
        srcIp: Int,
        dstIp: Int,
        srcPort: Int,
        dstPort: Int,
        payload: ByteArray,
        payloadOff: Int = 0,
        payloadLen: Int = -1
    ): ByteArray {
        val dataLen = if (payloadLen >= 0) payloadLen else payload.size - payloadOff
        val udpLen = UDP_HDR + dataLen
        val total = 20 + udpLen
        val out = ByteArray(total)
        writeIp(out, total, PROTO_UDP, srcIp, dstIp)

        var p = 20
        out[p++] = ((srcPort ushr 8) and 0xFF).toByte()
        out[p++] = (srcPort and 0xFF).toByte()
        out[p++] = ((dstPort ushr 8) and 0xFF).toByte()
        out[p++] = (dstPort and 0xFF).toByte()
        out[p++] = ((udpLen ushr 8) and 0xFF).toByte()
        out[p++] = (udpLen and 0xFF).toByte()
        out[p] = 0
        p++
        out[p] = 0
        p++ // 校验和占位
        if (dataLen > 0) System.arraycopy(payload, payloadOff, out, 20 + UDP_HDR, dataLen)

        val chk = fold(sum16(out, 20, udpLen, pseudoSum(srcIp, dstIp, PROTO_UDP, udpLen)))
        // UDP 校验和为 0 表示「不校验」，合法；这里 0 结果就写成 0xFFFF
        val real = if (chk == 0) 0xFFFF else chk
        out[20 + 6] = ((real ushr 8) and 0xFF).toByte()
        out[20 + 7] = (real and 0xFF).toByte()
        return out
    }

    // ---------------- ICMP 端口不可达 ----------------

    /**
     * 对「被丢弃的 UDP 包」（例如 QUIC 443/udp）回一个 ICMP 端口不可达，
     * 应用会立刻放弃 QUIC 走 TCP，而不是干等超时。
     */
    fun buildIcmpPortUnreachable(srcIp: Int, dstIp: Int, origPacket: ByteArray, origLen: Int): ByteArray {
        // ICMP 头 8 字节 + 原始 IP 头 20 + 原始传输层前 8 字节
        val bodyLen = 20 + minOf(8, maxOf(0, origLen - 20))
        val icmpLen = 8 + bodyLen
        val total = 20 + icmpLen
        val out = ByteArray(total)
        writeIp(out, total, PROTO_ICMP, srcIp, dstIp)
        var p = 20
        out[p++] = 3      // type: destination unreachable
        out[p++] = 3      // code: port unreachable
        out[p++] = 0
        out[p++] = 0
        out[p++] = 0
        out[p++] = 0
        out[p++] = 0
        out[p++] = 0
        // ICMP 校验和覆盖整个 ICMP 报文（无伪头部）
        out[p] = 0
        val cpy = minOf(origPacket.size, bodyLen)
        System.arraycopy(origPacket, 0, out, p, cpy)
        val sum = sum16(out, 20, icmpLen, 0)
        val chk = fold(sum)
        out[20 + 2] = ((chk ushr 8) and 0xFF).toByte()
        out[20 + 3] = (chk and 0xFF).toByte()
        return out
    }

    // ---------------- 解析 ----------------

    data class IpView(
        val version: Int,
        val headerLen: Int,
        val proto: Int,
        val srcIp: Int,
        val dstIp: Int,
        val totalLen: Int
    )

    fun parseIp(buf: ByteArray, len: Int): IpView? {
        if (len < 20) return null
        val version = (buf[0].toInt() and 0xFF) ushr 4
        val ihl = (buf[0].toInt() and 0x0F) * 4
        if (ihl < 20 || len < ihl) return null
        val total = ((buf[2].toInt() and 0xFF) shl 8) or (buf[3].toInt() and 0xFF)
        return IpView(
            version = version,
            headerLen = ihl,
            proto = buf[9].toInt() and 0xFF,
            srcIp = readInt(buf, 12),
            dstIp = readInt(buf, 16),
            totalLen = if (total in 20..len) total else len
        )
    }

    class TcpView(
        val srcPort: Int,
        val dstPort: Int,
        val seq: Long,
        val ack: Long,
        val flags: Int,
        val window: Int,
        val payloadOff: Int,
        val payloadLen: Int,
        /** 对端 SYN 里声明的 MSS；0 表示没带 */
        val mss: Int
    )

    fun parseTcp(buf: ByteArray, ip: IpView): TcpView? {
        val p = ip.headerLen
        val end = ip.totalLen
        if (end - p < 20) return null
        val srcPort = ((buf[p].toInt() and 0xFF) shl 8) or (buf[p + 1].toInt() and 0xFF)
        val dstPort = ((buf[p + 2].toInt() and 0xFF) shl 8) or (buf[p + 3].toInt() and 0xFF)
        val seq = readInt(buf, p + 4).toLong() and 0xFFFFFFFFL
        val ack = readInt(buf, p + 8).toLong() and 0xFFFFFFFFL
        val dataOff = ((buf[p + 12].toInt() and 0xF0) ushr 4) * 4
        if (dataOff < 20) return null
        val flags = buf[p + 13].toInt() and 0xFF
        val window = ((buf[p + 14].toInt() and 0xFF) shl 8) or (buf[p + 15].toInt() and 0xFF)
        val off = p + dataOff
        val dataLen = (end - off).coerceAtLeast(0)
        // 解析 MSS 选项（kind=2,len=4）
        var mss = 0
        var q = p + 20
        val optEnd = p + dataOff
        while (q + 1 < optEnd) {
            val kind = buf[q].toInt() and 0xFF
            if (kind == 0) break
            if (kind == 1) { q++; continue }
            if (q + 2 > optEnd) break
            val olen = buf[q + 1].toInt() and 0xFF
            if (olen < 2 || q + olen > optEnd) break
            if (kind == 2 && olen == 4) {
                mss = ((buf[q + 2].toInt() and 0xFF) shl 8) or (buf[q + 3].toInt() and 0xFF)
            }
            q += olen
        }
        return TcpView(srcPort, dstPort, seq, ack, flags, window, off, dataLen, mss)
    }

    class UdpView(
        val srcPort: Int,
        val dstPort: Int,
        val payloadOff: Int,
        val payloadLen: Int
    )

    fun parseUdp(buf: ByteArray, ip: IpView): UdpView? {
        val p = ip.headerLen
        if (ip.totalLen - p < 8) return null
        val srcPort = ((buf[p].toInt() and 0xFF) shl 8) or (buf[p + 1].toInt() and 0xFF)
        val dstPort = ((buf[p + 2].toInt() and 0xFF) shl 8) or (buf[p + 3].toInt() and 0xFF)
        val udpLen = ((buf[p + 4].toInt() and 0xFF) shl 8) or (buf[p + 5].toInt() and 0xFF)
        val dataLen = (udpLen - 8).coerceAtLeast(0)
        val off = p + 8
        val real = minOf(dataLen, ip.totalLen - off).coerceAtLeast(0)
        return UdpView(srcPort, dstPort, off, real)
    }

    /** 序列号「相对差」：a - b，结果落在 (-2G, 2G) */
    fun seqDelta(a: Long, b: Long): Long {
        val d = (a - b) and 0xFFFFFFFFL
        return if (d >= 0x80000000L) d - 0x100000000L else d
    }

    fun seqAt(base: Long, rel: Long): Long = (base + rel) and 0xFFFFFFFFL
}
