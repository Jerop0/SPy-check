package app.spycheck.scan

import android.app.KeyguardManager
import android.app.admin.DevicePolicyManager
import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import android.os.Build
import android.provider.Settings
import app.spycheck.core.Level
import app.spycheck.monitor.Monitor
import java.io.File
import java.security.KeyStore
import java.time.LocalDate
import java.time.temporal.ChronoUnit

data class DeviceCheck(val level: Level, val title: String, val detail: String, val settings: Intent? = null)

/** Looks at the phone itself: settings and changes that attackers use or leave behind. */
class DeviceChecks(private val context: Context) {
    fun run(): List<DeviceCheck> = listOfNotNull(
        root(), certificates(), vpn(), proxy(), debugging(), lock(), patch(), encryption(),
    ).sortedByDescending { it.level }

    private fun root(): DeviceCheck {
        val traces = listOf(
            "/system/bin/su", "/system/xbin/su", "/sbin/su", "/vendor/bin/su", "/data/local/su", "/data/local/bin/su",
            "/data/local/xbin/su", "/su/bin/su", "/system/app/Superuser.apk", "/sbin/.magisk", "/data/adb/magisk",
        ).filter { attempt { File(it).exists() } == true }
        val testKeys = Build.TAGS?.contains("test-keys") == true
        return if (traces.isNotEmpty() || testKeys) DeviceCheck(
            Level.REVIEW, "This phone looks rooted or modified",
            "Apps can get full control over it. If you did not do this yourself, back up your photos and reset the phone.",
        ) else DeviceCheck(Level.OK, "No signs of root", "The system does not look modified.")
    }

    private fun certificates(): DeviceCheck {
        val names = try {
            val store = KeyStore.getInstance("AndroidCAStore").apply { load(null) }
            store.aliases().toList().filter { it.startsWith("user:") }.map { alias ->
                (store.getCertificate(alias) as? java.security.cert.X509Certificate)?.subjectX500Principal?.name
                    ?.split(',')?.firstOrNull { it.trim().startsWith("CN=") || it.trim().startsWith("O=") }?.substringAfter('=') ?: "Unnamed"
            }
        } catch (_: Exception) {
            emptyList()
        }
        return if (names.isNotEmpty()) DeviceCheck(
            Level.REVIEW, "Someone added a security certificate",
            "${names.joinToString()} can be used to read encrypted traffic. Work or school phones may have this. Otherwise remove it.",
            Intent(Settings.ACTION_SECURITY_SETTINGS),
        ) else DeviceCheck(Level.OK, "No added certificates", "Nobody set the phone up to read your encrypted traffic.")
    }

    @Suppress("DEPRECATION")
    private fun vpn(): DeviceCheck? {
        if (Monitor.running.value) return null // that is our own
        val cm = context.getSystemService(ConnectivityManager::class.java)
        val active = attempt { cm.allNetworks.any { cm.getNetworkCapabilities(it)?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true } } == true
        return if (active) DeviceCheck(
            Level.REVIEW, "A VPN is on", "All your traffic goes through it. That is fine if you chose it yourself.",
            Intent(Settings.ACTION_VPN_SETTINGS),
        ) else null
    }

    private fun proxy(): DeviceCheck? {
        val host = attempt { context.getSystemService(ConnectivityManager::class.java).defaultProxy?.host }
        return if (host.isNullOrBlank()) null else DeviceCheck(
            Level.REVIEW, "Your traffic goes through a proxy", "The network sends your traffic through $host. If you do not know it, remove the proxy from the Wi-Fi settings.",
            Intent(Settings.ACTION_WIFI_SETTINGS),
        )
    }

