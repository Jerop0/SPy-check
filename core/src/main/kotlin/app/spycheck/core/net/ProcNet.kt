package app.spycheck.core.net

import java.io.File
import java.net.InetAddress
import java.net.InetSocketAddress

/** Finds the owner of a connection from /proc/net. Only used below Android 10. */
object ProcNet {
    fun ownerUid(proto: Int, local: InetSocketAddress, root: File = File("/proc/net")): Int {
        val base = if (proto == PROTO_TCP) "tcp" else "udp"
        for (name in listOf(base, base + "6")) {
            val lines = try {
                File(root, name).readLines()
            } catch (_: java.io.IOException) {
                continue
            }
            find(lines, local)?.let { return it }
        }
        return -1
    }

    internal fun find(lines: List<String>, local: InetSocketAddress): Int? {
        var wildcard: Int? = null
        for (line in lines.drop(1)) {
            val f = line.trim().split(Regex("\\s+"))
            if (f.size < 8) continue
            val (addr, port) = f[1].split(':').takeIf { it.size == 2 } ?: continue
            if (port.toInt(16) != local.port) continue
            val uid = f[7].toIntOrNull() ?: continue
            val ip = decode(addr) ?: continue
            if (ip == local.address) return uid
            if (ip.isAnyLocalAddress) wildcard = uid
        }
        return wildcard
    }

    /** The kernel prints each 32-bit word in host (little endian) order. */
    private fun decode(hex: String): InetAddress? {
        if (hex.length != 8 && hex.length != 32) return null
        val out = ByteArray(hex.length / 2)
        for (w in 0 until out.size / 4) for (i in 0..3) {
            out[w * 4 + i] = hex.substring(w * 8 + (3 - i) * 2, w * 8 + (3 - i) * 2 + 2).toInt(16).toByte()
        }
        return InetAddress.getByAddress(out) // turns IPv4-mapped addresses into IPv4
    }
}
