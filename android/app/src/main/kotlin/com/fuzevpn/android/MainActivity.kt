package com.fuzevpn.android

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.view.View
import io.flutter.embedding.android.FlutterActivity
import io.flutter.embedding.android.FlutterActivityLaunchConfigs.BackgroundMode
import io.flutter.embedding.engine.FlutterEngine

/** Flutter entry point; all platform communication is deliberately centralized. */
class MainActivity : FlutterActivity() {
    private var vpnBridge: AndroidVpnBridge? = null
    private var billingBridge: PlayBillingBridge? = null
    private var googleAuthBridge: GoogleAuthBridge? = null
    private var turnstileBridge: NativeTurnstileBridge? = null
    /** False for a copy started for a result, kept in the caller's task: it finishes without the bridges. */
    private var drivesApp = false

    override fun onCreate(savedInstanceState: Bundle?) {
        // Exported: any app can start it. FlutterActivity and its plugins read the engine,
        // entry point, route and engine flags from the launch intent, so they get the launcher's.
        intent = launcherIntent()
        // Decided before super.onCreate, which creates the engine. A copy must not take the
        // process-wide bridges from the running screen.
        drivesApp = LaunchInstancePolicy.drivesApp(isTaskRoot, startedForResult = callingActivity != null)
        super.onCreate(savedInstanceState)
        if (!drivesApp) finish()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(launcherIntent())
    }

    /** A finished copy never reaches onStart, so this engine never runs Dart. */
    override fun provideFlutterEngine(context: Context): FlutterEngine? =
        if (drivesApp) null else FlutterEngine(context, null, false)

    override fun configureFlutterEngine(flutterEngine: FlutterEngine) {
        super.configureFlutterEngine(flutterEngine)
        if (!drivesApp) return
        vpnBridge = AndroidVpnBridge.obtain(
            applicationContext,
            this,
            flutterEngine.dartExecutor.binaryMessenger,
        )
        billingBridge = PlayBillingBridge.attach(
            this,
            flutterEngine.dartExecutor.binaryMessenger,
        )
        googleAuthBridge = GoogleAuthBridge(this, flutterEngine.dartExecutor.binaryMessenger)
        turnstileBridge = NativeTurnstileBridge(this, flutterEngine.dartExecutor.binaryMessenger)
        DeviceProfile.register(this, flutterEngine.dartExecutor.binaryMessenger)
    }

    override fun onResume() {
        super.onResume()
        vpnBridge?.onActivityResumed()
        billingBridge?.onActivityResumed()
        googleAuthBridge?.onActivityResumed()
        turnstileBridge?.onActivityResumed()
    }

    /**
     * On a TV the first key of the remote reaches Flutter. A window opened in touch mode, after a
     * pointer or a touch panel was used, gives no view the focus, and Android then spends the first
     * navigation key, OK included, on leaving that mode: the button the app already shows as
     * focused did not answer it. The Flutter view, focusable in both modes, takes the focus itself.
     */
    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (!hasFocus || !drivesApp || !DeviceProfile.television(applicationContext)) return
        val flutterView = findViewById<View>(FLUTTER_VIEW_ID) ?: return
        if (!flutterView.hasFocus()) flutterView.requestFocus()
    }

    override fun onPause() {
        vpnBridge?.onActivityPaused(this)
        turnstileBridge?.onActivityPaused()
        googleAuthBridge?.onActivityPaused()
        billingBridge?.onActivityPaused()
        super.onPause()
    }

    override fun cleanUpFlutterEngine(flutterEngine: FlutterEngine) {
        closeEngineBridges()
        super.cleanUpFlutterEngine(flutterEngine)
    }

    /** The bridges of one Flutter engine, closed once: by its cleanup or by onDestroy. */
    private fun closeEngineBridges() {
        turnstileBridge?.close()
        turnstileBridge = null
        googleAuthBridge?.close()
        googleAuthBridge = null
        billingBridge?.close()
        billingBridge = null
    }

    @Deprecated("Deprecated in Android SDK")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        if (vpnBridge?.onActivityResult(requestCode, resultCode, data) == true) return
        super.onActivityResult(requestCode, resultCode, data)
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray,
    ) {
        if (vpnBridge?.onRequestPermissionsResult(requestCode, permissions, grantResults) == true) return
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
    }

    override fun onDestroy() {
        closeEngineBridges()
        vpnBridge?.detachFromActivity(this)
        vpnBridge = null
        super.onDestroy()
    }

    // Fixed Flutter settings, never read from a launch intent: no cached engine, no deep link.
    override fun getCachedEngineId(): String? = null
    override fun getCachedEngineGroupId(): String? = null
    override fun shouldDestroyEngineWithHost(): Boolean = true
    override fun getDartEntrypointFunctionName(): String = "main"
    override fun getDartEntrypointArgs(): List<String>? = null
    override fun getInitialRoute(): String = "/"
    override fun getBackgroundMode(): BackgroundMode = BackgroundMode.opaque
    override fun shouldRestoreAndSaveState(): Boolean = true
    override fun shouldHandleDeeplinking(): Boolean = false

    /** No extras, data, clip data or selector: only what the launcher itself sends. */
    private fun launcherIntent(): Intent = Intent(this, MainActivity::class.java)
        .setAction(Intent.ACTION_MAIN)
        .addCategory(Intent.CATEGORY_LAUNCHER)
}
