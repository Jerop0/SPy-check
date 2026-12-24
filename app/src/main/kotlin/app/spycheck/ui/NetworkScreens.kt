package app.spycheck.ui

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.net.VpnService
import android.os.Build
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.spycheck.AppModel
import app.spycheck.core.Connection
import app.spycheck.core.ConnectionRules
import app.spycheck.core.Finding
import app.spycheck.core.Level
import app.spycheck.graph
import app.spycheck.monitor.AppData
import app.spycheck.monitor.DataUsage
import app.spycheck.monitor.Monitor
import app.spycheck.monitor.MonitorService
import app.spycheck.scan.attempt
import app.spycheck.scan.openFirst
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

private class Noted(val connection: Connection, val findings: List<Finding>) {
    val level = findings.maxOfOrNull { it.level } ?: Level.OK

    /** Our own internal address would only worry people, so it is named for what it does. */
    val isLookup = connection.ip == MonitorService.VIRTUAL_DNS
    val name = if (isLookup) "Name lookups (DNS)" else connection.destination
}

private class Talker(val app: String, val label: String, val rows: List<Noted>) {
    val level = rows.maxOf { it.level }
    val last = rows.maxOf { it.connection.lastSeen }
}

private fun note(context: Context, rows: List<Connection>) = rows.map { Noted(it, ConnectionRules.assess(it, context.graph.indicators)) }

@Composable
fun NetworkScreen(open: (String) -> Unit) {
    val context = LocalContext.current
    val graph = context.graph
    val running by Monitor.running.collectAsStateWithLifecycle()
    val rows by graph.history.rows.collectAsStateWithLifecycle()
    var query by rememberSaveable { mutableStateOf("") }
    var confirmClear by remember { mutableStateOf(false) }
    val talkers by produceState(emptyList<Talker>(), rows) {
        value = withContext(Dispatchers.Default) {
            rows.groupBy { graph.names.packageOf(it.uid) }
                .map { (app, list) -> Talker(app, graph.names.label(app), note(context, list)) }
                .sortedWith(compareByDescending<Talker> { it.level }.thenByDescending { it.last })
        }
    }
    val q = query.trim()
    val shown = if (q.isEmpty()) talkers else talkers.filter { t -> t.label.contains(q, true) || t.rows.any { it.name.contains(q, true) } }

    Page("Connections") {
        item { MonitorPanel(running) }
        if (talkers.isNotEmpty()) item { OutlinedTextField(query, { query = it }, Modifier.fillMaxWidth().padding(horizontal = edge, vertical = 8.dp), label = { Text("Search apps or servers") }, singleLine = true) }
        if (talkers.isEmpty()) item {
            Soft(if (running) "Nothing yet. Use your phone as usual and come back." else "Turn on the monitor to see which apps go online, and where.", Modifier.padding(edge))
        }
        items(shown, key = { it.app }) { t ->
            val top = t.rows.filter { it.level == t.level }.maxBy { it.connection.lastSeen }
            Line(
                t.label,
                when (t.level) {
                    Level.OK -> {
                        val servers = t.rows.filter { !it.isLookup }
                        if (servers.isEmpty()) "Only name lookups so far" else many(servers.size, "server") + ", latest " + servers.maxBy { it.connection.lastSeen }.name
                    }
                    else -> top.findings.first { it.level == t.level }.title
                },
                t.level, app = t.app, end = ago(t.last), onClick = { open("net/${t.app}") },
            )
        }
        if (talkers.isNotEmpty()) item { TextButton({ confirmClear = true }, Modifier.padding(horizontal = 8.dp, vertical = 12.dp)) { Text("Clear this list") } }
    }
    if (confirmClear) Confirm("Clear all connections?", "The list on this phone is deleted. New connections keep being added while the monitor is on.", "Clear", { confirmClear = false }) { graph.history.clear() }
}

@Composable
private fun MonitorPanel(running: Boolean) {
    val context = LocalContext.current
    val problem by Monitor.lastProblem.collectAsStateWithLifecycle()
    var refused by remember { mutableStateOf(false) }
    val askVpn = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        if (it.resultCode == Activity.RESULT_OK) MonitorService.start(context) else refused = true
    }
    fun start() {
        refused = false
        val question = attempt { VpnService.prepare(context) }
        if (question != null) askVpn.launch(question) else MonitorService.start(context)
    }
    // The monitor also works without notifications, so the answer does not matter.
    val askNotify = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { start() }

    Panel(if (running) Level.OK else null) {
        Text(if (running) "The monitor is on" else "The monitor is off", style = MaterialTheme.typography.titleLarge)
        Soft("It uses Android's VPN feature to see where apps connect. Traffic goes straight on to its destination and never to us. The content of encrypted traffic stays unreadable. No other VPN can run at the same time.")
        if (!running) {
            Main("Turn on") { if (Build.VERSION.SDK_INT >= 33) askNotify.launch(Manifest.permission.POST_NOTIFICATIONS) else start() }
            val trouble = if (refused) "Android needs your permission for the VPN. If no question appeared, another VPN may be set to always on." else problem
            if (trouble != null) Text(trouble, color = Level.REVIEW.color(), style = MaterialTheme.typography.bodyMedium)
        } else {
            Second("Turn off") { MonitorService.stop(context) }
        }
    }
}

