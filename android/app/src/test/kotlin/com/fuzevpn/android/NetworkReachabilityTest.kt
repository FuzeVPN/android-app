package com.fuzevpn.android

import com.fuzevpn.android.NetworkReachability.Reading
import org.junit.Assert.assertEquals
import org.junit.Test

/** networkReachability: what Flutter tells the user when the API cannot be reached. */
class NetworkReachabilityTest {
    @Test fun theBestPhysicalNetworkDecides() {
        val validated = Reading(validated = true, captivePortal = false)
        val captive = Reading(validated = false, captivePortal = true)
        val unvalidated = Reading(validated = false, captivePortal = false)
        assertEquals("unknown", NetworkReachability.of(null))
        assertEquals("offline", NetworkReachability.of(emptyList()))
        assertEquals("online", NetworkReachability.of(listOf(validated)))
        assertEquals("online", NetworkReachability.of(listOf(captive, unvalidated, validated)))
        assertEquals("captive", NetworkReachability.of(listOf(unvalidated, captive)))
        assertEquals("unvalidated", NetworkReachability.of(listOf(unvalidated)))
        assertEquals("unvalidated", NetworkReachability.of(listOf(unvalidated, unvalidated)))
    }
}
