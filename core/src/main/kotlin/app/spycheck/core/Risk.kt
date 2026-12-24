package app.spycheck.core

enum class Level { OK, REVIEW, DANGER }

data class Finding(val level: Level, val title: String, val detail: String)

/** The sensitive things an app has actually been allowed to do. */
enum class Access(val label: String) {
    MICROPHONE("Microphone"),
    CAMERA("Camera"),
    LOCATION("Location"),
    BACKGROUND_LOCATION("Location in the background"),
    SMS("Read text messages"),
    SEND_SMS("Send text messages"),
    CALL_LOG("Call history"),
    PHONE("Phone calls and number"),
    CONTACTS("Contacts"),
    CALENDAR("Calendar"),
    FILES("Files, photos and videos"),
    ALL_FILES("All files on the phone"),
    BODY("Body sensors and activity"),
    NEARBY("Nearby devices"),
    OVERLAY("Draw over other apps"),
    INSTALL_APPS("Install other apps"),
    USAGE("See which apps you use"),
}

enum class Source { STORE, SIDELOADED, SYSTEM }

/** Everything the scanner reads about one installed app. */
data class AppFacts(
    val packageName: String,
    val label: String,
    val uid: Int = -1,
    val source: Source = Source.STORE,
    val installerName: String? = null,
    val installedAt: Long = 0,
    val updatedAt: Long = 0,
    val versionName: String = "",
    val targetSdk: Int = 35,
    val certSha1: List<String> = emptyList(),
    val granted: Set<Access> = emptySet(),
    val hasLauncherIcon: Boolean = true,
    val enabled: Boolean = true,
    val usesInternet: Boolean = true,
    val debuggable: Boolean = false,
    val accessibilityOn: Boolean = false,
    val deviceAdmin: Boolean = false,
    val readsNotifications: Boolean = false,
    val isKeyboard: Boolean = false,
    val isDefaultSms: Boolean = false,
    val isDefaultDialer: Boolean = false,
    val ignoresBatteryLimits: Boolean = false,
)

data class AppReport(val facts: AppFacts, val level: Level, val score: Int, val findings: List<Finding>, val known: KnownThreat? = null)

/**
 * Turns facts into a verdict. Known spy apps are DANGER on their own. Everything else is scored
 * on combinations, because a single powerful permission is normal for many honest apps.
 */
object RiskEngine {
    const val REVIEW_AT = 25
    const val DANGER_AT = 70

    private val disguises = Regex(
        "^(android|system|settings?|google( play)?( services)?|play (store|services|protect)|" +
            "(system|software|security|android|google|phone|device) (services?|updates?|settings?|health|manager|helper|framework)|" +
            "(sync|update|wi-?fi|battery|backup|device) (services?|helper|health))$",
        RegexOption.IGNORE_CASE,
    )

    fun assess(a: AppFacts, known: KnownThreat?): AppReport {
        val out = ArrayList<Finding>()
        var score = 0
        fun add(points: Int, title: String, detail: String) {
            score += points
            out += Finding(if (points >= 25) Level.REVIEW else Level.OK, title, detail)
        }

        if (known != null) {
            if (known.stalkerware) {
                score += 100
                out += Finding(
                    Level.DANGER, "Known spy app: ${known.name}",
                    "This app matches a public list of stalkerware, which secretly sends your messages, calls or location to someone else.",
                )
            } else {
                add(
                    40, "Known monitoring app: ${known.name}",
                    "This app openly monitors a phone, for example for parents or employers. If you did not agree to it, remove it.",
                )
            }
        }
        // Apps that came with the phone hold powerful access by design, so rules would only add noise.
        if (a.source == Source.SYSTEM) return report(a, score, out, known)

        val outside = a.source == Source.SIDELOADED
        val spying = a.granted.intersect(
            setOf(
                Access.MICROPHONE, Access.CAMERA, Access.LOCATION, Access.SMS, Access.CALL_LOG,
                Access.CONTACTS, Access.ALL_FILES,
            ),
        )

        if (a.accessibilityOn) add(
            30, "Can read and control your screen",
            "It is switched on as an accessibility service, so it can see everything shown and tap for you. Password managers use this honestly. Spy apps and banking malware depend on it.",
        )
        if (a.deviceAdmin) add(
            25, "Is a device administrator",
            "It can lock or wipe the phone and is harder to uninstall. Work email apps may need this.",
        )
        if (a.readsNotifications) add(
            15, "Reads your notifications",
            "It sees every notification, including message previews and login codes. Smartwatch apps need this.",
        )
        if (!a.hasLauncherIcon && a.enabled) {
            val serious = spying.isNotEmpty() || a.accessibilityOn || a.deviceAdmin || a.readsNotifications
            when {
                serious -> add(
                    30, "Hidden from your app list",
                    "It has no icon you can tap, yet it holds sensitive access. Spy apps hide this way.",
                )
                outside -> add(15, "Has no app icon", "You will not see it among your apps. Add-ons and themes are often like this.")
            }
        }
        if (outside) add(
            15, "Not from an app store",
            "It was installed from a file or by a computer, so no store has checked it.",
        )
        if (disguises.matches(a.label.trim())) add(
            35, "Uses a system-like name",
            "It calls itself \"${a.label}\" but did not come with the phone. Spy apps pick names like this to be ignored.",
        )
        if (a.targetSdk < 23) add(
            20, "Built for a very old Android",
            "Apps like this get all their permissions at install, without asking you.",
        )
        if (a.debuggable) add(10, "Test build", "It is a developer version, which real published apps never are.")
        if (a.accessibilityOn && Access.OVERLAY in a.granted) add(
            15, "Can cover other apps",
            "Together with screen control, this lets an app show fake login screens.",
        )
        val messages = Access.SMS in a.granted && !a.isDefaultSms
        if (messages) add(
            if (outside) 20 else 10, "Reads your text messages",
            "It is not your messaging app, but it can read SMS, including bank and login codes.",
        )
        if (Access.CALL_LOG in a.granted && !a.isDefaultDialer) add(
            if (outside) 15 else 5, "Reads your call history",
            "It is not your phone app, but it can see who you call.",
        )
        if (Access.BACKGROUND_LOCATION in a.granted) add(
            if (outside) 20 else 5, "Follows your location all the time",
            "It can read your location even when you are not using it.",
        )
        if (outside && Access.MICROPHONE in a.granted) add(10, "Can record sound", "The microphone is allowed.")
        if (outside && Access.CAMERA in a.granted) add(5, "Can use the camera", "The camera is allowed.")
        if (outside && spying.size >= 4) add(
            15, "Holds many sensitive permissions at once",
            spying.joinToString(", ") { it.label },
        )
        if (outside && Access.INSTALL_APPS in a.granted) add(10, "Can install other apps", "It may add more apps to your phone.")
        if (a.isKeyboard) add(
            if (outside) 30 else 10, "Is one of your keyboards",
            "A keyboard sees everything you type in it, including passwords.",
        )
        if (outside && a.ignoresBatteryLimits && spying.isNotEmpty()) add(
            5, "Runs without battery limits", "It is allowed to stay active in the background.",
        )
        return report(a, score, out, known)
    }

    private fun report(a: AppFacts, score: Int, findings: List<Finding>, known: KnownThreat?): AppReport {
        val level = when {
            score >= DANGER_AT -> Level.DANGER
            score >= REVIEW_AT -> Level.REVIEW
            else -> Level.OK
        }
        return AppReport(a, level, score, findings.sortedByDescending { it.level }, known)
    }
}