    private fun debugging(): DeviceCheck {
        fun on(name: String) = attempt { Settings.Global.getInt(context.contentResolver, name, 0) } == 1
        return if (on(Settings.Global.ADB_ENABLED) || on("adb_wifi_enabled")) DeviceCheck(
            Level.REVIEW, "USB debugging is on", "Someone with your phone and a computer can install apps and read data. Turn it off unless you develop apps.",
            Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS),
        ) else DeviceCheck(Level.OK, "USB debugging is off", "A computer cannot control this phone.")
    }

    private fun lock(): DeviceCheck =
        if (context.getSystemService(KeyguardManager::class.java).isDeviceSecure) {
            DeviceCheck(Level.OK, "Screen lock is on", "Change your PIN if someone else knows it.")
        } else {
            DeviceCheck(
                Level.REVIEW, "There is no screen lock", "Anyone who picks up your phone can install a spy app within minutes.",
                Intent(DevicePolicyManager.ACTION_SET_NEW_PASSWORD),
            )
        }

    private fun patch(): DeviceCheck? {
        val date = try {
            LocalDate.parse(Build.VERSION.SECURITY_PATCH)
        } catch (_: java.time.format.DateTimeParseException) {
            return null
        }
        val months = ChronoUnit.MONTHS.between(date, LocalDate.now())
        return if (months >= 6) DeviceCheck(
            Level.REVIEW, "Security updates are $months months old", "Known holes stay open without updates. Check for a system update.",
            Intent(Settings.ACTION_DEVICE_INFO_SETTINGS),
        ) else DeviceCheck(Level.OK, "Security updates are recent", "Last update: $date.")
    }

    private fun encryption(): DeviceCheck? {
        val status = context.getSystemService(DevicePolicyManager::class.java).storageEncryptionStatus
        return if (status == DevicePolicyManager.ENCRYPTION_STATUS_INACTIVE || status == DevicePolicyManager.ENCRYPTION_STATUS_UNSUPPORTED) DeviceCheck(
            Level.REVIEW, "Storage is not encrypted", "Someone with your phone could copy its data.", Intent(Settings.ACTION_SECURITY_SETTINGS),
        ) else null
    }
}

data class ManualCheck(val title: String, val detail: String, val button: String, val intents: List<Intent>)

/** Things Android does not let any app check. Accounts are hacked far more often than phones. */
fun manualChecks(): List<ManualCheck> = listOf(
    ManualCheck(
        "Who is signed in to your Google account", "Remove every device you do not know, then change your password.", "Open Google account",
        listOf(web("https://myaccount.google.com/device-activity")),
    ),
    ManualCheck(
        "Linked devices in WhatsApp", "In WhatsApp, open the menu and Linked devices. Log out all you do not know.", "Open WhatsApp",
        listOf(web("https://wa.me/")),
    ),
    ManualCheck(
        "Call forwarding", "This code shows whether your calls are sent to another number. It is only filled in; you press call.", "Fill in *#21#",
        listOf(Intent(Intent.ACTION_DIAL, Uri.fromParts("tel", "*#21#", null))),
    ),
    ManualCheck(
        "Google Play Protect", "Google's own scan should be switched on.", "Open Play Protect",
        listOf(
            Intent().setClassName("com.google.android.gms", "com.google.android.gms.security.settings.VerifyAppsSettingsActivity"),
            Intent(Settings.ACTION_SECURITY_SETTINGS),
        ),
    ),
    ManualCheck(
        "Who used your camera, microphone and location", "Android 12 and newer keep a list for the last day.", "Open privacy settings",
        listOf(Intent("android.intent.action.REVIEW_PERMISSION_USAGE"), Intent("android.settings.PRIVACY_SETTINGS"), Intent(Settings.ACTION_SETTINGS)),
    ),
)

private fun web(url: String) = Intent(Intent.ACTION_VIEW, Uri.parse(url))

/** Opens the first screen that exists on this phone. */
fun Context.openFirst(intents: List<Intent>): Boolean = intents.any { intent ->
    try {
        startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        true
    } catch (_: android.content.ActivityNotFoundException) {
        false
    } catch (_: SecurityException) {
        false
    }
}
