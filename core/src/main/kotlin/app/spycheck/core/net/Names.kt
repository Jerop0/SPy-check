package app.spycheck.core.net

import java.net.InetAddress

/** Reads the parts of a DNS response we need: the name that was asked, and the addresses returned. */
internal object Dns {
    class Answer(val name: String, val addresses: List<InetAddress>)

    fun parseResponse(b: ByteArray, off: Int, len: Int): Answer? = try {
        parse(b, off, off + len)
    } catch (_: IndexOutOfBoundsException) {
        null // truncated or malformed
    }

    private fun parse(b: ByteArray, off: Int, end: Int): Answer? {
        if (end - off < 12 || b.u8(off + 2) and 0x80 == 0) return null
        val questions = b.u16(off + 4)
        val answers = b.u16(off + 6)
        if (questions != 1) return null
        val name = StringBuilder()
        var i = off + 12
        while (true) {
            val n = b.u8(i)
            if (n == 0) break
            if (n and 0xc0 != 0) return null
            if (name.isNotEmpty()) name.append('.')
            for (k in 1..n) name.append((b.u8(i + k)).toChar())
            i += n + 1
            if (i >= end) return null
        }
        i += 5
        val out = ArrayList<InetAddress>()
        repeat(answers) {
            while (true) { // skip the owner name
                if (i >= end) return finish(name, out)
                val n = b.u8(i)
                if (n and 0xc0 == 0xc0) {
                    i += 2
                    break
                }
                i += n + 1
                if (n == 0) break
            }
            if (i + 10 > end) return finish(name, out)
            val type = b.u16(i)
            val rdLen = b.u16(i + 8)
            i += 10
            if (i + rdLen > end) return finish(name, out)
            if ((type == 1 && rdLen == 4) || (type == 28 && rdLen == 16)) {
                out += InetAddress.getByAddress(b.copyOfRange(i, i + rdLen))
            }
            i += rdLen
        }
        return finish(name, out)
    }

    private fun finish(name: CharSequence, out: List<InetAddress>): Answer? {
        val n = Hostname.clean(name.toString()) ?: return null
        return Answer(n, out)
    }
}

/** Reads the server name an app announces when it opens a TLS or plain HTTP connection. */
internal object ServerName {
    fun sniff(b: ByteArray, off: Int, len: Int): String? = try {
        if (len > 5 && b.u8(off) == 0x16 && b.u8(off + 1) == 3) tls(b, off, off + len) else http(b, off, len)
    } catch (_: IndexOutOfBoundsException) {
        null
    }

    /** True while [b] is the start of a TLS hello that has not fully arrived. */
    fun needsMore(b: ByteArray): Boolean =
        b.size < 5 || (b.u8(0) == 0x16 && b.u8(1) == 3 && b.size < minOf(5 + b.u16(3), 8192))

    private fun tls(b: ByteArray, off: Int, end: Int): String? {
        var i = off + 5
        if (b.u8(i) != 1) return null // not a ClientHello
        i += 4 + 2 + 32
        i += 1 + b.u8(i) // session id
        i += 2 + b.u16(i) // cipher suites
        i += 1 + b.u8(i) // compression
        val extEnd = minOf(end, i + 2 + b.u16(i))
        i += 2
        while (i + 4 <= extEnd) {
            val type = b.u16(i)
            val n = b.u16(i + 2)
            i += 4
            if (type == 0) {
                val nameLen = b.u16(i + 3)
                if (b.u8(i + 2) != 0 || i + 5 + nameLen > end) return null
                return Hostname.clean(String(b, i + 5, nameLen, Charsets.ISO_8859_1))
            }
            i += n
        }
        return null
    }

    private val methods = listOf("GET ", "POST ", "HEAD ", "PUT ", "OPTIONS ", "DELETE ", "PATCH ", "CONNECT ")

    private fun http(b: ByteArray, off: Int, len: Int): String? {
        val text = String(b, off, minOf(len, 2048), Charsets.ISO_8859_1)
        if (methods.none { text.startsWith(it) }) return null
        val at = text.indexOf("\r\nhost:", ignoreCase = true)
        if (at < 0) return null
        val eol = text.indexOf("\r\n", at + 7)
        if (eol < 0) return null
        return Hostname.clean(text.substring(at + 7, eol).trim().substringBefore(':'))
    }
}

internal object Hostname {
    /** Names come from the network, so only plain host characters are let through to the UI. */
    fun clean(raw: String): String? {
        val n = raw.lowercase().trimEnd('.')
        if (n.isEmpty() || n.length > 253) return null
        if (!n.all { it in 'a'..'z' || it in '0'..'9' || it == '-' || it == '.' || it == '_' }) return null
        return n
    }
}
