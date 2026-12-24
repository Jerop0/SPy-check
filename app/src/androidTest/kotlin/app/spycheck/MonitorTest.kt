package app.spycheck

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
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Runs on an emulator with internet access. The workflow puts fetch.sh on it. */
@RunWith(AndroidJUnit4::class)
class MonitorTest {
    private val app = ApplicationProvider.getApplicationContext<SpyCheckApp>()
    private val graph = app.graph
    private val shellApp = graph.names.packageOf(2000)

    /** Loads a page as another user id than ours, so that it goes through the monitor. */
    private fun fetch(host: String) = shell("sh /data/local/tmp/fetch.sh $host").trim()

    @After
    fun stop() {
        graph.choices.block(shellApp, false)
        MonitorService.stop(app)
        waitFor("monitor to stop") { !Monitor.running.value }
    }

    @Test
    fun trafficIsPassedOnRecordedAndCanBeBlocked() {
        waitFor("internet on the emulator", 60) { fetch("example.com") == "200" }
        shell("appops set ${app.packageName} ACTIVATE_VPN allow")
        ActivityScenario.launch(MainActivity::class.java).use {
            graph.history.clear()
            MonitorService.start(app)
            waitFor("monitor to start") { Monitor.running.value }
            assertEquals(null, Monitor.lastProblem.value)

            waitFor("a page through the monitor", 40) { fetch("example.com") == "200" }
            waitFor("the connection in the list") { graph.history.rows.value.any { it.host == "example.com" && it.bytesDown > 100 } }
            val row = graph.history.rows.value.first { it.host == "example.com" && it.bytesDown > 100 }
            assertEquals("the right app is named", 2000, row.uid)

            graph.choices.block(shellApp, true)
            waitFor("the block to work") { fetch("example.com") != "200" }
            waitFor("the block in the list") { graph.history.rows.value.any { it.uid == 2000 && it.blockedCount > 0 } }
            graph.choices.block(shellApp, false)
            waitFor("the block to end") { fetch("example.com") == "200" }

            MonitorService.stop(app)
            waitFor("monitor to stop") { !Monitor.running.value }
        }
        waitFor("internet without the monitor") { fetch("example.com") == "200" }
        assertTrue("history is saved", graph.records.connections().any { (name, c) -> name == shellApp && c.host == "example.com" })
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
