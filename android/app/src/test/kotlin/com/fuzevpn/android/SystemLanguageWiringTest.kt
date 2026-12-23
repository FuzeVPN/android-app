package com.fuzevpn.android

import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * A tunnel runs without any activity: only the application hears that Android's language changed. The bridge-host
 * suite checks what the bridge then draws again; Android itself calls the application, so the wiring is pinned here.
 */
class SystemLanguageWiringTest {
    private val application = listOf("src/main/kotlin", "android/app/src/main/kotlin")
        .map { File(it, "com/fuzevpn/android/SharedVpnHost.kt") }
        .first { it.isFile }
        .readText()
        .substringAfter("class FuzeVpnApplication : Application() {")

    @Test fun theApplicationTellsTheBridgeAndroidsLanguagesAtItsStartAndAtEachChange() {
        val start = application.substringAfter("override fun onCreate() {").substringBefore("\n    }")
        assertTrue(start, start.contains(
            "AndroidVpnBridge.obtain(this).onSystemLanguages(resources.configuration.locales.toLanguageTags())"))
        val changed = application.substringAfter("override fun onConfigurationChanged(newConfig: Configuration) {", "")
            .substringBefore("\n    }")
        assertTrue(changed, changed.contains("super.onConfigurationChanged(newConfig)"))
        assertTrue(changed, changed.contains(
            "AndroidVpnBridge.obtain(this).onSystemLanguages(newConfig.locales.toLanguageTags())"))
    }
}
