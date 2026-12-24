package app.spycheck.ui

import android.app.Activity
import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.spycheck.BuildConfig
import app.spycheck.cloud.Account
import app.spycheck.cloud.Billing
import app.spycheck.cloud.Claim
import app.spycheck.cloud.CloudModel
import app.spycheck.cloud.Family
import app.spycheck.cloud.Invitation
import app.spycheck.cloud.InvitePreview
import app.spycheck.core.Level
import app.spycheck.scan.openFirst

private fun LazyListScope.block(content: @Composable ColumnScope.() -> Unit) = item {
    Column(Modifier.padding(horizontal = edge, vertical = 6.dp), verticalArrangement = Arrangement.spacedBy(12.dp), content = content)
}

private fun planName(a: Account) = when (a.plan.name) {
    "family" -> "Family plan"
    "premium" -> if (a.plan.viaFamily) "Premium through your family" else "Premium"
    else -> "Free plan"
}

@Composable
fun AccountScreen(model: CloudModel, open: (String) -> Unit) {
    val signedIn by model.cloud.session.collectAsStateWithLifecycle()
    if (!signedIn) {
        SignInScreen(model)
        return
    }
    val account by model.cloud.account.collectAsStateWithLifecycle()
    val a = account
    val busy by model.busy.collectAsStateWithLifecycle()
    Page("Account") {
        block {
            if (a != null) {
                Text(a.name, style = MaterialTheme.typography.titleLarge)
                Soft("${a.email}\n${planName(a)}")
            }
            Message(model)
            if (a == null) Second("Try again", !busy) { model.act { model.cloud.refresh() } }
        }
        if (a != null) {
            item { Line("Messages", "Sign-ins, family and claims", onClick = { open("notices") }) }
            item { Line("Backup and sync", "Encrypted with a code that only you have", onClick = { open("backup") }) }
            item { Line("Family", "See at a glance if everyone's phone is fine", onClick = { open("family") }) }
            item { Line("Plan", planName(a), onClick = { open("plan") }) }
            item { Line("Phones and password", "Where you are signed in", onClick = { open("security") }) }
            item { Line("Delete account", "Removes all your data from the server", onClick = { open("delete") }) }
            block { Second("Sign out", !busy) { model.act { model.cloud.logout() } } }
        }
    }
}

@Composable
fun NoticesScreen(model: CloudModel, back: () -> Unit) {
    val context = LocalContext.current
    val notices by model.notices.collectAsStateWithLifecycle()
    val loaded by model.loaded.collectAsStateWithLifecycle()
    LaunchedEffect(Unit) { model.loadNotices() }
    Page("Messages", back) {
        block { Message(model) }
        if ("notices" in loaded && notices.isEmpty()) item { Soft("No messages.", Modifier.padding(edge)) }
        items(notices, key = { it.id }) { Line(it.title, "${it.body}\n${context.moment(it.createdAt)}", if (it.type == "danger") Level.DANGER else if (it.read) Level.OK else Level.REVIEW) }
    }
}

@Composable
fun SecurityScreen(model: CloudModel, back: () -> Unit) {
    val sessions by model.sessions.collectAsStateWithLifecycle()
    val busy by model.busy.collectAsStateWithLifecycle()
    var current by remember { mutableStateOf("") }
    var next by remember { mutableStateOf("") }
    var changed by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) { model.loadSessions() }
    Page("Phones and password", back) {
        block { Message(model) }
        section("Signed-in phones", "Sign out every phone you do not know, then change your password.")
        items(sessions, key = { it.id }) { s ->
            Line(s.device, if (s.current) "This phone" else "Last used ${ago(s.lastSeenAt)}") {
                if (!s.current) TextButton({ model.act({ model.cloud.endSession(s.id) }) { model.loadSessions() } }) { Text("Sign out") }
            }
        }
        section("Change password", "This signs out all your other phones.")
        block {
            Field("Current password", current, secret = true) { current = it }
            Field("New password", next, secret = true, note = "At least 10 characters") { next = it }
            Main("Change password", !busy && current.isNotEmpty() && next.length >= 10) {
                model.act({ model.cloud.changePassword(current, next) }) {
                    current = ""
                    next = ""
                    changed = true
                    model.loadSessions()
                }
            }
            if (changed) Soft("Your password was changed.")
        }
    }
}

