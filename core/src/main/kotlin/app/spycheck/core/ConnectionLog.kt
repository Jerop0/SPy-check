package app.spycheck.core

import app.spycheck.core.net.Flow
import java.net.InetAddress

/** All connections one app made to one destination, added together. */
data class Connection(
    val uid: Int,
    val host: String?,
    val ip: String,
    val port: Int,
    val tcp: Boolean,
    val firstSeen: Long,
    val lastSeen: Long,
    val count: Int,
    val bytesUp: Long,
    val bytesDown: Long,
    val screenOffCount: Int,
    val blockedCount: Int,
) {
    val destination get() = host ?: ip
    val key get() = "$uid|$destination|$port|${if (tcp) "t" else "u"}"
}

/** Groups single flows into [Connection] rows. Safe to call from several threads. */
class ConnectionLog(initial: Collection<Connection> = emptyList(), private val maxRows: Int = 5000) {
    private class Live(val flow: Flow, val screenOff: Boolean) {
        var key: String? = null
        var up = 0L
        var down = 0L
    }

    private val rows = LinkedHashMap<String, Connection>()
    private val live = ArrayList<Live>()
    private val changed = HashSet<String>()

    init {
        initial.forEach { rows[it.key] = it }
    }

    @Synchronized
    fun add(flow: Flow, screenOff: Boolean) {
        live += Live(flow, screenOff)
    }

    /**
     * Moves new traffic into the rows. A flow is only filed once its name is known, or after a
     * short wait, so that one connection does not show up twice (by address and by name).
     * Returns the rows that changed.
     */
    @Synchronized
    fun update(now: Long): List<Connection> {
        changed.clear()
        val it = live.iterator()
        while (it.hasNext()) {
            val l = it.next()
            val f = l.flow
            val closed = f.closed // read before the counters, so the last bytes are not missed
            var key = l.key
            if (key == null) {
                if (f.host == null && !closed && now - f.startedAt < SETTLE_MS) continue
                key = file(l)
                l.key = key
            }
            val up = f.bytesUp
            val down = f.bytesDown
            if (up != l.up || down != l.down) {
                val r = rows[key]
                if (r != null) {
                    rows[key] = r.copy(
                        bytesUp = r.bytesUp + up - l.up, bytesDown = r.bytesDown + down - l.down,
                        lastSeen = maxOf(r.lastSeen, now),
                    )
                    changed += key
                }
                l.up = up
                l.down = down
            }
            if (closed) it.remove()
        }
        trim()
        return changed.mapNotNull { rows[it] }
    }

    private fun file(l: Live): String {
        val f = l.flow
        val ip = f.remote.hostAddress!!.substringBefore('%')
        val fresh = Connection(
            f.uid, f.host, ip, f.remotePort, f.tcp, f.startedAt, f.startedAt, 1, 0, 0,
            if (l.screenOff) 1 else 0, if (f.blocked) 1 else 0,
        )
        val key = fresh.key
        val old = rows[key]
        rows[key] = if (old == null) fresh else old.copy(
            ip = ip, lastSeen = maxOf(old.lastSeen, f.startedAt), count = old.count + 1,
            screenOffCount = old.screenOffCount + fresh.screenOffCount,
            blockedCount = old.blockedCount + fresh.blockedCount,
        )
        changed += key
        return key
    }

    private fun trim() {
        if (rows.size <= maxRows) return
        val inUse = live.mapNotNullTo(HashSet()) { it.key }
        rows.values.filter { it.key !in inUse }.sortedBy { it.lastSeen }
            .take(rows.size - maxRows).forEach { rows.remove(it.key) }
    }

    @Synchronized
    fun snapshot(): List<Connection> = rows.values.toList()

    @Synchronized
    fun clear() {
        rows.clear()
        live.clear()
    }

    private companion object {
        const val SETTLE_MS = 3000L
    }
}

/** Explains what stands out about a destination. */
object ConnectionRules {
    /** Ports that remote-control malware and test tools commonly use by default. */
    private val suspectPorts = setOf(1337, 4444, 4445, 5552, 5555, 6666, 6667, 7771, 8848, 9999, 22222, 31337)

    fun assess(c: Connection, known: Indicators): List<Finding> {
        val out = ArrayList<Finding>()
        val threat = c.host?.let { known.host(it) }
        if (threat != null) {
            out += Finding(
                if (threat.stalkerware) Level.DANGER else Level.REVIEW,
                if (threat.stalkerware) "Known spy app server: ${threat.name}" else "Monitoring app server: ${threat.name}",
                "This address is on a public list for ${threat.name}. Opening its website in a browser also shows up here.",
            )
        } else {
            known.ip(c.ip)?.let {
                out += Finding(
                    Level.REVIEW, "Address once used by ${it.name}",
                    "Server addresses change owners, so this alone is not proof.",
                )
            }
        }
        val local = isLocal(c.ip)
        if (!local && c.tcp && c.port in suspectPorts) out += Finding(
            Level.REVIEW, "Unusual port ${c.port}",
            "Remote-control tools often use this port. Some games and chat apps do too.",
        )
        if (!local && c.host == null && c.tcp && c.port != 443 && c.port != 80 && c.port != 853) out += Finding(
            Level.OK, "No name, only an address", "The app went straight to a numeric address.",
        )
        if (c.tcp && c.port == 80 && !local) out += Finding(
            Level.OK, "Not encrypted", "Others on the same network could read this traffic.",
        )
        return out
    }

    fun isLocal(ip: String): Boolean {
        if (ip.isEmpty() || ip.any { it !in "0123456789abcdefABCDEF:." }) return false
        val a = InetAddress.getByName(ip) // numeric only, so this never does a lookup
        val b = a.address
        return a.isSiteLocalAddress || a.isLoopbackAddress || a.isLinkLocalAddress || a.isMulticastAddress ||
            a.isAnyLocalAddress || (b.size == 16 && b[0].toInt() and 0xfe == 0xfc) ||
            (b.size == 4 && b.all { it == (-1).toByte() })
    }
}
