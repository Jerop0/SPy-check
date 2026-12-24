package app.spycheck.core.net

import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.StandardSocketOptions
import java.nio.ByteBuffer
import java.nio.channels.CancelledKeyException
import java.nio.channels.ClosedSelectorException
import java.nio.channels.DatagramChannel
import java.nio.channels.SelectionKey
import java.nio.channels.Selector
import java.nio.channels.SocketChannel
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadLocalRandom
import java.util.concurrent.atomic.AtomicLong

/** The virtual network interface. [read] blocks and returns -1 once the interface is closed. */
interface TunDevice {
    fun read(buf: ByteArray): Int
    fun write(buf: ByteArray, len: Int)
}

/** What the relay needs from its host (the Android VPN service, or a test harness). */
interface RelayHost {
    /** Keeps a relay socket out of the VPN, otherwise its traffic would loop back in. */
    fun protect(ch: SocketChannel): Boolean
    fun protect(ch: DatagramChannel): Boolean

    /** The Android user id that owns a connection, or -1 when unknown. */
    fun ownerUid(proto: Int, local: InetSocketAddress, remote: InetSocketAddress): Int

    /** The DNS server of the real network. Queries to the virtual DNS address go there. */
    fun dnsServer(): InetAddress?

    fun isBlocked(uid: Int): Boolean
    fun onFlow(flow: Flow)
}

/** One connection made by an app. Counters are updated by the relay thread and read by others. */
class Flow(
    val id: Long,
    val tcp: Boolean,
    val uid: Int,
    val remote: InetAddress,
    val remotePort: Int,
    val startedAt: Long,
    val blocked: Boolean,
) {
    @Volatile var host: String? = null
        internal set
    @Volatile var bytesUp = 0L
        internal set
    @Volatile var bytesDown = 0L
        internal set
    @Volatile var closed = false
        internal set
}

/**
 * Passes traffic between a virtual network interface and real sockets, and reports each
 * connection. Payloads are forwarded, never stored; only the DNS answer and the server name in
 * the first bytes of a connection are read, to show a readable destination.
 *
 * TCP is terminated here: this class acts as the server for the app's kernel, and opens a normal
 * socket to the real destination.
 */
