package app.spycheck.monitor

import android.content.Context
import android.content.pm.PackageManager
import app.spycheck.Choices
import app.spycheck.Records
import app.spycheck.core.Connection
import app.spycheck.core.ConnectionLog
import app.spycheck.scan.attempt
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/** Whether the connection monitor runs, readable from anywhere in the app. */
object Monitor {
    internal val state = MutableStateFlow(false)
    val running: StateFlow<Boolean> = state

    internal val problem = MutableStateFlow<String?>(null)
    val lastProblem: StateFlow<String?> = problem
}

/** Turns Android user ids into app names. Several packages can share one id. */
class AppNames(private val context: Context) {
    private val pm: PackageManager = context.packageManager
    private val ids = ConcurrentHashMap<Int, String>()
    private val labels = ConcurrentHashMap<String, String>()

    /** The package behind a user id, or "uid:1000" style names for parts of the system. */
    fun packageOf(uid: Int): String = ids.getOrPut(uid) { attempt { pm.getPackagesForUid(uid) }?.minOrNull()?.takeIf { uid >= 10_000 } ?: "uid:$uid" }

    fun uidOf(name: String): Int? =
        if (name.startsWith("uid:")) name.substring(4).toIntOrNull() else attempt { pm.getPackageUid(name, 0) }

    fun label(name: String): String = labels.getOrPut(name) {
        when (name) {
            "uid:-1" -> "Unknown app"
            "uid:0" -> "Android kernel"
            "uid:1000" -> "Android system"
            "uid:1051" -> "Android name lookup (DNS)"
            "uid:1020" -> "Local network discovery"
            "uid:2000" -> "Computer over USB (adb)"
            else -> if (name.startsWith("uid:")) "Android system (${name.substring(4)})"
            else attempt { pm.getApplicationInfo(name, 0).loadLabel(pm).toString() } ?: name
        }
    }

    /** Installs and updates can change names and ids. */
    fun forget() {
        ids.clear()
        labels.clear()
    }
}

/** The connection history: in memory while the monitor runs, and in the database for later. */
class ConnectionHistory(private val records: Records, private val names: AppNames) {
    @Volatile private var log: ConnectionLog? = null
    private val _rows = MutableStateFlow<List<Connection>>(emptyList())
    val rows: StateFlow<List<Connection>> = _rows

    @Synchronized
    fun open(): ConnectionLog = log ?: ConnectionLog(load()).also {
        log = it
        _rows.value = it.snapshot()
    }

    private fun load(): List<Connection> {
        records.trimConnections(System.currentTimeMillis() - KEEP_MS)
        return records.connections().mapNotNull { (app, c) -> names.uidOf(app)?.let { c.copy(uid = it) } }
    }

    /** Files new traffic and returns the rows that changed. */
    fun update(): List<Connection> {
        val log = open()
        val changed = log.update(System.currentTimeMillis())
        if (changed.isNotEmpty()) _rows.value = log.snapshot()
        return changed
    }

    fun save(rows: Collection<Connection>) = records.saveConnections(rows.map { names.packageOf(it.uid) to it })

    @Synchronized
    fun clear() {
        open().clear()
        records.clearConnections()
        _rows.value = emptyList()
    }

    /** Takes rows from a backup for apps that exist on this phone and are not known yet. */
    @Synchronized
    fun restore(rows: List<Pair<String, Connection>>) {
        if (Monitor.running.value) return
        val known = open().snapshot().mapTo(HashSet()) { it.key }
        val fresh = rows.mapNotNull { (app, c) -> names.uidOf(app)?.let { c.copy(uid = it) } }.filter { it.key !in known }
        save(fresh)
        log = null
        open()
    }

    private companion object {
        const val KEEP_MS = 30L * 24 * 3600 * 1000
    }
}

internal fun blockedUids(choices: Choices, names: AppNames): Set<Int> = choices.blocked.value.keys.mapNotNullTo(HashSet()) { names.uidOf(it) }
