package app.spycheck.core.net

import app.spycheck.core.ConnectionLog
import java.io.DataInputStream
import java.io.DataOutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.UnixDomainSocketAddress
import java.nio.channels.Channels
import java.nio.channels.DatagramChannel
import java.nio.channels.SocketChannel
import java.util.Random

/**
 * Runs the relay on a real TUN interface owned by tools/tun_test.py, which passes packets over a
 * Unix socket. Arguments: socket path, real DNS address, loss in percent.
 */
fun main(args: Array<String>) {
    val sock = SocketChannel.open(UnixDomainSocketAddress.of(args[0]))
    val dns = InetAddress.getByName(args[1])
    val loss = args[2].toDouble() / 100
    val random = Random(7)
    val input = DataInputStream(Channels.newInputStream(sock).buffered(1 shl 16))
    val output = DataOutputStream(Channels.newOutputStream(sock).buffered(1 shl 16))
    var badChecksums = 0
    val log = ConnectionLog()

    val tun = object : TunDevice {
        override fun read(buf: ByteArray): Int = try {
            var n: Int
            do {
                n = input.readUnsignedShort()
                input.readFully(buf, 0, n)
            } while (loss > 0 && random.nextDouble() < loss)
            n
        } catch (_: java.io.EOFException) {
            -1
        }

        override fun write(buf: ByteArray, len: Int) {
            val fragment = buf.u8(0) shr 4 == 4 && buf.u16(6) and 0x3fff != 0
            if (!fragment && !PacketBuilder.checksumOk(buf, len)) badChecksums++
            if (loss > 0 && random.nextDouble() < loss) return
            output.writeShort(len)
            output.write(buf, 0, len)
            output.flush()
        }
    }
    val host = object : RelayHost {
        override fun protect(ch: SocketChannel) = true
        override fun protect(ch: DatagramChannel) = true
        override fun ownerUid(proto: Int, local: InetSocketAddress, remote: InetSocketAddress) =
            if (remote.port == 9099) 666 else 1000

        override fun dnsServer() = dns
        override fun isBlocked(uid: Int) = uid == 666
        override fun onFlow(flow: Flow) = log.add(flow, screenOff = false)
    }
    val errors = ArrayList<String>()
    val relay = Relay(tun, host, listOf(InetAddress.getByName("10.111.222.2")))
    relay.onInternalError = { errors += it.stackTraceToString() }
    relay.start()
    println("READY")
    while (true) {
        when (readLine() ?: break) {
            "report" -> {
                log.update(System.currentTimeMillis() + 10_000)
                for (c in log.snapshot()) {
                    println("ROW ${c.uid} ${c.destination} ${c.port} ${if (c.tcp) "tcp" else "udp"} n=${c.count} up=${c.bytesUp} down=${c.bytesDown} blocked=${c.blockedCount}")
                }
                println("OPEN ${relay.connectionCount}")
                println("BADSUM $badChecksums")
                errors.forEach { println("ERROR $it") }
                println("END")
            }
        }
    }
    relay.stop()
}