@Composable
fun BackupScreen(model: CloudModel, back: () -> Unit) {
    val context = LocalContext.current
    val cloud = model.cloud
    val account by cloud.account.collectAsStateWithLifecycle()
    val hasCode by model.hasCode.collectAsStateWithLifecycle()
    val backups by model.backups.collectAsStateWithLifecycle()
    val busy by model.busy.collectAsStateWithLifecycle()
    var shownCode by remember { mutableStateOf<String?>(null) }
    var typed by remember { mutableStateOf("") }
    var ask by remember { mutableStateOf<String?>(null) }
    var info by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(Unit) { model.act({ cloud.refresh() }) { model.loadBackups() } }
    val a = account
    Page("Backup and sync", back) {
        block {
            Soft("Your choices, past checks and connection list are encrypted on this phone before they are sent. Nobody can read them without your recovery code, including us.")
            Message(model)
            info?.let { Soft(it) }
        }
        val code = shownCode
        if (code != null) item {
            Panel(Level.REVIEW) {
                Text("Your recovery code", style = MaterialTheme.typography.titleMedium)
                SelectionContainer { Text(code, style = MaterialTheme.typography.titleLarge, fontFamily = FontFamily.Monospace) }
                Soft("Write it down and keep it away from this phone. You need it on a new phone. If you lose it, nobody can bring your backups back.")
                Main("I wrote it down") { shownCode = null }
            }
        } else if (!hasCode && a != null) block {
            if (a.keyId == null) {
                Main("Create my recovery code", !busy) {
                    model.act({ cloud.createVault().readableCode }) {
                        shownCode = it
                        model.hasCode.value = true
                    }
                }
            } else {
                Text("Enter your recovery code", style = MaterialTheme.typography.titleMedium)
                Soft("You made it on another phone. It opens your backups here.")
                Field("Recovery code", typed) { typed = it }
                Main("Open", !busy && typed.isNotBlank()) {
                    model.act({ cloud.enterCode(typed) }) { right ->
                        if (right) model.hasCode.value = true else model.message.value = "This is not the right code. Check each letter and try again."
                    }
                }
                TextButton({ ask = "erase" }) { Text("I lost my code") }
            }
        } else if (hasCode && a != null) {
            block {
                Main("Back up now", !busy) {
                    model.act({ cloud.backUp() }) {
                        info = "Backup saved."
                        model.loadBackups()
                    }
                }
                if (a.plan.sync) {
                    Second("Synchronize now", !busy) { model.act({ cloud.sync() }) { info = "Your phones are up to date." } }
                    if (cloud.lastSyncAt > 0) Soft("Last synchronized ${ago(cloud.lastSyncAt)}. It also happens by itself every few hours.")
                } else {
                    Soft("The free plan keeps your newest backup. Premium keeps 30 and synchronizes your phones.")
                }
                TextButton({ model.act({ cloud.vault?.readableCode }) { shownCode = it } }) { Text("Show my recovery code") }
            }
            section("Your backups")
            if (backups.isEmpty()) item { Soft("There is no backup yet.", Modifier.padding(horizontal = edge)) }
            items(backups, key = { it.id }) { b ->
                Line(context.moment(b.createdAt), "${b.device}, ${context.size(b.size.toLong())}") {
                    TextButton({ model.act({ cloud.restore(b.id) }) { info = "The backup was added to this phone. Nothing was removed." } }) { Text("Restore") }
                    TextButton({ ask = b.id }) { Text("Delete") }
                }
            }
            block { TextButton({ ask = "erase" }) { Text("Erase all cloud data") } }
        }
    }
    when (val target = ask) {
        null -> Unit
        "erase" -> Confirm("Erase all cloud data?", "All backups and synchronized data are deleted from the server. What is on this phone stays. After that you can make a new recovery code.", "Erase", { ask = null }) {
            model.act({ cloud.eraseCloudData() }) {
                model.hasCode.value = false
                model.loadBackups()
            }
        }
        else -> Confirm("Delete this backup?", "It cannot be brought back.", "Delete", { ask = null }) { model.act({ cloud.deleteBackup(target) }) { model.loadBackups() } }
    }
}

