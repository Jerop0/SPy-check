package app.spycheck.cloud

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import app.spycheck.graph
import java.io.IOException
import java.security.GeneralSecurityException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONException

/** Runs cloud requests for the account screens, one at a time, and keeps what they return. */
class CloudModel(app: Application) : AndroidViewModel(app) {
    val cloud = app.graph.cloud
    private val _busy = MutableStateFlow(false)
    val busy: StateFlow<Boolean> = _busy
    val message = MutableStateFlow<String?>(null)
    val hasCode = MutableStateFlow(false)

    val family = MutableStateFlow<Family?>(null)
    val claims = MutableStateFlow<List<Claim>>(emptyList())
    val notices = MutableStateFlow<List<Notice>>(emptyList())
    val sessions = MutableStateFlow<List<PhoneSession>>(emptyList())
    val backups = MutableStateFlow<List<Backup>>(emptyList())
    /** Which lists were fetched, so that "empty" and "not loaded" look different. */
    val loaded = MutableStateFlow<Set<String>>(emptySet())

    init {
        if (cloud.signedIn) act { cloud.refresh() }
        viewModelScope.launch(Dispatchers.IO) { hasCode.value = cloud.vault != null }
        viewModelScope.launch {
            cloud.session.collect { on ->
                if (!on) {
                    family.value = null
                    claims.value = emptyList()
                    notices.value = emptyList()
                    sessions.value = emptyList()
                    backups.value = emptyList()
                    loaded.value = emptySet()
                    hasCode.value = false
                }
            }
        }
    }

    /** Runs [work] in the background, then [then] on the screen's thread if it succeeded. */
    fun <T> act(work: () -> T, then: (T) -> Unit) {
        viewModelScope.launch {
            _busy.value = true
            try {
                val r = withContext(Dispatchers.IO) { work() }
                message.value = null
                then(r)
            } catch (e: ApiException) {
                message.value = e.message
            } catch (_: IOException) {
                message.value = "No connection to the server. Check your internet and try again."
            } catch (_: GeneralSecurityException) {
                message.value = "This data was locked with a different recovery code."
            } catch (_: JSONException) {
                message.value = "The server gave an unexpected answer. Please update the app."
            } finally {
                _busy.value = false
            }
        }
    }

    fun act(work: () -> Unit) = act(work) {}

    private fun <T> load(name: String, into: MutableStateFlow<T>, read: () -> T) = act(read) {
        into.value = it
        loaded.value += name
    }

    fun loadFamily() = load("family", family) { cloud.family() }
    fun loadClaims() = load("claims", claims) { cloud.claims() }
    fun loadNotices() = load("notices", notices) { cloud.notices().also { if (it.any { n -> !n.read }) cloud.markRead() } }
    fun loadSessions() = load("sessions", sessions) { cloud.sessions() }
    fun loadBackups() = load("backups", backups) { cloud.backups() }

    fun changeFamily(work: () -> Unit) = act(work) { loadFamily() }
    fun changeClaims(work: () -> Unit) = act(work) { loadClaims() }
}
