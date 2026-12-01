package com.fuzevpn.android

/** A service of this app as ActivityManager lists it to the app (getRunningServices). */
internal data class ListedService(val className: String, val pid: Int)

/**
 * The VPN host classes ([hosts]) to stop by their component, in case a dead process left a record
 * of one. When the process dies while Android's Vpn unbinds its host, ActivityManager takes the
 * record out of the dying process without bringing it down: neither restarted nor stopped, it
 * keeps its foreground notification, the dead process's last text, until it is stopped or a new
 * host reuses it (campaign 26/11, N4: `app=null`, `isForeground=true`, « Reconnexion… · trafic
 * bloqué » with no tunnel, D2).
 *
 * getRunningServices never lists that record: an app without REAL_GET_TASKS sees only its records
 * that have a process (AOSP ActiveServices.getRunningServiceInfoLocked). So nothing is stopped
 * while a host runs here ([hostHere]), nor a host class listed with a process: this process's own,
 * or one Android is creating in it (its process is set before its onCreate runs). Every other host
 * class is stopped by its component: stopService finds the record a dead process left, and does
 * nothing when there is none.
 */
internal fun vpnHostsToRelease(listed: List<ListedService>, hostHere: Boolean, hosts: Set<String>): Set<String> {
    if (hostHere) return emptySet()
    val running = listed.filter { it.pid > 0 }.mapTo(hashSetOf()) { it.className }
    return hosts.filterTo(linkedSetOf()) { it !in running }
}
