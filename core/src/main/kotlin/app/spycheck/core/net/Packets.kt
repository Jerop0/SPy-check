package app.spycheck.core.net

import java.net.InetAddress

internal const val PROTO_TCP = 6
internal const val PROTO_UDP = 17

internal const val FIN = 0x01
internal const val SYN = 0x02
internal const val RST = 0x04
internal const val PSH = 0x08
internal const val ACK = 0x10

internal fun ByteArray.u8(i: Int): Int = this[i].toInt() and 0xff
internal fun ByteArray.u16(i: Int): Int = (u8(i) shl 8) or u8(i + 1)
internal fun ByteArray.i32(i: Int): Int = (u16(i) shl 16) or u16(i + 2)
internal fun ByteArray.put16(i: Int, v: Int) {
    this[i] = (v ushr 8).toByte()
    this[i + 1] = v.toByte()
}

internal fun ByteArray.put32(i: Int, v: Int) {
    put16(i, v ushr 16)
    put16(i + 2, v and 0xffff)
}

/** A parsed view of one IP packet that carries TCP or UDP. The packet bytes are not copied. */
internal class Segment(
    val data: ByteArray,
    val proto: Int,
    val src: InetAddress,
    val dst: InetAddress,
    val srcPort: Int,
    val dstPort: Int,
    val payloadOff: Int,
    val payloadLen: Int,
    private val l4: Int,
) {
    // The TCP accessors are only meaningful when proto == PROTO_TCP.
    val seq get() = data.i32(l4 + 4)
    val ack get() = data.i32(l4 + 8)
    val flags get() = data.u8(l4 + 13)
    val window get() = data.u16(l4 + 14)

    fun has(flag: Int) = flags and flag != 0

    /**
     * Reads a TCP option value: MSS (kind 2) or window scale (kind 3). Options without a value,
     * such as SACK permitted (kind 4), give 0. Returns -1 when absent.
     */
    fun option(kind: Int): Int {
        var i = l4 + 20
        while (i < payloadOff) {
            val k = data.u8(i)
            if (k == 0) return -1
            if (k == 1) {
                i++
                continue
            }
            if (i + 1 >= payloadOff) return -1
            val len = data.u8(i + 1)
            if (len < 2 || i + len > payloadOff) return -1
            if (k == kind) {
                return when (len) {
                    2 -> 0
                    3 -> data.u8(i + 2)
                    4 -> data.u16(i + 2)
                    else -> -1
                }
            }
            i += len
        }
        return -1
    }

    companion object {
        /** Returns null for anything that is not a complete, unfragmented TCP or UDP packet. */
        fun parse(p: ByteArray, len: Int): Segment? {
            if (len < 20) return null
            val l4: Int
            val end: Int
            val proto: Int
            val src: InetAddress
            val dst: InetAddress
            when (p.u8(0) shr 4) {
                4 -> {
                    l4 = (p.u8(0) and 0xf) * 4
                    end = p.u16(2)
                    if (l4 < 20 || end > len || end < l4) return null
                    if (p.u16(6) and 0x3fff != 0) return null // fragment
                    proto = p.u8(9)
                    src = InetAddress.getByAddress(p.copyOfRange(12, 16))
                    dst = InetAddress.getByAddress(p.copyOfRange(16, 20))
                }
                6 -> {
                    if (len < 40) return null
                    end = 40 + p.u16(4)
                    if (end > len) return null
                    var next = p.u8(6)
                    var off = 40
                    // hop-by-hop, routing and destination options
                    while (next == 0 || next == 43 || next == 60) {
                        if (off + 8 > end) return null
                        next = p.u8(off)
                        off += 8 + p.u8(off + 1) * 8
                    }
                    l4 = off
                    proto = next
                    src = InetAddress.getByAddress(p.copyOfRange(8, 24))
                    dst = InetAddress.getByAddress(p.copyOfRange(24, 40))
                }
                else -> return null
            }
            val payload = when (proto) {
                PROTO_TCP -> {
                    if (l4 + 20 > end) return null
                    val h = (p.u8(l4 + 12) shr 4) * 4
                    if (h < 20) return null
                    l4 + h
                }
                PROTO_UDP -> {
                    if (l4 + 8 > end) return null
                    l4 + 8
                }
                else -> return null
            }
            if (payload > end) return null
            return Segment(p, proto, src, dst, p.u16(l4), p.u16(l4 + 2), payload, end - payload, l4)
        }
    }
}

/** Writes IP + TCP/UDP headers around a payload already placed at [headerLen]. */
internal object PacketBuilder {
    fun ipHeader(v6: Boolean) = if (v6) 40 else 20

