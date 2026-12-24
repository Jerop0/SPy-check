package app.spycheck

import android.net.Uri
import android.net.VpnService
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import app.spycheck.core.Level
import app.spycheck.core.Source
import app.spycheck.monitor.Monitor
import app.spycheck.monitor.MonitorService
import app.spycheck.scan.AppScanner
import app.spycheck.scan.DeviceChecks
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Needs an emulator or phone with internet access. */
@RunWith(AndroidJUnit4::class)
class MonitorTest {
    private val app = ApplicationProvider.getApplicationContext<SpyCheckApp>()
    private val graph = app.graph
    private val other = "app.spycheck.test"
    private var last = ""

    /** Loads a page as another app, so that it goes through the monitor. */
    private fun works(): Boolean {
        val answer = app.contentResolver.call(Uri.parse("content://$other.fetch"), "fetch", "https://example.com/", null)
        last = answer?.getString("result") ?: "no answer"
        return last == "200"
    }

    /** What a failure message needs: the last answer, and what the monitor saw of it. */
    private fun state(): String {
        val seen = rows().joinToString { "${it.destination}:${it.port} n=${it.count} blocked=${it.blockedCount} down=${it.bytesDown}" }
        return "Last answer: $last. Blocked now: ${graph.choices.blocked.value.keys}. Monitor saw: $seen"
    }

    private fun rows() = graph.history.rows.value.filter { graph.names.packageOf(it.uid) == other }

    @After
    fun stop() {
        graph.choices.block(other, false)
        MonitorService.stop(app)
        waitFor("monitor to stop") { !Monitor.running.value }
    }

    @Test
    fun trafficIsPassedOnRecordedAndCanBeBlocked() {
        waitFor("internet on the emulator", 60, ::state) { works() }
        shell("appops set ${app.packageName} ACTIVATE_VPN allow")
        ActivityScenario.launch(MainActivity::class.java).use {
            graph.history.clear()
            // As in the app: Android accepts a VPN only after this call. Null means that it is allowed.
            assertNull("VPN permission", VpnService.prepare(app))
            MonitorService.start(app)
            waitFor("monitor to start or fail") { Monitor.running.value || Monitor.lastProblem.value != null }
            assertNull("monitor problem", Monitor.lastProblem.value)

            waitFor("a page through the monitor", 40, ::state) { works() }
            waitFor("the connection, under the right app", 30, ::state) { rows().any { it.host == "example.com" && it.port == 443 && it.bytesDown > 100 } }

            graph.choices.block(other, true)
            waitFor("the block to work") { !works() }
            waitFor("the block in the list", 30, ::state) { rows().any { it.blockedCount > 0 } }
            graph.choices.block(other, false)
            waitFor("the block to end", 30, ::state) { works() }

            MonitorService.stop(app)
            waitFor("monitor to stop") { !Monitor.running.value }
        }
        waitFor("internet without the monitor", 30, ::state) { works() }
        assertTrue("history is saved", graph.records.connections().any { (name, c) -> name == other && c.host == "example.com" })
    }

    @Test
    fun scanReadsEveryAppAndAccusesNobodyOnACleanPhone() {
        val apps = AppScanner(app, graph.indicators).scan()
        assertTrue("found ${apps.size} apps", apps.size > 50)
        assertFalse(apps.any { it.facts.packageName == app.packageName })
        assertEquals(emptyList<String>(), apps.filter { it.level == Level.DANGER }.map { it.facts.packageName })
        assertTrue(apps.any { it.facts.source == Source.SYSTEM && it.facts.certSha1.isNotEmpty() && it.facts.granted.isNotEmpty() })
        // The emulator is driven over adb and has no screen lock. Both must be noticed.
        val open = DeviceChecks(app).run().filter { it.level != Level.OK }.map { it.title }
        assertTrue("$open", "USB debugging is on" in open && "There is no screen lock" in open)
    }
}
