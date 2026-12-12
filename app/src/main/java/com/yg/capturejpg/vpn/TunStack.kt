package com.yg.capturejpg.vpn

import java.util.ArrayDeque

/** TCP 四元组。方向固定为「App -> 远端」，回包时反过来用。 */
class ConnKey(
    val srcIp: Int,
    val srcPort: Int,
    val dstIp: Int,
    val dstPort: Int
) {
    override fun hashCode(): Int =
        ((srcIp * 31 + srcPort) * 31 + dstIp) * 31 + dstPort

    override fun equals(other: Any?): Boolean {
        if (other !is ConnKey) return false
        return srcIp == other.srcIp && srcPort == other.srcPort &&
            dstIp == other.dstIp && dstPort == other.dstPort
    }

    override fun toString(): String =
        "${Ip.ipToString(srcIp)}:$srcPort -> ${Ip.ipToString(dstIp)}:$dstPort"
}

/**
 * 一条「虚拟 TCP 连接」。
 *
 * 上层（TLS/HTTP 中继线程）看到的是阻塞的 read / write，和普通 Socket 一样用；
 * 底层由 TunStack 的收包线程喂数据、发包线程取数据。
 *
 * 序列号处理：
 * - 对端序号统一换算成相对偏移 `seq - (peerIsn + 1)`，
 *   32 位回绕、重传、乱序都在一个小整数区间里算，不会溢出
 * - 我方待发数据同样按相对偏移排队（unacked 的 key 就是相对偏移）
 */