class Relay(
    private val tun: TunDevice,
    private val host: RelayHost,
    private val virtualDns: List<InetAddress>,
    private val mtu: Int = 1500,
    private val clock: () -> Long = { System.nanoTime() / 1_000_000 },
) {
    private data class Key(val local: InetSocketAddress, val remote: InetSocketAddress)
    private class Packet(val buf: ByteArray, val len: Int)

    private val selector = Selector.open()
    private val inbox = LinkedBlockingQueue<Packet>(INBOX)
    private val pool = ConcurrentLinkedQueue<ByteArray>()
    private val tasks = ConcurrentLinkedQueue<() -> Unit>()
    private val conns = HashMap<Key, Tcp>()
    private val udps = HashMap<InetSocketAddress, Udp>()
    private val dirty = LinkedHashSet<Tcp>()
    private val names = object : LinkedHashMap<InetAddress, String>(256, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<InetAddress, String>) = size > 4096
    }
    private val nextId = AtomicLong(1)
    private val out = ByteArray(65536 + 64)
    private val io = ByteBuffer.allocate(65536)
    @Volatile private var running = true
    private val threads = ArrayList<Thread>()

    fun start() {
        threads += Thread(::readLoop, "relay-read")
        threads += Thread(::mainLoop, "relay-main")
        threads.forEach {
            it.isDaemon = true
            it.start()
        }
    }

    /** Stops the relay. The caller closes the interface so that the reader returns. */
    fun stop() {
        running = false
        selector.wakeup()
    }

    fun join(ms: Long) = threads.forEach { it.join(ms) }

    /** Call after the set of blocked apps changes, to cut connections that are already open. */
    fun recheckBlocked() {
        tasks += {
            for (c in conns.values.toList()) if (host.isBlocked(c.flow.uid)) c.abort()
            for (u in udps.values.toList()) if (host.isBlocked(u.uid)) u.close()
        }
        selector.wakeup()
    }

    val connectionCount get() = conns.size

    // ---- threads ----

    private fun readLoop() {
        while (running) {
            val b = pool.poll() ?: ByteArray(mtu + 128)
            val n = try {
                tun.read(b)
            } catch (_: IOException) {
                -1
            }
            if (n < 0) break
            if (n == 0) {
                pool.offer(b)
                continue
            }
            try {
                inbox.put(Packet(b, n)) // blocks when the main thread falls behind
            } catch (_: InterruptedException) {
                break
            }
            selector.wakeup()
        }
        running = false
        selector.wakeup()
    }

    private fun mainLoop() {
        var lastTick = clock()
        try {
            while (running) {
                val wait = if (conns.values.any { it.needsTimer() }) TICK else IDLE_TICK
                if (inbox.isEmpty() && tasks.isEmpty()) selector.select(wait) else selector.selectNow()
                while (true) (tasks.poll() ?: break).invoke()

                var budget = INBOX
                while (budget-- > 0) {
                    val p = inbox.poll() ?: break
                    guarded { fromApp(p.buf, p.len) }
                    if (pool.size < 64) pool.offer(p.buf)
                }
                flushDirty()

                val keys = selector.selectedKeys().iterator()
                while (keys.hasNext()) {
                    val k = keys.next()
                    keys.remove()
                    guarded {
                        when (val a = k.attachment()) {
                            is Tcp -> a.ready(k)
                            is Udp -> a.ready()
                        }
                    }
                }
                flushDirty()

                val now = clock()
                if (now - lastTick >= TICK) {
                    lastTick = now
                    conns.values.toList().forEach { it.tick(now) }
                    udps.values.toList().forEach { it.tick(now) }
                }
            }
        } catch (_: ClosedSelectorException) {
        } finally {
            conns.values.toList().forEach { it.drop() }
            udps.values.toList().forEach { it.close() }
            selector.close()
        }
    }

    /** One bad packet or socket must never take the phone's connectivity down. */
    private inline fun guarded(block: () -> Unit) {
        try {
            block()
        } catch (_: CancelledKeyException) {
        } catch (_: IOException) {
        } catch (e: RuntimeException) {
            onInternalError(e)
        }
    }

    var onInternalError: (RuntimeException) -> Unit = {}

    private fun flushDirty() {
        if (dirty.isEmpty()) return
        for (c in dirty) c.flushAck()
        dirty.clear()
    }

    private fun fromApp(b: ByteArray, len: Int) {
        val s = Segment.parse(b, len) ?: return
        if (s.proto == PROTO_TCP) tcpIn(s) else udpIn(s)
    }

    /** Maps the virtual DNS address to the real server, for port 53 only. */
    private fun realTarget(dst: InetAddress, port: Int): InetSocketAddress? {
        if (dst !in virtualDns) return InetSocketAddress(dst, port)
        if (port != 53) return null
        return host.dnsServer()?.let { InetSocketAddress(it, 53) }
    }

    private fun open(tcp: Boolean, local: InetSocketAddress, remote: InetSocketAddress): Flow {
        val uid = host.ownerUid(if (tcp) PROTO_TCP else PROTO_UDP, local, remote)
        val f = Flow(
            nextId.getAndIncrement(), tcp, uid, remote.address, remote.port,
            System.currentTimeMillis(), host.isBlocked(uid),
        )
        f.host = names[remote.address]
        return f
    }

    // ---- TCP ----

    private fun tcpIn(s: Segment) {
        val key = Key(InetSocketAddress(s.src, s.srcPort), InetSocketAddress(s.dst, s.dstPort))
        val existing = conns[key]
        if (existing != null) {
            if (s.has(SYN) && !s.has(ACK) && existing.isStale(s.seq)) existing.drop() else {
                existing.segment(s)
                return
            }
        }
        if (s.has(RST)) return
        if (!s.has(SYN) || s.has(ACK)) {
            reset(key, s)
            return
        }
        val target = realTarget(s.dst, s.dstPort)
        if (target == null) {
            reset(key, s)
            return
        }
        val flow = open(true, key.local, key.remote)
        host.onFlow(flow)
        if (flow.blocked) {
            flow.closed = true
            reset(key, s)
            return
        }
        if (conns.size >= MAX_TCP) conns.values.minByOrNull { it.lastActive }?.abort()
        val c = Tcp(key, flow, s)
        conns[key] = c
        c.connect(target)
    }

    /** Refuses a segment the way a closed port does. */
    private fun reset(key: Key, s: Segment) {
        val seqLen = s.payloadLen + (if (s.has(SYN)) 1 else 0) + (if (s.has(FIN)) 1 else 0)
        val n = PacketBuilder.tcp(
            out, key.remote.address, key.local.address, key.remote.port, key.local.port,
            if (s.has(ACK)) s.ack else 0, s.seq + seqLen, RST or ACK, 0, null, 0,
        )
        tun.write(out, n)
    }

    private enum class State { CONNECTING, HANDSHAKE, OPEN, GONE }

    private class Chunk(val seq: Int, val data: ByteArray)

    private inner class Tcp(val key: Key, val flow: Flow, syn: Segment) {
        private val v6 = key.local.address.address.size == 16
        private val ch: SocketChannel = SocketChannel.open()
        private var sk: SelectionKey? = null
        private var state = State.CONNECTING
        private val irs = syn.seq
        private var rcvNxt = syn.seq + 1
        private var sndUna = ThreadLocalRandom.current().nextInt()
        private var sndNxt = sndUna
        private var sndMax = sndUna
        private val mss: Int
        private val peerScale: Int
        private val myScale: Int
        private var sndWnd = syn.window
        private var advertised = 0
        private val toApp = ByteRing(BUF)
        private val toRemote = ByteRing(BUF)
        private var appFin = false
        private var remoteEof = false
        private var remoteShut = false
        private var finAcked = false
        private var dupAcks = 0
        private var rto = RTO_MIN
        private var retries = 0
        private var timerFrom = clock()
        private var opening: ByteArray? = ByteArray(0)
        private val sackOk = syn.option(4) >= 0
        private val early = ArrayList<Chunk>() // data that arrived after a gap, in order
        private var newestEarly = 0
        var lastActive = clock()
            private set

        init {
            val overhead = PacketBuilder.ipHeader(v6) + 20
            val offered = syn.option(2)
            mss = minOf(if (offered > 0) offered else 536, mtu - overhead).coerceAtLeast(200)
            val scale = syn.option(3)
            peerScale = if (scale >= 0) minOf(scale, 14) else 0
            myScale = if (scale >= 0) SCALE else 0
        }

        fun isStale(synSeq: Int) = synSeq != irs

        fun connect(target: InetSocketAddress) {
            try {
                ch.configureBlocking(false)
                ch.setOption(StandardSocketOptions.TCP_NODELAY, true)
                if (!host.protect(ch)) throw IOException("socket not protected")
                val now = ch.connect(target)
                sk = ch.register(selector, SelectionKey.OP_CONNECT, this)
                if (now) connected()
            } catch (_: IOException) {
                abort()
            } catch (_: RuntimeException) { // unresolved or unsupported address
                abort()
            }
        }

        private fun connected() {
            state = State.HANDSHAKE
            sendSynAck()
            interest()
        }

        private fun sendSynAck() {
            val m = mtu - PacketBuilder.ipHeader(v6) - 20
            var opts = byteArrayOf(2, 4, (m shr 8).toByte(), m.toByte())
            if (sackOk) opts += byteArrayOf(1, 1, 4, 2)
            if (myScale > 0) opts += byteArrayOf(1, 3, 3, myScale.toByte())
            val wnd = minOf(toRemote.free, 65535)
            advertised = wnd
            send(sndUna, SYN or ACK, wnd, opts, 0)
            sndNxt = sndUna + 1
            sndMax = sndNxt
            timerFrom = clock()
        }

        fun ready(k: SelectionKey) {
            if (state == State.GONE) return
            try {
                if (k.isConnectable) {
                    ch.finishConnect()
                    connected()
                    return
                }
                if (k.isWritable) pushToRemote()
                if (state != State.GONE && k.isReadable) pullFromRemote()
            } catch (_: IOException) {
                abort()
                return
            }
            if (state != State.GONE) interest()
        }

        private fun pullFromRemote() {
            while (toApp.free > 0) {
                io.clear()
                io.limit(minOf(io.capacity(), toApp.free))
                val n = ch.read(io)
                if (n < 0) {
                    remoteEof = true
                    break
                }
                if (n == 0) break
                toApp.write(io.array(), 0, n)
                flow.bytesDown += n
                lastActive = clock()
            }
            pump()
        }

        private fun pushToRemote() {
            if (state == State.CONNECTING) return
            val n = toRemote.drainTo(ch)
            if (n > 0) {
                lastActive = clock()
                // Tell the app about freed space when its view of the window had become small.
                if (advertised < BUF / 2 && toRemote.free - advertised >= BUF / 4) dirty += this
            }
            if (appFin && toRemote.size == 0 && !remoteShut) {
                remoteShut = true
                ch.shutdownOutput()
                finishIfDone()
            }
        }

        private fun interest() {
            val k = sk ?: return
            if (!k.isValid) return
            var ops = 0
            if (state == State.CONNECTING) {
                ops = SelectionKey.OP_CONNECT
            } else {
                if (!remoteEof && toApp.free > 0) ops = ops or SelectionKey.OP_READ
                if (toRemote.size > 0) ops = ops or SelectionKey.OP_WRITE
            }
            if (k.interestOps() != ops) k.interestOps(ops)
        }

        fun segment(s: Segment) {
            lastActive = clock()
            if (s.has(RST)) {
                // Accept a reset only when it is in sequence.
                if (s.seq - rcvNxt in 0..BUF || state == State.CONNECTING) drop()
                return
            }
            if (state == State.CONNECTING) return // SYN retransmit while we are still connecting
            if (s.has(SYN)) {
                if (state == State.HANDSHAKE) sendSynAck() else dirty += this
                return
            }
            if (s.has(ACK)) acked(s)
            if (state != State.OPEN) return

            val len = s.payloadLen
            val behind = rcvNxt - s.seq
            var consumedAll = behind in 0..len
            if (len > 0 && behind in 0 until len) {
                val off = s.payloadOff + behind
                val want = len - behind
                val took = toRemote.write(s.data, off, want)
                if (took > 0) sniff(s.data, off, took)
                rcvNxt += took
                flow.bytesUp += took
                consumedAll = took == want
                if (early.isNotEmpty()) joinEarly()
            } else if (len > 0 && behind < 0) {
                keepEarly(s)
            }
            if (s.has(FIN) && consumedAll && !appFin && s.seq + len == rcvNxt) {
                rcvNxt++
                appFin = true
            }
            when {
                // A gap: answer each segment at once, since three repeats make the sender resend quickly.
                behind < 0 && len > 0 -> flushAck()
                len > 0 || s.has(FIN) || behind != 0 -> dirty += this
            }
            try {
                pushToRemote()
            } catch (_: IOException) {
                abort()
                return
            }
            if (state != State.GONE) interest()
        }

        /** Holds data that arrived after a gap, so that only the missing part must be sent again. */
        private fun keepEarly(s: Segment) {
            val ahead = s.seq - rcvNxt
            newestEarly = s.seq
            if (ahead + s.payloadLen > toRemote.free) return // outside the window we offered
            val at = early.indexOfFirst { it.seq - rcvNxt >= ahead }.let { if (it < 0) early.size else it }
            val dup = early.getOrNull(at)
            val chunk = Chunk(s.seq, s.data.copyOfRange(s.payloadOff, s.payloadOff + s.payloadLen))
            if (dup == null || dup.seq != s.seq) early.add(at, chunk)
            else if (dup.data.size < chunk.data.size) early[at] = chunk
        }

        private fun joinEarly() {
            while (early.isNotEmpty()) {
                val c = early[0]
                val skip = rcvNxt - c.seq
                if (skip < 0) return
                if (skip < c.data.size) {
                    val want = c.data.size - skip
                    val took = toRemote.write(c.data, skip, want)
                    sniff(c.data, skip, took)
                    rcvNxt += took
                    flow.bytesUp += took
                    if (took < want) return
                }
                early.removeAt(0)
            }
        }

        /** Lists the ranges held in [early], newest first, as a TCP SACK option. */
        private fun sackOption(): ByteArray? {
            if (!sackOk || early.isEmpty()) return null
            val ranges = ArrayList<IntArray>()
            for (c in early) {
                val last = ranges.lastOrNull()
                val end = c.seq + c.data.size
                if (last != null && c.seq - last[1] <= 0) {
                    if (end - last[1] > 0) last[1] = end
                } else {
                    ranges += intArrayOf(c.seq, end)
                }
            }
            ranges.sortBy { if (newestEarly - it[0] >= 0 && newestEarly - it[1] < 0) 0 else 1 }
            val n = minOf(ranges.size, 4)
            val o = ByteArray(4 + n * 8)
            o[0] = 1
            o[1] = 1
            o[2] = 5
            o[3] = (2 + n * 8).toByte()
            for (i in 0 until n) {
                o.put32(4 + i * 8, ranges[i][0])
                o.put32(8 + i * 8, ranges[i][1])
            }
            return o
        }

        /** Collects the opening bytes, at most one TLS hello, until the server name is found. */
        private fun sniff(b: ByteArray, off: Int, len: Int) {
            val all = (opening ?: return) + b.copyOfRange(off, off + len)
            val name = ServerName.sniff(all, 0, all.size)
            if (name != null) flow.host = name
            opening = if (name == null && ServerName.needsMore(all)) all else null
        }

        private fun acked(s: Segment) {
            val n = s.ack - sndUna
            if (n < 0 || n > sndMax - sndUna) return
            if (state == State.HANDSHAKE) {
                if (n != 1) return
                state = State.OPEN
                sndUna = s.ack
                sndNxt = s.ack
                sndMax = s.ack
                sndWnd = s.window shl peerScale
                progress()
                pump()
                return
            }
            val wnd = s.window shl peerScale
            if (n > 0) {
                val data = minOf(n, toApp.size)
                toApp.discard(data)
                if (n > data) finAcked = true
                sndUna = s.ack
                if (sndNxt - sndUna < 0) sndNxt = sndUna
                progress()
            } else if (s.payloadLen == 0 && !s.has(FIN) && wnd == sndWnd && sndMax != sndUna) {
                if (++dupAcks == 3) { // a segment was lost on the way to the app
                    sndNxt = sndUna
                    timerFrom = clock()
                }
            }
            sndWnd = wnd
            pump()
            finishIfDone()
        }

        private fun progress() {
            dupAcks = 0
            retries = 0
            rto = RTO_MIN
            timerFrom = clock()
        }

        /** Sends whatever the app's window allows, then the FIN once the remote side is done. */
        private fun pump() {
            if (state != State.OPEN || finAcked) return
            val hdr = PacketBuilder.ipHeader(v6) + 20
            if (sndNxt == sndUna) timerFrom = clock()
            while (true) {
                val inflight = sndNxt - sndUna
                if (inflight >= toApp.size) break
                val n = minOf(mss, toApp.size - inflight, sndWnd - inflight)
                if (n <= 0) break
                toApp.peek(inflight, out, hdr, n)
                val last = inflight + n == toApp.size
                send(sndNxt, if (last) ACK or PSH else ACK, window(), null, n)
                sndNxt += n
                if (sndNxt - sndMax > 0) sndMax = sndNxt
            }
            if (remoteEof && sndNxt - sndUna == toApp.size) {
                send(sndNxt, FIN or ACK, window(), null, 0)
                sndNxt++
                if (sndNxt - sndMax > 0) sndMax = sndNxt
            }
        }

        private fun window(): Int {
            val w = minOf(toRemote.free shr myScale, 65535)
            advertised = w shl myScale
            return w
        }

        fun flushAck() {
            if (state == State.OPEN) send(sndNxt, ACK, window(), sackOption(), 0)
        }

        private fun send(seq: Int, flags: Int, wnd: Int, opts: ByteArray?, len: Int) {
            val n = PacketBuilder.tcp(
                out, key.remote.address, key.local.address, key.remote.port, key.local.port,
                seq, rcvNxt, flags, wnd, opts, len,
            )
            tun.write(out, n)
        }

        fun needsTimer() = state == State.HANDSHAKE || sndMax != sndUna || (toApp.size > 0 && state == State.OPEN)

        fun tick(now: Long) {
            val idle = now - lastActive
            val limit = when {
                state == State.CONNECTING -> CONNECT_TIMEOUT
                remoteEof || appFin -> HALF_CLOSED_TIMEOUT
                else -> IDLE_TIMEOUT
            }
            if (idle > limit) {
                abort()
                return
            }
            if (!needsTimer() || now - timerFrom < rto) return
            timerFrom = now
            rto = minOf(rto * 2, RTO_MAX)
            when {
                state == State.HANDSHAKE -> if (++retries > 6) abort() else sendSynAck()
                sndMax != sndUna -> if (++retries > 12) abort() else {
                    sndNxt = sndUna
                    if (sndWnd == 0) probe() else pump()
                }
                else -> probe() // window closed: ask whether it has opened again
            }
        }

        private fun probe() = send(sndUna - 1, ACK, window(), null, 0)

        private fun finishIfDone() {
            if (state != State.GONE && finAcked && appFin && remoteShut) {
                flushAck()
                drop()
            }
        }

        /** Tells the app the connection failed, then forgets it. */
        fun abort() {
            if (state == State.GONE) return
            val seq = if (state == State.CONNECTING) 0 else sndNxt
            send(seq, RST or ACK, 0, null, 0)
            drop()
        }

        fun drop() {
            if (state == State.GONE) return
            // Pass an app's reset on instead of a clean close when data was cut short.
            val clean = finAcked || remoteShut || state == State.CONNECTING
            state = State.GONE
            flow.closed = true
            conns.remove(key, this)
            try {
                if (!clean) ch.setOption(StandardSocketOptions.SO_LINGER, 0)
            } catch (_: IOException) {
            }
            try {
                ch.close()
            } catch (_: IOException) {
            }
        }
    }

    // ---- UDP ----

    private fun udpIn(s: Segment) {
        val local = InetSocketAddress(s.src, s.srcPort)
        val remote = InetSocketAddress(s.dst, s.dstPort)
        val target = realTarget(s.dst, s.dstPort) ?: return
        val u = udps[local] ?: run {
            if (udps.size >= MAX_UDP) udps.values.minByOrNull { it.lastActive }?.close()
            val ch = DatagramChannel.open()
            try {
                ch.configureBlocking(false)
                if (!host.protect(ch)) throw IOException("socket not protected")
                val created = Udp(local, ch)
                ch.register(selector, SelectionKey.OP_READ, created)
                udps[local] = created
                created
            } catch (e: IOException) {
                ch.close()
                throw e
            }
        }
        u.send(s, remote, target)
    }

    /** One app-side port. It may talk to many remote hosts, so calls and games keep working. */
    private inner class Udp(val local: InetSocketAddress, val ch: DatagramChannel) {
        private val flows = HashMap<InetSocketAddress, Flow>()
        private var viaVirtualDns: InetSocketAddress? = null
        private var realDns: InetSocketAddress? = null
        var uid = -1
            private set
        var lastActive = clock()
            private set

        private fun flow(remote: InetSocketAddress) = flows.getOrPut(remote) {
            open(false, local, remote).also {
                uid = it.uid
                host.onFlow(it)
            }
        }

        fun send(s: Segment, remote: InetSocketAddress, target: InetSocketAddress) {
            lastActive = clock()
            val f = flow(remote)
            if (f.blocked || host.isBlocked(f.uid)) return
            if (target != remote) {
                viaVirtualDns = remote
                realDns = target
            }
            f.bytesUp += s.payloadLen
            ch.send(ByteBuffer.wrap(s.data, s.payloadOff, s.payloadLen), target)
        }

        fun ready() {
            val hdr = PacketBuilder.ipHeader(local.address.address.size == 16) + 8
            var budget = 64
            while (budget-- > 0) {
                io.clear()
                val from = ch.receive(io) as? InetSocketAddress ?: return
                val n = io.position()
                lastActive = clock()
                val seen = if (from == realDns) viaVirtualDns!! else from
                if (seen.address.address.size != local.address.address.size) continue
                if (n + hdr > out.size || n > 65507) continue
                if (from.port == 53) learn(n)
                flow(seen).bytesDown += n
                System.arraycopy(io.array(), 0, out, hdr, n)
                val len = PacketBuilder.udp(out, seen.address, local.address, seen.port, local.port, n)
                if (len <= mtu) tun.write(out, len) else fragment(len, hdr - 8)
            }
        }

        private fun learn(n: Int) {
            val a = Dns.parseResponse(io.array(), 0, n) ?: return
            for (ip in a.addresses) names[ip] = a.name
        }

        /** Splits a large IPv4 datagram so it fits the interface. IPv6 ones are dropped (rare). */
        private fun fragment(len: Int, ipHdr: Int) {
            if (ipHdr != 20) return
            val whole = out.copyOf(len)
            val chunk = (mtu - 20) and 7.inv()
            val id = ThreadLocalRandom.current().nextInt(1, 65536)
            var off = 0
            while (off < len - 20) {
                val n = minOf(chunk, len - 20 - off)
                System.arraycopy(whole, 0, out, 0, 20)
                System.arraycopy(whole, 20 + off, out, 20, n)
                PacketBuilder.fragmentHeader(out, 20 + n, id, off, more = off + n < len - 20)
                tun.write(out, 20 + n)
                off += n
            }
        }

        fun tick(now: Long) {
            val limit = if (flows.keys.all { it.port == 53 }) DNS_TIMEOUT else UDP_TIMEOUT
            if (now - lastActive > limit) close()
        }

        fun close() {
            flows.values.forEach { it.closed = true }
            udps.remove(local, this)
            try {
                ch.close()
            } catch (_: IOException) {
            }
        }
    }

    private companion object {
        const val INBOX = 512
        const val BUF = 256 * 1024
        const val SCALE = 3
        const val MAX_TCP = 700
        const val MAX_UDP = 200
        const val TICK = 200L
        const val IDLE_TICK = 5_000L
        const val RTO_MIN = 400L
        const val RTO_MAX = 10_000L
        const val CONNECT_TIMEOUT = 75_000L
        const val HALF_CLOSED_TIMEOUT = 10 * 60_000L
        const val IDLE_TIMEOUT = 2 * 60 * 60_000L
        const val DNS_TIMEOUT = 15_000L
        const val UDP_TIMEOUT = 120_000L
    }
}
