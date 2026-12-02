package com.fuzevpn.build;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import javax.xml.XMLConstants;
import javax.xml.parsers.DocumentBuilderFactory;
import org.w3c.dom.Element;
import org.w3c.dom.Node;

/**
 * Checks the merged app manifest, including what library manifests merge in:
 * permissions, exported components and package-visibility queries.
 */
public final class AndroidManifestPolicy {
    private static final String ANDROID = "http://schemas.android.com/apk/res/android";
    private static final Set<String> PERMISSIONS = Set.of(
            "android.permission.INTERNET", "android.permission.ACCESS_NETWORK_STATE",
            "android.permission.FOREGROUND_SERVICE", "android.permission.FOREGROUND_SERVICE_SPECIAL_USE",
            "android.permission.POST_NOTIFICATIONS",
            "com.android.vending.BILLING");
    // Exported components and the permission a caller must hold ("" for the launcher activity).
    private static final Map<String, String> EXPORTED_COMPONENTS = Map.of(
            "com.fuzevpn.android.MainActivity", "",
            "com.fuzevpn.android.VpnQuickTileService", "android.permission.BIND_QUICK_SETTINGS_TILE",
            "androidx.profileinstaller.ProfileInstallReceiver", "android.permission.DUMP",
            "com.google.android.gms.auth.api.signin.RevocationBoundService",
            "com.google.android.gms.auth.api.signin.permission.REVOCATION_NOTIFICATION");
    // Each <queries> entry, written by describe(): split tunneling's launcher apps (phone and TV
    // launchers) and Play Billing.
    private static final Set<String> QUERIES = Set.of(
            "intent action=android.intent.action.MAIN category=android.intent.category.LAUNCHER",
            "intent action=android.intent.action.MAIN category=android.intent.category.LEANBACK_LAUNCHER",
            "intent action=com.android.vending.billing.InAppBillingService.BIND",
            "intent action=com.google.android.apps.play.billingtestcompanion.BillingOverrideService.BIND");
    private static final Set<String> COMPONENTS = Set.of("activity", "activity-alias", "service", "receiver", "provider");

    private AndroidManifestPolicy() {}

    public static void verify(Path manifest) {
        verify(manifest, "com.fuzevpn");
    }

    public static void verify(Path manifest, String expectedApplicationId) {
        if (!Set.of("com.fuzevpn", "com.fuzevpn.recoverytest").contains(expectedApplicationId)) {
            throw new IllegalStateException("ANDROID_APPLICATION_ID_UNREVIEWED: " + expectedApplicationId);
        }
        try {
            var factory = DocumentBuilderFactory.newInstance();
            factory.setNamespaceAware(true);
            factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
            factory.setAttribute(XMLConstants.ACCESS_EXTERNAL_DTD, "");
            factory.setAttribute(XMLConstants.ACCESS_EXTERNAL_SCHEMA, "");
            var document = factory.newDocumentBuilder().parse(manifest.toFile());
            if (!expectedApplicationId.equals(document.getDocumentElement().getAttribute("package"))) {
                throw new IllegalStateException("ANDROID_APPLICATION_ID_MISMATCH: " + expectedApplicationId);
            }
            String receiverPermission = expectedApplicationId + ".DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION";
            for (String tag : new String[]{"uses-permission", "uses-permission-sdk-23"}) {
                var permissions = document.getElementsByTagName(tag);
                for (int i = 0; i < permissions.getLength(); i++) {
                    String name = ((Element) permissions.item(i)).getAttributeNS(ANDROID, "name");
                    if (!PERMISSIONS.contains(name) && !receiverPermission.equals(name)) {
                        throw new IllegalStateException("ANDROID_PERMISSION_UNREVIEWED: " + name);
                    }
                }
            }
            var applications = document.getElementsByTagName("application");
            for (int i = 0; i < applications.getLength(); i++) {
                for (Element component : children((Element) applications.item(i))) {
                    if (COMPONENTS.contains(component.getTagName()) && exported(component)) {
                        String name = component.getAttributeNS(ANDROID, "name");
                        String permission = EXPORTED_COMPONENTS.get(name);
                        if (permission == null) {
                            throw new IllegalStateException("ANDROID_EXPORTED_COMPONENT_UNREVIEWED: " + name);
                        }
                        if (!permission.equals(component.getAttributeNS(ANDROID, "permission"))) {
                            throw new IllegalStateException("ANDROID_EXPORTED_PERMISSION_CHANGED: " + name);
                        }
                    }
                }
            }
            var queries = document.getElementsByTagName("queries");
            for (int i = 0; i < queries.getLength(); i++) {
                for (Element query : children((Element) queries.item(i))) {
                    String description = describe(query);
                    if (!QUERIES.contains(description)) {
                        throw new IllegalStateException("ANDROID_QUERY_UNREVIEWED: " + description);
                    }
                }
            }
        } catch (IllegalStateException error) {
            throw error;
        } catch (Exception error) {
            throw new IllegalStateException("ANDROID_MANIFEST_UNREADABLE: " + manifest, error);
        }
    }

    private static List<Element> children(Element parent) {
        List<Element> elements = new ArrayList<>();
        for (Node node = parent.getFirstChild(); node != null; node = node.getNextSibling()) {
            if (node instanceof Element) {
                elements.add((Element) node);
            }
        }
        return elements;
    }

    /** Explicit android:exported wins; without it, an intent filter exports all but a provider. */
    private static boolean exported(Element component) {
        if (component.hasAttributeNS(ANDROID, "exported")) {
            return !"false".equals(component.getAttributeNS(ANDROID, "exported"));
        }
        return !"provider".equals(component.getTagName()) && component.getElementsByTagName("intent-filter").getLength() > 0;
    }

    /** A query in one sorted line: its element, then an intent's actions, categories and data. */
    private static String describe(Element query) {
        return switch (query.getTagName()) {
            case "package" -> "package " + query.getAttributeNS(ANDROID, "name");
            case "provider" -> "provider " + query.getAttributeNS(ANDROID, "authorities");
            case "intent" -> describeIntent(query);
            default -> "<" + query.getTagName() + ">";
        };
    }

    private static String describeIntent(Element intent) {
        Set<String> actions = new TreeSet<>();
        Set<String> categories = new TreeSet<>();
        Set<String> data = new TreeSet<>();
        for (Element child : children(intent)) {
            switch (child.getTagName()) {
                case "action" -> actions.add(child.getAttributeNS(ANDROID, "name"));
                case "category" -> categories.add(child.getAttributeNS(ANDROID, "name"));
                case "data" -> {
                    Set<String> attributes = new TreeSet<>();
                    var map = child.getAttributes();
                    for (int i = 0; i < map.getLength(); i++) {
                        attributes.add(map.item(i).getLocalName() + ":" + map.item(i).getNodeValue());
                    }
                    data.add(String.join(";", attributes));
                }
                default -> data.add("<" + child.getTagName() + ">");
            }
        }
        StringBuilder line = new StringBuilder("intent");
        if (!actions.isEmpty()) line.append(" action=").append(String.join(",", actions));
        if (!categories.isEmpty()) line.append(" category=").append(String.join(",", categories));
        if (!data.isEmpty()) line.append(" data=").append(String.join(",", data));
        return line.toString();
    }
}