class TcpConn(
    val key: ConnKey,
    /** 我方 ISN */
    val isn: Long,
    /** 对端 ISN */
    val peerIsn: Long,
    private val rcvWindow: Int,
    /** 对端声明的 MSS（我们单段最大长度）；0 = 用默认值 */
    val peerMss: Int = 0
) {
    /** 本连接实际使用的单段长度上限 */
    val segSize: Int = if (peerMss in 200..Ip.MSS) peerMss else Ip.MSS


    enum class State { SYN_RCVD, ESTABLISHED, CLOSED }

    val lock = Object()

    /** 我方序号基准：ISN 后的第一个字节 */
    val myBase: Long = (isn + 1) and 0xFFFFFFFFL
    val peerBase: Long = (peerIsn + 1) and 0xFFFFFFFFL

    @Volatile var state = State.SYN_RCVD

    /** 我方下一个要发的相对偏移（0 = 基准） */
    var myRel = 0L

    /** 对端已 ACK 到的相对偏移 */
    var ackedRel = 0L

    /** 对端已发来的相对偏移 */
    var peerRel = 0L

    @Volatile var finFromPeer = false
    @Volatile var finSent = false
    @Volatile var finQueued = false
    @Volatile var reset = false
    @Volatile var closedAt = 0L

    val ooo = java.util.TreeMap<Long, ByteArray>()
    private val recvQ = ArrayDeque<ByteArray>()
    private var recvBytes = 0

    private val sendQ = ArrayDeque<ByteArray>()
    var sendBytes = 0
        private set

    /** 相对偏移 -> 该段数据（重传用） */
    val unacked = LinkedHashMap<Long, ByteArray>()

    var lastSendAt = 0L
    var retries = 0

    val createdAt = System.currentTimeMillis()
    var lastActiveAt = createdAt

    // ---------------- 应用层接口 ----------------

    /** 阻塞读。返回 -1 表示对端关闭或连接被复位。 */
    fun read(buf: ByteArray, off: Int, len: Int): Int {
        synchronized(lock) {
            while (recvBytes == 0) {
                if (reset) return -1
                if (finFromPeer) return -1
                if (state == State.CLOSED) return -1
                lock.wait(120)
            }
            val head = recvQ.peekFirst() ?: return -1
            val n = minOf(len, head.size)
            System.arraycopy(head, 0, buf, off, n)
            if (n == head.size) recvQ.pollFirst()
            else recvQ.addFirst(head.copyOfRange(n, head.size))
            recvBytes -= n
            lastActiveAt = System.currentTimeMillis()
            return n
        }
    }

    /** 写入待发队列；切片与发送交给发包线程 */
    fun write(data: ByteArray, off: Int, len: Int) {
        if (len <= 0) return
        synchronized(lock) {
            if (state == State.CLOSED || reset) return
            sendQ.addLast(if (off == 0 && len == data.size) data else data.copyOfRange(off, off + len))
            sendBytes += len
            lock.notifyAll()
        }
    }

    fun write(data: ByteArray) = write(data, 0, data.size)

    /** 上层数据发完后调用：排队一个 FIN */
    fun closeGracefully() {
        synchronized(lock) { finSent = true }
    }

    fun abort() {
        synchronized(lock) {
            reset = true
            state = State.CLOSED
            closedAt = System.currentTimeMillis()
            lock.notifyAll()
        }
    }

    // ---------------- 供 TunStack 使用 ----------------

    fun deliver(rel: Long, data: ByteArray) {
        if (data.isEmpty()) return
        synchronized(lock) {
            lastActiveAt = System.currentTimeMillis()
            if (rel < peerRel) {
                // 部分重叠：裁掉已交付部分
                val skip = (peerRel - rel).toInt()
                if (skip >= data.size) return
                val rest = data.copyOfRange(skip, data.size)
                ooo[peerRel] = rest
                drainOoo()
            } else if (rel > peerRel) {
                ooo[rel] = data
                drainOoo()
            } else {
                push(data)
                peerRel += data.size
                drainOoo()
            }
            lock.notifyAll()
        }
    }

    private fun drainOoo() {
        while (true) {
            val e = ooo.firstEntry() ?: return
            if (e.key < peerRel) {
                ooo.remove(e.key)
                continue
            }
            if (e.key > peerRel) return
            ooo.remove(e.key)
            push(e.value)
            peerRel += e.value.size
        }
    }

    private fun push(d: ByteArray) {
        if (d.isEmpty()) return
        recvQ.addLast(d)
        recvBytes += d.size
    }

    fun notePeerFin(rel: Long) {
        synchronized(lock) {
            if (rel >= peerRel) {
                finFromPeer = true
                lock.notifyAll()
            }
        }
    }

    fun canRead(): Boolean = synchronized(lock) { recvBytes > 0 || finFromPeer || reset }

    fun takeSend(maxLen: Int): ByteArray? {
        synchronized(lock) {
            if (sendQ.isEmpty()) return null
            val head = sendQ.peekFirst() ?: return null
            if (head.size <= maxLen) {
                sendQ.pollFirst()
                sendBytes -= head.size
                return head
            }
            val part = head.copyOfRange(0, maxLen)
            sendQ.addFirst(head.copyOfRange(maxLen, head.size))
            sendBytes -= maxLen
            return part
        }
    }

    fun ackTo(rel: Long) {
        synchronized(lock) {
            if (rel <= ackedRel) return
            ackedRel = rel
            val it = unacked.entries.iterator()
            while (it.hasNext()) {
                val e = it.next()
                if (e.key + e.value.size <= ackedRel) it.remove()
            }
            retries = 0
        }
    }

    fun inFlight(): Long = synchronized(lock) { unacked.values.sumOf { it.size.toLong() } }

    fun rcvWindowValue(): Int = synchronized(lock) {
        (rcvWindow - recvBytes).coerceIn(0, rcvWindow)
    }

    fun isClosed(): Boolean = state == State.CLOSED
}

/**
 * 极简 TCP/IP 协议栈：只服务「隧道内单向代理」这个场景。
 *
 * 不做的部分（此处用不到）：
 * - IPv6（VPN 只下发 IPv4 地址与路由）
 * - 拥塞控制（TUN 回环链路不丢包，固定窗口 + 定时重传足够）
 * - 时间戳 / SACK（对端会用，但我们只按累计 ACK 确认，语义仍然正确）
 */
