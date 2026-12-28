package com.fuzevpn.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class VpnStateTest {
    @Test
    fun serializesTheCompleteChannelContract() {
        val state = VpnState(
            status = VpnStatus.ERROR,
            protocol = VpnProtocol.OPENVPN,
            messageCode = "certificate_validation_failed",
            connectedAtMillis = 1_726_000_000L,
            locationId = "frankfurt-01",
            locationName = "Frankfurt 01",
            receivedBytes = 1_024L,
            sentBytes = 2_048L,
            latestHandshakeMillis = 1_726_000_100L,
            timestampMillis = 1_726_000_123L,
        )

        assertEquals(
            mapOf(
                "status" to "error",
                "protocol" to "openvpn",
                "message_code" to "certificate_validation_failed",
                "connected_at" to 1_726_000_000L,
                "location_id" to "frankfurt-01",
                "location_name" to "Frankfurt 01",
                "received_bytes" to 1_024L,
                "sent_bytes" to 2_048L,
                "latest_handshake" to 1_726_000_100L,
                "timestamp" to 1_726_000_123L,
                "system_protection" to emptyMap<String, Any?>(),
            ),
            state.toChannelMap(),
        )
    }

    @Test
    fun omitsOptionalFieldsWithoutSerializingNulls() {
        val values = VpnState(timestampMillis = 42L).toChannelMap()

        assertEquals("idle", values["status"])
        assertEquals(42L, values["timestamp"])
        assertFalse(values.containsKey("protocol"))
        assertFalse(values.containsKey("message_code"))
        assertFalse(values.containsKey("connected_at"))
        assertFalse(values.containsKey("received_bytes"))
        assertNull(VpnProtocol.fromWireValue("unknown"))
        assertEquals(VpnProtocol.WIREGUARD, VpnProtocol.fromWireValue("wireguard"))
    }

    // Why an OpenVPN recovery or a system start does not end is told while it goes on, and leaves with it.
    @Test fun aRecoveryIssueIsSentOnlyWhileARecoveryOrARestoreGoesOn() {
        fun issue(status: VpnStatus, protocol: VpnProtocol, code: String?) = VpnState(status = status, protocol = protocol,
            messageCode = code, recoveryIssue = "secure_storage_read_failed").toChannelMap()["recovery_issue"]
        assertEquals("secure_storage_read_failed", issue(VpnStatus.CONNECTING, VpnProtocol.OPENVPN, "openvpn_reconnecting"))
        for (protocol in VpnProtocol.entries) {
            assertEquals("secure_storage_read_failed", issue(VpnStatus.CONNECTING, protocol, "system_vpn_restoring"))
        }
        assertNull(issue(VpnStatus.CONNECTING, VpnProtocol.OPENVPN, null))
        assertNull(issue(VpnStatus.CONNECTING, VpnProtocol.WIREGUARD, "wireguard_recovering"))
        assertNull(issue(VpnStatus.ERROR, VpnProtocol.OPENVPN, "openvpn_recovery_exhausted"))
        assertNull(issue(VpnStatus.CONNECTED, VpnProtocol.OPENVPN, null))
    }

    // Split tunneling: the list saved when the tunnel started, named only while it is connected.
    @Test fun excludedAppsAreNamedOnlyWhileConnected() {
        val apps = listOf("com.example.game", "org.example.bank")
        assertEquals(apps, VpnState(status = VpnStatus.CONNECTED, protocol = VpnProtocol.OPENVPN,
            excludedApps = apps).toChannelMap()["excluded_apps"])
        assertEquals(emptyList<String>(),
            VpnState(status = VpnStatus.CONNECTED, excludedApps = emptyList()).toChannelMap()["excluded_apps"])
        assertFalse(VpnState(status = VpnStatus.CONNECTING, excludedApps = apps).toChannelMap().containsKey("excluded_apps"))
        assertFalse(VpnState(status = VpnStatus.CONNECTED).toChannelMap().containsKey("excluded_apps"))
    }

    @Test fun amneziaIsItsOwnProtocolOnTheChannelIncludingRecovery() {
        val state = VpnState(protocol = VpnProtocol.WIREGUARD, amnezia = true)
        for (status in VpnStatus.entries) {
            val channel = state.copy(status = status).toChannelMap()
            assertEquals(status.name, "amneziawg", channel["protocol"])
            assertFalse(channel.containsKey("transport"))
        }
        val recovery = state.copy(status = VpnStatus.CONNECTING, messageCode = "wireguard_waiting_network")
        assertTrue(recovery.isWireGuardRecovery)
        assertTrue(recovery.isWaitingForNetwork)
        val sample = recovery.withTunnelStatistics(TunnelStatistics(125L, 418L, 1000L)).toChannelMap()
        assertEquals("amneziawg", sample["protocol"])
        assertEquals(125L, sample["received_bytes"])
        assertEquals(418L, sample["sent_bytes"])
        assertFalse(state.copy(stealth = true).toChannelMap().containsKey("transport"))
        assertEquals("openvpn", state.copy(protocol = VpnProtocol.OPENVPN).toChannelMap()["protocol"])
        assertFalse(state.copy(protocol = null).toChannelMap().containsKey("protocol"))
    }

    // A WireGuard tunnel through the stealth engine says so; its protocol stays WireGuard.
    @Test fun aTunnelThroughTheStealthEngineIsNamedAsSuch() {
        for (status in VpnStatus.entries) {
            val map = VpnState(status = status, protocol = VpnProtocol.WIREGUARD, stealth = true).toChannelMap()
            assertEquals(status.name, "stealth", map["transport"])
            assertEquals("wireguard", map["protocol"])
        }
        assertFalse(VpnState(status = VpnStatus.CONNECTED, protocol = VpnProtocol.WIREGUARD).toChannelMap().containsKey("transport"))
        assertFalse(VpnState(status = VpnStatus.CONNECTED, protocol = VpnProtocol.OPENVPN, stealth = true).toChannelMap()
            .containsKey("transport"))
        assertFalse(VpnState(stealth = true).toChannelMap().containsKey("transport"))
    }

    // VM campaign of 28/11, E2: an ERROR says that a VPN host of this app runs without a tunnel, and nothing else does.
    @Test fun aHostWithoutATunnelIsNamedOnlyByAnError() {
        assertEquals(true, VpnState(status = VpnStatus.ERROR, hostWithoutTunnel = true).toChannelMap()["host_without_tunnel"])
        assertFalse(VpnState(status = VpnStatus.ERROR).toChannelMap().containsKey("host_without_tunnel"))
        for (status in VpnStatus.entries.filter { it != VpnStatus.ERROR }) {
            assertFalse(status.name, VpnState(status = status, hostWithoutTunnel = true).toChannelMap().containsKey("host_without_tunnel"))
        }
    }

    // E1 and E3: what the tile reads of a recovery, of a system start's state and of its wait for a network.
    @Test fun aSystemStartWaitsForANetworkOnlyWhileItsRecordSaysSo() {
        fun restore(resume: String) = VpnState(status = VpnStatus.CONNECTING, protocol = VpnProtocol.OPENVPN,
            messageCode = "system_vpn_restoring", systemProtection = mapOf("resume_state" to resume))
        assertTrue(restore("waiting_network").isSystemRestore && restore("waiting_network").isWaitingForNetwork)
        assertTrue(restore("restoring").isSystemRestore)
        assertFalse(restore("restoring").isWaitingForNetwork)
        assertFalse(restore("waiting_network").copy(status = VpnStatus.PREPARING).isSystemRestore)
        val recovery = VpnState(status = VpnStatus.CONNECTING, protocol = VpnProtocol.OPENVPN, messageCode = "openvpn_reconnecting")
        assertTrue(recovery.isOpenVpnRecovery)
        assertFalse(recovery.isWaitingForNetwork)
        assertFalse(recovery.copy(protocol = VpnProtocol.WIREGUARD).isOpenVpnRecovery)
        assertFalse(recovery.copy(messageCode = null).isOpenVpnRecovery)
        val wireGuard = VpnState(status = VpnStatus.CONNECTING, protocol = VpnProtocol.WIREGUARD, messageCode = "wireguard_waiting_network")
        assertTrue(wireGuard.isWaitingForNetwork)
        assertFalse(wireGuard.copy(messageCode = "wireguard_recovering").isWaitingForNetwork)
    }

    // A stealth recovery without usable entries keeps its tunnel: its state is a recovery like the two
    // others (the bridge's observer, the tile and the user stop follow it), never a wait for a network,
    // and only of a WireGuard tunnel that is connecting.
    @Test fun aStalledStealthRecoveryIsARecoveryOfTheTunnelThatStays() {
        val stalled = VpnState(status = VpnStatus.CONNECTING, protocol = VpnProtocol.WIREGUARD,
            messageCode = "stealth_recovery_stalled", stealth = true)
        assertTrue(stalled.isWireGuardRecovery)
        assertFalse(stalled.isWaitingForNetwork)
        assertFalse(stalled.isOpenVpnRecovery || stalled.isSystemRestore)
        assertEquals("stealth", stalled.toChannelMap()["transport"])
        assertEquals("connecting", stalled.toChannelMap()["status"])
        assertEquals("stealth_recovery_stalled", stalled.toChannelMap()["message_code"])
        assertTrue(stalled.copy(messageCode = "wireguard_recovering").isWireGuardRecovery)
        assertTrue(stalled.copy(messageCode = "wireguard_waiting_network").isWireGuardRecovery)
        assertFalse(stalled.copy(status = VpnStatus.ERROR).isWireGuardRecovery)
        assertFalse(stalled.copy(status = VpnStatus.CONNECTED).isWireGuardRecovery)
        assertFalse(stalled.copy(protocol = VpnProtocol.OPENVPN).isWireGuardRecovery)
        assertFalse(stalled.copy(messageCode = "stealth_entries_unavailable").isWireGuardRecovery)
    }

    @Test fun firstFailedStatisticsReadDoesNotPublishInventedZeroCounters() {
        val state = VpnState(status = VpnStatus.CONNECTED).withTunnelStatistics(null)
        assertNull(state.receivedBytes)
        assertNull(state.sentBytes)
        assertFalse(state.toChannelMap().containsKey("received_bytes"))
        assertFalse(state.toChannelMap().containsKey("sent_bytes"))
    }

    @Test fun failedStatisticsReadRetainsTheLastSuccessfulSample() {
        val state = VpnState(status = VpnStatus.CONNECTED)
            .withTunnelStatistics(TunnelStatistics(1024L, 2048L, 100L))
            .withTunnelStatistics(null)
        assertEquals(1024L, state.receivedBytes)
        assertEquals(2048L, state.sentBytes)
        assertEquals(100L, state.latestHandshakeMillis)
    }

    @Test fun validZeroCountersRemainDistinctFromMissingStatistics() {
        val state = VpnState(status = VpnStatus.CONNECTED)
            .withTunnelStatistics(TunnelStatistics(1024L, 2048L, 100L))
            .withTunnelStatistics(TunnelStatistics())
        assertEquals(0L, state.toChannelMap()["received_bytes"])
        assertEquals(0L, state.toChannelMap()["sent_bytes"])
        assertNull(state.latestHandshakeMillis)
    }
}
