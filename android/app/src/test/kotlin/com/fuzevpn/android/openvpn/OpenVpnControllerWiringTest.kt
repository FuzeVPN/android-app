package com.fuzevpn.android.openvpn

import com.fuzevpn.android.openvpn.OpenVpnController.IdentityGeneration
import java.io.File
import java.lang.reflect.Modifier
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Final reaudit B13 and B18: OwnedNativeOperationsTest and BoundedNativeCallTest
 * prove the extracted parts only. OpenVpnLostKeyTest runs the real controller over
 * a synthetic Keystore, but the JVM has no native Core, so its native wiring is
 * pinned in its source: callNative delegates to callBoundedNative, and every native
 * identity guard asks OwnedNativeOperations whether a native session is still in use.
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

    // OpenVpnRecoveryTest proves the answer of requestStop(), the native tests what Core does with it.
    @Test fun theNativeStopLearnsWhetherAndroidReportedAnInterruption() {
        val stop = source.substringAfter("private fun stopNativeLocked(").substringBefore("private fun finishNativeDestructionLocked(")
        assertTrue(stop.contains("val interrupted = sessionEvents.requestStop()"))
        assertTrue(stop.contains("OpenVpnNative.stop(handle, interrupted)"))
        assertEquals(1, source.split("OpenVpnNative.stop(").size - 1)
    }

    // A proof read between the two finds no failure: it ended a recovery or a restore for good
    // (openvpn_connection_proof_missing), where a lost transport is only tried again.
    @Test fun whatEndsASessionIsPublishedBeforeItsProofIsWithdrawn() {
        val state = source.substringAfter("override fun onNativeState(").substringBefore("override fun ")
        val published = state.indexOf("sessionEvents.publish(")
        assertTrue(state, published in 0 until state.indexOf("clearConnectionIdentity()"))
    }

    // The same loss between CONNECTED and the look that confirms it.
    @Test fun aSessionLostAsItConnectsEndsItsStartWithWhatEndedIt() {
        val start = source.substringAfter("private suspend fun startValidatedProfileLocked(").substringBefore("private fun persistActivation(")
        assertTrue(start.contains("""if (terminal?.isConnected() == true) sessionFailure ?: "openvpn_connection_proof_missing""""))
    }

    // OpenVpnRecoveryTest proves that slowCallback holds up nothing: whatever reads the storage or signs goes through it.
    @Test fun theKeystoreIsNeverUsedUnderTheSessionMonitor() {
        val callbacks = source.substringAfter("private fun nativeCallback(").substringBefore("fun observeStates()")
        for ((method, keystore) in listOf("onPkiCertificate" to "secureStore.read(", "onPkiSign" to "signForCore(")) {
            val body = callbacks.substringAfter("override fun $method(").substringBefore("override fun ")
            assertTrue(method, body.contains("sessionEvents.slowCallback(generation, null) {"))
            assertTrue(method, body.contains(keystore))
            // OpenVpnPkiAnswersTest proves the rest: asked again, or named, when the storage fails for a moment.
            assertTrue(method, body.contains("pki.answer {"))
        }
        val state = callbacks.substringAfter("override fun onNativeState(").substringBefore("override fun ")
        assertTrue(state, state.contains("val code = pki.code(reason)"))
        assertTrue(state, state.contains("OpenVpnNativeState.fromNative(state, code)"))
        val signature = source.substringAfter("private fun signForCore(").substringBefore("private fun signatureAlgorithm(")
        assertTrue(signature, signature.contains("throw VpnNativeException(OpenVpnPkiAnswers.KEY_LOST)"))
        assertTrue(signature, signature.contains("""throw keystoreFailure(error, "secure_storage_read_failed")"""))
        for (quick in callbacks.split("sessionEvents.callback(").drop(1).map { it.substringBefore("override fun ") }) {
            assertTrue(quick, !quick.contains("secureStore") && !quick.contains("signForCore"))
        }
    }

    // OpenVpnNetworkProfileTest proves what the activation refuses: a refused one leaves the stored profile.
    @Test fun anActivationIsValidatedBeforeItReplacesTheStoredProfile() {
        val connect = source.substringAfter("suspend fun connect(").substringBefore("suspend fun reconnectLocal(")
        val validated = connect.indexOf("OpenVpnActivation.from(activation, accountId, deviceId).toCanonicalProfile()")
        // What the tile becomes goes in the same commit (QuickTileProfileStoreTest).
        assertTrue(validated in 0 until connect.indexOf(
            "persistActivation(identity, validatedProfile, renewal, replacing(connection.fingerprint))"))
        assertEquals("persisted elsewhere", 1, Regex("""(?<!fun )persistActivation\(""").findAll(source).count())
    }

    // The bridge host tests prove what a due certificate changes; OpenVpnCertificateLifetime, when it is due.
    @Test fun theSessionRemembersTheEndOfTheCertificateItStartedWith() {
        val start = source.substringAfter("private suspend fun startValidatedProfileLocked(")
        val noted = start.indexOf("sessionNotAfter = notAfter")
        assertTrue(noted in 0 until start.indexOf("sessionEvents.begin()"))
        assertEquals("forgotten or written elsewhere", 1, Regex("""sessionNotAfter = """).findAll(source).count())
        // The end the certificate itself gives, in both starts: the API may add a fraction of a second, and a refusal
        // noted with it would outlast that certificate accepted again.
        assertTrue(source.contains("startValidatedProfileLocked(identity, profile.canonical, profile.network, certificateNotAfter,"))
        assertTrue(source.contains("startValidatedProfileLocked(identity, canonicalProfile, network, certificateNotAfter,"))
        // A key Android lost under the tunnel calls for the same renewal.
        assertTrue(Regex("""fun sessionCertificateDue\(\): Boolean = sessionPki\.keyLost \|\|\s+""" +
            """sessionNotAfter\?\.let \{ OpenVpnCertificateLifetime\.at\(Instant\.now\(\), it\)\.renewalDue \} == true""")
            .containsMatchIn(source))
    }

    // The server refuses it once: it never starts Core again while it is due, and its renewal alone can. Noted
    // before the session ends, since the recovery that reads it starts there.
    @Test fun aCertificateTheServerRefusedIsNotedBeforeItsSessionEnds() {
        // OpenVpnLostKeyTest proves what it notes, and that the same certificate accepted again clears it.
        val state = source.substringAfter("override fun onNativeState(").substringBefore("override fun ")
        val noted = state.indexOf("""if (state == "error" && certificateRefusedByServer(code)) refusedCertificate = certificate""")
        assertTrue(state, noted in 0 until state.indexOf("sessionEvents.publish("))
        assertTrue(source.contains("presentable = !keyLost && !refused)"))
        for (code in listOf("tls_certificate_revoked", "tls_certificate_expired", "tls_alert_unknown_ca",
            "tls_client_certificate_required", "openvpn_auth_failed")) assertTrue(code, certificateRefusedByServer(code))
        // This device's own refusal of the server, a lost transport or no answer say nothing of its certificate.
        for (code in listOf("certificate_validation_failed", "openvpn_reconnect_required", "openvpn_connection_timeout",
            "tls_version_rejected", "openvpn_external_pki_failed")) assertTrue(code, !certificateRefusedByServer(code))
    }

    // JNI_OnLoad registers these methods explicitly: one descriptor that differs from its Kotlin
    // declaration fails the whole registration, and OpenVPN with it.
    @Test fun everyRegisteredNativeMethodHasTheDescriptorOfItsKotlinDeclaration() {
        fun file(kotlin: String, cpp: String) = listOf(File("src/main/$kotlin$cpp"), File("android/app/src/main/$kotlin$cpp"))
            .first { it.isFile }.readText()
        fun descriptor(type: String) = when (type) {
            "Boolean" -> "Z"
            "Int" -> "I"
            "Long" -> "J"
            "LongArray" -> "[J"
            "String", "String?" -> "Ljava/lang/String;"
            "Callback" -> "Lcom/fuzevpn/android/openvpn/OpenVpnNative\$Callback;"
            else -> error("unknown type $type")
        }
        val declared = Regex("""external fun (\w+)\(([^)]*)\): ([\w?]+)""")
            .findAll(file("kotlin/com/fuzevpn/android/openvpn/", "OpenVpnNative.kt")).associate { match ->
                val (name, parameters, result) = match.destructured
                name to parameters.split(",").filter { it.isNotBlank() }
                    .joinToString("", "(", ")") { descriptor(it.substringAfter(":").trim()) } + descriptor(result)
            }
        val registered = Regex("""const_cast<char\*>\("(native\w+)"\),\s*const_cast<char\*>\("([^"]+)"\)""")
            .findAll(file("cpp/", "openvpn_jni.cpp")).associate { it.groupValues[1] to it.groupValues[2] }
        assertEquals(8, declared.size)
        assertEquals(declared, registered)
    }

    // R8 ignores without a word a rule whose parameters differ from those of the method.
    @Test fun theReleaseBuildKeepsEveryNativeMethodAsDeclared() {
        val rules = listOf("proguard-rules.pro", "android/app/proguard-rules.pro").map(::File).first { it.isFile }.readText()
        val kept = rules.substringAfter("class com.fuzevpn.android.openvpn.OpenVpnNative {").substringBefore('}')
            .lines().map { it.trim() }.filter { it.isNotEmpty() }
        val declared = OpenVpnNative::class.java.declaredMethods.filter { Modifier.isNative(it.modifiers) }.map { method ->
            "public native ${method.returnType.typeName} ${method.name}(${method.parameterTypes.joinToString(", ") { it.name }});"
        }
        assertEquals(declared.sorted(), kept.sorted())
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
        assertEquals("one commit", 1, persist.split("secureStore.").size - 1)
        assertTrue(persist.contains("secureStore.updateSlotsAtomically("))
        assertTrue(persist.substringAfter("secureStore.updateSlotsAtomically(").contains("related.stored()"))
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
