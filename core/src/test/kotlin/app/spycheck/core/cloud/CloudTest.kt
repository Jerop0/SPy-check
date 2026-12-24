package app.spycheck.core.cloud

import java.security.GeneralSecurityException
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class CloudTest {
    @Test
    fun `a recovery code opens the same data on another phone`() {
        val a = Vault.create()
        val b = assertNotNull(Vault.fromCode(" " + a.readableCode.lowercase().replace('-', ' ')))
        assertEquals(a.keyId, b.keyId)
        assertTrue(a.keyId.matches(Regex("[0-9a-f]{16}")))
        assertContentEquals("hello".toByteArray(), b.open(a.seal("hello".toByteArray(), "backup"), "backup"))
        assertEquals(a.itemId("trusted", "x"), b.itemId("trusted", "x"))
        assertNotEquals(a.itemId("trusted", "x"), a.itemId("blocked", "x"))
    }

    @Test
    fun `typing mistakes in the code are noticed`() {
        val code = Vault.create().code
        for (i in code.indices) {
            val wrong = code.replaceRange(i, i + 1, if (code[i] == 'A') "B" else "A")
            assertNull(Vault.fromCode(wrong), "position $i")
        }
        assertNull(Vault.fromCode(code.dropLast(1)))
        assertNull(Vault.fromCode(""))
    }

    @Test
    fun `changed, swapped or foreign data is refused`() {
        val v = Vault.create()
        val sealed = v.seal(ByteArray(100), "backup")
        assertFailsWith<GeneralSecurityException> { v.open(sealed, "sync") }
        assertFailsWith<GeneralSecurityException> { Vault.create().open(sealed, "backup") }
        assertFailsWith<GeneralSecurityException> { v.open(sealed.replaceRange(30, 31, if (sealed[30] == 'A') "B" else "A"), "backup") }
        assertFailsWith<GeneralSecurityException> { v.open("AAAA", "backup") }
        assertFailsWith<GeneralSecurityException> { v.open("?", "backup") }
    }

    /** Behaves like POST /v1/sync on the server. */
    private class Server(val page: Int = 500) {
        val rows = LinkedHashMap<String, Remote>()
        var seq = 0L

        fun handle(since: Long, changes: List<Change>): SyncReply {
            val applied = ArrayList<Applied>()
            for (c in changes) {
                if ((rows[c.id]?.seq ?: 0) > c.base) continue
                rows[c.id] = Remote(c.collection, c.id, ++seq, c.data)
                applied += Applied(c.id, seq)
            }
            val newer = rows.values.filter { it.seq > since }.sortedBy { it.seq }
            return SyncReply(newer.take(page).lastOrNull()?.seq ?: since, newer.size > page, applied, newer.take(page))
        }
    }

    private class Phone(vault: Vault, server: Server) {
        val data = HashMap<ItemKey, String>()
        val state = SyncState()
        private val engine = SyncEngine(vault, server::handle)

        fun sync() {
            for ((k, v) in engine.run(data, state)) if (v == null) data.remove(k) else data[k] = v
        }
    }

    private fun key(i: Int) = ItemKey("trusted", "app$i")

    @Test
    fun `edits, deletions and conflicts reach every phone`() {
        val vault = Vault.create()
        val server = Server()
        val a = Phone(vault, server)
        val b = Phone(vault, server)
        a.data[key(1)] = "one"
        a.data[key(2)] = "two"
        a.sync()
        b.sync()
        assertEquals(a.data, b.data)
        b.data.remove(key(1))
        b.data[key(2)] = "from b"
        a.data[key(2)] = "from a"
        b.sync()
        a.sync()
        assertEquals(mapOf(key(2) to "from b"), a.data.toMap())
        assertTrue(server.rows.values.none { it.data?.contains("one") == true })
    }

    @Test
    fun `a deleted item can be added again, also on a phone that never saw it`() {
        val vault = Vault.create()
        val server = Server()
        val a = Phone(vault, server)
        val b = Phone(vault, server)
        a.data[key(1)] = "old"
        a.sync()
        a.data.remove(key(1))
        a.sync()
        a.data[key(1)] = "new"
        a.sync()
        assertEquals("new", a.data[key(1)])
        a.data.remove(key(1))
        a.sync()
        b.sync()
        b.data[key(1)] = "from b"
        b.sync()
        a.sync()
        assertEquals("from b", a.data[key(1)])
    }

    @Test
    fun `phones always end up equal after random edits`() {
        val r = Random(5)
        val vault = Vault.create()
        val server = Server(page = 7)
        val phones = List(3) { Phone(vault, server) }
        repeat(300) {
            val p = phones[r.nextInt(3)]
            repeat(r.nextInt(6)) {
                val k = key(r.nextInt(40))
                if (r.nextInt(3) == 0) p.data.remove(k) else p.data[k] = "v${r.nextInt(1000)}"
            }
            if (r.nextBoolean()) p.sync()
        }
        repeat(2) { phones.forEach { it.sync() } }
        assertEquals(phones[0].data, phones[1].data)
        assertEquals(phones[0].data, phones[2].data)
    }

    @Test
    fun `more items than fit in one request`() {
        val vault = Vault.create()
        val server = Server()
        val a = Phone(vault, server)
        for (i in 0 until 1234) a.data[key(i)] = "v$i"
        a.sync()
        val b = Phone(vault, server)
        b.sync()
        assertEquals(1234, b.data.size)
    }
}
