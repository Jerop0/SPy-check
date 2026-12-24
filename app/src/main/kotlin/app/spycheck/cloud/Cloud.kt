package app.spycheck.cloud

import android.content.Context
import android.os.Build
import android.util.AtomicFile
import androidx.core.content.edit
import app.spycheck.BuildConfig
import app.spycheck.Graph
import app.spycheck.ScanSummary
import app.spycheck.core.Connection
import app.spycheck.core.Level
import app.spycheck.core.cloud.Applied
import app.spycheck.core.cloud.Change
import app.spycheck.core.cloud.ItemKey
import app.spycheck.core.cloud.Remote
import app.spycheck.core.cloud.SyncEngine
import app.spycheck.core.cloud.SyncReply
import app.spycheck.core.cloud.SyncState
import app.spycheck.core.cloud.Vault
import app.spycheck.monitor.Monitor
import java.io.File
import java.io.FileNotFoundException
import java.time.Instant
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

data class Plan(val name: String, val viaFamily: Boolean, val productId: String?, val expiresAt: Long?, val autoRenewing: Boolean, val sync: Boolean, val backups: Int, val familySize: Int)
data class Account(
    val id: String, val email: String, val name: String, val keyId: String?, val plan: Plan,
    val claimsReady: Boolean, val billingReady: Boolean, val claimWaitDays: Int,
)
data class PhoneSession(val id: String, val device: String, val lastSeenAt: Long, val current: Boolean)
data class Backup(val id: String, val device: String, val createdAt: Long, val size: Int)
data class DeviceStatus(val device: String, val level: Level, val danger: Int, val review: Int, val monitoring: Boolean, val scannedAt: Long)
data class Member(val userId: String, val name: String, val role: String, val share: Boolean, val devices: List<DeviceStatus>)
data class OpenInvite(val id: String, val email: String?, val role: String, val expiresAt: Long)
data class Family(val name: String, val role: String, val share: Boolean, val me: String, val members: List<Member>, val invites: List<OpenInvite>)
data class Invitation(val code: String, val link: String)
data class InvitePreview(val family: String, val owner: String, val ownerEmail: String, val members: Int, val role: String)
data class Claim(
    val id: String, val status: String, val claimant: String, val family: String, val mine: Boolean, val identity: String?,
    val reason: String, val createdAt: Long, val objectionUntil: Long?,
)
data class Notice(val id: String, val type: String, val title: String, val body: String, val createdAt: Long, val read: Boolean)

/** Optional online services. Every function blocks and must run in the background. */
class Cloud(private val context: Context, private val graph: Graph) {
    private val secrets = Secrets(context)
    private val prefs = context.getSharedPreferences("cloud", Context.MODE_PRIVATE)
    private val syncFile = AtomicFile(File(context.filesDir, "sync.json"))
    @Volatile private var token: String? = secrets.get(TOKEN)
    private val api = Api(BuildConfig.API_URL) { token }

    private val _account = MutableStateFlow<Account?>(null)
    val account: StateFlow<Account?> = _account
    private val _session = MutableStateFlow(token != null)
    val session: StateFlow<Boolean> = _session

    val available get() = api.available
    val signedIn get() = token != null
    private val device get() = "${Build.MANUFACTURER.replaceFirstChar(Char::uppercase)} ${Build.MODEL}".take(60)

    /** The key for cloud data on this phone, once a recovery code was made or entered. */
    val vault: Vault? get() = secrets.get(CODE)?.let(Vault::fromCode)

    // ---- account ----

    fun register(email: String, password: String, name: String) {
        api.post("/auth/register", json("email" to email, "password" to password, "name" to name))
    }

    fun verify(email: String, password: String, code: String) =
        signIn(api.post("/auth/verify", json("email" to email, "password" to password, "code" to code, "device" to device)))

    fun login(email: String, password: String) = signIn(api.post("/auth/login", json("email" to email, "password" to password, "device" to device)))