    /** The payload must already sit at ipHeader + 20 + options.size. Returns the packet length. */
    fun tcp(
        b: ByteArray, src: InetAddress, dst: InetAddress, sport: Int, dport: Int,
        seq: Int, ack: Int, flags: Int, window: Int, options: ByteArray?, payloadLen: Int,
    ): Int {
        val s = src.address
        val d = dst.address
        val l4 = ipHeader(s.size == 16)
        val hdr = 20 + (options?.size ?: 0)
        val l4Len = hdr + payloadLen
        ip(b, s, d, PROTO_TCP, l4Len)
        b.put16(l4, sport)
        b.put16(l4 + 2, dport)
        b.put32(l4 + 4, seq)
        b.put32(l4 + 8, ack)
        b[l4 + 12] = ((hdr / 4) shl 4).toByte()
        b[l4 + 13] = flags.toByte()
        b.put16(l4 + 14, window)
        b.put16(l4 + 16, 0)
        b.put16(l4 + 18, 0)
        options?.copyInto(b, l4 + 20)
        b.put16(l4 + 16, l4Checksum(b, s, d, PROTO_TCP, l4, l4Len))
        return l4 + l4Len
    }

    /** The payload must already sit at ipHeader + 8. Returns the packet length. */
    fun udp(b: ByteArray, src: InetAddress, dst: InetAddress, sport: Int, dport: Int, payloadLen: Int): Int {
        val s = src.address
        val d = dst.address
        val l4 = ipHeader(s.size == 16)
        val l4Len = 8 + payloadLen
        ip(b, s, d, PROTO_UDP, l4Len)
        b.put16(l4, sport)
        b.put16(l4 + 2, dport)
        b.put16(l4 + 4, l4Len)
        b.put16(l4 + 6, 0)
        val c = l4Checksum(b, s, d, PROTO_UDP, l4, l4Len)
        b.put16(l4 + 6, if (c == 0) 0xffff else c)
        return l4 + l4Len
    }

    /** Rewrites an IPv4 header for one fragment; [off] is the payload offset and a multiple of 8. */
    fun fragmentHeader(b: ByteArray, total: Int, id: Int, off: Int, more: Boolean) {
        b.put16(2, total)
        b.put16(4, id)
        b.put16(6, (off / 8) or (if (more) 0x2000 else 0))
        b.put16(10, 0)
        b.put16(10, fold(sum(b, 0, 20, 0)))
    }

    private fun ip(b: ByteArray, s: ByteArray, d: ByteArray, proto: Int, l4Len: Int) {
        if (s.size == 4) {
            b[0] = 0x45
            b[1] = 0
            b.put16(2, 20 + l4Len)
            b.put16(4, 0)
            b.put16(6, 0x4000)
            b[8] = 64
            b[9] = proto.toByte()
            b.put16(10, 0)
            s.copyInto(b, 12)
            d.copyInto(b, 16)
            b.put16(10, fold(sum(b, 0, 20, 0)))
        } else {
            b.put32(0, 0x60000000)
            b.put16(4, l4Len)
            b[6] = proto.toByte()
            b[7] = 64
            s.copyInto(b, 8)
            d.copyInto(b, 24)
        }
    }

    private fun l4Checksum(b: ByteArray, s: ByteArray, d: ByteArray, proto: Int, off: Int, len: Int): Int {
        var acc = sum(s, 0, s.size, 0)
        acc = sum(d, 0, d.size, acc)
        acc += proto + len
        return fold(sum(b, off, len, acc))
    }

    private fun sum(b: ByteArray, off: Int, len: Int, start: Long): Long {
        var acc = start
        var i = off
        val end = off + (len and 1.inv())
        while (i < end) {
            acc += b.u16(i)
            i += 2
        }
        if (len and 1 != 0) acc += b.u8(i) shl 8
        return acc
    }

    private fun fold(v: Long): Int {
        var x = v
        while (x ushr 16 != 0L) x = (x and 0xffff) + (x ushr 16)
        return x.toInt().inv() and 0xffff
    }

    /** Verifies the layer-4 checksum of a received packet. Used by tests. */
    fun checksumOk(p: ByteArray, len: Int): Boolean {
        val v6 = p.u8(0) shr 4 == 6
        val s = if (v6) p.copyOfRange(8, 24) else p.copyOfRange(12, 16)
        val d = if (v6) p.copyOfRange(24, 40) else p.copyOfRange(16, 20)
        val off = if (v6) 40 else 20
        val proto = if (v6) p.u8(6) else p.u8(9)
        return l4Checksum(p, s, d, proto, off, len - off) == 0
    }
}
