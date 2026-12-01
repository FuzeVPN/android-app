// SPDX-License-Identifier: MPL-2.0
package com.fuzevpn.android

/** App disclosure and Android authorization are separate, explicit decisions. */
internal object VpnDisclosurePolicy {
    const val CURRENT_VERSION = "1"
    fun accepted(value: String?): Boolean = value == CURRENT_VERSION
    /**
     * A record that can never be decrypted again (corrupt, or its Keystore key gone) is no consent:
     * the disclosure is asked again and its acceptance overwrites the record. An unavailable
     * Keystore stays an error.
     */
    fun acceptedRecord(read: () -> String?): Boolean = try {
        accepted(read())
    } catch (error: SecureStorageException) {
        if (error.code == "secure_storage_corrupt" || error.keyMissing) false else throw error
    }
    fun mayRequest(accepted: Boolean, androidPermission: Boolean, explicitAcceptance: Boolean): Boolean =
        explicitAcceptance || mayStart(accepted, androidPermission)
    fun mayStart(accepted: Boolean, androidPermission: Boolean): Boolean = accepted && androidPermission
}