    fun forgot(email: String) {
        api.post("/auth/forgot", json("email" to email))
    }

    fun reset(email: String, code: String, password: String) =
        signIn(api.post("/auth/reset", json("email" to email, "code" to code, "password" to password, "device" to device)))

    private fun signIn(answer: JSONObject) {
        val t = answer.getString("token")
        secrets.set(TOKEN, t)
        token = t
        _session.value = true
        CloudWorker.schedule(context)
        Push.register(this)
        refresh()
    }

    /** Runs a request and signs out locally when the server no longer accepts this phone. */
    private fun <T> authed(block: () -> T): T = try {
        block()
    } catch (e: ApiException) {
        if (e.status == 401 && e.code == "signed_out") forgetSession()
        throw e
    }

    fun refresh(): Account = authed {
        val a = api.get("/account")
        val p = a.getJSONObject("plan")
        val limits = p.getJSONObject("limits")
        val server = a.getJSONObject("server")
        Account(
            a.getString("id"), a.getString("email"), a.getString("name"), a.text("keyId"),
            Plan(
                p.getString("name"), p.getBoolean("viaFamily"), p.text("productId"), p.time("expiresAt"), p.getBoolean("autoRenewing"),
                limits.getBoolean("sync"), limits.getInt("backups"), limits.getInt("familySize"),
            ),
            server.getBoolean("claims"), server.getBoolean("billing"), server.getInt("claimWaitDays"),
        ).also { _account.value = it }
    }

    fun rename(name: String) {
        authed { api.post("/account", json("name" to name)) }
        refresh()
    }

    fun changePassword(current: String, password: String) {
        authed { api.post("/account/password", json("current" to current, "password" to password)) }
    }

    fun sessions(): List<PhoneSession> = authed {
        api.get("/account/sessions").list("sessions") { PhoneSession(it.getString("id"), it.getString("device"), it.time("lastSeenAt")!!, it.getBoolean("current")) }
    }

    fun endSession(id: String) {
        authed { api.delete("/account/sessions/$id") }
    }

    fun logout() {
        try {
            api.post("/auth/logout")
        } finally {
            forgetSession()
        }
    }

    fun deleteAccount(password: String) {
        authed { api.post("/account/delete", json("password" to password)) }
        forgetSession()
    }

    /** Forgets everything about the account. The phone's own records and choices stay. */
    private fun forgetSession() {
        token = null
        secrets.set(TOKEN, null)
        secrets.set(CODE, null)
        syncFile.delete()
        prefs.edit { clear() }
        CloudWorker.cancel(context)
        _account.value = null
        _session.value = false
    }

    fun setPushToken(t: String?) {
        if (signedIn) authed { api.put("/push-token", json("token" to t)) }
    }

    // ---- encryption key ----

    /** Makes a new recovery code. Call only when the account has no cloud data yet. */
    fun createVault(): Vault = Vault.create().also { secrets.set(CODE, it.code) }

    /** Accepts the recovery code from another phone. Returns false when it is not the right one. */
    fun enterCode(typed: String): Boolean {
        val v = Vault.fromCode(typed) ?: return false
        val expected = refresh().keyId
        if (expected != null && expected != v.keyId) return false
        secrets.set(CODE, v.code)
        return true
    }

    fun eraseCloudData() {
        authed { api.delete("/cloud-data") }
        secrets.set(CODE, null)
        syncFile.delete()
        refresh()
    }

    private fun needVault() = vault ?: throw ApiException(0, "no_code", "Set up your recovery code first.")

    // ---- backup ----

    val lastBackupAt get() = prefs.getLong("backup_at", 0)

    fun backups(): List<Backup> = authed {
        api.get("/backups").list("backups") { Backup(it.getString("id"), it.getString("device"), it.time("createdAt")!!, it.getInt("size")) }
    }

