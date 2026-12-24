package app.spycheck.monitor

import android.app.AppOpsManager
import android.app.usage.NetworkStats
import android.app.usage.NetworkStatsManager
import android.content.Context
import android.net.ConnectivityManager
import android.os.Build
import android.os.Process
import app.spycheck.scan.attempt

data class AppData(val app: String, val sent: Long, val received: Long, val sentInBackground: Long)

/** Android's own record of data use, which also covers the time before this app was installed. */
object DataUsage {
    @Suppress("DEPRECATION")
    fun allowed(context: Context): Boolean = attempt {
        val ops = context.getSystemService(AppOpsManager::class.java)
        val op = AppOpsManager.OPSTR_GET_USAGE_STATS
        val mode = if (Build.VERSION.SDK_INT >= 29) ops.unsafeCheckOpNoThrow(op, Process.myUid(), context.packageName)
        else ops.checkOpNoThrow(op, Process.myUid(), context.packageName)
        mode == AppOpsManager.MODE_ALLOWED
    } == true

    @Suppress("DEPRECATION")
    fun last(context: Context, names: AppNames, days: Int): List<AppData> {
        val stats = context.getSystemService(NetworkStatsManager::class.java)
        val end = System.currentTimeMillis()
        val sums = HashMap<String, LongArray>()
        for (network in listOf(ConnectivityManager.TYPE_WIFI, ConnectivityManager.TYPE_MOBILE)) {
            val buckets = try {
                stats.querySummary(network, null, end - days * 86_400_000L, end)
            } catch (_: Exception) { // some phones refuse mobile data without extra permissions
                null
            } ?: continue
            buckets.use {
                val b = NetworkStats.Bucket()
                while (it.hasNextBucket()) {
                    it.getNextBucket(b)
                    val s = sums.getOrPut(label(b.uid, names)) { LongArray(3) }
                    s[0] += b.txBytes
                    s[1] += b.rxBytes
                    if (b.state != NetworkStats.Bucket.STATE_FOREGROUND) s[2] += b.txBytes
                }
            }
        }
        return sums.map { (app, s) -> AppData(app, s[0], s[1], s[2]) }.filter { it.sent + it.received > 0 }.sortedByDescending { it.sent }
    }

    private fun label(uid: Int, names: AppNames) = when (uid) {
        NetworkStats.Bucket.UID_REMOVED -> "Apps that were uninstalled"
        NetworkStats.Bucket.UID_TETHERING -> "Hotspot"
        else -> names.label(names.packageOf(uid))
    }
}
