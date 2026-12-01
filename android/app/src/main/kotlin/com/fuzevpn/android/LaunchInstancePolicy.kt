package com.fuzevpn.android

/**
 * Which [MainActivity] instance drives the app: runs Dart and holds the process-wide bridges.
 * singleTask starts every launch at the root of the app's own task, except a start for a result,
 * which Android keeps in the caller's task. Being the root does not settle it alone: a caller that
 * finishes itself makes that copy the root of its task, while the result request still names it.
 */
internal object LaunchInstancePolicy {
    fun drivesApp(isTaskRoot: Boolean, startedForResult: Boolean): Boolean = isTaskRoot && !startedForResult
}
