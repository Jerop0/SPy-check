package app.spycheck.scan

import android.Manifest.permission as P
import android.accessibilityservice.AccessibilityServiceInfo
import android.app.AppOpsManager
import android.app.admin.DevicePolicyManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.content.pm.PackageInstaller
import android.content.pm.PackageManager
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import android.provider.Telephony
import android.telecom.TelecomManager
import android.view.accessibility.AccessibilityManager
import android.view.inputmethod.InputMethodManager
import app.spycheck.core.Access
import app.spycheck.core.AppFacts
import app.spycheck.core.AppReport
import app.spycheck.core.Indicators
import app.spycheck.core.RiskEngine
import app.spycheck.core.Source
import java.security.MessageDigest

/** Reads what every installed app is and what it is allowed to do. */
class AppScanner(private val context: Context, private val indicators: Indicators) {
    private val pm = context.packageManager
    private val ops = context.getSystemService(AppOpsManager::class.java)

    @Suppress("DEPRECATION")
    fun scan(): List<AppReport> {
        val certs = if (Build.VERSION.SDK_INT >= 28) PackageManager.GET_SIGNING_CERTIFICATES else PackageManager.GET_SIGNATURES
        val installed = pm.getInstalledPackages(PackageManager.GET_PERMISSIONS or PackageManager.MATCH_DISABLED_COMPONENTS or certs)
        val powers = Powers()
        return installed.filter { it.packageName != context.packageName && it.applicationInfo != null }
            .map { info ->
                val facts = facts(info, info.applicationInfo!!, powers)
                RiskEngine.assess(facts, indicators.app(facts.packageName, facts.certSha1))
            }
            .sortedWith(compareByDescending<AppReport> { it.level }.thenByDescending { it.score }.thenBy { it.facts.label.lowercase() })
    }

