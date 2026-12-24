package app.spycheck.cloud

import android.content.Context
import android.util.Log
import app.spycheck.BuildConfig
import com.google.android.gms.tasks.Tasks
import com.google.android.play.core.integrity.IntegrityManagerFactory
import com.google.android.play.core.integrity.IntegrityTokenRequest
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

/** Google Play's proof that a request comes from the original app. The server decides if it is needed. */
object Integrity {
    fun token(context: Context, nonce: () -> String): String? {
        if (BuildConfig.PLAY_CLOUD_PROJECT == 0L) return null
        val value = nonce()
        return try {
            val request = IntegrityTokenRequest.builder().setNonce(value).setCloudProjectNumber(BuildConfig.PLAY_CLOUD_PROJECT).build()
            Tasks.await(IntegrityManagerFactory.create(context).requestIntegrityToken(request), 30, TimeUnit.SECONDS).token()
        } catch (e: ExecutionException) {
            Log.w("Integrity", "no integrity token", e)
            null
        } catch (e: TimeoutException) {
            Log.w("Integrity", "no integrity token", e)
            null
        }
    }
}
