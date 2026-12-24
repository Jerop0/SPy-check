package app.spycheck.monitor

import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.VpnService
import android.os.Build
import android.os.ParcelFileDescriptor
import android.os.PowerManager
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import android.system.StructPollfd
import android.util.Log
import androidx.core.app.NotificationCompat
import app.spycheck.MainActivity
import app.spycheck.R
import app.spycheck.SpyCheckApp
import app.spycheck.core.Connection
import app.spycheck.core.ConnectionLog
import app.spycheck.core.ConnectionRules
import app.spycheck.core.Level
import app.spycheck.core.net.Flow
import app.spycheck.core.net.ProcNet
import app.spycheck.core.net.Relay
import app.spycheck.core.net.RelayHost
import app.spycheck.core.net.TunDevice
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.nio.channels.DatagramChannel
import java.nio.channels.SocketChannel
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/**
 * A VPN that ends inside the phone. Android hands every app's packets to it; the relay passes
 * them on to the real network and notes who talked to whom. Nothing is sent anywhere else.
 */
class MonitorService : VpnService(), RelayHost {
    private val graph get() = (application as SpyCheckApp).graph
    private val cm by lazy { getSystemService(ConnectivityManager::class.java) }
    private val power by lazy { getSystemService(PowerManager::class.java) }
    private var scope: CoroutineScope? = null
    private var ticker: ScheduledExecutorService? = null
    private var tun: PhoneTun? = null
    private var relay: Relay? = null
    private var sensors: SensorLog? = null
    private lateinit var log: ConnectionLog
    @Volatile private var dns: InetAddress? = null
    @Volatile private var blocked: Set<Int> = emptySet()
    private val unsaved = HashMap<String, Connection>()
    private val warned = HashSet<String>()

    private val onNetwork = object : ConnectivityManager.NetworkCallback() {
        override fun onLinkPropertiesChanged(network: Network, link: LinkProperties) = findDns()
        override fun onCapabilitiesChanged(network: Network, capabilities: NetworkCapabilities) = findDns()
        override fun onLost(network: Network) = findDns()
    }

    /**
     * Looks up the DNS server of the real network. Android 9 names our own VPN as this app's
     * default network, and using that would send every lookup back to ourselves.
     */
    private fun findDns() {
        dns = realNetwork()?.let(cm::getLinkProperties)?.let { bestDns(it.dnsServers) }
        if (dns == null) Log.w(TAG, "no DNS server on the real network")
    }

