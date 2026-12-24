package app.spycheck

import android.os.ParcelFileDescriptor
import androidx.test.platform.app.InstrumentationRegistry

/** Runs a command as the adb shell user, which is a different "app" than the one under test. */
fun shell(command: String): String =
    ParcelFileDescriptor.AutoCloseInputStream(InstrumentationRegistry.getInstrumentation().uiAutomation.executeShellCommand(command))
        .use { it.readBytes().decodeToString() }

fun waitFor(what: String, seconds: Int = 30, detail: () -> String = { "" }, condition: () -> Boolean) {
    val end = System.currentTimeMillis() + seconds * 1000L
    while (!condition()) {
        if (System.currentTimeMillis() > end) throw AssertionError("Timed out waiting for: $what. ${detail().replace('\n', ' ')}")
        Thread.sleep(200)
    }
}

fun screenshot(name: String) {
    shell("mkdir -p /sdcard/Download/spycheck")
    shell("screencap -p /sdcard/Download/spycheck/$name.png")
}