@Composable
fun PlanScreen(model: CloudModel, back: () -> Unit) {
    val context = LocalContext.current
    val account by model.cloud.account.collectAsStateWithLifecycle()
    val billing = remember { Billing(context, model.cloud) }
    DisposableEffect(billing) {
        billing.open()
        onDispose { billing.close() }
    }
    val offers by billing.offers.collectAsStateWithLifecycle()
    val message by billing.message.collectAsStateWithLifecycle()
    val a = account ?: return Page("Plan", back) { block { Message(model) } }
    Page("Plan", back) {
        block {
            Text(planName(a), style = MaterialTheme.typography.titleLarge)
            a.plan.expiresAt?.let { Soft(if (a.plan.autoRenewing) "Renews on ${context.date(it)}" else "Ends on ${context.date(it)}") }
            Soft("Checking your phone and watching connections is free, always.")
            message?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodyMedium) }
        }
        for ((id, title, text) in listOf(
            Triple("spycheck_premium", "Premium", "30 backups and synchronization between your phones."),
            Triple("spycheck_family", "Family", "Premium for up to 6 people, and a shared view of whose phone needs attention."),
        )) {
            item(key = id) {
                Panel {
                    Text(title, style = MaterialTheme.typography.titleMedium)
                    Soft(text)
                    val mine = offers.filter { it.productId == id }
                    if (mine.isEmpty()) Soft("Google Play shows no price for this plan right now.")
                    for (o in mine) Main("${o.price} ${o.period}", a.billingReady) { (context as? Activity)?.let { billing.buy(it, o, a.id) } }
                }
            }
        }
        block {
            Soft("Google Play charges you until you cancel. You can cancel at any time and keep the plan until the paid period ends.")
            if (a.plan.productId != null) Second("Manage in Google Play") {
                context.openFirst(listOf(Intent(Intent.ACTION_VIEW, Uri.parse("https://play.google.com/store/account/subscriptions?sku=${a.plan.productId}&package=${BuildConfig.APPLICATION_ID}"))))
            }
        }
    }
}

@Composable
fun FamilyScreen(model: CloudModel, inviteCode: String?, open: (String) -> Unit, back: () -> Unit) {
    val family by model.family.collectAsStateWithLifecycle()
    val loaded by model.loaded.collectAsStateWithLifecycle()
    LaunchedEffect(Unit) { model.loadFamily() }
    Page(family?.name ?: "Family", back) {
        block { Message(model) }
        val f = family
        if (f != null) members(model, f, open) else if ("family" in loaded) item { NoFamily(model, inviteCode) }
    }
}

@Composable
private fun NoFamily(model: CloudModel, inviteCode: String?) {
    val account by model.cloud.account.collectAsStateWithLifecycle()
    val busy by model.busy.collectAsStateWithLifecycle()
    var code by rememberSaveable { mutableStateOf(inviteCode.orEmpty()) }
    var preview by remember { mutableStateOf<InvitePreview?>(null) }
    var share by remember { mutableStateOf(false) }
    var name by rememberSaveable { mutableStateOf("") }
    val p = preview
    Column(Modifier.padding(horizontal = edge), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        if (p == null) {
            Text("Join with an invitation", style = MaterialTheme.typography.titleMedium)
            Field("Invitation code", code) { code = it }
            Main("Show invitation", !busy && code.length >= 12) { model.act({ model.cloud.previewInvite(code) }) { preview = it } }
            if ((account?.plan?.familySize ?: 0) > 0) {
                Text("Or start a family", Modifier.padding(top = 20.dp), style = MaterialTheme.typography.titleMedium)
                Field("Name of the family", name) { name = it }
                Main("Start a family", !busy && name.isNotBlank()) { model.changeFamily { model.cloud.createFamily(name.trim()) } }
            } else {
                Soft("To start your own family you need the Family plan. Joining one is free.", Modifier.padding(top = 20.dp))
            }
        } else {
            Text("${p.owner} invites you to ${p.family}", style = MaterialTheme.typography.titleLarge)
            Soft("${p.ownerEmail}, ${many(p.members, "member")}.${if (p.role == "helper") " You would be a helper: you get warnings and can take over if ${p.owner} is gone." else ""}")
            Toggle("Share my phone's result", "They see if your phone passed its check and how many warnings it has. Never your apps, connections or location.", share) { share = it }
            Soft("If you think someone in this family is watching you, do not share. They would see when you find something.")
            Main("Join", !busy) { model.changeFamily { model.cloud.acceptInvite(code, share) } }
            Second("Not now") { preview = null }
        }
    }
}

