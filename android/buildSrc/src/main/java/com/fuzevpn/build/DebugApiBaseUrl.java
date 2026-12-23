package com.fuzevpn.build;

import java.net.URI;
import java.net.URISyntaxException;
import java.nio.charset.StandardCharsets;
import java.util.Base64;

/**
 * The lab API address of a debug build. The Dart client reads the FUZEVPN_API_BASE_URL dart-define
 * itself; native requests need the same address, whatever its form.
 */
public final class DebugApiBaseUrl {
    private static final String NAME = "FUZEVPN_API_BASE_URL";

    private DebugApiBaseUrl() {}

    /**
     * The override in Flutter's "dart-defines" property (comma-separated, each one base64-encoded),
     * as the Dart client uses it: its query and fragment dropped, its path ending with a slash.
     * Empty without an override. An address native code cannot follow stops the build: it would
     * reach production while the application reaches the lab.
     */
    public static String fromDartDefines(String defines) {
        String override = null;
        for (String encoded : defines.split(",")) {
            String define;
            try {
                define = new String(Base64.getDecoder().decode(encoded), StandardCharsets.UTF_8);
            } catch (IllegalArgumentException notADefine) {
                continue;
            }
            if (!define.startsWith(NAME + "=")) continue;
            String value = define.substring(NAME.length() + 1);
            if (override != null && !override.equals(value)) throw refused("it is defined twice");
            override = value;
        }
        return override == null || override.isEmpty() ? "" : normalized(override);
    }

    private static String normalized(String override) {
        URI uri;
        try {
            uri = new URI(override);
        } catch (URISyntaxException malformed) {
            throw refused("it is not a URL");
        }
        // Dart encodes other characters and resolves dot segments, java.net.URI does not.
        if (!override.chars().allMatch(character -> character > 0x20 && character < 0x7f)) {
            throw refused("it has unencoded characters");
        }
        if (!"https".equalsIgnoreCase(uri.getScheme())) throw refused("native requests use HTTPS only");
        String host = uri.getHost();
        if (host == null || host.isEmpty() || host.contains("%")) throw refused("its host is not valid");
        if (uri.getRawUserInfo() != null) throw refused("it carries user information");
        int port = uri.getPort();
        if (port == 0 || port > 65535) throw refused("its port is not valid");
        String path = uri.getRawPath();
        for (String segment : path.split("/")) {
            String decoded = segment.replace("%2e", ".").replace("%2E", ".");
            if (decoded.equals(".") || decoded.equals("..")) throw refused("its path has dot segments");
        }
        // Embedded in a Java string literal: java.net.URI allows neither a quote nor a backslash.
        return "https://" + host + (port == -1 ? "" : ":" + port) + (path.endsWith("/") ? path : path + "/");
    }

    /** The address itself stays out of the build log. */
    private static IllegalStateException refused(String reason) {
        return new IllegalStateException("DEBUG_API_BASE_URL_REFUSED: " + NAME + " cannot be used by a debug build: "
                + reason + ". See docs/ARCHITECTURE.md.");
    }
}