    fun backUp() {
        val v = needVault()
        val content = JSONObject().put("version", 1).put("createdAt", System.currentTimeMillis())
            .put("trusted", JSONObject(graph.choices.trusted.value)).put("blocked", JSONObject(graph.choices.blocked.value))
            .put("scans", JSONArray(graph.records.scans().map(::scanJson)))
            .put("connections", JSONArray(graph.records.connections().map { (app, c) -> connectionJson(app, c) }))
        val sealed = v.seal(content.toString().toByteArray(), "backup")
        authed { api.post("/backups", json("keyId" to v.keyId, "data" to sealed)) }
        prefs.edit { putLong("backup_at", System.currentTimeMillis()) }
    }

    /** Adds what is in the backup to this phone. Nothing on the phone is removed. */
    fun restore(id: String) {
        val v = needVault()
        val answer = authed { api.get("/backups/$id") }
        val content = JSONObject(String(v.open(answer.getString("data"), "backup")))
        for (name in listOf("trusted", "blocked")) {
            val o = content.getJSONObject(name)
            for (key in o.keys()) graph.choices.set(name, key, o.getString(key))
        }
        content.list("scans", ::readScan).forEach(graph.records::saveScan)
        graph.history.restore(content.list("connections", ::readConnection))
    }

    fun deleteBackup(id: String) {
        authed { api.delete("/backups/$id") }
    }

    private fun connectionJson(app: String, c: Connection) = json(
        "a" to app, "h" to c.host, "i" to c.ip, "p" to c.port, "t" to c.tcp, "f" to c.firstSeen, "l" to c.lastSeen,
        "n" to c.count, "u" to c.bytesUp, "d" to c.bytesDown, "s" to c.screenOffCount, "b" to c.blockedCount,
    )

    private fun readConnection(o: JSONObject) = o.getString("a") to Connection(
        -1, o.text("h"), o.getString("i"), o.getInt("p"), o.getBoolean("t"), o.getLong("f"), o.getLong("l"),
        o.getInt("n"), o.getLong("u"), o.getLong("d"), o.getInt("s"), o.getInt("b"),
    )

    private fun scanJson(s: ScanSummary) = json(
        "id" to s.id, "at" to s.at, "device" to s.device, "level" to s.level.name, "danger" to s.danger, "review" to s.review, "flagged" to JSONArray(s.flagged),
    )

    private fun readScan(o: JSONObject): ScanSummary {
        val flagged = o.getJSONArray("flagged")
        return ScanSummary(
            o.getString("id"), o.getLong("at"), o.getString("device"), Level.valueOf(o.getString("level")),
            o.getInt("danger"), o.getInt("review"), List(flagged.length()) { flagged.getString(it) },
        )
    }

    // ---- sync ----

    val lastSyncAt get() = prefs.getLong("sync_at", 0)

    /** Brings trusted apps, blocked apps and past scans in line with the person's other phones. */
    @Synchronized
    fun sync() {
        val v = needVault()
        val local = HashMap<ItemKey, String>()
        for ((k, value) in graph.choices.trusted.value) local[ItemKey("trusted", k)] = value
        for ((k, value) in graph.choices.blocked.value) local[ItemKey("blocked", k)] = value
        for (s in graph.records.scans()) local[ItemKey("scans", s.id)] = scanJson(s).toString()

        val state = loadSync()
        val engine = SyncEngine(v) { since, changes -> authed { exchange(v, since, changes) } }
        val incoming = engine.run(local, state)
        for ((item, value) in incoming) {
            if (item.collection != "scans") graph.choices.set(item.collection, item.key, value)
            else if (value == null) graph.records.deleteScan(item.key)
            else graph.records.saveScan(readScan(JSONObject(value)))
        }
        graph.records.trimScans()
        saveSync(state)
        prefs.edit { putLong("sync_at", System.currentTimeMillis()) }
    }

