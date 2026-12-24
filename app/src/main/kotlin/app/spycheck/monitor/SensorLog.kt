package app.spycheck.monitor

import android.app.usage.UsageEvents
import android.app.usage.UsageStatsManager
import android.content.Context
import android.hardware.camera2.CameraManager
import android.media.AudioManager
import android.media.AudioRecordingConfiguration
import android.os.Handler
import android.os.HandlerThread
import android.os.PowerManager
import app.spycheck.Records
import app.spycheck.scan.attempt

/**
 * Notes when any app uses the camera or microphone. Android tells every app that this happens,
 * but not who does it, so the log adds the app that was on the screen at that moment.
 */
class SensorLog(private val context: Context, private val records: Records, private val names: AppNames, private val changed: () -> Unit) {
    private val thread = HandlerThread("sensor-log").apply { start() }
    private val handler = Handler(thread.looper)
    private val audio = context.getSystemService(AudioManager::class.java)
    private val cameras = context.getSystemService(CameraManager::class.java)
    private val power = context.getSystemService(PowerManager::class.java)
    private val open = HashMap<String, Long>()
    private val busyCameras = HashSet<String>()

    private val onAudio = object : AudioManager.AudioRecordingCallback() {
        override fun onRecordingConfigChanged(configs: List<AudioRecordingConfiguration>) = set("microphone", configs.isNotEmpty())
    }
    private val onCamera = object : CameraManager.AvailabilityCallback() {
        override fun onCameraUnavailable(cameraId: String) {
            busyCameras += cameraId
            set("camera", true)
        }

        override fun onCameraAvailable(cameraId: String) {
            busyCameras -= cameraId
            set("camera", busyCameras.isNotEmpty())
        }
    }

    fun start() {
        attempt { audio.registerAudioRecordingCallback(onAudio, handler) }
        attempt { cameras.registerAvailabilityCallback(onCamera, handler) }
    }

    fun stop() {
        attempt { audio.unregisterAudioRecordingCallback(onAudio) }
        attempt { cameras.unregisterAvailabilityCallback(onCamera) }
        handler.post { for (kind in open.keys.toList()) set(kind, false) }
        thread.quitSafely()
    }

    /** Only runs on [thread]. */
    private fun set(kind: String, active: Boolean) {
        val now = System.currentTimeMillis()
        val id = open[kind]
        if (active && id == null) {
            val screenOff = !power.isInteractive
            open[kind] = records.sensorStarted(kind, now, if (screenOff) null else appOnScreen(now), screenOff)
        } else if (!active && id != null) {
            open.remove(kind)
            records.sensorEnded(id, now)
        } else {
            return
        }
        changed()
    }

    private fun appOnScreen(now: Long): String? {
        if (!DataUsage.allowed(context)) return null
        val events = attempt { context.getSystemService(UsageStatsManager::class.java).queryEvents(now - 3_600_000, now) } ?: return null
        var last: String? = null
        val e = UsageEvents.Event()
        @Suppress("DEPRECATION")
        while (events.getNextEvent(e)) if (e.eventType == UsageEvents.Event.MOVE_TO_FOREGROUND) last = e.packageName
        return last?.let(names::label)
    }
}
