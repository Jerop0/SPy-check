package app.spycheck.core

import app.spycheck.core.Access.*
import app.spycheck.core.net.Flow
import java.io.File
import java.net.InetAddress
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class RulesTest {
    private val list = Indicators.load(File("../app/src/main/assets/ioc.tsv").bufferedReader())
    private fun level(a: AppFacts) = RiskEngine.assess(a, list.app(a.packageName, a.certSha1)).level

    @Test
    fun `honest apps are not accused`() {
        val everything = setOf(MICROPHONE, CAMERA, LOCATION, CONTACTS, FILES, PHONE, NEARBY)
        assertEquals(Level.OK, level(AppFacts("com.whatsapp", "WhatsApp", granted = everything)))
        assertEquals(Level.OK, level(AppFacts("com.google.android.apps.maps", "Maps", granted = setOf(LOCATION, BACKGROUND_LOCATION))))
        assertEquals(Level.OK, level(AppFacts("com.truecaller", "Truecaller", granted = setOf(SMS, CALL_LOG, CONTACTS))))
        assertEquals(Level.OK, level(AppFacts("org.game", "Game", source = Source.SIDELOADED)))
        assertEquals(Level.REVIEW, level(AppFacts("com.x8bit.bitwarden", "Bitwarden", accessibilityOn = true)))
        assertEquals(Level.OK, level(AppFacts("com.android.systemui", "System UI", source = Source.SYSTEM, accessibilityOn = true, hasLauncherIcon = false)))
    }

    @Test
    fun `a typical unknown spy app is flagged without being on the list`() {
        val spy = AppFacts(
            "com.sys.svc", "System Service", source = Source.SIDELOADED, hasLauncherIcon = false, accessibilityOn = true,
            granted = setOf(MICROPHONE, LOCATION, BACKGROUND_LOCATION, SMS, CALL_LOG, CONTACTS),
        )
        assertEquals(Level.DANGER, level(spy))
        val quieter = spy.copy(label = "Notes", accessibilityOn = false, granted = setOf(LOCATION))
        assertEquals(Level.REVIEW, level(quieter))
    }

    @Test
    fun `listed apps are matched by package or signature`() {
        assertEquals(Level.DANGER, level(AppFacts("com.thetruth", "Anything")))
        assertEquals(Level.DANGER, level(AppFacts("renamed.app", "Notes", certSha1 = listOf("31a6ececd97cf39bc4126b8745cd94a7c30bf81c"))))
        assertEquals(Level.REVIEW, level(AppFacts("com.microsoft.familysafety", "Family Safety")))
        assertNull(list.app("com.whatsapp", listOf("AA")))
    }

    @Test
    fun `hosts match on whole labels only`() {
        assertEquals("TheTruthSpy", list.host("media.copy9.com")?.name)
        assertNull(list.host("notcopy9.com"))
        for (h in listOf("google.com", "firebaseio.com", "appspot.com", "graph.facebook.com", "github.com", "s3.amazonaws.com"))
            assertNull(list.host(h), h)
    }

    private fun flow(ip: String, port: Int, host: String?, at: Long, id: Long = 1) =
        Flow(id, true, 10001, InetAddress.getByName(ip), port, at, false).also { f ->
            Flow::class.java.getDeclaredField("host").apply { isAccessible = true }.set(f, host)
        }

    private fun Flow.traffic(up: Long, closed: Boolean) {
        Flow::class.java.getDeclaredField("bytesUp").apply { isAccessible = true }.setLong(this, up)
        Flow::class.java.getDeclaredField("closed").apply { isAccessible = true }.setBoolean(this, closed)
    }

    @Test
    fun `connections to one place are added together and never double counted`() {
        val log = ConnectionLog()
        val a = flow("1.2.3.4", 443, "a.com", 1000)
        val b = flow("1.2.3.5", 443, "a.com", 2000, 2)
        log.add(a, screenOff = true)
        log.add(b, screenOff = false)
        a.traffic(100, false)
        log.update(2000)
        a.traffic(150, true)
        b.traffic(7, true)
        log.update(3000)
        assertTrue(log.update(4000).isEmpty())
        val row = log.snapshot().single()
        assertEquals(157, row.bytesUp)
        assertEquals(2, row.count)
        assertEquals(1, row.screenOffCount)
    }

    @Test
    fun `a nameless flow waits before it is filed by address`() {
        val log = ConnectionLog()
        log.add(flow("1.2.3.4", 4444, null, 1000), screenOff = false)
        log.update(2000)
        assertTrue(log.snapshot().isEmpty())
        log.update(5000)
        val row = log.snapshot().single()
        assertEquals("1.2.3.4", row.destination)
        assertEquals(Level.REVIEW, ConnectionRules.assess(row, list).maxOf { it.level })
    }

    @Test
    fun `destination notes`() {
        fun notes(ip: String, port: Int, host: String?) = ConnectionRules.assess(
            Connection(1, host, ip, port, true, 0, 0, 1, 0, 0, 0, 0), list,
        )
        assertEquals(Level.DANGER, assertNotNull(notes("9.9.9.9", 443, "my.copy9.com").firstOrNull()).level)
        assertTrue(notes("9.9.9.9", 443, "example.com").isEmpty())
        assertTrue(notes("192.168.1.10", 5555, null).isEmpty())
        assertTrue(ConnectionRules.isLocal("fd00::1") && ConnectionRules.isLocal("224.0.0.251"))
        assertTrue(!ConnectionRules.isLocal("8.8.8.8") && !ConnectionRules.isLocal("evil.example"))
    }
}