private fun LazyListScope.members(model: CloudModel, f: Family, open: (String) -> Unit) {
    val owner = f.role == "owner"
    item {
        Toggle("Share my phone's result", "The family sees if your phone passed its check and how many warnings it has. Never your apps, connections or location.", f.share) { on ->
            model.changeFamily { model.cloud.setSharing(on) }
        }
    }
    section("People")
    items(f.members, key = { it.userId }) { m -> MemberLine(model, m, f) }
    if (owner) {
        section("Invite someone", "Invitations work once and end after 7 days.")
        item { InviteForm(model) }
        items(f.invites, key = { it.id }) { i ->
            Line(i.email ?: "Open invitation", "${if (i.role == "helper") "Helper" else "Member"}, not accepted yet") {
                TextButton({ model.changeFamily { model.cloud.cancelInvite(i.id) } }) { Text("Withdraw") }
            }
        }
    }
    section("Handing over")
    item {
        Line("Claims", if (f.role == "helper") "Take over the family if its owner is gone" else "Requests to take over the family", onClick = { open("claims") })
    }
    item { LeaveOrClose(model, f) }
}

@Composable
private fun MemberLine(model: CloudModel, m: app.spycheck.cloud.Member, f: Family) {
    var ask by remember { mutableStateOf(false) }
    val worst = m.devices.maxOfOrNull { it.level }
    val status = when {
        !m.share -> "Does not share"
        m.devices.isEmpty() -> "Shares, no check yet"
        else -> m.devices.joinToString("\n") { d ->
            val state = when (d.level) {
                Level.DANGER -> many(d.danger, "danger")
                Level.REVIEW -> many(d.review, "thing") + " to review"
                Level.OK -> "all fine"
            }
            "${d.device}: $state, checked ${ago(d.scannedAt)}"
        }
    }
    val role = when (m.role) {
        "owner" -> "owner"
        "helper" -> "helper"
        else -> null
    }
    Line(listOfNotNull(if (m.userId == f.me) "${m.name} (you)" else m.name, role).joinToString(", "), status, worst) {
        if (f.role == "owner" && m.role != "owner") {
            val helper = m.role == "helper"
            TextButton({ model.changeFamily { model.cloud.setRole(m.userId, if (helper) "member" else "helper") } }) { Text(if (helper) "Make a normal member" else "Make a helper") }
            TextButton({ ask = true }) { Text("Remove") }
        }
    }
    if (ask) Confirm("Remove ${m.name}?", "They lose Premium through your family, and you no longer see their status.", "Remove", { ask = false }) { model.changeFamily { model.cloud.removeMember(m.userId) } }
}

@Composable
private fun InviteForm(model: CloudModel) {
    val context = LocalContext.current
    val busy by model.busy.collectAsStateWithLifecycle()
    var email by rememberSaveable { mutableStateOf("") }
    var helper by rememberSaveable { mutableStateOf(false) }
    var made by remember { mutableStateOf<Invitation?>(null) }
    Column(Modifier.padding(horizontal = edge), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        val i = made
        if (i != null) {
            SelectionContainer { Text(i.code.chunked(4).joinToString("-"), style = MaterialTheme.typography.titleLarge, fontFamily = FontFamily.Monospace) }
            Main("Send the invitation") {
                context.openFirst(listOf(Intent.createChooser(Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, "Join my family on SpyCheck: ${i.link}"), "Send the invitation")))
            }
            TextButton({ made = null }) { Text("Invite someone else") }
        } else {
            Field("Their email (optional)", email, androidx.compose.ui.text.input.KeyboardType.Email, note = "With an email, only that person can use the invitation") { email = it.trim() }
            Toggle("Helper", "Gets warnings about the family's phones and can take over if you are gone.", helper) { helper = it }
            Main("Create invitation", !busy) {
                model.act({ model.cloud.invite(email.ifEmpty { null }, helper) }) {
                    made = it
                    email = ""
                    model.loadFamily()
                }
            }
        }
    }
}

@Composable
private fun LeaveOrClose(model: CloudModel, f: Family) {
    var ask by remember { mutableStateOf(false) }
    val owner = f.role == "owner"
    Column(Modifier.padding(horizontal = edge, vertical = 16.dp)) { Second(if (owner) "Close the family" else "Leave the family") { ask = true } }
    if (ask) Confirm(
        if (owner) "Close ${f.name}?" else "Leave ${f.name}?",
        if (owner) "Everyone is removed and loses Premium through your family." else "You stop sharing at once and lose Premium through this family. The owner is told that you left.",
        if (owner) "Close" else "Leave", { ask = false },
    ) { model.changeFamily { if (owner) model.cloud.closeFamily() else model.cloud.removeMember(f.me) } }
}