    private fun exchange(v: Vault, since: Long, changes: List<Change>): SyncReply {
        val list = JSONArray(changes.map { json("collection" to it.collection, "id" to it.id, "base" to it.base, "data" to it.data) })
        val r = api.post("/sync", json("keyId" to v.keyId, "since" to since, "changes" to list))
        return SyncReply(
            r.getLong("seq"), r.getBoolean("more"),
            r.list("applied") { Applied(it.getString("id"), it.getLong("seq")) },
            r.list("items") { Remote(it.getString("collection"), it.getString("id"), it.getLong("seq"), it.text("data")) },
        )
    }

    private fun loadSync(): SyncState = try {
        val o = JSONObject(syncFile.readFully().decodeToString())
        val state = SyncState(o.getLong("seq"))
        for (i in o.list("items") { it }) {
            val item = i.text("k")?.let { ItemKey(i.getString("c"), it) }
            state.items[i.getString("id")] = SyncState.Known(i.getLong("s"), item, i.text("v"))
        }
        state
    } catch (_: FileNotFoundException) {
        SyncState()
    } catch (_: JSONException) {
        SyncState()
    }

    private fun saveSync(state: SyncState) {
        val items = JSONArray(state.items.map { (id, k) -> json("id" to id, "s" to k.seq, "c" to k.item?.collection, "k" to k.item?.key, "v" to k.value) })
        val out = syncFile.startWrite()
        try {
            out.write(json("seq" to state.seq, "items" to items).toString().toByteArray())
            syncFile.finishWrite(out)
        } catch (e: java.io.IOException) {
            syncFile.failWrite(out)
            throw e
        }
    }

    // ---- family ----

    fun family(): Family? = authed {
        val answer = api.get("/family")
        if (answer.isNull("family")) return@authed null
        val f = answer.getJSONObject("family")
        Family(
            f.getString("name"), f.getString("role"), f.getBoolean("share"), f.getString("me"),
            f.list("members") { m ->
                Member(m.getString("userId"), m.getString("name"), m.getString("role"), m.getBoolean("share"), m.list("devices") { d ->
                    DeviceStatus(
                        d.getString("device"), Level.valueOf(d.getString("level")), d.getInt("danger"), d.getInt("review"), d.getBoolean("monitoring"),
                        java.time.OffsetDateTime.parse(d.getString("scannedAt")).toInstant().toEpochMilli(),
                    )
                })
            },
            f.list("invites") { OpenInvite(it.getString("id"), it.text("email"), it.getString("role"), it.time("expiresAt")!!) },
        )
    }

    fun createFamily(name: String) = done { api.post("/family", json("name" to name)) }
    fun closeFamily() = done { api.delete("/family") }

    fun invite(email: String?, helper: Boolean): Invitation = authed {
        val r = api.post("/family/invites", json("email" to email, "role" to if (helper) "helper" else "member"))
        Invitation(r.getString("code"), r.getString("link"))
    }

    fun cancelInvite(id: String) = done { api.delete("/family/invites/$id") }

    fun previewInvite(code: String): InvitePreview = authed {
        val r = api.post("/invites/preview", json("code" to code))
        InvitePreview(r.getString("family"), r.getString("owner"), r.getString("ownerEmail"), r.getInt("members"), r.getString("role"))
    }

    fun acceptInvite(code: String, share: Boolean) {
        done { api.post("/invites/accept", json("code" to code, "share" to share)) }
        refresh()
        reportStatus()
    }

    fun setSharing(on: Boolean) {
        done { api.put("/family/sharing", json("share" to on)) }
        reportStatus()
    }

    fun setRole(userId: String, role: String) = done { api.put("/family/members/$userId", json("role" to role)) }
    fun removeMember(userId: String) = done { api.delete("/family/members/$userId") }

    private fun done(block: () -> JSONObject) {
        authed(block)
    }

    /** Tells the server the result of the last scan. It drops it unless family sharing is on. */
    fun reportStatus() {
        val s = graph.records.scans().firstOrNull { it.id.startsWith(installId) } ?: return
        authed {
            api.put(
                "/status",
                json("level" to s.level.name, "danger" to s.danger, "review" to s.review, "monitoring" to Monitor.running.value, "scannedAt" to Instant.ofEpochMilli(s.at).toString()),
            )
        }
    }

