package com.fuzevpn.build;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Base64;
import java.util.stream.Collectors;

public final class DebugApiBaseUrlTest {
    private static int passed;

    public static void main(String[] args) {
        accepted("", "");
        accepted("", "OTHER=1", "FUZEVPN_API_BASE_URL_NEXT=https://other.example.test/");
        accepted("", "FUZEVPN_API_BASE_URL=");
        expect("", DebugApiBaseUrl.fromDartDefines("not base64!,???"));
        // Every form the Dart client follows reaches native code as the same origin and path.
        accepted("https://lab.example.test/", "A=1", "FUZEVPN_API_BASE_URL=https://lab.example.test", "Z=a,b");
        accepted("https://lab.example.test:8443/api/", "FUZEVPN_API_BASE_URL=https://lab.example.test:8443/api");
        accepted("https://lab.example.test/api/", "FUZEVPN_API_BASE_URL=https://lab.example.test/api/?x=1#y");
        accepted("https://[2001:db8::1]/api/", "FUZEVPN_API_BASE_URL=https://[2001:db8::1]/api");
        accepted("https://[2001:db8::1]:8443/", "FUZEVPN_API_BASE_URL=https://[2001:db8::1]:8443");
        accepted("https://lab.example.test/a%2Fb/$c/", "FUZEVPN_API_BASE_URL=HTTPS://lab.example.test/a%2Fb/$c/");
        accepted("https://lab.example.test/", "FUZEVPN_API_BASE_URL=https://lab.example.test",
                "FUZEVPN_API_BASE_URL=https://lab.example.test");
        // Nothing else is replaced by the production address.
        for (String value : new String[]{"http://lab.example.test/", "lab.example.test", "ftp://lab.example.test/",
                "https:///path", "https:lab", "https://user:secret@lab.example.test/", "https://lab example.test/",
                "https://lab_1.example.test/", "https://lab.example.test:99999/", "https://lab.example.test:0/",
                "https://lab.example.test/a/../b", "https://lab.example.test/%2E%2e/b", "https://lab.example.test/\u00e9",
                "https://lab.example.test/\"+x+\"", "https://lab.example.test/\\u0022", " https://lab.example.test/"}) {
            refused(value, "FUZEVPN_API_BASE_URL=" + value);
        }
        refused("two addresses", "FUZEVPN_API_BASE_URL=https://a.example.test/", "FUZEVPN_API_BASE_URL=https://b.example.test/");
        System.out.println("DebugApiBaseUrl: " + passed + " checks passed");
    }

    private static String defines(String... values) {
        return Arrays.stream(values)
                .map(value -> Base64.getEncoder().encodeToString(value.getBytes(StandardCharsets.UTF_8)))
                .collect(Collectors.joining(","));
    }

    private static void accepted(String expected, String... values) {
        expect(expected, DebugApiBaseUrl.fromDartDefines(defines(values)));
    }

    private static void expect(String expected, String actual) {
        if (!expected.equals(actual)) throw new AssertionError("Expected " + expected + ", got " + actual);
        passed++;
    }

    private static void refused(String description, String... values) {
        try {
            DebugApiBaseUrl.fromDartDefines(defines(values));
        } catch (IllegalStateException error) {
            if (!error.getMessage().startsWith("DEBUG_API_BASE_URL_REFUSED:") || error.getMessage().contains("example.test")) {
                throw new AssertionError("Unexpected message for " + description, error);
            }
            passed++;
            return;
        }
        throw new AssertionError("Accepted: " + description);
    }
}
