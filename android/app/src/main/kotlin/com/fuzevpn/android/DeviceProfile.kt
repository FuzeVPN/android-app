package com.fuzevpn.android

import android.app.UiModeManager
import android.content.Context
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.os.Build
import io.flutter.plugin.common.BinaryMessenger
import io.flutter.plugin.common.MethodChannel

/**
 * What kind of device runs the app, read once by Dart at startup: a TV (driven by a remote, seen from
 * afar) and the store the app may sell through. Fire TV has neither Google Play nor its billing.
 */
internal object DeviceProfile {
    /** Amazon's own feature for Fire TV devices, and the Amazon Appstore's installer package. */
    private const val FIRE_TV_FEATURE = "amazon.hardware.fire_tv"
    private const val AMAZON_APPSTORE = "com.amazon.venezia"
    private const val GOOGLE_PLAY = "com.android.vending"
    private val HANDHELD: Map<String, Any> = mapOf("television" to false, "amazon" to false)

    fun register(context: Context, messenger: BinaryMessenger) {
        val appContext = context.applicationContext
        MethodChannel(messenger, "com.fuzevpn/device").setMethodCallHandler { call, result ->
            when (call.method.takeIf { call.arguments == null }) {
                // Unreadable: a phone sold through Google Play, the app's usual behaviour. No error code.
                "getProfile" -> result.success(try { read(appContext) } catch (_: RuntimeException) { HANDHELD })
                "networkAnswered" -> {
                    UpdateNotes.networkKept(appContext)
                    result.success(null)
                }
                "networkMaybeCut" -> result.success(UpdateNotes.networkMaybeCut(appContext))
                else -> result.notImplemented()
            }
        }
    }

    /** Whether a remote drives the app. Unreadable: a phone, as for Dart. */
    fun television(context: Context): Boolean = try {
        read(context)["television"] == true
    } catch (_: RuntimeException) {
        false
    }

    fun read(context: Context): Map<String, Any> {
        val packages = context.packageManager
        val uiMode = (context.getSystemService(Context.UI_MODE_SERVICE) as? UiModeManager)?.currentModeType
        val fireTv = packages.hasSystemFeature(FIRE_TV_FEATURE)
        val television = uiMode == Configuration.UI_MODE_TYPE_TELEVISION ||
            packages.hasSystemFeature(PackageManager.FEATURE_LEANBACK) || fireTv
        // Use the installer only to select the update link. Never assume that
        // a sideload or an unknown source can be replaced by a Play build.
        val source = installer(context)
        return mapOf(
            "television" to television,
            "amazon" to (fireTv || source == AMAZON_APPSTORE),
            "play_install" to (!fireTv && source == GOOGLE_PLAY),
        )
    }

    /** The package that installed this app; null for a sideload or when Android does not say. */
    private fun installer(context: Context): String? = try {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            context.packageManager.getInstallSourceInfo(context.packageName).installingPackageName
        } else {
            @Suppress("DEPRECATION") context.packageManager.getInstallerPackageName(context.packageName)
        }
    } catch (_: PackageManager.NameNotFoundException) {
        null
    } catch (_: IllegalArgumentException) {
        null
    }
}
