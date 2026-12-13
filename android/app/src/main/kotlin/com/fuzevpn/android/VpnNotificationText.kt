package com.fuzevpn.android

import android.content.Context

/**
 * The words of the VPN notification: its title and its text, each a string resource that takes the
 * protocol label (« WireGuard », « AmneziaWG », the localized stealth mode name, « OpenVPN »,
 * or « VPN » without a protocol) when it has one.
 * VpnForegroundService.notificationFor shows them. Decided apart from Android's Notification so that
 * the bridge-host suite renders what each call of the bridge leaves shown (fakes/HostSingletons.kt).
 */
internal data class VpnNotificationText(val title: Int, val text: Int, val protocolLabel: String) {
    fun title(context: Context): String = render(context, title)

    fun text(context: Context): String = render(context, text)

    private fun render(context: Context, id: Int): String =
        if (id == R.string.vpn_notification_title || id == R.string.vpn_system_action_required ||
            id == R.string.vpn_tile_setup_required) context.getString(id)
        else context.getString(id, protocolLabel)

    companion object {
        const val DEFAULT_STEALTH_LABEL = "Stealth"

        /**
         * [actionRequired]: the bridge decided that the traffic leaves outside the VPN (no tunnel, no
         * unconfirmed stop, no lockdown: AndroidVpnBridge.trafficUnprotected) of an ERROR or a CONNECTING;
         * with IDLE, that a stop is left to Android's settings. [waitingForNetwork]: a WireGuard recovery,
         * or a system start without a tunnel of this app (a process restart, Android's own start of the
         * permanent VPN), waiting for a network before its next attempt. [stealth]: the WireGuard
         * tunnel goes through the stealth engine (VpnState.stealth). [stealthStalled]: that tunnel
         * recovers without any usable stealth entry (stealth_recovery_stalled): it keeps its interface,
         * so the text still says that the traffic is blocked, and the title sends the user to the app,
         * where the state says why. [openApp] asks the user to open the app on a failed restore,
         * whether or not Android blocks traffic.
         */
        fun of(protocol: VpnProtocol?, status: VpnStatus, reconnecting: Boolean = false,
               actionRequired: Boolean = false, waitingForNetwork: Boolean = false,
               stealth: Boolean = false, stealthStalled: Boolean = false, openApp: Boolean = false,
               amnezia: Boolean = false, stealthLabel: String = DEFAULT_STEALTH_LABEL): VpnNotificationText {
            val label = protocol?.let { protocolLabel(it, stealth, amnezia, stealthLabel) } ?: "VPN"
            val title = if (openApp && status == VpnStatus.ERROR) R.string.vpn_tile_setup_required
                else R.string.vpn_notification_title
            return when {
                // A wait for a network says so, as a WireGuard recovery's does (campaign 28/11, E1). Without
                // a tunnel and without Android's lockdown, the text still says that the traffic is not
                // protected, as the restore says it before each attempt and during its pauses (not during
                // an attempt's handshake, which the engine's notification shows: a known limit), and the
                // wait takes the title: both stay shown in the collapsed notification on every Android
                // version. With the lockdown, the text says the wait and nothing claims the traffic is
                // unprotected.
                waitingForNetwork && status == VpnStatus.CONNECTING -> if (actionRequired) {
                    VpnNotificationText(R.string.vpn_notification_waiting_network, R.string.vpn_notification_unprotected, label)
                } else {
                    VpnNotificationText(title, R.string.vpn_notification_waiting_network, label)
                }
                // An error, or a restore still connecting, that leaves traffic outside the VPN.
                actionRequired && (status == VpnStatus.ERROR || status == VpnStatus.CONNECTING) ->
                    VpnNotificationText(title, R.string.vpn_notification_unprotected, label)
                // With IDLE: stopped in Android's settings.
                actionRequired -> VpnNotificationText(title, R.string.vpn_system_action_required, label)
                waitingForNetwork -> VpnNotificationText(title, R.string.vpn_notification_waiting_network, label)
                // The tunnel stays and blocks the traffic: never « non protégé ».
                !amnezia && stealthStalled && status == VpnStatus.CONNECTING && reconnecting -> VpnNotificationText(
                    R.string.vpn_tile_setup_required, R.string.vpn_notification_reconnecting, label)
                else -> VpnNotificationText(title, when (status) {
                    VpnStatus.CONNECTED -> R.string.vpn_notification_connected
                    VpnStatus.CONNECTING, VpnStatus.PREPARING, VpnStatus.AUTHORIZING ->
                        if (reconnecting) R.string.vpn_notification_reconnecting else R.string.vpn_notification_connecting
                    VpnStatus.DISCONNECTING -> R.string.vpn_notification_disconnecting
                    VpnStatus.ERROR -> R.string.vpn_notification_interrupted
                    VpnStatus.IDLE -> R.string.vpn_notification_title
                }, label)
            }
        }

        /** The notification and tile use the same localized label for stealth mode as the app. */
        fun protocolLabel(
            protocol: VpnProtocol,
            stealth: Boolean,
            amnezia: Boolean,
            stealthLabel: String,
        ): String = when (protocol) {
            VpnProtocol.WIREGUARD -> when {
                amnezia -> "AmneziaWG"
                stealth -> stealthLabel
                else -> "WireGuard"
            }
            VpnProtocol.OPENVPN -> "OpenVPN"
        }
    }
}
