package com.fuzevpn.android

/**
 * Wi-Fi and mobile data of a test device, put back by [close] as they were read. Shared by the instrumented tests,
 * which hold the shell, and their host test. An unreadable setting is never taken for a disabled radio.
 */
internal class DeviceRadios private constructor(
    private val initial: Map<Radio, Boolean>,
    private val pause: () -> Unit,
    private val shell: (String) -> String,
) : AutoCloseable {
    private enum class Radio(val setting: String, val service: String) { WIFI("wifi_on", "wifi"), DATA("mobile_data", "data") }

    fun setAll(enabled: Boolean) = Radio.entries.forEach { command(it, enabled) }

    private fun command(radio: Radio, enabled: Boolean) {
        shell("svc ${radio.service} ${if (enabled) "enable" else "disable"}")
    }

    /** Each radio is restored and checked on its own: a failure on one never leaves the other as the test set it. */
    override fun close() {
        val failures = initial.mapNotNull { (radio, enabled) ->
            runCatching {
                command(radio, enabled)
                var attempts = 0
                while (read(shell, radio) != enabled) {
                    check(++attempts < RESTORE_ATTEMPTS) { "still not ${if (enabled) "enabled" else "disabled"}" }
                    pause()
                }
            }.exceptionOrNull()?.let { radio.service to it }
        }
        if (failures.isEmpty()) return
        throw AssertionError("Radios not restored: " + failures.joinToString { "${it.first} (${it.second.message})" })
            .apply { failures.forEach { addSuppressed(it.second) } }
    }

    companion object {
        private const val RESTORE_ATTEMPTS = 100

        /** Null unless both settings are exactly 0 or 1 (airplane mode writes 2 or 3): nothing may then be changed. */
        fun read(pause: () -> Unit = { Thread.sleep(100) }, shell: (String) -> String): DeviceRadios? {
            val initial = Radio.entries.associateWith { read(shell, it) ?: return null }
            return DeviceRadios(initial, pause, shell)
        }

        private fun read(shell: (String) -> String, radio: Radio): Boolean? {
            fun setting(name: String) = shell("settings get global $name").trim()
            // With several SIMs, Android writes mobile data per subscription and leaves the plain setting at its default.
            val own = if (radio == Radio.DATA) setting(radio.setting + setting("multi_sim_data_call")) else "null"
            return when (if (own == "null") setting(radio.setting) else own) {
                "1" -> true
                "0" -> false
                else -> null
            }
        }
    }
}