    @Suppress("DEPRECATION")
    private fun realNetwork(): Network? {
        val active = cm.activeNetwork
        return cm.allNetworks.mapNotNull { n -> cm.getNetworkCapabilities(n)?.let { n to it } }
            .filter { (_, c) -> c.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) && !c.hasTransport(NetworkCapabilities.TRANSPORT_VPN) }
            .maxByOrNull { (n, c) ->
                (if (n == active) 4 else 0) + (if (c.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)) 2 else 0) +
                    (if (c.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)) 1 else 0)
            }?.first
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            shutDown()
            return START_NOT_STICKY
        }
        try {
            val type = if (Build.VERSION.SDK_INT >= 34) ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE else 0
            if (Build.VERSION.SDK_INT >= 29) startForeground(NOTIFICATION, notification(), type) else startForeground(NOTIFICATION, notification())
            if (relay == null) startUp()
        } catch (e: Exception) {
            Log.w(TAG, "could not start", e)
            Monitor.problem.value = "The monitor could not start. Another VPN may be in the way."
            shutDown()
            return START_NOT_STICKY
        }
        return START_STICKY
    }

    private fun startUp() {
        Monitor.problem.value = null
        val link = realNetwork()?.let(cm::getLinkProperties)
        findDns()
        val builder = Builder().setSession(getString(R.string.app_name)).setMtu(MTU)
            .addAddress("10.111.222.1", 30).addRoute("0.0.0.0", 0).addDnsServer(VIRTUAL_DNS)
            .addDisallowedApplication(packageName)
            .setConfigureIntent(openApp())
        if (link?.linkAddresses.orEmpty().any { it.address is Inet6Address && !it.address.isLinkLocalAddress }) {
            builder.addAddress("fd00:111:222::1", 126).addRoute("::", 0)
        }
        if (Build.VERSION.SDK_INT >= 29) builder.setMetered(false) // keeps the real network's own setting
        val fd = builder.establish() ?: throw IllegalStateException("VPN permission is missing")

        val history = graph.history
        log = history.open()
        blocked = blockedUids(graph.choices, graph.names)
        val device = PhoneTun(fd).also { tun = it }
        relay = Relay(device, this, listOf(InetAddress.getByName(VIRTUAL_DNS)), MTU).also {
            it.onInternalError = { e -> Log.e(TAG, "relay error", e) }
            it.start()
        }
        val realNetworks = NetworkRequest.Builder().addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN).build()
        cm.registerNetworkCallback(realNetworks, onNetwork)
        sensors = SensorLog(this, graph.records, graph.names) { graph.sensorsChanged() }.also { it.start() }
        ticker = Executors.newSingleThreadScheduledExecutor().also { it.scheduleWithFixedDelay(::tick, 1, 1, TimeUnit.SECONDS) }
        scope = CoroutineScope(SupervisorJob() + Dispatchers.Default).also { s ->
            s.launch {
                graph.choices.blocked.collect {
                    blocked = blockedUids(graph.choices, graph.names)
                    relay?.recheckBlocked()
                }
            }
        }
        Monitor.state.value = true
    }

    private var ticks = 0

    private fun tick() {
        try {
            for (c in graph.history.update()) {
                unsaved[c.key] = c
                warn(c)
            }
            if (++ticks % 10 == 0) save()
        } catch (e: RuntimeException) {
            Log.e(TAG, "tick failed", e)
        }
    }

    private fun save() {
        graph.history.save(unsaved.values)
        unsaved.clear()
    }

    /** Known spy servers are worth interrupting for; everything else waits in the list. */
    private fun warn(c: Connection) {
        val finding = ConnectionRules.assess(c, graph.indicators).firstOrNull { it.level == Level.DANGER } ?: return
        if (!warned.add("${c.uid}|${finding.title}")) return
        val app = graph.names.label(graph.names.packageOf(c.uid))
        graph.notify(
            title = "$app contacted a spy app server", body = "${c.destination}. ${finding.title}. Open SpyCheck to see what to do.",
            channel = SpyCheckApp.ALERTS, id = finding.title.hashCode(),
        )
    }

    private fun shutDown() {
        Monitor.state.value = false
        scope?.cancel()
        scope = null
        sensors?.stop()
        sensors = null
        if (relay != null) attemptUnregister()
        val r = relay
        val t = tun
        relay = null
        tun = null
        r?.stop()
        t?.wake()
        r?.join(2_000)
        t?.close()
        ticker?.let {
            it.shutdown()
            it.awaitTermination(2, TimeUnit.SECONDS)
            tick()
            save()
        }
        ticker = null
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun attemptUnregister() {
        try {
            cm.unregisterNetworkCallback(onNetwork)
        } catch (_: IllegalArgumentException) { // was never registered
        }
    }

    /** The user turned the VPN off in Settings, or started another one. */
    override fun onRevoke() = shutDown()

    override fun onDestroy() {
        if (relay != null) shutDown()
        super.onDestroy()
    }

    // ---- RelayHost ----

    // This app is excluded from the VPN, so its sockets already use the real network.
    override fun protect(ch: SocketChannel) = true
    override fun protect(ch: DatagramChannel) = true

    override fun ownerUid(proto: Int, local: InetSocketAddress, remote: InetSocketAddress): Int =
        if (Build.VERSION.SDK_INT >= 29) {
            try {
                cm.getConnectionOwnerUid(proto, local, remote)
            } catch (_: SecurityException) {
                -1
            }
        } else {
            ProcNet.ownerUid(proto, local)
        }

    override fun dnsServer(): InetAddress? = dns
    override fun isBlocked(uid: Int): Boolean = uid in blocked
    override fun onFlow(flow: Flow) = log.add(flow, screenOff = !power.isInteractive)

    private fun bestDns(servers: List<InetAddress>): InetAddress? =
        servers.firstOrNull { it is Inet4Address } ?: servers.firstOrNull { !it.isLinkLocalAddress } ?: servers.firstOrNull()

    private fun openApp() = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)

    private fun notification() = NotificationCompat.Builder(this, SpyCheckApp.MONITOR)
        .setSmallIcon(R.drawable.ic_notification)
        .setContentTitle("Watching connections")
        .setContentText("Traffic stays on your phone. Tap to see who your apps talk to.")
        .setOngoing(true)
        .setContentIntent(openApp())
        .addAction(0, "Stop", PendingIntent.getService(this, 1, Intent(this, MonitorService::class.java).setAction(ACTION_STOP), PendingIntent.FLAG_IMMUTABLE))
        .build()

    companion object {
        private const val TAG = "MonitorService"
        private const val ACTION_STOP = "app.spycheck.STOP"
        private const val NOTIFICATION = 1
        private const val MTU = 1500

        /** Where apps send name lookups while the monitor runs. It exists only inside the phone. */
        const val VIRTUAL_DNS = "10.111.222.2"

        /** Call only after [VpnService.prepare] returned null, meaning that the user agreed. */
        fun start(context: Context) {
            context.startForegroundService(Intent(context, MonitorService::class.java))
        }

        fun stop(context: Context) {
            context.startService(Intent(context, MonitorService::class.java).setAction(ACTION_STOP))
        }
    }
}

/** The phone's side of the VPN. Its descriptor never blocks; reads wait in poll(), so stopping never hangs. */
private class PhoneTun(private val pfd: ParcelFileDescriptor) : TunDevice {
    private val fd = pfd.fileDescriptor
    private val pipe = Os.pipe()

    override fun read(buf: ByteArray): Int {
        while (true) {
            try {
                val n = Os.read(fd, buf, 0, buf.size)
                if (n > 0) return n
            } catch (e: ErrnoException) {
                if (e.errno != OsConstants.EAGAIN && e.errno != OsConstants.EINTR) return -1
            }
            val waits = arrayOf(fd, pipe[0]).map { f -> StructPollfd().apply { this.fd = f; events = OsConstants.POLLIN.toShort() } }.toTypedArray()
            try {
                Os.poll(waits, -1)
            } catch (e: ErrnoException) {
                if (e.errno != OsConstants.EINTR) return -1
            }
            if (waits[1].revents.toInt() != 0) return -1
        }
    }

    override fun write(buf: ByteArray, len: Int) {
        try {
            Os.write(fd, buf, 0, len)
        } catch (_: ErrnoException) { // queue full: the packet is lost and gets sent again
        }
    }

    fun wake() {
        try {
            Os.write(pipe[1], byteArrayOf(1), 0, 1)
        } catch (_: ErrnoException) {
        }
    }

    fun close() {
        pfd.close()
        for (p in pipe) try {
            Os.close(p)
        } catch (_: ErrnoException) {
        }
    }
}
