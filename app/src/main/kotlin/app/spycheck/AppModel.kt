package app.spycheck

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import app.spycheck.cloud.CloudWorker
import app.spycheck.core.AppReport
import app.spycheck.core.Level
import app.spycheck.scan.AppScanner
import app.spycheck.scan.DeviceCheck
import app.spycheck.scan.DeviceChecks
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

/** A scan with the user's own decisions applied. */
data class Result(val at: Long, val apps: List<Judged>, val checks: List<DeviceCheck>) {
    val dangerous = apps.filter { it.level == Level.DANGER }
    val toReview = apps.filter { it.level == Level.REVIEW }
    val openChecks = checks.filter { it.level != Level.OK }
    val level = when {
        dangerous.isNotEmpty() -> Level.DANGER
        toReview.isNotEmpty() || openChecks.isNotEmpty() -> Level.REVIEW
        else -> Level.OK
    }
}

data class Judged(val report: AppReport, val trusted: Boolean) {
    /** Trust settles doubts about an app, but never clears a known spy app. */
    val level = if (trusted && report.known?.stalkerware != true) Level.OK else report.level
    val facts get() = report.facts
}

class AppModel(app: Application) : AndroidViewModel(app) {
    private val graph = app.graph
    private data class Raw(val at: Long, val apps: List<AppReport>, val checks: List<DeviceCheck>)

    private val raw = MutableStateFlow<Raw?>(null)
    private val _scanning = MutableStateFlow(false)
    val scanning: StateFlow<Boolean> = _scanning
    val history = MutableStateFlow<List<ScanSummary>>(emptyList())

    val result: StateFlow<Result?> = combine(raw, graph.choices.trusted) { r, _ ->
        r?.let { Result(it.at, it.apps.map { a -> Judged(a, graph.choices.isTrusted(a.facts)) }, it.checks) }
    }.stateIn(viewModelScope, SharingStarted.Eagerly, null)

    init {
        scan()
        viewModelScope.launch(Dispatchers.IO) { graph.history.open() }
        viewModelScope.launch { graph.packageVersion.collect { if (it > 0) scan() } }
    }

    fun scan() {
        if (_scanning.value) return
        _scanning.value = true
        viewModelScope.launch(Dispatchers.IO) {
            try {
                val now = System.currentTimeMillis()
                val r = Raw(now, AppScanner(graph.app, graph.indicators).scan(), DeviceChecks(graph.app).run())
                raw.value = r
                val judged = Result(now, r.apps.map { Judged(it, graph.choices.isTrusted(it.facts)) }, r.checks)
                graph.records.saveScan(
                    graph.cloud.newScan(
                        now, judged.level, judged.dangerous.size, judged.toReview.size + judged.openChecks.size,
                        (judged.dangerous + judged.toReview).map { it.facts.label } + judged.openChecks.map { it.title },
                    ),
                )
                graph.records.trimScans()
                loadHistory()
                if (graph.cloud.signedIn) CloudWorker.visitSoon(graph.app)
            } finally {
                _scanning.value = false
            }
        }
    }

    fun loadHistory() {
        viewModelScope.launch(Dispatchers.IO) { history.value = graph.records.scans() }
    }
}

/** A plain-text report, for asking someone else for advice. */
fun Result.asText(): String = buildString {
    appendLine("SpyCheck report, ${java.text.DateFormat.getDateTimeInstance().format(at)}")
    appendLine("${android.os.Build.MANUFACTURER} ${android.os.Build.MODEL}, Android ${android.os.Build.VERSION.RELEASE}, security update ${android.os.Build.VERSION.SECURITY_PATCH}")
    appendLine("${apps.size} apps checked, ${dangerous.size} dangerous, ${toReview.size} to review")
    for (a in dangerous + toReview) {
        appendLine()
        appendLine("[${a.level}] ${a.facts.label} (${a.facts.packageName} ${a.facts.versionName})")
        a.facts.certSha1.lastOrNull()?.let { appendLine("  signature $it") }
        for (f in a.report.findings) appendLine("  - ${f.title}")
    }
    appendLine()
    for (c in checks) appendLine("[${c.level}] ${c.title}")
}
