package app.spycheck

import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import app.spycheck.core.Connection
import app.spycheck.core.Level

/** A finished scan, as it is remembered and synchronized. */
data class ScanSummary(val id: String, val at: Long, val device: String, val level: Level, val danger: Int, val review: Int, val flagged: List<String>)

/** One use of the camera or microphone. [app] is what was on the screen, when that is known. */
data class SensorUse(val id: Long, val kind: String, val startedAt: Long, val endedAt: Long?, val app: String?, val screenOff: Boolean)

/** Everything the app remembers, in a database that only this app can read. */
class Records(context: Context) : SQLiteOpenHelper(context, "records.db", null, 1) {
    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            """create table connection (app text, host text, ip text, port int, tcp int, first int, last int, count int,
               up int, down int, screen_off int, blocked int, dest text, primary key (app, dest, port, tcp))""",
        )
        db.execSQL("create table sensor (id integer primary key autoincrement, kind text, started int, ended int, app text, screen_off int)")
        db.execSQL("create table scan (id text primary key, at int, device text, level text, danger int, review int, flagged text)")
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit

    private fun <T> list(sql: String, vararg args: String, read: (Cursor) -> T): List<T> =
        readableDatabase.rawQuery(sql, args).use { c -> buildList { while (c.moveToNext()) add(read(c)) } }

    private inline fun transaction(block: (SQLiteDatabase) -> Unit) {
        val db = writableDatabase
        db.beginTransaction()
        try {
            block(db)
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    // ---- connections, stored by package name because user ids differ between phones ----

    fun saveConnections(rows: Collection<Pair<String, Connection>>) {
        if (rows.isEmpty()) return
        transaction { db ->
            for ((app, c) in rows) {
                val v = ContentValues().apply {
                    put("app", app); put("host", c.host); put("ip", c.ip); put("port", c.port); put("tcp", if (c.tcp) 1 else 0)
                    put("first", c.firstSeen); put("last", c.lastSeen); put("count", c.count); put("up", c.bytesUp); put("down", c.bytesDown)
                    put("screen_off", c.screenOffCount); put("blocked", c.blockedCount); put("dest", c.destination)
                }
                db.insertWithOnConflict("connection", null, v, SQLiteDatabase.CONFLICT_REPLACE)
            }
        }
    }

    fun connections(): List<Pair<String, Connection>> = list("select * from connection order by last desc limit 5000") { c ->
        fun long(name: String) = c.getLong(c.getColumnIndexOrThrow(name))
        fun text(name: String): String? = c.getString(c.getColumnIndexOrThrow(name))
        text("app")!! to Connection(
            uid = -1, host = text("host"), ip = text("ip")!!, port = long("port").toInt(), tcp = long("tcp") == 1L,
            firstSeen = long("first"), lastSeen = long("last"), count = long("count").toInt(), bytesUp = long("up"), bytesDown = long("down"),
            screenOffCount = long("screen_off").toInt(), blockedCount = long("blocked").toInt(),
        )
    }

    fun trimConnections(before: Long) {
        writableDatabase.delete("connection", "last < ?", arrayOf(before.toString()))
    }

    fun clearConnections() {
        writableDatabase.delete("connection", null, null)
    }

    // ---- camera and microphone ----

    fun sensorStarted(kind: String, at: Long, app: String?, screenOff: Boolean): Long =
        writableDatabase.insert("sensor", null, ContentValues().apply { put("kind", kind); put("started", at); put("app", app); put("screen_off", if (screenOff) 1 else 0) })

    fun sensorEnded(id: Long, at: Long) {
        writableDatabase.update("sensor", ContentValues().apply { put("ended", at) }, "id = ?", arrayOf(id.toString()))
    }

    fun sensorUses(): List<SensorUse> = list("select id, kind, started, ended, app, screen_off from sensor order by started desc limit 300") { c ->
        SensorUse(c.getLong(0), c.getString(1), c.getLong(2), if (c.isNull(3)) null else c.getLong(3), c.getString(4), c.getInt(5) == 1)
    }

    fun clearSensorUses() {
        writableDatabase.delete("sensor", null, null)
    }

    // ---- scans ----

    fun saveScan(s: ScanSummary) {
        val v = ContentValues().apply {
            put("id", s.id); put("at", s.at); put("device", s.device); put("level", s.level.name)
            put("danger", s.danger); put("review", s.review); put("flagged", s.flagged.joinToString("\n"))
        }
        writableDatabase.insertWithOnConflict("scan", null, v, SQLiteDatabase.CONFLICT_REPLACE)
    }

    fun deleteScan(id: String) {
        writableDatabase.delete("scan", "id = ?", arrayOf(id))
    }

    fun scans(): List<ScanSummary> = list("select id, at, device, level, danger, review, flagged from scan order by at desc limit $MAX_SCANS") { c ->
        ScanSummary(
            c.getString(0), c.getLong(1), c.getString(2), Level.valueOf(c.getString(3)), c.getInt(4), c.getInt(5),
            c.getString(6).split('\n').filter(String::isNotEmpty),
        )
    }

    fun trimScans() {
        writableDatabase.execSQL("delete from scan where id not in (select id from scan order by at desc limit $MAX_SCANS)")
    }

    private companion object {
        const val MAX_SCANS = 100
    }
}
