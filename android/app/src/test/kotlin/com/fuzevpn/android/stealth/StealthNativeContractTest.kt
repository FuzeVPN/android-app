package com.fuzevpn.android.stealth

import com.fuzevpn.android.VpnNativeException
import java.io.File
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The JNI boundary the Go glue of libwg-go binds by name (furtif contract §1.2): the static natives
 * Java_com_fuzevpn_android_stealth_XrayNative_*, and protectSocket(I)Z, called back from Go. R8 must
 * keep each of them with that exact descriptor.
 */
class StealthNativeContractTest {
    private val declared: Map<String, Method> = XrayNative::class.java.declaredMethods
        .filter { Modifier.isPublic(it.modifiers) && Modifier.isStatic(it.modifiers) }
        .associateBy { it.name }

    @Test fun theNativesAreStaticMethodsWithTheContractsDescriptors() {
        assertEquals(EXPECTED.keys + "protectSocket", declared.keys)
        for ((name, descriptor) in EXPECTED) {
            val method = declared.getValue(name)
            assertTrue(name, Modifier.isNative(method.modifiers))
            assertEquals(name, descriptor, descriptor(method))
        }
        val protect = declared.getValue("protectSocket")
        assertFalse(Modifier.isNative(protect.modifiers))
        assertEquals("(I)Z", descriptor(protect))
        assertEquals("com.fuzevpn.android.stealth.XrayNative", XrayNative::class.java.name)
    }

    @Test fun proguardKeepsEveryOneOfThem() {
        val rules = listOf("proguard-rules.pro", "android/app/proguard-rules.pro").map(::File).first { it.isFile }.readText()
        val start = rules.indexOf("-keep,includedescriptorclasses class com.fuzevpn.android.stealth.XrayNative {")
        assertTrue("no keep rule for XrayNative", start >= 0)
        val block = rules.substring(start, rules.indexOf('}', start)).lines().drop(1).map { it.trim() }.filter { it.isNotEmpty() }
        val expected = declared.values.map { method ->
            val parameters = method.parameterTypes.joinToString(", ") { it.typeName }
            "public static ${if (Modifier.isNative(method.modifiers)) "native " else ""}${method.returnType.typeName} ${method.name}($parameters);"
        }
        assertEquals(expected.sorted(), block.sorted())
    }

    // Called on a Go thread: nothing may reach native code. No descriptor below zero is protected,
    // and without a VPN host (here SharedVpnHost cannot even initialise) no socket is.
    @Test fun protectSocketAnswersFalseWithoutEverThrowing() {
        assertFalse(XrayNative.protectSocket(-1))
        assertFalse(XrayNative.protectSocket(Int.MIN_VALUE))
        assertFalse(XrayNative.protectSocket(42))
        assertFalse(XrayNative.protectSocket(42))
    }

    // A build without the engine never calls JNI; a build that declares one, but whose library is
    // not loaded (as on this JVM), reports the engine unavailable. Stops never fail.
    @Test fun theJniEngineReportsAMissingEngineAsUnavailable() {
        for (version in listOf("", "26.11.9")) {
            val engine = JniStealthEngine(version)
            for (call in listOf<() -> Any>({ engine.start("{}") }, { engine.localPort(0) }, { engine.switch(0, "{}") })) {
                val error = assertThrows(version, VpnNativeException::class.java) { call() }
                assertEquals(StealthEngine.UNAVAILABLE, error.code)
            }
            engine.stop(0)
            engine.stopAll()
        }
        // Without the engine nothing came through it, and no JNI is called; with it, a library not
        // loaded makes the engine unavailable, as every other call.
        assertEquals(0L, JniStealthEngine("").downlinkPackets(0))
        val error = assertThrows(VpnNativeException::class.java) { JniStealthEngine("26.11.9").downlinkPackets(0) }
        assertEquals(StealthEngine.UNAVAILABLE, error.code)
    }

    private fun descriptor(method: Method): String =
        method.parameterTypes.joinToString("", "(", ")") { type(it) } + type(method.returnType)

    private fun type(type: Class<*>): String = when (type) {
        Int::class.javaPrimitiveType -> "I"
        Long::class.javaPrimitiveType -> "J"
        Boolean::class.javaPrimitiveType -> "Z"
        Void.TYPE -> "V"
        else -> "L" + type.name.replace('.', '/') + ";"
    }

    private companion object {
        val EXPECTED = mapOf(
            "xrayVersion" to "()Ljava/lang/String;",
            "xrayStart" to "(Ljava/lang/String;)I",
            "xrayLocalPort" to "(I)I",
            "xraySwitch" to "(ILjava/lang/String;)I",
            "xrayStop" to "(I)V",
            "xrayStopAll" to "()V",
            "xrayDownlinkPackets" to "(I)J",
        )
    }
}
