package com.fuzevpn.android.openvpn

import com.fuzevpn.android.openvpn.OpenVpnController.IdentityGeneration
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Final reaudit B13 and B18: OwnedNativeOperationsTest and BoundedNativeCallTest
 * prove the extracted parts only. The real controller needs Keystore and JNI and
 * has no JVM double, so its wiring is pinned in its source: callNative delegates
 * to callBoundedNative, and every native identity guard asks OwnedNativeOperations
 * whether a native session is still in use.
 */
class OpenVpnControllerWiringTest {
    private val source: String = listOf("src/main/kotlin", "android/app/src/main/kotlin")
        .map { File(it, "com/fuzevpn/android/openvpn/OpenVpnController.kt") }
        .first { it.isFile }
        .readText()

    @Test fun callNativeDelegatesToTheBoundedCall() {
        assertTrue(Regex("""private fun <T> callNative\(timeoutMillis: Long, block: \(\) -> T\): T =\s+""" +
            """callBoundedNative\(nativeExecutor, timeoutMillis, \{ operationUncertain = true \}, block\)""")
            .containsMatchIn(source))
    }

    // OpenVpnRecoveryTest proves the gate's part. Every refusal before a session begins is
    // published by failed(): both starts must forget the finished session before the first one.
    @Test fun eachStartForgetsTheFinishedSessionBeforeItCanRefuse() {
        for (start in listOf("suspend fun connect(", "suspend fun reconnectLocal(")) {
            val at = source.indexOf(start)
            assertTrue(start, at >= 0)
            val requested = source.indexOf("sessionEvents.startRequested()", at)
            assertTrue(start, requested in at until source.indexOf("failed(", at))
        }
        assertEquals(2, source.split("sessionEvents.startRequested()").size - 1)
    }

    @Test fun identityGuardsAskWhetherANativeSessionIsInUse() {
        val guards = Regex("""if \((.+?)\) \{\s+throw VpnNativeException\("openvpn_identity_in_use"\)""")
            .findAll(source).map { it.groupValues[1] }.toList()
        assertEquals(guards.toString(), 3, guards.size)
        assertTrue(guards.toString(), guards.all { it == "ownedNative.nativeSessionInUse()" })
    }

    @Test fun bothStartsRetireThePreviousGenerationOnlyAfterTheNativeProof() {
        val start = source.substringAfter("private suspend fun startValidatedProfileLocked(")
            .substringBefore("private fun persistActivation(")
        assertTrue(start.contains("if (terminal?.isConnected() == true && isConnected()) {"))
        assertTrue(start.substringAfter("if (terminal?.isConnected() == true && isConnected()) {")
            .substringBefore("return OpenVpnStartResult.connected()").contains("finishRetirementAfterProof("))
        assertEquals(2, source.split("val started = startValidatedProfileLocked(").size - 1)
        val persist = source.substringAfter("private fun persistActivation(").substringBefore("private fun deleteIdentity(")
        assertTrue(persist.contains("values.putAll(renewalGenerations(identity.baseIdentityId, identity.generation))"))
        assertTrue(persist.contains("secureStore.updateAtomically("))
    }

    @Test fun aLocalProofAfterProcessDeathCompletesThePersistedRenewalOnceInEitherDirection() {
        for (proven in IdentityGeneration.entries) {
            // Renewal committed, but no network or Core proof before process
            // death. Only the durable fields reach the local restart.
            val stored = OpenVpnController.renewalGenerations("device", proven).toMutableMap()
            val deleted = mutableListOf<IdentityGeneration>()
            assertEquals(proven.wireValue, stored["fuzevpn.openvpn.device.active_generation"])
            assertEquals(proven.other().wireValue, stored["fuzevpn.openvpn.device.retired_generation"])
            repeat(2) {
                OpenVpnController.finishRetirementAfterProof(
                    "device", proven, stored::get,
                    deleteGeneration = { deleted.add(it) },
                    clearMarker = { stored.remove(it) },
                )
            }
            assertEquals(listOf(proven.other()), deleted)
            assertEquals(mapOf("fuzevpn.openvpn.device.active_generation" to proven.wireValue), stored)
        }
    }

    @Test fun anUnavailableKeystoreDefersCleanupAndAStaleMarkerNeverDeletesAnActiveOrPendingKey() {
        val active = IdentityGeneration.ALTERNATE
        val stored = OpenVpnController.renewalGenerations("device", active).toMutableMap()
        val deleted = mutableListOf<IdentityGeneration>()
        var unavailable = true
        fun prove() = OpenVpnController.finishRetirementAfterProof(
            "device", active, stored::get,
            deleteGeneration = {
                if (unavailable) error("Keystore unavailable")
                deleted.add(it)
            },
            clearMarker = { stored.remove(it) },
        )
        prove()
        assertEquals("a", stored["fuzevpn.openvpn.device.retired_generation"])
        unavailable = false
        stored["fuzevpn.openvpn.device.renewal_pending"] = "a"
        prove()
        stored.remove("fuzevpn.openvpn.device.renewal_pending")
        stored["fuzevpn.openvpn.device.active_generation"] = "a"
        prove()
        stored["fuzevpn.openvpn.device.active_generation"] = "b"
        stored["fuzevpn.openvpn.device.retired_generation"] = "b"
        prove()
        assertTrue(deleted.isEmpty())
        stored["fuzevpn.openvpn.device.retired_generation"] = "a"
        prove()
        assertEquals(listOf(IdentityGeneration.LEGACY), deleted)
        assertEquals(setOf("fuzevpn.openvpn.device.active_generation"), stored.keys)
    }
}