    /** Special roles that are held by few apps, looked up once per scan. */
    private inner class Powers {
        val launcher = pm.queryIntentActivities(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER), 0)
            .mapTo(HashSet()) { it.activityInfo.packageName }
        val accessibility = context.getSystemService(AccessibilityManager::class.java)
            ?.getEnabledAccessibilityServiceList(AccessibilityServiceInfo.FEEDBACK_ALL_MASK).orEmpty()
            .mapTo(HashSet()) { it.resolveInfo.serviceInfo.packageName }
        val admins = context.getSystemService(DevicePolicyManager::class.java)?.activeAdmins.orEmpty().mapTo(HashSet()) { it.packageName }
        val listeners = Settings.Secure.getString(context.contentResolver, "enabled_notification_listeners").orEmpty()
            .split(':').mapNotNullTo(HashSet()) { ComponentName.unflattenFromString(it)?.packageName }
        val keyboards = context.getSystemService(InputMethodManager::class.java)?.enabledInputMethodList.orEmpty().mapTo(HashSet()) { it.packageName }
        val sms: String? = attempt { Telephony.Sms.getDefaultSmsPackage(context) }
        val dialer: String? = attempt { context.getSystemService(TelecomManager::class.java)?.defaultDialerPackage }
        val power: PowerManager = context.getSystemService(PowerManager::class.java)
    }

    private fun facts(info: PackageInfo, app: ApplicationInfo, powers: Powers): AppFacts {
        val name = info.packageName
        val system = app.flags and ApplicationInfo.FLAG_SYSTEM != 0
        val installer = if (system) null else installer(name)
        return AppFacts(
            packageName = name,
            label = app.loadLabel(pm).toString(),
            uid = app.uid,
            source = if (system) Source.SYSTEM else source(name, installer),
            installerName = installer?.let { appName(it) },
            installedAt = info.firstInstallTime,
            updatedAt = info.lastUpdateTime,
            versionName = info.versionName.orEmpty(),
            targetSdk = app.targetSdkVersion,
            certSha1 = certificates(info),
            granted = access(info, app),
            hasLauncherIcon = name in powers.launcher,
            enabled = app.enabled,
            usesInternet = info.requestedPermissions?.contains(P.INTERNET) == true,
            debuggable = app.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0,
            accessibilityOn = name in powers.accessibility,
            deviceAdmin = name in powers.admins,
            readsNotifications = name in powers.listeners,
            isKeyboard = name in powers.keyboards,
            isDefaultSms = name == powers.sms,
            isDefaultDialer = name == powers.dialer,
            ignoresBatteryLimits = attempt { powers.power.isIgnoringBatteryOptimizations(name) } == true,
        )
    }

    @Suppress("DEPRECATION")
    private fun installer(name: String): String? = attempt {
        if (Build.VERSION.SDK_INT >= 30) pm.getInstallSourceInfo(name).installingPackageName else pm.getInstallerPackageName(name)
    }

    private fun source(name: String, installer: String?): Source {
        if (Build.VERSION.SDK_INT >= 33) {
            val how = attempt { pm.getInstallSourceInfo(name).packageSource }
            if (how == PackageInstaller.PACKAGE_SOURCE_LOCAL_FILE || how == PackageInstaller.PACKAGE_SOURCE_DOWNLOADED_FILE) return Source.SIDELOADED
        }
        return if (installer in stores) Source.STORE else Source.SIDELOADED
    }

    private fun appName(name: String) = attempt { pm.getApplicationInfo(name, 0).loadLabel(pm).toString() } ?: name

    @Suppress("DEPRECATION")
    private fun certificates(info: PackageInfo): List<String> {
        val signatures = if (Build.VERSION.SDK_INT >= 28) {
            info.signingInfo?.let { if (it.hasMultipleSigners()) it.apkContentsSigners else it.signingCertificateHistory }
        } else {
            info.signatures
        }
        return signatures.orEmpty().map { s ->
            MessageDigest.getInstance("SHA-1").digest(s.toByteArray()).joinToString("") { "%02X".format(it) }
        }
    }

    private fun access(info: PackageInfo, app: ApplicationInfo): Set<Access> {
        val out = HashSet<Access>()
        val requested = info.requestedPermissions ?: return out
        val flags = info.requestedPermissionsFlags
        for ((i, permission) in requested.withIndex()) {
            val granted = flags != null && flags[i] and PackageInfo.REQUESTED_PERMISSION_GRANTED != 0
            if (granted) permissions[permission]?.let(out::add)
            // These are switches in Settings rather than normal permissions.
            special[permission]?.let { (op, access) -> if (allowed(op, app.uid, info.packageName)) out += access }
        }
        return out
    }

    @Suppress("DEPRECATION")
    private fun allowed(op: String, uid: Int, name: String): Boolean = attempt {
        val mode = if (Build.VERSION.SDK_INT >= 29) ops.unsafeCheckOpNoThrow(op, uid, name) else ops.checkOpNoThrow(op, uid, name)
        mode == AppOpsManager.MODE_ALLOWED
    } == true

    private companion object {
        val stores = setOf(
            "com.android.vending", "com.sec.android.app.samsungapps", "com.huawei.appmarket", "com.xiaomi.mipicks",
            "com.xiaomi.market", "com.amazon.venezia", "org.fdroid.fdroid", "org.fdroid.basic", "com.heytap.market",
            "com.oppo.market", "com.bbk.appstore", "com.vivo.appstore", "com.hihonor.appmarket", "com.facebook.system",
        )

        val permissions = mapOf(
            P.RECORD_AUDIO to Access.MICROPHONE,
            P.CAMERA to Access.CAMERA,
            P.ACCESS_FINE_LOCATION to Access.LOCATION,
            P.ACCESS_COARSE_LOCATION to Access.LOCATION,
            "android.permission.ACCESS_BACKGROUND_LOCATION" to Access.BACKGROUND_LOCATION,
            P.READ_SMS to Access.SMS,
            P.RECEIVE_SMS to Access.SMS,
            P.SEND_SMS to Access.SEND_SMS,
            P.READ_CALL_LOG to Access.CALL_LOG,
            P.READ_PHONE_STATE to Access.PHONE,
            P.CALL_PHONE to Access.PHONE,
            P.READ_CONTACTS to Access.CONTACTS,
            P.READ_CALENDAR to Access.CALENDAR,
            P.READ_EXTERNAL_STORAGE to Access.FILES,
            "android.permission.READ_MEDIA_IMAGES" to Access.FILES,
            "android.permission.READ_MEDIA_VIDEO" to Access.FILES,
            "android.permission.READ_MEDIA_AUDIO" to Access.FILES,
            P.BODY_SENSORS to Access.BODY,
            "android.permission.ACTIVITY_RECOGNITION" to Access.BODY,
            "android.permission.BLUETOOTH_SCAN" to Access.NEARBY,
            "android.permission.NEARBY_WIFI_DEVICES" to Access.NEARBY,
        )

        val special = mapOf(
            P.SYSTEM_ALERT_WINDOW to ("android:system_alert_window" to Access.OVERLAY),
            "android.permission.MANAGE_EXTERNAL_STORAGE" to ("android:manage_external_storage" to Access.ALL_FILES),
            P.REQUEST_INSTALL_PACKAGES to ("android:request_install_packages" to Access.INSTALL_APPS),
            P.PACKAGE_USAGE_STATS to ("android:get_usage_stats" to Access.USAGE),
        )
    }
}

/** Phones differ in what they let apps read. A refused question must not stop the scan. */
internal inline fun <T> attempt(block: () -> T): T? = try {
    block()
} catch (_: RuntimeException) {
    null
} catch (_: PackageManager.NameNotFoundException) {
    null
}
