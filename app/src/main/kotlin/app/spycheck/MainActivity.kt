package app.spycheck

import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Icon
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.spycheck.cloud.CloudModel
import app.spycheck.ui.AccountScreen
import app.spycheck.ui.AppConnectionsScreen
import app.spycheck.ui.AppScreen
import app.spycheck.ui.AppsScreen
import app.spycheck.ui.BackupScreen
import app.spycheck.ui.CheckScreen
import app.spycheck.ui.ClaimsScreen
import app.spycheck.ui.DeleteScreen
import app.spycheck.ui.FamilyScreen
import app.spycheck.ui.NetworkScreen
import app.spycheck.ui.NoticesScreen
import app.spycheck.ui.PlanScreen
import app.spycheck.ui.RecordsScreen
import app.spycheck.ui.SecurityScreen
import app.spycheck.ui.SpyCheckTheme
import kotlinx.coroutines.flow.MutableStateFlow

class MainActivity : ComponentActivity() {
    private val model: AppModel by viewModels()
    private val cloud: CloudModel by viewModels()

    /** A page asked for by a link such as spycheck://invite/CODE. */
    private val link = MutableStateFlow<String?>(null)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        if (savedInstanceState == null) follow(intent)
        setContent { SpyCheckTheme { Main(model, cloud, link) } }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        follow(intent)
    }

    private fun follow(intent: Intent?) {
        val uri = intent?.data?.takeIf { it.scheme == "spycheck" } ?: return
        link.value = when (uri.host) {
            "invite" -> "family/" + uri.lastPathSegment.orEmpty().filter { it.isLetterOrDigit() }.take(20)
            "claims" -> "claims"
            else -> null
        }
    }
}

private enum class Tab(val id: String, val title: String, val icon: Int) {
    CHECK("check", "Check", R.drawable.ic_check),
    APPS("apps", "Apps", R.drawable.ic_apps),
    NETWORK("network", "Network", R.drawable.ic_network),
    RECORDS("records", "Records", R.drawable.ic_records),
    ACCOUNT("account", "Account", R.drawable.ic_account),
}

private val needsAccount = setOf("notices", "backup", "family", "plan", "security", "delete", "claims")

@Composable
private fun Main(model: AppModel, cloud: CloudModel, link: MutableStateFlow<String?>) {
    // The pages on top of each other, as "tab|page|page". A string survives restarts by itself.
    var path by rememberSaveable { mutableStateOf(Tab.CHECK.id) }
    val signedIn by cloud.cloud.session.collectAsStateWithLifecycle()
    val wanted by link.collectAsStateWithLifecycle()
    val pages = path.split('|')
    val tab = Tab.entries.first { it.id == pages.first() }
    val open = { page: String -> path = if (Tab.entries.any { it.id == page }) page else "$path|$page" }
    val back = { path = path.substringBeforeLast('|') }

    // Links to account pages wait until someone is signed in.
    LaunchedEffect(wanted, signedIn) {
        val page = wanted ?: return@LaunchedEffect
        if (signedIn) {
            path = "${Tab.ACCOUNT.id}|$page"
            link.value = null
        } else {
            path = Tab.ACCOUNT.id
        }
    }
    LaunchedEffect(signedIn) { if (!signedIn && pages.last().substringBefore('/') in needsAccount) path = Tab.ACCOUNT.id }
    BackHandler(pages.size > 1 || tab != Tab.CHECK) { if (pages.size > 1) back() else path = Tab.CHECK.id }

    Scaffold(
        bottomBar = {
            NavigationBar {
                for (t in Tab.entries) NavigationBarItem(t == tab, { path = t.id }, { Icon(painterResource(t.icon), null) }, label = { Text(t.title, maxLines = 1) })
            }
        },
    ) { inner ->
        val keep = rememberSaveableStateHolder()
        Box(Modifier.padding(inner)) {
            keep.SaveableStateProvider(path) {
                val page = pages.last()
                val argument = page.substringAfter('/', "")
                when (page.substringBefore('/')) {
                    "check" -> CheckScreen(model, open)
                    "apps" -> AppsScreen(model, open)
                    "network" -> NetworkScreen(open)
                    "records" -> RecordsScreen(model)
                    "account" -> AccountScreen(cloud, open)
                    "app" -> AppScreen(model, argument, open, back)
                    "net" -> AppConnectionsScreen(argument, open, back)
                    "notices" -> NoticesScreen(cloud, back)
                    "backup" -> BackupScreen(cloud, back)
                    "family" -> FamilyScreen(cloud, argument.ifEmpty { null }, open, back)
                    "claims" -> ClaimsScreen(cloud, back)
                    "plan" -> PlanScreen(cloud, back)
                    "security" -> SecurityScreen(cloud, back)
                    "delete" -> DeleteScreen(cloud, back)
                }
            }
        }
    }
}
