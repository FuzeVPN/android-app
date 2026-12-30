package android.provider

import android.content.ContentResolver

object Settings {
    const val ACTION_VPN_SETTINGS = "android.settings.VPN_SETTINGS"

    object Secure {
        /**
         * Readable by key, as Android lets an app that is neither system nor privileged read them.
         * Android 12+ (SDK_INT >= 31): always_on_vpn_lockdown is @Readable, always_on_vpn_app is not
         * (SecurityException), whatever this flag says. Android 8 to 11 let it read both: true models
         * that; false (the default) refuses every read there, which leaves the checks neutral.
         */
        @Volatile var readable = false
        @Volatile var alwaysOnVpnApp: String? = null
        @Volatile var onPermanentVpnRead: (() -> Unit)? = null
        /** always_on_vpn_lockdown as Android stores it: "1" when the permanent VPN blocks traffic without it. */
        @Volatile var alwaysOnVpnLockdown: String? = null
        @JvmStatic fun getString(resolver: ContentResolver?, name: String): String? {
            val android12 = android.os.Build.VERSION.SDK_INT >= 31
            if (android12 && name != "always_on_vpn_lockdown" || !android12 && !readable) {
                throw SecurityException("Settings key: <$name> is not readable")
            }
            return when (name) {
                "always_on_vpn_app" -> alwaysOnVpnApp.also { onPermanentVpnRead?.invoke() }
                "always_on_vpn_lockdown" -> alwaysOnVpnLockdown
                else -> null
            }
        }
        fun reset() { readable = false; alwaysOnVpnApp = null; alwaysOnVpnLockdown = null; onPermanentVpnRead = null }
    }
}
