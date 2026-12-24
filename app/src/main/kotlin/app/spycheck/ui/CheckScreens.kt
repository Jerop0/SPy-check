package app.spycheck.ui

import android.content.Intent
import android.net.Uri
import android.provider.Settings
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.spycheck.AppModel
import app.spycheck.Judged
import app.spycheck.Result
import app.spycheck.asText
import app.spycheck.core.Level
import app.spycheck.core.Source
import app.spycheck.graph
import app.spycheck.scan.manualChecks
import app.spycheck.scan.openFirst

@Composable
fun CheckScreen(model: AppModel, open: (String) -> Unit) {
    val context = LocalContext.current
    val scanning by model.scanning.collectAsStateWithLifecycle()
    val result by model.result.collectAsStateWithLifecycle()
    val r = result
    Page("SpyCheck") {
        item { Verdict(r, scanning, model::scan) }
        if (r != null) {
            if (r.dangerous.isNotEmpty()) item { BeforeYouRemove() }
            val flagged = r.dangerous + r.toReview
            if (flagged.isNotEmpty()) {
                section("Apps to look at")
                items(flagged.take(6), key = { "app-" + it.facts.packageName }) { AppLine(it, open) }
                if (flagged.size > 6) item { TextButton({ open("apps") }, Modifier.padding(horizontal = 8.dp)) { Text("Show all ${flagged.size}") } }
            }
            section("Your phone")
            items(r.checks, key = { "check-" + it.title }) { c ->
                Line(c.title, c.detail, c.level) {
                    if (c.settings != null) TextButton({ context.openFirst(listOf(c.settings, Intent(Settings.ACTION_SETTINGS))) }) { Text("Open settings") }
                }
            }
            section("Check these yourself", "No app can look here. Accounts are hacked much more often than phones.")
            items(manualChecks(), key = { "manual-" + it.title }) { m ->
                Line(m.title, m.detail) { TextButton({ context.openFirst(m.intents) }) { Text(m.button) } }
            }
            item {
                Column(Modifier.padding(horizontal = edge, vertical = 24.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
                    Second("Share this report") {
                        val send = Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, r.asText())
                        context.openFirst(listOf(Intent.createChooser(send, "Share report")))
                    }
                    Soft("A clean result is a good sign, not a guarantee. Rare, very advanced spyware can hide from every app. The check runs on your phone and sends your app list to nobody.")
                    Soft("The list of ${context.graph.indicators.size} spy app traces comes from Echap's stalkerware-indicators (CC BY 4.0).")
                }
            }
        }
    }
}

@Composable
private fun Verdict(r: Result?, scanning: Boolean, scan: () -> Unit) = Panel(r?.level) {
    if (r == null) {
        Row(horizontalArrangement = Arrangement.spacedBy(14.dp), verticalAlignment = Alignment.CenterVertically) {
            CircularProgressIndicator(Modifier.size(28.dp))
            Text("Checking your phone", style = MaterialTheme.typography.titleLarge)
        }
        return@Panel
    }
    val doubts = r.toReview.size + r.openChecks.size
    Text(
        when (r.level) {
            Level.DANGER -> if (r.dangerous.size == 1) "1 app looks dangerous" else "${r.dangerous.size} apps look dangerous"
            Level.REVIEW -> "No spy app found, ${many(doubts, "thing")} to review"
            Level.OK -> "No signs of spying found"
        },
        style = MaterialTheme.typography.headlineMedium, color = r.level.color(),
    )
    Soft("${r.apps.size} apps and ${r.checks.size} settings checked ${ago(r.at)}.")
    Main(if (scanning) "Checking" else "Check again", enabled = !scanning, onClick = scan)
}

@Composable
private fun BeforeYouRemove() {
    val context = LocalContext.current
    Panel {
        Text("Before you remove anything", style = MaterialTheme.typography.titleMedium)
        Soft("Did someone you know put this on your phone? They may notice when it stops working. If that could put you in danger, get advice first, from a phone they cannot see.")
        Second("Find help near you") { context.openFirst(listOf(Intent(Intent.ACTION_VIEW, Uri.parse("https://stopstalkerware.org/resources/")))) }
    }
}

