package com.fuzevpn.android

import io.flutter.plugin.common.MethodCall

// Select on the channel thread, decode arguments and access the store on the worker.
internal fun interface BridgeOperation {
    suspend fun run(): Any?
}

internal inline fun writeOperation(crossinline action: suspend () -> Unit) = BridgeOperation {
    action()
    null
}

internal inline fun MethodCall.readArgs(crossinline read: suspend (Map<String, Any?>) -> Any?) =
    BridgeOperation { read(requireMap()) }

internal inline fun MethodCall.writeArgs(crossinline write: suspend (Map<String, Any?>) -> Unit) =
    writeOperation { write(requireMap()) }

// Wire names shared by the method channel and the prepared profile decoder.
// Decode inside the operation that owns the reply and its cancellation fence.
internal const val ACCOUNT_ID = "account_id"
internal const val DEVICE_ID = "device_id"
internal const val LOCATION_ID = "location_id"
internal const val LOCATION_NAME = "location_name"
internal const val TRANSPORT = "transport"
internal const val PAYLOAD = "payload"
internal const val DESTINATION = "destination"
internal const val VALUE = "value"

internal fun MethodCall.requireMap(): Map<String, Any?> =
    (arguments as? Map<*, *>)?.entries?.associate { (key, value) ->
        (key as? String ?: throw VpnNativeException("invalid_arguments")) to value
    }
        ?: throw VpnNativeException("invalid_arguments")

internal fun MethodCall.requireAccountId(): String = requireMap().requiredString(ACCOUNT_ID)

/** Absence is allowed, but an explicitly supplied value must have its wire type. */
internal inline fun <reified T : Any> MethodCall.optionalArgument(key: String): T? {
    val value = (arguments as? Map<*, *>)?.get(key) ?: return null
    return value as? T ?: throw VpnNativeException("invalid_arguments")
}

internal fun Map<String, Any?>.requiredString(key: String): String =
    (this[key] as? String)?.takeIf { it.isNotBlank() }
        ?: throw VpnNativeException("invalid_arguments")

internal fun Map<String, Any?>.requiredStringList(key: String): List<String> =
    (this[key] as? List<*>)?.map { it as? String ?: throw VpnNativeException("invalid_arguments") }
        ?.takeIf { it.isNotEmpty() }
        ?: throw VpnNativeException("invalid_arguments")

internal fun Map<String, Any?>.requiredDisplayName(key: String): String =
    requiredString(key).takeIf { value ->
        value.length <= 96 && value.none(Char::isISOControl)
    } ?: throw VpnNativeException("invalid_arguments")

internal fun Map<String, Any?>.toWireGuardRequest(): WireGuardRequest = WireGuardRequest(
    accountId = requiredString(ACCOUNT_ID),
    deviceId = requiredString(DEVICE_ID),
    locationId = requiredString(LOCATION_ID),
    locationName = requiredDisplayName(LOCATION_NAME),
    address = requiredString("address"),
    dns = requiredStringList("dns"),
    serverPublicKey = requiredString("server_public_key"),
    endpoint = requiredString("endpoint"),
    allowedIps = requiredStringList("allowed_ips"),
    network = TunnelNetworkSpec.from(this),
    transport = transportArgument(),
)

/** "transport": absent is direct, as before the stealth mode; anything unknown is refused. */
internal fun Map<String, Any?>.transportArgument(): WireGuardTransport =
    if (this[TRANSPORT] == null) WireGuardTransport.DIRECT
    else WireGuardTransport.fromWireValue(this[TRANSPORT] as? String) ?: throw VpnNativeException("invalid_arguments")
