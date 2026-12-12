package com.fuzevpn.android

import java.util.regex.Pattern

/** No gesture may accept an Android permission prompt or another app's dialog. */
internal object RedmiUiGuard {
    const val PACKAGE_NAME = "com.fuzevpn"

    fun perform(owner: String?, foreground: String?, locked: Boolean, action: () -> Unit) {
        check(!locked && owner == PACKAGE_NAME && foreground == PACKAGE_NAME) { "unexpected_ui_target" }
        action()
    }

    // Flutter merges neighbouring labels with line breaks in accessibility nodes.
    fun line(label: String): Pattern =
        Pattern.compile("(?s)(?:.*\\n)?" + Pattern.quote(label) + "(?:\\n.*)?")

    fun locationNames(location: String): List<String> = listOf(
        location,
        location.replace(Regex("-0?([0-9]+)$"), " $1"),
        location.replace(Regex("-([0-9]+)$"), " $1"),
    ).distinct()

    fun matchesActiveLocation(metric: String, expected: String): Boolean {
        val lines = metric.lines().map { it.trim() }.filter { it.isNotEmpty() }
        return lines.size == 2 && lines.first() == "Emplacement actif" &&
            lines.last() in locationNames(expected)
    }
}
