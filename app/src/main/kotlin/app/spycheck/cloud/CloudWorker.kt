package app.spycheck.cloud

import android.content.Context
import androidx.work.Constraints
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequest
import androidx.work.PeriodicWorkRequest
import androidx.work.WorkManager
import androidx.work.Worker
import androidx.work.WorkerParameters
import app.spycheck.graph
import java.util.concurrent.TimeUnit

/** Synchronizes, backs up and looks for messages every few hours while signed in. */
class CloudWorker(context: Context, params: WorkerParameters) : Worker(context, params) {
    override fun doWork(): Result = if (applicationContext.graph.cloud.visit()) Result.success() else Result.retry()

    companion object {
        private val online = Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build()

        fun schedule(context: Context) {
            val work = PeriodicWorkRequest.Builder(CloudWorker::class.java, 4, TimeUnit.HOURS).setConstraints(online).build()
            WorkManager.getInstance(context).enqueueUniquePeriodicWork("cloud", ExistingPeriodicWorkPolicy.KEEP, work)
        }

        /** Soon after something changed, such as a new scan. */
        fun visitSoon(context: Context) {
            val work = OneTimeWorkRequest.Builder(CloudWorker::class.java).setConstraints(online).setInitialDelay(5, TimeUnit.SECONDS).build()
            WorkManager.getInstance(context).enqueueUniqueWork("cloud-soon", ExistingWorkPolicy.REPLACE, work)
        }

        fun cancel(context: Context) {
            WorkManager.getInstance(context).cancelUniqueWork("cloud")
            WorkManager.getInstance(context).cancelUniqueWork("cloud-soon")
        }
    }
}