    /** Marks which scans were made by this installation, among those synchronized from other phones. */
    val installId: String by lazy {
        val p = context.getSharedPreferences("install", Context.MODE_PRIVATE)
        p.getString("id", null) ?: java.util.UUID.randomUUID().toString().also { id -> p.edit { putString("id", id) } }
    }

    fun newScan(at: Long, level: Level, danger: Int, review: Int, flagged: List<String>) =
        ScanSummary("$installId-$at", at, device, level, danger, review, flagged)

    // ---- claims ----

    fun claims(): List<Claim> = authed {
        api.get("/claims").list("claims") {
            Claim(
                it.getString("id"), it.getString("status"), it.getString("claimant"), it.getString("family"), it.getBoolean("mine"),
                it.text("identity"), it.getString("reason"), it.time("createdAt")!!, it.time("objectionUntil"),
            )
        }
    }

    /** Opens a claim and returns the address of the identity check. */
    fun startClaim(reason: String): String = authed {
        val body = json("reason" to reason)
        Integrity.token(context) { api.post("/integrity/nonce").getString("nonce") }?.let { body.put("integrityToken", it) }
        api.post("/claims", body).getString("url")
    }

    fun continueClaim(id: String): String = authed { api.post("/claims/$id/verify").getString("url") }
    fun refreshClaim(id: String) = done { api.post("/claims/$id/refresh") }
    fun cancelClaim(id: String) = done { api.post("/claims/$id/cancel") }
    fun objectToClaim(id: String) = done { api.post("/claims/$id/object") }

    // ---- notifications and plan ----

    fun notices(): List<Notice> = authed {
        api.get("/notifications").list("notifications") {
            Notice(it.getString("id"), it.getString("type"), it.getString("title"), it.getString("body"), it.time("createdAt")!!, it.getBoolean("read"))
        }
    }

    fun markRead() = done { api.post("/notifications/read") }

    fun reportPurchase(purchaseToken: String) {
        done { api.post("/billing/google", json("purchaseToken" to purchaseToken)) }
        refresh()
    }

    /** Shows server messages on phones that get no pushes. Returns quietly when there is nothing new. */
    fun showNewNotices() {
        val seen = prefs.getLong("notice_at", 0)
        val fresh = notices().filter { !it.read && it.createdAt > seen }
        if (fresh.isEmpty()) return
        prefs.edit { putLong("notice_at", fresh.maxOf { it.createdAt }) }
        if (Push.available || seen == 0L) return
        for (n in fresh.take(5)) graph.notify(n.title, n.body, channel(n.type), n.id.hashCode())
    }

    fun channel(type: String) = if (type == "danger" || type == "login") app.spycheck.SpyCheckApp.ALERTS else app.spycheck.SpyCheckApp.ACCOUNT

    /** The regular background visit. One part failing must not stop the others. */
    fun visit(): Boolean {
        if (!signedIn) return true
        var ok = true
        fun step(block: () -> Unit) {
            if (!signedIn) return
            try {
                block()
            } catch (_: ApiException) { // the server said no; trying again soon would not help
            } catch (_: java.io.IOException) {
                ok = false
            } catch (e: java.security.GeneralSecurityException) {
                android.util.Log.w("Cloud", "cloud data could not be opened", e)
            }
        }
        var plan: Plan? = null
        step { plan = refresh().plan }
        step { reportStatus() }
        step { showNewNotices() }
        if (vault != null) {
            if (plan?.sync == true) step { sync() }
            val every = if (plan?.sync == true) 24 * 3600_000L else 7 * 24 * 3600_000L
            if (plan != null && System.currentTimeMillis() - lastBackupAt > every) step { backUp() }
        }
        return ok
    }

    private companion object {
        const val TOKEN = "token"
        const val CODE = "code"
    }
}