@Composable
fun ClaimsScreen(model: CloudModel, back: () -> Unit) {
    val context = LocalContext.current
    val account by model.cloud.account.collectAsStateWithLifecycle()
    val family by model.family.collectAsStateWithLifecycle()
    val claims by model.claims.collectAsStateWithLifecycle()
    val loaded by model.loaded.collectAsStateWithLifecycle()
    val busy by model.busy.collectAsStateWithLifecycle()
    var reason by rememberSaveable { mutableStateOf("") }
    fun check(url: String) {
        context.openFirst(listOf(Intent(Intent.ACTION_VIEW, Uri.parse(url))))
    }
    // Coming back from the identity check in the browser is the moment to look for the result.
    LifecycleResumeEffect(Unit) {
        val pending = claims.filter { it.mine && it.status == "identity" }
        if (family == null) model.loadFamily()
        model.changeClaims { pending.forEach { model.cloud.refreshClaim(it.id) } }
        onPauseOrDispose { }
    }
    Page("Claims", back) {
        block {
            Soft("If the owner of a family is gone, a helper can take over. The helper proves their identity, then the owner has ${account?.claimWaitDays ?: 7} days to object.")
            Message(model)
        }
        items(claims, key = { it.id }) { ClaimLine(model, it, ::check) }
        if ("claims" in loaded && claims.none { it.status == "identity" || it.status == "waiting" }) {
            if (family?.role == "helper") block {
                Text("Take over ${family?.name}", style = MaterialTheme.typography.titleMedium)
                if (account?.claimsReady == true) {
                    Field("Why (the owner sees this)", reason) { reason = it.take(500) }
                    Soft("Our partner Didit checks an identity document and a selfie in your browser. We only get the result. The documents are erased when the claim is decided.")
                    Main("Start the identity check", !busy) {
                        model.act({ model.cloud.startClaim(reason.trim()) }) {
                            check(it)
                            model.loadClaims()
                        }
                    }
                } else {
                    Soft("Identity checks are not set up on this server yet.")
                }
            } else if (claims.isEmpty()) block { Soft("There are no claims.") }
        }
    }
}

@Composable
private fun ClaimLine(model: CloudModel, c: Claim, check: (String) -> Unit) {
    val context = LocalContext.current
    val who = if (c.mine) "Your claim on ${c.family}" else "${c.claimant} wants to take over ${c.family}"
    val state = when (c.status) {
        "identity" -> if (c.identity == "In Review") "The identity check is being reviewed" else "Waiting for the identity check"
        "waiting" -> "Identity confirmed. Takes effect on ${c.objectionUntil?.let(context::date)} unless the owner objects"
        "approved" -> "Done. The family was handed over"
        "rejected" -> "Turned down"
        else -> "Withdrawn"
    }
    val isOpen = c.status == "identity" || c.status == "waiting"
    Line(who, listOf(c.reason, state, context.moment(c.createdAt)).filter(String::isNotEmpty).joinToString("\n"), if (isOpen) Level.REVIEW else Level.OK) {
        if (c.mine && c.status == "identity") TextButton({ model.act({ model.cloud.continueClaim(c.id) }) { check(it) } }) { Text("Continue the identity check") }
        if (c.mine && isOpen) TextButton({ model.changeClaims { model.cloud.cancelClaim(c.id) } }) { Text("Withdraw") }
        if (!c.mine && isOpen) TextButton({ model.changeClaims { model.cloud.objectToClaim(c.id) } }) { Text("Object") }
    }
}

@Composable
fun DeleteScreen(model: CloudModel, back: () -> Unit) {
    val busy by model.busy.collectAsStateWithLifecycle()
    var password by remember { mutableStateOf("") }
    LaunchedEffect(Unit) { model.message.value = null }
    Page("Delete account", back) {
        block {
            Soft("This deletes your account, backups, synchronized data, family membership, claims and messages from the server. It happens at once and cannot be undone.")
            Soft("If you own a family, a helper takes it over. Without a helper the family ends. A Google Play subscription is set to stop renewing.")
            Soft("Records and choices on this phone stay.")
            Field("Password", password, secret = true) { password = it }
            Message(model)
            Main("Delete my account for good", !busy && password.isNotEmpty()) { model.act({ model.cloud.deleteAccount(password) }) { back() } }
        }
    }
}
