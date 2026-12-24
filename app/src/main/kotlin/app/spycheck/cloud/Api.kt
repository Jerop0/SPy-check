package app.spycheck.cloud

import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

/** An answer from the server that says no. [message] is written for the user. */
class ApiException(val status: Int, val code: String, message: String) : IOException(message)

/** The connection to the SpyCheck server. Call it from a background thread. */
class Api(private val base: String, private val token: () -> String?) {
    val available get() = base.isNotEmpty()

    fun get(path: String) = call("GET", path, null)
    fun post(path: String, body: JSONObject = JSONObject()) = call("POST", path, body)
    fun put(path: String, body: JSONObject) = call("PUT", path, body)
    fun delete(path: String) = call("DELETE", path, null)

    private fun call(method: String, path: String, body: JSONObject?): JSONObject {
        if (!available) throw ApiException(0, "no_server", "This version of the app has no server set up.")
        val c = URL("$base/v1$path").openConnection() as HttpURLConnection
        try {
            c.requestMethod = method
            c.connectTimeout = 15_000
            c.readTimeout = 60_000
            c.instanceFollowRedirects = false
            c.setRequestProperty("Accept", "application/json")
            token()?.let { c.setRequestProperty("Authorization", "Bearer $it") }
            if (body != null) {
                val bytes = body.toString().toByteArray()
                c.doOutput = true
                c.setFixedLengthStreamingMode(bytes.size)
                c.setRequestProperty("Content-Type", "application/json")
                c.outputStream.use { it.write(bytes) }
            }
            val status = c.responseCode
            val text = (if (status < 400) c.inputStream else c.errorStream)?.use { it.readBytes().decodeToString() }.orEmpty()
            val json = try {
                if (text.isEmpty()) JSONObject() else JSONObject(text)
            } catch (_: JSONException) {
                throw ApiException(status, "bad_answer", "The server gave an unexpected answer. Please try again later.")
            }
            if (status !in 200..299) throw ApiException(status, json.optString("error", "server"), json.optString("message", "The server could not do this ($status)."))
            return json
        } finally {
            c.disconnect()
        }
    }
}

internal fun json(vararg pairs: Pair<String, Any?>) = JSONObject().apply { for ((k, v) in pairs) put(k, v ?: JSONObject.NULL) }
internal fun JSONObject.text(name: String): String? = if (isNull(name)) null else getString(name)
internal fun JSONObject.time(name: String): Long? = text(name)?.let { java.time.Instant.parse(it).toEpochMilli() }
internal fun <T> JSONArray.map(read: (JSONObject) -> T): List<T> = List(length()) { read(getJSONObject(it)) }
internal fun <T> JSONObject.list(name: String, read: (JSONObject) -> T): List<T> = if (isNull(name)) emptyList() else getJSONArray(name).map(read)
