package app.spycheck

import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.work.testing.WorkManagerTestInitHelper
import app.spycheck.cloud.ApiException
import app.spycheck.core.Level
import app.spycheck.core.cloud.Vault
import java.net.URL
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/** The app against the real server and database, which the workflow runs next to the emulator. */
@RunWith(AndroidJUnit4::class)
class CloudFlowTest {
    private val app = ApplicationProvider.getApplicationContext<SpyCheckApp>()
    private val graph = app.graph
    private val cloud = graph.cloud

    /** Reads the newest message to [email] from the test mailbox. */
    private fun codeFor(email: String): String {
        var code: String? = null
        waitFor("mail to $email") {
            val found = JSONObject(URL("http://10.0.2.2:8025/api/v1/search?query=to:$email").readText()).getJSONArray("messages")
            code = (0 until found.length()).firstNotNullOfOrNull { i ->
                Regex("\\b\\d{6}\\b").find(found.getJSONObject(i).let { it.getString("Subject") + " " + it.getString("Snippet") })?.value
            }
            code != null
        }
        return code!!
    }

    @Test
    fun accountBackupSyncFamilyAndDeletion() {
        assumeTrue("built without a server", cloud.available)
        WorkManagerTestInitHelper.initializeTestWorkManager(app) // no background visits in between
        if (cloud.signedIn) cloud.logout()
        val email = "phone${System.currentTimeMillis()}@example.com"
        val password = "correct horse battery"

        cloud.register(email, password, "Test")
        val refused = assertThrows(ApiException::class.java) { cloud.verify(email, password + "x", codeFor(email)) }
        assertEquals("bad_code", refused.code)
        cloud.verify(email, password, codeFor(email))
        assertEquals(email, cloud.refresh().email)

        // Back up, sign out, sign in as on a new phone, and get everything back.
        val code = cloud.createVault().readableCode
        graph.choices.set("trusted", "com.example.trusted", "SIGNATURE")
        graph.records.saveScan(cloud.newScan(1_700_000_000_000, Level.REVIEW, 0, 1, listOf("Something")))
        cloud.backUp()
        cloud.sync()
        cloud.logout()
        assertFalse(cloud.signedIn)
        graph.choices.set("trusted", "com.example.trusted", null)
        cloud.login(email, password)
        assertNull("the code does not come from the server", cloud.vault)
        assertFalse("a wrong code is refused", cloud.enterCode(Vault.create().code))
        assertTrue(cloud.enterCode(code.lowercase()))
        cloud.restore(cloud.backups().single().id)
        assertEquals("SIGNATURE", graph.choices.trusted.value["com.example.trusted"])
        graph.choices.set("trusted", "com.example.trusted", null)
        cloud.sync() // a fresh phone takes what the server has
        assertEquals("SIGNATURE", graph.choices.trusted.value["com.example.trusted"])
        graph.choices.set("trusted", "com.example.trusted", null)
        cloud.sync() // now it is a real deletion
        cloud.sync()
        assertNull(graph.choices.trusted.value["com.example.trusted"])

        cloud.createFamily("Home")
        cloud.setSharing(true)
        val invitation = cloud.invite(null, helper = true)
        assertEquals(12, invitation.code.length)
        cloud.reportStatus()
        val family = cloud.family()!!
        assertEquals("owner", family.role)
        assertEquals(1, family.invites.size)
        assertEquals(1, family.members.single().devices.size)
        assertTrue(cloud.claims().isEmpty())
        assertTrue("the second sign-in is reported", cloud.notices().any { it.type == "login" })
        assertTrue(cloud.sessions().single().current)
        assertTrue("the background visit works", cloud.visit())

        cloud.deleteAccount(password)
        assertFalse(cloud.signedIn)
        assertEquals("bad_login", assertThrows(ApiException::class.java) { cloud.login(email, password) }.code)
    }
}
