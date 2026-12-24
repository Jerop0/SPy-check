package app.spycheck.cloud

import android.content.Context
import android.util.Log
import app.spycheck.BuildConfig
import app.spycheck.graph
import com.google.firebase.FirebaseApp
import com.google.firebase.FirebaseOptions
import com.google.firebase.messaging.FirebaseMessaging
import com.google.firebase.messaging.FirebaseMessagingService
import com.google.firebase.messaging.RemoteMessage
import java.io.IOException
import java.util.concurrent.Executors

/** Firebase Cloud Messaging. Without its settings the app looks for messages on its own schedule. */
object Push {
    @Volatile var available = false
        private set
    private val worker by lazy { Executors.newSingleThreadExecutor() }

    fun initialize(context: Context) {
        if (BuildConfig.FIREBASE_APP_ID.isEmpty()) return
        val options = FirebaseOptions.Builder().setApplicationId(BuildConfig.FIREBASE_APP_ID).setApiKey(BuildConfig.FIREBASE_API_KEY)
            .setProjectId(BuildConfig.FIREBASE_PROJECT_ID).setGcmSenderId(BuildConfig.FIREBASE_SENDER_ID).build()
        FirebaseApp.initializeApp(context, options)
        available = true
        if (context.graph.cloud.signedIn) register(context.graph.cloud)
    }

    fun register(cloud: Cloud) {
        if (!available) return
        FirebaseMessaging.getInstance().token.addOnCompleteListener { task ->
            if (task.isSuccessful) send(cloud, task.result) else Log.w("Push", "no push token", task.exception)
        }
    }

    internal fun send(cloud: Cloud, token: String) = worker.execute {
        try {
            cloud.setPushToken(token)
        } catch (e: IOException) {
            Log.w("Push", "push token not sent", e)
        }
    }
}

class PushService : FirebaseMessagingService() {
    override fun onNewToken(token: String) = Push.send(graph.cloud, token)

    override fun onMessageReceived(message: RemoteMessage) {
        val title = message.data["title"] ?: return
        if (!graph.cloud.signedIn) return
        graph.notify(title, message.data["body"].orEmpty(), graph.cloud.channel(message.data["type"].orEmpty()), (message.messageId ?: title).hashCode())
    }
}
