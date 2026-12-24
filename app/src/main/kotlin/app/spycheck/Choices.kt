package app.spycheck

import android.content.Context
import androidx.core.content.edit
import app.spycheck.core.AppFacts
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/** What the user decided about apps. Kept as package name to value. */
class Choices(context: Context) {
    private val prefs = context.getSharedPreferences("choices", Context.MODE_PRIVATE)
    private val _trusted = MutableStateFlow(load("trusted"))
    private val _blocked = MutableStateFlow(load("blocked"))

    /** Trusted apps, with the signature they had. A lookalike signed by someone else is not trusted. */
    val trusted: StateFlow<Map<String, String>> = _trusted

    /** Apps whose internet is cut while the monitor runs. */
    val blocked: StateFlow<Map<String, String>> = _blocked

    fun isTrusted(a: AppFacts) = _trusted.value[a.packageName].let { it != null && it == signature(a) }

    fun trust(a: AppFacts, on: Boolean) = set("trusted", _trusted, a.packageName, if (on) signature(a) else null)

    fun block(packageName: String, on: Boolean) = set("blocked", _blocked, packageName, if (on) "1" else null)

    fun set(collection: String, packageName: String, value: String?) = when (collection) {
        "trusted" -> set(collection, _trusted, packageName, value)
        "blocked" -> set(collection, _blocked, packageName, value)
        else -> Unit
    }

    private fun signature(a: AppFacts) = a.certSha1.lastOrNull().orEmpty()

    @Synchronized
    private fun set(name: String, flow: MutableStateFlow<Map<String, String>>, key: String, value: String?) {
        val next = if (value == null) flow.value - key else flow.value + (key to value)
        prefs.edit { putStringSet(name, next.mapTo(HashSet()) { "${it.key}\n${it.value}" }) }
        flow.value = next
    }

    private fun load(name: String): Map<String, String> =
        prefs.getStringSet(name, emptySet()).orEmpty().associate { it.substringBefore('\n') to it.substringAfter('\n') }
}
