package app.spycheck.core.net

import java.nio.ByteBuffer
import java.nio.channels.SocketChannel

/** Circular byte buffer that starts small and grows up to [cap], so idle connections stay cheap. */
internal class ByteRing(private val cap: Int) {
    private var buf = ByteArray(minOf(8192, cap))
    private var head = 0
    var size = 0
        private set

    val free get() = cap - size

    private fun reserve(extra: Int) {
        val need = size + extra
        if (need <= buf.size) return
        var n = buf.size
        while (n < need) n *= 2
        val next = ByteArray(minOf(n, cap))
        peek(0, next, 0, size)
        buf = next
        head = 0
    }

    /** Appends as much as fits and returns the number of bytes taken. */
    fun write(src: ByteArray, off: Int, len: Int): Int {
        val n = minOf(len, free)
        if (n <= 0) return 0
        reserve(n)
        val tail = (head + size) % buf.size
        val first = minOf(n, buf.size - tail)
        System.arraycopy(src, off, buf, tail, first)
        System.arraycopy(src, off + first, buf, 0, n - first)
        size += n
        return n
    }

    /** Copies [len] bytes starting [from] bytes after the head, without consuming them. */
    fun peek(from: Int, dst: ByteArray, dstOff: Int, len: Int) {
        if (len == 0) return
        val at = (head + from) % buf.size
        val first = minOf(len, buf.size - at)
        System.arraycopy(buf, at, dst, dstOff, first)
        System.arraycopy(buf, 0, dst, dstOff + first, len - first)
    }

    fun discard(n: Int) {
        head = (head + n) % buf.size
        size -= n
        if (size == 0) head = 0
    }

    /** Sends the contents to a channel until it is empty or the channel stops accepting. */
    fun drainTo(ch: SocketChannel): Int {
        var total = 0
        while (size > 0) {
            val chunk = minOf(size, buf.size - head)
            val n = ch.write(ByteBuffer.wrap(buf, head, chunk))
            if (n <= 0) break
            discard(n)
            total += n
            if (n < chunk) break
        }
        return total
    }
}
