package com.fuzevpn.android

// Gradle generates BuildConfig and R in the application build.
object BuildConfig {
    const val DEBUG = false
    const val BUILD_TYPE = "release"
    /** False: the Maven debug runtime. As below, for one test. */
    @Volatile var USE_PATCHED_WIREGUARD_AAR = true
    const val DEBUG_API_BASE_URL = ""
    /** The stealth engine the build declares (empty: none); a test may change it, HarnessControl.reset restores it. */
    @Volatile var STEALTH_ENGINE_VERSION = "26.11.9"
}

object R {
    object string {
        const val vpn_notification_title = 1
        const val vpn_tile_label = 2
        const val vpn_tile_working = 3
        const val vpn_tile_connected = 4
        const val vpn_tile_waiting_network = 5
        const val vpn_tile_reconnecting = 6
        const val vpn_tile_connecting = 7
        const val vpn_tile_disconnecting = 8
        const val vpn_tile_setup_required = 9
        const val vpn_tile_interrupted = 10
        const val vpn_tile_ready = 11
        const val vpn_notification_connected = 12
        const val vpn_notification_connecting = 13
        const val vpn_notification_disconnecting = 14
        const val vpn_notification_interrupted = 15
        const val vpn_notification_reconnecting = 16
        const val vpn_system_action_required = 17
        const val vpn_notification_unprotected = 18
        const val vpn_notification_waiting_network = 19
        const val vpn_protocol_stealth = 20
        const val vpn_protocol_automatic = 21
    }
}
