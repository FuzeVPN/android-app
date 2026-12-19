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
    // tile names it so while the state says so, and otherwise its profile's protocol, « Stealth » for a profile
    // that asks for the stealth engine (campaign 15/12).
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

    // Campaign 15/12: after a stealth session ended by a disconnection, the idle tile said « Prêt · WireGuard »
    // while its click started stealth again. The idle tile names the transport its profile asks for: stealth
    // for a stealth profile, « WireGuard » for an automatic or direct one; a state with a protocol says its own.
    @Test fun theIdleTileNamesTheStealthTransportItsProfileAsksFor() {
        val idle = VpnState(VpnStatus.IDLE)
        assertEquals("Stealth", quickTileProtocolLabel(idle, VpnProtocol.WIREGUARD, profileStealth = true))
        assertEquals("Furtif", quickTileProtocolLabel(idle, VpnProtocol.WIREGUARD, profileStealth = true,
            stealthLabel = "Furtif"))
        assertEquals("WireGuard", quickTileProtocolLabel(idle, VpnProtocol.WIREGUARD))
        assertEquals("WireGuard", quickTileProtocolLabel(idle, VpnProtocol.WIREGUARD, profileStealth = false))
        // A state with a protocol says its own transport, whatever the profile asks for.
        val direct = VpnState(VpnStatus.CONNECTED, protocol = VpnProtocol.WIREGUARD)
        assertEquals("WireGuard", quickTileProtocolLabel(direct, VpnProtocol.WIREGUARD, profileStealth = true))
        assertEquals("OpenVPN", quickTileProtocolLabel(direct.copy(protocol = VpnProtocol.OPENVPN),
            VpnProtocol.WIREGUARD, profileStealth = true))
        assertEquals("Stealth", quickTileProtocolLabel(direct.copy(stealth = true), VpnProtocol.WIREGUARD))
        // AmneziaWG keeps its own name, and OpenVPN is never stealth.
        assertEquals("AmneziaWG", quickTileProtocolLabel(idle, VpnProtocol.WIREGUARD, profileAmnezia = true,
            profileStealth = true))
        assertEquals("OpenVPN", quickTileProtocolLabel(idle, VpnProtocol.OPENVPN, profileStealth = true))
        assertEquals(null, quickTileProtocolLabel(idle, null, profileStealth = true))
    }

    @Test fun notificationAndQuickTileUseTheLocalizedStealthModeNameOnlyForStealth() {
        val stealth = VpnState(VpnStatus.CONNECTED, protocol = VpnProtocol.WIREGUARD, stealth = true)
        val french = "Furtif"
        assertEquals(words(R.string.vpn_notification_title, R.string.vpn_notification_connected, french),
            VpnNotificationText.of(stealth.protocol, stealth.status, stealth = true, stealthLabel = french))
        assertEquals(french, quickTileProtocolLabel(stealth, VpnProtocol.WIREGUARD, stealthLabel = french))
        assertEquals("WireGuard", quickTileProtocolLabel(stealth.copy(stealth = false), null, stealthLabel = french))
        assertEquals("AmneziaWG", quickTileProtocolLabel(stealth.copy(amnezia = true), null, stealthLabel = french))
        assertEquals("OpenVPN", VpnNotificationText.of(VpnProtocol.OPENVPN, VpnStatus.CONNECTING,
            stealth = true, stealthLabel = french).protocolLabel)
    }

    @Test fun amneziaUsesItsOwnLabelInTheNotificationAndTileEvenAcrossProfileChanges() {
        val awg = VpnState(VpnStatus.CONNECTED, protocol = VpnProtocol.WIREGUARD, amnezia = true)
        val idle = VpnState()
        assertEquals(words(R.string.vpn_notification_title, R.string.vpn_notification_connected, "AmneziaWG"),
            VpnNotificationText.of(awg.protocol, awg.status, amnezia = true))
        assertEquals(words(R.string.vpn_notification_title, R.string.vpn_notification_reconnecting, "AmneziaWG"),
            VpnNotificationText.of(awg.protocol, VpnStatus.CONNECTING, reconnecting = true, amnezia = true))
        assertEquals(words(R.string.vpn_notification_title, R.string.vpn_notification_waiting_network, "AmneziaWG"),
            VpnNotificationText.of(awg.protocol, VpnStatus.CONNECTING, waitingForNetwork = true, amnezia = true))
        assertEquals("AmneziaWG", quickTileProtocolLabel(awg, VpnProtocol.OPENVPN))
        assertEquals("AmneziaWG", quickTileProtocolLabel(idle, VpnProtocol.WIREGUARD, profileAmnezia = true))
        assertEquals("WireGuard", quickTileProtocolLabel(awg.copy(amnezia = false), awg.protocol, profileAmnezia = true))
        assertEquals("Stealth", quickTileProtocolLabel(awg.copy(amnezia = false, stealth = true), awg.protocol, profileAmnezia = true))
        assertEquals("OpenVPN", quickTileProtocolLabel(awg.copy(protocol = VpnProtocol.OPENVPN), awg.protocol, profileAmnezia = true))
        assertEquals(null, quickTileProtocolLabel(idle, null, profileAmnezia = true))
    }

    // A stealth recovery without usable entries keeps its tunnel and its interface: the text still says
    // « trafic bloqué », never « non protégé », and the title sends the user to the app. A wait for a
    // network, a tunnel proven again or another status say what they said.
    @Test fun aStalledStealthRecoverySendsToTheAppAndStillSaysTheTrafficIsBlocked() {
        assertEquals(words(R.string.vpn_tile_setup_required, R.string.vpn_notification_reconnecting, "Stealth"),
            VpnNotificationText.of(VpnProtocol.WIREGUARD, VpnStatus.CONNECTING, reconnecting = true, stealth = true,
                stealthStalled = true))
        assertEquals(words(R.string.vpn_notification_title, R.string.vpn_notification_waiting_network, "Stealth"),
            VpnNotificationText.of(VpnProtocol.WIREGUARD, VpnStatus.CONNECTING, reconnecting = true,
                waitingForNetwork = true, stealth = true, stealthStalled = true))
        assertEquals(words(R.string.vpn_notification_title, R.string.vpn_notification_connected, "Stealth"),
            VpnNotificationText.of(VpnProtocol.WIREGUARD, VpnStatus.CONNECTED, stealth = true, stealthStalled = true))
        assertEquals(words(R.string.vpn_notification_title, R.string.vpn_notification_connecting, "Stealth"),
            VpnNotificationText.of(VpnProtocol.WIREGUARD, VpnStatus.CONNECTING, stealth = true, stealthStalled = true))
        assertEquals(words(R.string.vpn_notification_title, R.string.vpn_notification_disconnecting, "Stealth"),
            VpnNotificationText.of(VpnProtocol.WIREGUARD, VpnStatus.DISCONNECTING, reconnecting = true, stealth = true,
                stealthStalled = true))
        // An error or a restore that leaves the traffic outside the VPN keeps its warning.
        assertEquals(words(R.string.vpn_notification_title, R.string.vpn_notification_unprotected, "Stealth"),
            VpnNotificationText.of(VpnProtocol.WIREGUARD, VpnStatus.CONNECTING, reconnecting = true,
                actionRequired = true, stealth = true, stealthStalled = true))
    }

    @Test fun aRestoreCanAskToOpenTheAppWithOrWithoutAWarningAboutTraffic() {
        assertEquals(words(R.string.vpn_tile_setup_required, R.string.vpn_notification_interrupted, "WireGuard"),
            VpnNotificationText.of(VpnProtocol.WIREGUARD, VpnStatus.ERROR, openApp = true))
        assertEquals(words(R.string.vpn_tile_setup_required, R.string.vpn_notification_unprotected, "WireGuard"),
            VpnNotificationText.of(VpnProtocol.WIREGUARD, VpnStatus.ERROR, actionRequired = true, openApp = true))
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
