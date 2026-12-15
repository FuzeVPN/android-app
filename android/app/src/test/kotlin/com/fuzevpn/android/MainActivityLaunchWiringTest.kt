package com.fuzevpn.android

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The exported launcher activity. Any app can start it with any extras and data, and Flutter's
 * embedding reads its engine, entry point, route and engine flags from that intent. JVM tests
 * have neither Android's task manager nor FlutterActivity, so this wiring is pinned in the source.
 */
class MainActivityLaunchWiringTest {
    private fun source(path: String): String = listOf("src/main", "android/app/src/main")
        .map { File(it, path) }
        .first { it.isFile }
        .readText()
        .replace("\r\n", "\n")

    private val activity = source("kotlin/com/fuzevpn/android/MainActivity.kt")
    /** Without comments, which name what the code must not do. */
    private val activityCode = activity.replace(Regex("(?s)/\\*.*?\\*/|//[^\\n]*"), "")

    private fun manifestEntry(): String {
        val manifest = source("AndroidManifest.xml").replace(Regex("(?s)<!--.*?-->"), "")
        val at = manifest.indexOf("android:name=\"com.fuzevpn.android.MainActivity\"")
        assertTrue(manifest, at >= 0)
        return manifest.substring(manifest.lastIndexOf("<activity", at), manifest.indexOf("</activity>", at))
    }

    // One instance at the root of its own task, which no other app's activity can join (empty
    // affinity). A launch reaches it through onNewIntent.
    @Test fun theLauncherActivityIsOneInstanceInATaskOfItsOwn() {
        val entry = manifestEntry()
        assertTrue(entry, entry.contains("android:exported=\"true\""))
        assertTrue(entry, entry.contains("android:launchMode=\"singleTask\""))
        assertTrue(entry, entry.contains("android:taskAffinity=\"\""))
        assertFalse(entry, entry.contains("allowTaskReparenting"))
    }

    // Flutter's default is to push the intent's data URI as a route, on start and on every new intent.
    @Test fun theAppHasNoDeepLink() {
        val entry = manifestEntry()
        assertTrue(entry, Regex("<meta-data\\s+android:name=\"flutter_deeplinking_enabled\"\\s+android:value=\"false\"\\s*/>")
            .containsMatchIn(entry))
        val filters = Regex("(?s)<intent-filter>(.*?)</intent-filter>").findAll(entry).toList()
        assertEquals(1, filters.size)
        assertEquals(listOf("android.intent.action.MAIN", "android.intent.category.LAUNCHER",
            "android.intent.category.LEANBACK_LAUNCHER"),
            Regex("android:name=\"([^\"]+)\"").findAll(filters.single().groupValues[1]).map { it.groupValues[1] }.toList())
        assertFalse(entry, entry.contains("<data"))
        assertTrue(activityCode.contains("override fun shouldHandleDeeplinking(): Boolean = false"))
    }

    // FlutterActivity, its delegate and the plugin registry read getIntent() directly; onNewIntent
    // hands its intent to the plugins and to the route push. Both only ever see the launcher's intent.
    @Test fun flutterAndItsPluginsOnlySeeTheLauncherIntent() {
        val create = block(activityCode, "override fun onCreate(savedInstanceState: Bundle?)")
        val replaced = create.indexOf("intent = launcherIntent()")
        assertTrue(create, replaced >= 0 && replaced < create.indexOf("super.onCreate(savedInstanceState)"))
        val newIntent = block(activityCode, "override fun onNewIntent(intent: Intent)")
        assertTrue(newIntent, newIntent.contains("super.onNewIntent(launcherIntent())"))
        // The received intent is named once, in the parameter list, and never used.
        assertEquals(newIntent, 1, newIntent.split("intent").size - 1)
        // Built from nothing: no parameter, so nothing of a received intent can be copied.
        val launcher = activityCode.substring(activityCode.indexOf("private fun launcherIntent(): Intent ="))
        assertTrue(launcher, launcher.startsWith("private fun launcherIntent(): Intent = Intent(this, MainActivity::class.java)"))
        assertTrue(launcher, launcher.contains(".setAction(Intent.ACTION_MAIN)") && launcher.contains(".addCategory(Intent.CATEGORY_LAUNCHER)"))
        for (read in listOf("Extra", "extras", ".data", "dataString", "clipData", "selector", "getIntent", "setIntent")) {
            assertFalse(read, activityCode.contains(read))
        }
    }