class TunStack(
    private val localIp: Int,
    /** 把 IP 报文写回 TUN */
    private val emit: (ByteArray, Int) -> Unit,
    /** 新连接建立时回调（上层负责起中继线程） */
    private val onAccepted: (TcpConn) -> Unit,
    private val log: (String) -> Unit,
    /** UDP 转发回调；null 时一律回 ICMP 端口不可达 */
    private val onUdp: ((srcIp: Int, srcPort: Int, dstIp: Int, dstPort: Int, payload: ByteArray) -> Unit)? = null
) {

    private val conns = java.util.concurrent.ConcurrentHashMap<ConnKey, TcpConn>()

    /**
     * 并发连接上限。
     *
     * 旧值 200 太小：现代 App 首屏动辄几十个连接，加上 keep-alive 复用，
     * 很容易顶满；顶满后所有新 SYN 都被 RST —— 表现为**整机断网**。
     * 这里放宽到 800，并配合「先回收空闲连接再拒绝」策略。
     */
    private val maxConn = 800

    private val rnd = java.util.Random()

    fun activeCount(): Int = conns.size

    /** 回收空闲连接：按最后活跃时间排序，释放最老的 1/4 */
    private fun reclaimIdleConnections() {
        val now = System.currentTimeMillis()
        val victims = conns.values
            .filter { now - it.lastActiveAt > 30_000 }
            .sortedBy { it.lastActiveAt }
            .take(maxOf(1, conns.size / 4))
        for (c in victims) {
            c.abort()
            conns.remove(c.key)
        }
        if (victims.isNotEmpty()) log("回收 ${victims.size} 条空闲连接")
    }

    fun shutdown() {
        conns.values.forEach { it.abort() }
        conns.clear()
    }

    // ---------------- 收包 ----------------

    fun handlePacket(buf: ByteArray, len: Int) {
        val ip = Ip.parseIp(buf, len) ?: return
        if (ip.version != 4) return

        // TUN 里收到的是「App 发出的包」：源地址是自己下发的地址，目的地址是真实服务器。
        // 这里必须按**源**地址过滤 —— 按目的地址过滤会让所有包都被丢掉（曾经写错过）。
        if (ip.srcIp != localIp) return

        when (ip.proto) {
            Ip.PROTO_TCP -> handleTcp(buf, ip)
            Ip.PROTO_UDP -> handleUdp(buf, ip)
            else -> {}
        }
    }

    private fun handleTcp(buf: ByteArray, ip: Ip.IpView) {
        val tcp = Ip.parseTcp(buf, ip) ?: return

        val key = ConnKey(ip.srcIp, tcp.srcPort, ip.dstIp, tcp.dstPort)

        // 握手：只处理 SYN（不带 ACK）
        if (tcp.flags and Ip.SYN != 0 && tcp.flags and Ip.ACK == 0) {
            if (conns.containsKey(key)) return
            if (conns.size >= maxConn) {
                // 先尝试回收空闲连接；回收不到才拒绝
                reclaimIdleConnections()
                if (conns.size >= maxConn) {
                    log("连接数达到上限 $maxConn，拒绝 ${Ip.ipToString(ip.dstIp)}:${tcp.dstPort}")
                    sendRst(ip.srcIp, tcp.srcPort, ip.dstIp, tcp.dstPort, 0, tcp.seq + 1)
                    return
                }
            }
            val isn = (rnd.nextInt().toLong() and 0xFFFFFFFFL)
            val conn = TcpConn(key, isn, tcp.seq, Ip.RCV_WINDOW, tcp.mss)
            conns[key] = conn
            sendSegment(conn, ip.srcIp, tcp.srcPort, conn.myBase, conn.peerBase, Ip.SYN or Ip.ACK, ByteArray(0), 0, Ip.MSS)
            runCatching { onAccepted(conn) }
            return
        }

        val conn = conns[key]
        if (conn == null) {
            if (tcp.flags and Ip.RST == 0) {
                sendRst(ip.srcIp, tcp.srcPort, ip.dstIp, tcp.dstPort, 0, tcp.seq + tcp.payloadLen)
            }
            return
        }

        if (tcp.flags and Ip.RST != 0) {
            conn.abort()
            conns.remove(key)
            return
        }

        if (tcp.flags and Ip.ACK != 0) {
            conn.ackTo(Ip.seqDelta(tcp.ack, conn.myBase))
            if (conn.state == TcpConn.State.SYN_RCVD) conn.state = TcpConn.State.ESTABLISHED
        }

        if (tcp.payloadLen > 0) {
            val rel = Ip.seqDelta(tcp.seq, conn.peerBase)
            conn.deliver(rel, buf.copyOfRange(tcp.payloadOff, tcp.payloadOff + tcp.payloadLen))
            sendAck(conn, ip.srcIp, tcp.srcPort)
        }

        if (tcp.flags and Ip.FIN != 0) {
            conn.notePeerFin(Ip.seqDelta(tcp.seq + tcp.payloadLen, conn.peerBase))
            sendAck(conn, ip.srcIp, tcp.srcPort)
        }
    }

    private fun handleUdp(buf: ByteArray, ip: Ip.IpView) {
        val udp = Ip.parseUdp(buf, ip) ?: return
        val payload = buf.copyOfRange(udp.payloadOff, udp.payloadOff + udp.payloadLen)
        if (onUdp != null) {
            onUdp.invoke(ip.srcIp, udp.srcPort, ip.dstIp, udp.dstPort, payload)
            return
        }
        // 没有 UDP 转发器时：回 ICMP 端口不可达，让 App 立刻改用 TCP（QUIC 就靠这个降级）
        rejectUdp(buf, ip)
    }

    /** 回 ICMP 端口不可达 */
    fun rejectUdp(origPacket: ByteArray, ip: Ip.IpView) {
        val icmp = Ip.buildIcmpPortUnreachable(ip.dstIp, ip.srcIp, origPacket, ip.totalLen)
        emit(icmp, icmp.size)
    }

    /** 把 UDP 回包写回 TUN（供 UDP 转发器调用） */
    fun sendUdp(srcIp: Int, srcPort: Int, dstIp: Int, dstPort: Int, payload: ByteArray) {
        val pkt = Ip.buildUdp(srcIp, dstIp, srcPort, dstPort, payload)
        emit(pkt, pkt.size)
    }

    // ---------------- 发包 ----------------

    private fun sendAck(conn: TcpConn, dstIp: Int, dstPort: Int) {
        val seq = Ip.seqAt(conn.myBase, conn.myRel)
        val ack = Ip.seqAt(conn.peerBase, conn.peerRel)
        sendSegment(conn, dstIp, dstPort, seq, ack, Ip.ACK, ByteArray(0), 0, 0)
    }

    private fun sendRst(appIp: Int, appPort: Int, remoteIp: Int, remotePort: Int, seq: Long, ack: Long) {
        // 回给 App 的 RST：源 = 远端，目的 = App
        val pkt = Ip.buildTcp(remoteIp, appIp, remotePort, appPort, seq, ack, Ip.RST, 0, null)
        emit(pkt, pkt.size)
    }

    private fun sendSegment(
        conn: TcpConn,
        dstIp: Int,
        dstPort: Int,
        seq: Long,
        ack: Long,
        flags: Int,
        payload: ByteArray,
        payloadLen: Int,
        mss: Int
    ) {
        // 回给 App 的报文：源 = 远端服务器，目的 = App 自己（写反了会导致包被内核丢弃）
        val pkt = Ip.buildTcp(
            srcIp = conn.key.dstIp,
            dstIp = localIp,
            srcPort = conn.key.dstPort,
            dstPort = dstPort,
            seq = seq,
            ack = ack,
            flags = flags,
            window = conn.rcvWindowValue(),
            payload = payload,
            payloadLen = payloadLen,
            mss = mss
        )
        emit(pkt, pkt.size)
    }

    /**
     * 发包线程每 ~5ms 调一次：发新数据、重传超时段、发 FIN、回收死连接。
     */
    fun pump() {
        val now = System.currentTimeMillis()
        val dead = ArrayList<ConnKey>(4)

        for (conn in conns.values) {
            if (conn.reset || conn.state == TcpConn.State.CLOSED) {
                synchronized(conn.lock) {
                    if (conn.closedAt == 0L) conn.closedAt = now
                }
                if (now - conn.closedAt > 15_000) dead.add(conn.key)
                continue
            }

            // 1) 重传（只重传最早的一段，够用）
            var retrans: ByteArray? = null
            var retransRel = 0L
            synchronized(conn.lock) {
                if (conn.unacked.isNotEmpty() && now - conn.lastSendAt > 400) {
                    val e = conn.unacked.entries.first()
                    retransRel = e.key
                    retrans = e.value
                    conn.lastSendAt = now
                    conn.retries++
                }
            }
            retrans?.let { data ->
                if (conn.retries > 10) {
                    log("${conn.key} 连续重传 ${conn.retries} 次无响应，复位")
                    conn.abort()
                } else {
                    sendSegment(
                        conn, conn.key.dstIp, conn.key.dstPort,
                        Ip.seqAt(conn.myBase, retransRel),
                        Ip.seqAt(conn.peerBase, conn.peerRel),
                        Ip.ACK or Ip.PSH,
                        data, data.size, 0
                    )
                }
            }

            // 2) 发新数据
            while (true) {
                if (conn.inFlight() > 96L * 1024) break
                val data = conn.takeSend(conn.segSize) ?: break
                val rel: Long
                synchronized(conn.lock) {
                    rel = conn.myRel
                    conn.myRel = rel + data.size
                    conn.unacked[rel] = data
                    conn.lastSendAt = now
                    conn.retries = 0
                }
                sendSegment(
                    conn, conn.key.dstIp, conn.key.dstPort,
                    Ip.seqAt(conn.myBase, rel),
                    Ip.seqAt(conn.peerBase, conn.peerRel),
                    Ip.ACK or Ip.PSH, data, data.size, 0
                )
            }

            // 3) 发 FIN（数据全部发完且都确认了才发）
            var sendFinNow = false
            var finRel = 0L
            synchronized(conn.lock) {
                if (conn.finSent && !conn.finQueued && conn.sendBytes == 0 && conn.unacked.isEmpty()) {
                    finRel = conn.myRel
                    conn.myRel = finRel + 1
                    conn.finQueued = true
                    sendFinNow = true
                }
            }
            if (sendFinNow) {
                sendSegment(
                    conn, conn.key.dstIp, conn.key.dstPort,
                    Ip.seqAt(conn.myBase, finRel),
                    Ip.seqAt(conn.peerBase, conn.peerRel),
                    Ip.ACK or Ip.FIN, ByteArray(0), 0, 0
                )
            }

            // 4) 双方都写完 → 关
            synchronized(conn.lock) {
                if (conn.finQueued && conn.unacked.isEmpty() && conn.finFromPeer) {
                    conn.state = TcpConn.State.CLOSED
                    conn.closedAt = now
                }
            }

            // 5) 空闲回收：10 分钟没有收发
            if (now - conn.lastActiveAt > 600_000 && conn.inFlight() == 0L) {
                log("${conn.key} 空闲超时，复位")
                conn.abort()
            }
        }

        dead.forEach { conns.remove(it) }
    }

    fun remove(conn: TcpConn) {
        conns.remove(conn.key)
    }

    fun address(): String = Ip.ipToString(localIp)
}