@Composable
fun AppLine(a: Judged, open: (String) -> Unit) = Line(
    a.facts.label,
    when {
        a.level != Level.OK -> a.report.findings.take(2).joinToString(". ") { it.title }
        a.trusted -> "You trust this app"
        a.facts.source == Source.SYSTEM -> "Came with the phone"
        else -> a.report.findings.firstOrNull()?.title ?: "Nothing unusual"
    },
    level = a.level, app = a.facts.packageName, onClick = { open("app/" + a.facts.packageName) },
)

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun AppsScreen(model: AppModel, open: (String) -> Unit) {
    val result by model.result.collectAsStateWithLifecycle()
    var filter by rememberSaveable { mutableStateOf("yours") }
    var query by rememberSaveable { mutableStateOf("") }
    val all = result?.apps.orEmpty()
    val shown = all.filter {
        when (filter) {
            "flagged" -> it.level != Level.OK
            "yours" -> it.facts.source != Source.SYSTEM || it.level != Level.OK
            else -> true
        } && (query.isBlank() || it.facts.label.contains(query.trim(), true) || it.facts.packageName.contains(query.trim(), true))
    }
    Page("Apps") {
        item {
            Column(Modifier.padding(horizontal = edge), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(query, { query = it }, Modifier.fillMaxWidth(), label = { Text("Search apps") }, singleLine = true)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    for ((id, name) in listOf("flagged" to "To review", "yours" to "Added later", "all" to "All apps")) {
                        FilterChip(filter == id, { filter = id }, { Text(name) })
                    }
                }
            }
        }
        if (result != null && shown.isEmpty()) item { Soft(if (query.isBlank()) "No app needs a review." else "No app matches \"$query\".", Modifier.padding(edge)) }
        items(shown, key = { it.facts.packageName }) { AppLine(it, open) }
    }
}

@Composable
fun AppScreen(model: AppModel, name: String, open: (String) -> Unit, back: () -> Unit) {
    val context = LocalContext.current
    val result by model.result.collectAsStateWithLifecycle()
    val blocked by context.graph.choices.blocked.collectAsStateWithLifecycle()
    val app = result?.apps?.find { it.facts.packageName == name }
    if (app == null) {
        Page(context.graph.names.label(name), back) { item { Soft("This app is no longer installed.", Modifier.padding(edge)) } }
        return
    }
    val f = app.facts
    val settings = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", name, null))
    Page(f.label, back) {
        item {
            Panel(app.level) {
                Text(
                    when (app.level) {
                        Level.DANGER -> "Looks dangerous"
                        Level.REVIEW -> "Do you know this app?"
                        Level.OK -> if (app.trusted) "You trust this app" else "Nothing suspicious"
                    },
                    style = MaterialTheme.typography.titleLarge, color = app.level.color(),
                )
                Soft(
                    when (f.source) {
                        Source.SYSTEM -> "It came with the phone."
                        Source.STORE -> "Installed from ${f.installerName} on ${context.date(f.installedAt)}."
                        Source.SIDELOADED -> "Installed from a file${f.installerName?.let { " by $it" }.orEmpty()} on ${context.date(f.installedAt)}, not from an app store."
                    },
                )
                if (f.source != Source.SYSTEM) {
                    if (f.deviceAdmin) Soft("First switch off its device administrator access, otherwise Android refuses to uninstall it.")
                    Main("Uninstall") { context.openFirst(listOf(Intent(Intent.ACTION_DELETE, Uri.fromParts("package", name, null)))) }
                }
                Second("Permissions and settings") { context.openFirst(listOf(settings)) }
            }
        }
        if (app.report.findings.isNotEmpty()) {
            section("What we noticed")
            items(app.report.findings) { Line(it.title, it.detail, it.level) }
        }
        section("What it may use")
        item { Soft(if (f.granted.isEmpty()) "No sensitive permissions." else f.granted.sorted().joinToString(", ") { it.label } + ".", Modifier.padding(horizontal = edge)) }
        section("Your decision")
        if (app.report.known?.stalkerware != true && (app.trusted || app.report.level != Level.OK)) item {
            Toggle("I trust this app", "It no longer counts as something to review.", app.trusted) { context.graph.choices.trust(f, it) }
        }
        if (f.usesInternet && f.uid >= 10_000) item {
            Toggle("Block its internet", "Works while the connection monitor is on.", name in blocked) { context.graph.choices.block(name, it) }
        }
        item { Line("Its connections", "See which servers it contacted.", onClick = { open("net/" + context.graph.names.packageOf(f.uid)) }) }
        section("Details")
        item { Soft("$name\nVersion ${f.versionName}\nUpdated ${context.date(f.updatedAt)}\nSignature ${f.certSha1.lastOrNull() ?: "unknown"}", Modifier.padding(horizontal = edge)) }
    }
}
