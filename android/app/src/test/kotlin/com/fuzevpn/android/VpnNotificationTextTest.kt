package com.fuzevpn.android

import org.junit.Assert.assertEquals
import org.junit.Test

/** The words of the VPN notification, as VpnForegroundService.notificationFor shows them. */
class VpnNotificationTextTest {
    private fun words(title: Int, text: Int, label: String = "OpenVPN") = VpnNotificationText(title, text, label)

    // VM campaign of 28/11, E1: a system start waiting for a network said « Connexion OpenVPN en cours » or
    // « OpenVPN non connecté · trafic non protégé ». It says the wait: with lockdown as the text; without, as the
    // title, the text keeping the warning.
    @Test fun aWaitForANetworkSaysSoAndKeepsTheWarningWithoutLockdown() {
        assertEquals(words(R.string.vpn_notification_title, R.string.vpn_notification_waiting_network),
            VpnNotificationText.of(VpnProtocol.OPENVPN, VpnStatus.CONNECTING, waitingForNetwork = true))
        assertEquals(words(R.string.vpn_notification_waiting_network, R.string.vpn_notification_unprotected),
            VpnNotificationText.of(VpnProtocol.OPENVPN, VpnStatus.CONNECTING, actionRequired = true, waitingForNetwork = true))
        // A WireGuard recovery's wait, its interface kept, as before.
        assertEquals(words(R.string.vpn_notification_title, R.string.vpn_notification_waiting_network, "WireGuard"),
            VpnNotificationText.of(VpnProtocol.WIREGUARD, VpnStatus.CONNECTING, reconnecting = true, waitingForNetwork = true))
    }

    // A WireGuard tunnel through the stealth engine is named « Stealth », as the application names it; the
    // tile names it so while the state says so, and its profile's protocol otherwise.
    @Test fun aTunnelThroughTheStealthEngineIsNamedStealth() {
        assertEquals(words(R.string.vpn_notification_title, R.string.vpn_notification_connected, "Stealth"),
            VpnNotificationText.of(VpnProtocol.WIREGUARD, VpnStatus.CONNECTED, stealth = true))
        assertEquals(words(R.string.vpn_notification_title, R.string.vpn_notification_reconnecting, "Stealth"),
            VpnNotificationText.of(VpnProtocol.WIREGUARD, VpnStatus.CONNECTING, reconnecting = true, stealth = true))
        assertEquals(words(R.string.vpn_notification_title, R.string.vpn_notification_connected, "WireGuard"),
            VpnNotificationText.of(VpnProtocol.WIREGUARD, VpnStatus.CONNECTED))
        assertEquals(words(R.string.vpn_notification_title, R.string.vpn_notification_connected),
            VpnNotificationText.of(VpnProtocol.OPENVPN, VpnStatus.CONNECTED, stealth = true))

        val stealth = VpnState(VpnStatus.CONNECTED, protocol = VpnProtocol.WIREGUARD, stealth = true)
        assertEquals("Stealth", quickTileProtocolLabel(stealth, VpnProtocol.WIREGUARD))
        assertEquals("WireGuard", quickTileProtocolLabel(stealth.copy(stealth = false), VpnProtocol.WIREGUARD))
        assertEquals("WireGuard", quickTileProtocolLabel(VpnState(VpnStatus.IDLE), VpnProtocol.WIREGUARD))
        assertEquals("OpenVPN", quickTileProtocolLabel(VpnState(VpnStatus.IDLE, stealth = true), VpnProtocol.OPENVPN))
        assertEquals(null, quickTileProtocolLabel(VpnState(VpnStatus.IDLE), null))
    }

    @Test fun everythingElseSaysWhatItSaidBefore() {
        val title = R.string.vpn_notification_title
        assertEquals(words(title, R.string.vpn_notification_unprotected),
            VpnNotificationText.of(VpnProtocol.OPENVPN, VpnStatus.CONNECTING, actionRequired = true))
        assertEquals(words(title, R.string.vpn_notification_unprotected),
            VpnNotificationText.of(VpnProtocol.OPENVPN, VpnStatus.ERROR, actionRequired = true))
        assertEquals(words(title, R.string.vpn_system_action_required, "VPN"),
            VpnNotificationText.of(null, VpnStatus.IDLE, actionRequired = true))
        assertEquals(words(title, R.string.vpn_notification_connecting),
            VpnNotificationText.of(VpnProtocol.OPENVPN, VpnStatus.CONNECTING))
        assertEquals(words(title, R.string.vpn_notification_reconnecting),
            VpnNotificationText.of(VpnProtocol.OPENVPN, VpnStatus.CONNECTING, reconnecting = true))
        assertEquals(words(title, R.string.vpn_notification_connected),
            VpnNotificationText.of(VpnProtocol.OPENVPN, VpnStatus.CONNECTED))
        assertEquals(words(title, R.string.vpn_notification_interrupted, "VPN"),
            VpnNotificationText.of(null, VpnStatus.ERROR))
        assertEquals(words(title, R.string.vpn_notification_disconnecting, "WireGuard"),
            VpnNotificationText.of(VpnProtocol.WIREGUARD, VpnStatus.DISCONNECTING))
        assertEquals(words(title, R.string.vpn_notification_title, "VPN"), VpnNotificationText.of(null, VpnStatus.IDLE))
    }
}