    // Every FlutterActivity setting that the 3.47.8 embedding reads from the intent, at the value
    // a plain launch gives it. getFlutterShellArgs and getAppBundlePath read the replaced intent.
    @Test fun flutterSettingsAreFixed() {
        for (setting in listOf(
            "override fun getCachedEngineId(): String? = null",
            "override fun getCachedEngineGroupId(): String? = null",
            "override fun shouldDestroyEngineWithHost(): Boolean = true",
            "override fun getDartEntrypointFunctionName(): String = \"main\"",
            "override fun getDartEntrypointArgs(): List<String>? = null",
            "override fun getInitialRoute(): String = \"/\"",
            "override fun getBackgroundMode(): BackgroundMode = BackgroundMode.opaque",
            "override fun shouldRestoreAndSaveState(): Boolean = true",
        )) {
            assertTrue(setting, activityCode.contains(setting))
        }
    }

    // A start for a result puts a second instance in the caller's task, despite singleTask, and the
    // caller can finish itself to make it that task's root. LaunchInstancePolicyTest runs the rule;
    // here, its inputs. The copy finishes before onStart, runs no Dart and never takes the
    // process-wide VPN and billing bridges from the running screen.
    @Test fun aCopyInAnotherAppsTaskNeverTakesTheBridges() {
        val create = block(activityCode, "override fun onCreate(savedInstanceState: Bundle?)")
        val decided = create.indexOf(
            "drivesApp = LaunchInstancePolicy.drivesApp(isTaskRoot, startedForResult = callingActivity != null)")
        val created = create.indexOf("super.onCreate(savedInstanceState)")
        assertTrue(create, decided in 0 until created)
        // Set nowhere else: false (a copy) until decided.
        assertTrue(activityCode.contains("private var drivesApp = false"))
        assertEquals(1, Regex("(?<!var )drivesApp =").findAll(activityCode).count())
        assertTrue(create, create.indexOf("if (!drivesApp) finish()") > created)
        assertTrue(activityCode.contains(
            "override fun provideFlutterEngine(context: Context): FlutterEngine? =\n        if (drivesApp) null else FlutterEngine(context, null, false)"))
        val configure = block(activityCode, "override fun configureFlutterEngine(flutterEngine: FlutterEngine)")
        val guard = configure.indexOf("if (!drivesApp) return")
        assertTrue(configure, guard > configure.indexOf("super.configureFlutterEngine(flutterEngine)"))
        for (bridge in listOf("AndroidVpnBridge.obtain(", "PlayBillingBridge.attach(", "GoogleAuthBridge(", "NativeTurnstileBridge(",
            "DeviceProfile.register(")) {
            assertTrue(bridge, configure.indexOf(bridge) > guard)
            assertEquals(bridge, 1, activityCode.split(bridge).size - 1)
        }
    }

    // A window opened in touch mode gives no view the focus, and Android spends the first navigation
    // key on leaving that mode: OK on the remote did nothing on the button shown as focused (found on
    // the Android TV 16 VM, 14/12/2026). Only the instance that runs Dart, and only on a TV.
    @Test fun onATelevisionTheFlutterViewTakesTheFocusWithItsWindow() {
        val focus = block(activityCode, "override fun onWindowFocusChanged(hasFocus: Boolean)")
        val guard = focus.indexOf("if (!hasFocus || !drivesApp || !DeviceProfile.television(applicationContext)) return")
        assertTrue(focus, guard > focus.indexOf("super.onWindowFocusChanged(hasFocus)"))
        val view = focus.indexOf("val flutterView = findViewById<View>(FLUTTER_VIEW_ID) ?: return")
        assertTrue(focus, view > guard)
        assertTrue(focus, focus.indexOf("if (!flutterView.hasFocus()) flutterView.requestFocus()") > view)
    }

    /** The braces-balanced body that follows [start]; these bodies hold no brace in a string. */
    private fun block(source: String, start: String): String {
        val at = source.indexOf(start)
        assertTrue("missing: $start", at >= 0)
        val open = source.indexOf('{', at)
        var depth = 0
        for (index in open until source.length) {
            when (source[index]) {
                '{' -> depth += 1
                '}' -> if (--depth == 0) return source.substring(at, index + 1)
            }
        }
        throw AssertionError("unbalanced: $start")
    }
}