/** All connections of one app. */
@Composable
fun AppConnectionsScreen(app: String, open: (String) -> Unit, back: () -> Unit) {
    val context = LocalContext.current
    val graph = context.graph
    val all by graph.history.rows.collectAsStateWithLifecycle()
    val installed = app.startsWith("uid:").not()
    val rows = remember(all) {
        note(context, all.filter { graph.names.packageOf(it.uid) == app }).sortedWith(compareByDescending<Noted> { it.level }.thenByDescending { it.connection.lastSeen })
    }
    Page(graph.names.label(app), back) {
        item {
            Column(Modifier.padding(horizontal = edge), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Soft(if (rows.isEmpty()) "No connections seen. Only connections made while the monitor is on are listed." else many(rows.count { !it.isLookup }, "server") + ". Sent ${context.size(rows.sumOf { it.connection.bytesUp })}, received ${context.size(rows.sumOf { it.connection.bytesDown })}.")
                if (installed) Second("About this app") { open("app/$app") }
            }
        }
        items(rows, key = { it.connection.key }) { n ->
            val c = n.connection
            val facts = buildList {
                add("${many(c.count, "connection")}, last ${ago(c.lastSeen)}")
                add("sent ${context.size(c.bytesUp)}, received ${context.size(c.bytesDown)}")
                if (c.screenOffCount > 0) add("${c.screenOffCount} with the screen off")
                if (c.blockedCount > 0) add("${c.blockedCount} blocked")
                add(if (n.isLookup) "asks which address belongs to a name" else if (ConnectionRules.isLocal(c.ip)) "in your own network" else "${c.ip} port ${c.port} ${if (c.tcp) "TCP" else "UDP"}")
            }
            Line(n.name, facts.joinToString("\n"), n.level) {
                for (f in n.findings) Text("${f.title}. ${f.detail}", Modifier.padding(top = 4.dp), style = MaterialTheme.typography.bodyMedium, color = f.level.color())
            }
        }
    }
}

/** Camera and microphone use, data use, and past checks. */
@Composable
fun RecordsScreen(model: AppModel) {
    val context = LocalContext.current
    val graph = context.graph
    val running by Monitor.running.collectAsStateWithLifecycle()
    val version by graph.sensorVersion.collectAsStateWithLifecycle()
    val history by model.history.collectAsStateWithLifecycle()
    var allowed by remember { mutableStateOf(DataUsage.allowed(context)) }
    LifecycleResumeEffect(Unit) {
        allowed = DataUsage.allowed(context)
        onPauseOrDispose { }
    }
    val uses by produceState(emptyList<app.spycheck.SensorUse>(), version, running) { value = withContext(Dispatchers.IO) { graph.records.sensorUses() } }
    val data by produceState<List<AppData>?>(null, allowed) { value = if (allowed) withContext(Dispatchers.IO) { DataUsage.last(context, graph.names, 7) } else null }

    Page("Records") {
        section("Camera and microphone", "Logged while the connection monitor is on.")
        if (uses.isEmpty()) item { Soft(if (running) "No use seen since you turned the monitor on." else "The monitor is off, so nothing is logged.", Modifier.padding(horizontal = edge)) }
        items(uses.take(40), key = { "use-${it.id}" }) { u ->
            val length = u.endedAt?.let { ((it - u.startedAt) / 1000).coerceAtLeast(1) }
            Line(
                if (u.kind == "camera") "Camera" else "Microphone",
                listOfNotNull(
                    context.moment(u.startedAt),
                    when {
                        length == null -> if (running) "still on" else null
                        length < 90 -> "$length seconds"
                        else -> "${length / 60} minutes"
                    },
                    if (u.screenOff) "The screen was off" else u.app?.let { "$it was on the screen" },
                ).joinToString("\n"),
                if (u.screenOff) Level.REVIEW else Level.OK,
            )
        }
        section("Data use in the last 7 days", "From Android's own records, so it also covers the time before you installed SpyCheck.")
        val d = data
        if (!allowed) item {
            Column(Modifier.padding(horizontal = edge), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Soft("Allow usage access for SpyCheck to see how much each app sent. It also lets the log above name the app on the screen.")
                Second("Allow usage access") { context.openFirst(listOf(Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS))) }
            }
        } else if (d != null && d.isEmpty()) item { Soft("No data use recorded.", Modifier.padding(horizontal = edge)) }
        items(d.orEmpty().take(30), key = { "data-${it.app}" }) {
            Line(it.app, "Received ${context.size(it.received)}. ${context.size(it.sentInBackground)} sent while you were not using it.", end = "${context.size(it.sent)} sent")
        }
        section("Past checks")
        items(history, key = { "scan-${it.id}" }) { s ->
            Line("${context.moment(s.at)}, ${s.device}", if (s.flagged.isEmpty()) "Nothing found" else s.flagged.joinToString(", "), s.level)
        }
    }
}

@Composable
fun Confirm(title: String, text: String, yes: String, close: () -> Unit, act: () -> Unit) = AlertDialog(
    onDismissRequest = close,
    title = { Text(title) },
    text = { Text(text) },
    confirmButton = {
        TextButton({
            close()
            act()
        }) { Text(yes) }
    },
    dismissButton = { TextButton(close) { Text("Keep") } },
)
