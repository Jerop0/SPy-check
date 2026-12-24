package app.spycheck.core.net

import java.net.InetAddress
import java.net.InetSocketAddress
import java.util.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class PacketTest {
    private fun ip(s: String) = InetAddress.getByName(s)

    @Test
    fun `tcp round trip for both ip versions`() {
        for ((a, b) in listOf("10.0.0.1" to "93.184.216.34", "fd00::1" to "2606:2800:220:1::1946")) {
            for (size in listOf(0, 1, 2, 333)) {
                val buf = ByteArray(1500)
                val hdr = PacketBuilder.ipHeader(ip(a).address.size == 16) + 24
                Random(size.toLong()).ints(size.toLong()).toArray().forEachIndexed { i, v -> buf[hdr + i] = v.toByte() }
                val opts = byteArrayOf(2, 4, 5, 0x64)
                val n = PacketBuilder.tcp(buf, ip(a), ip(b), 4000, 443, -5, 77, SYN or ACK, 1234, opts, size)
                assertTrue(PacketBuilder.checksumOk(buf, n))
                val s = assertNotNull(Segment.parse(buf, n))
                assertEquals(ip(a), s.src)
                assertEquals(ip(b), s.dst)
                assertEquals(443, s.dstPort)
                assertEquals(-5, s.seq)
                assertEquals(77, s.ack)
                assertEquals(1234, s.window)
                assertEquals(0x564, s.option(2))
                assertEquals(-1, s.option(3))
                assertEquals(size, s.payloadLen)
            }
        }
    }

    @Test
    fun `udp round trip for both ip versions`() {
        for ((a, b) in listOf("10.0.0.1" to "8.8.8.8", "fd00::1" to "2001:4860:4860::8888")) {
            val buf = ByteArray(1500)
            val n = PacketBuilder.udp(buf, ip(a), ip(b), 5353, 53, 101)
            assertTrue(PacketBuilder.checksumOk(buf, n))
            assertEquals(101, assertNotNull(Segment.parse(buf, n)).payloadLen)
        }
    }

    @Test
    fun `random bytes never crash the parsers`() {
        val r = Random(1)
        repeat(200_000) {
            val b = ByteArray(r.nextInt(120)).also(r::nextBytes)
            if (b.isNotEmpty()) b[0] = (if (r.nextBoolean()) 0x45 else 0x60).toByte()
            Segment.parse(b, b.size)?.let { s -> if (s.proto == PROTO_TCP) s.option(3) }
            if (b.size > 5) {
                b[0] = 0x16
                b[1] = 3
                b[5] = 1
            }
            ServerName.sniff(b, 0, b.size)
            if (b.size > 5) {
                b[2] = 0x80.toByte()
                b[4] = 0
                b[5] = 1
            }
            Dns.parseResponse(b, 0, b.size)
        }
    }

    @Test
    fun `dns answer follows an alias to its addresses`() {
        val name = byteArrayOf(3) + "www".toByteArray() + byteArrayOf(4) + "Test".toByteArray() + byteArrayOf(0)
        val head = byteArrayOf(0, 1, 0x81.toByte(), 0x80.toByte(), 0, 1, 0, 2, 0, 0, 0, 0)
        val cname = byteArrayOf(0xc0.toByte(), 12, 0, 5, 0, 1, 0, 0, 0, 9, 0, 3, 1, 'x'.code.toByte(), 0)
        val a = byteArrayOf(1, 'x'.code.toByte(), 0, 0, 1, 0, 1, 0, 0, 0, 9, 0, 4, 1, 2, 3, 4)
        val msg = head + name + byteArrayOf(0, 1, 0, 1) + cname + a
        val r = assertNotNull(Dns.parseResponse(msg, 0, msg.size))
        assertEquals("www.test", r.name)
        assertEquals(listOf(ip("1.2.3.4")), r.addresses)
        for (cut in 0 until msg.size) Dns.parseResponse(msg.copyOf(cut), 0, cut) // must not throw
    }

    @Test
    fun `http host is read and unsafe names are refused`() {
        fun sniff(t: String) = t.toByteArray().let { ServerName.sniff(it, 0, it.size) }
        assertEquals("example.com", sniff("GET / HTTP/1.1\r\nHost: Example.com:8080\r\n\r\n"))
        assertNull(sniff("GET / HTTP/1.1\r\nHost: <b>x</b>\r\n\r\n"))
        assertNull(sniff("not http at all"))
    }

    @Test
    fun `proc net lookup handles mapped addresses`() {
        val lines = listOf(
            "  sl  local_address rem_address   st tx_queue rx_queue tr tm->when retrnsmt   uid",
            "   0: 0100007F:1F90 00000000:0000 0A 00000000:00000000 00:00000000 00000000 10055 0 1",
            "   1: 0000000000000000FFFF00000101A8C0:A3F2 0000000000000000FFFF00002222D85D:01BB 01 0:0 0:0 0 10123 0 2",
            "   2: 00000000:14E9 00000000:0000 07 0:0 0:0 0 1020 0 3",
        )
        assertEquals(10055, ProcNet.find(lines, InetSocketAddress(ip("127.0.0.1"), 8080)))
        assertEquals(10123, ProcNet.find(lines, InetSocketAddress(ip("192.168.1.1"), 0xA3F2)))
        assertEquals(1020, ProcNet.find(lines, InetSocketAddress(ip("10.0.0.2"), 5353)))
        assertNull(ProcNet.find(lines, InetSocketAddress(ip("10.0.0.2"), 9)))
    }

    @Test
    fun `ring wraps and grows without losing bytes`() {
        val ring = ByteRing(50_000)
        val r = Random(3)
        val expect = ArrayDeque<Byte>()
        repeat(3000) {
            val chunk = ByteArray(r.nextInt(3000)).also(r::nextBytes)
            val took = ring.write(chunk, 0, chunk.size)
            assertEquals(minOf(chunk.size, 50_000 - expect.size), took)
            for (i in 0 until took) expect.addLast(chunk[i])
            val n = r.nextInt(ring.size + 1).coerceAtMost(2900)
            val got = ByteArray(n)
            ring.peek(0, got, 0, n)
            ring.discard(n)
            for (b in got) assertEquals(expect.removeFirst(), b)
        }
    }
}
