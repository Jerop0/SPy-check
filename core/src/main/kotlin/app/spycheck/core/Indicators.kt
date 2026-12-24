package app.spycheck.core

import java.io.BufferedReader

/** A match against the public stalkerware list. */
data class KnownThreat(val name: String, val stalkerware: Boolean)

/** Package names, signing certificates, domains and server addresses of known spy apps. */
class Indicators private constructor(
    private val packages: Map<String, KnownThreat>,
    private val certs: Map<String, KnownThreat>,
    private val domains: Map<String, KnownThreat>,
    private val ips: Map<String, KnownThreat>,
) {
    val size get() = packages.size + certs.size + domains.size + ips.size

    fun app(packageName: String, certSha1: Collection<String>): KnownThreat? =
        packages[packageName] ?: certs.values(certSha1)

    private fun Map<String, KnownThreat>.values(keys: Collection<String>) =
        keys.firstNotNullOfOrNull { this[it.uppercase()] }

    /** Matches the host itself or any parent domain on the list. */
    fun host(host: String): KnownThreat? {
        var h = host.lowercase()
        while (true) {
            domains[h]?.let { return it }
            val dot = h.indexOf('.')
            if (dot < 0) return null
            h = h.substring(dot + 1)
        }
    }

    fun ip(ip: String): KnownThreat? = ips[ip]

    companion object {
        fun load(reader: BufferedReader): Indicators {
            val maps = mapOf(
                "pkg" to HashMap<String, KnownThreat>(), "cert" to HashMap(),
                "domain" to HashMap(), "ip" to HashMap(),
            )
            reader.useLines { lines ->
                for (line in lines) {
                    val f = line.split('\t')
                    if (f.size != 4) continue
                    val threat = KnownThreat(f[1], f[0] == "stalkerware")
                    // When both lists name the same value, the stalkerware entry wins.
                    maps[f[2]]?.merge(f[3], threat) { a, b -> if (a.stalkerware) a else b }
                }
            }
            return Indicators(maps["pkg"]!!, maps["cert"]!!, maps["domain"]!!, maps["ip"]!!)
        }
    }
}
