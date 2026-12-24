package app.spycheck

import android.Manifest
import android.annotation.SuppressLint
import android.app.Application
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import app.spycheck.cloud.Cloud
import app.spycheck.cloud.CloudWorker
import app.spycheck.cloud.Push
import app.spycheck.core.Indicators
import app.spycheck.monitor.AppNames
import app.spycheck.monitor.ConnectionHistory
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

class SpyCheckApp : Application() {
    lateinit var graph: Graph
        private set

    override fun onCreate() {
        super.onCreate()
        graph = Graph(this)
        val manager = getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(NotificationChannel(MONITOR, "Connection monitor", NotificationManager.IMPORTANCE_LOW))
        manager.createNotificationChannel(NotificationChannel(ALERTS, "Warnings", NotificationManager.IMPORTANCE_HIGH))
        manager.createNotificationChannel(NotificationChannel(ACCOUNT, "Account and family", NotificationManager.IMPORTANCE_DEFAULT))
        Push.initialize(this)
        if (graph.cloud.signedIn) CloudWorker.schedule(this)

        val packages = IntentFilter().apply {
            addAction(Intent.ACTION_PACKAGE_ADDED)
            addAction(Intent.ACTION_PACKAGE_REPLACED)
            addAction(Intent.ACTION_PACKAGE_REMOVED)
            addDataScheme("package")
        }
        val onPackages = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                graph.names.forget()
                graph.packagesChanged()
            }
        }
        ContextCompat.registerReceiver(this, onPackages, packages, ContextCompat.RECEIVER_EXPORTED)
    }

    companion object {
        const val MONITOR = "monitor"
        const val ALERTS = "alerts"
        const val ACCOUNT = "account"
    }
}

/** The app's long-lived parts, created once. */
class Graph(val app: Context) {
    val indicators: Indicators by lazy { app.assets.open("ioc.tsv").bufferedReader().use(Indicators::load) }
    val records = Records(app)
    val choices = Choices(app)
    val names = AppNames(app)
    val history = ConnectionHistory(records, names)
    val cloud = Cloud(app, this)

    private val _sensorVersion = MutableStateFlow(0)
    val sensorVersion: StateFlow<Int> = _sensorVersion
    fun sensorsChanged() {
        _sensorVersion.value++
    }

    private val _packageVersion = MutableStateFlow(0)
    val packageVersion: StateFlow<Int> = _packageVersion
    fun packagesChanged() {
        _packageVersion.value++
    }

    @SuppressLint("MissingPermission") // checked in the first line
    fun notify(title: String, body: String, channel: String, id: Int) {
        if (Build.VERSION.SDK_INT >= 33 && ContextCompat.checkSelfPermission(app, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) return
        val open = PendingIntent.getActivity(app, 0, Intent(app, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        val n = NotificationCompat.Builder(app, channel).setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(title).setContentText(body).setStyle(NotificationCompat.BigTextStyle().bigText(body))
            .setContentIntent(open).setAutoCancel(true).build()
        NotificationManagerCompat.from(app).notify(id, n)
    }
}

val Context.graph: Graph get() = (applicationContext as SpyCheckApp).graph
