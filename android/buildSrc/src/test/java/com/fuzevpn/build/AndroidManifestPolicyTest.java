package com.fuzevpn.build;

import java.nio.file.Files;
import java.nio.file.Path;

public final class AndroidManifestPolicyTest {
    public static void main(String[] args) throws Exception {
        Path manifest = Files.createTempFile("fuzevpn-merged-manifest-", ".xml");
        String start = "<manifest xmlns:android=\"http://schemas.android.com/apk/res/android\" package=\"com.fuzevpn\">";
        Files.writeString(manifest, start + "<uses-permission android:name=\"android.permission.INTERNET\"/></manifest>");
        AndroidManifestPolicy.verify(manifest);
        int passed = 1;
        for (String tag : new String[]{"uses-permission", "uses-permission-sdk-23"}) {
            Files.writeString(manifest, start + "<" + tag
                    + " android:name=\"com.android.vending.BILLING\"/></manifest>");
            AndroidManifestPolicy.verify(manifest);
            passed++;
            Files.writeString(manifest, start + "<" + tag
                    + " android:name=\"com.fuzevpn.DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION\"/></manifest>");
            AndroidManifestPolicy.verify(manifest);
            passed++;
            Files.writeString(manifest, start + "<" + tag
                    + " android:name=\"com.fuzevpn.android.DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION\"/></manifest>");
            boolean previousPermissionRejected = false;
            try { AndroidManifestPolicy.verify(manifest); }
            catch (IllegalStateException expected) {
                if (!expected.getMessage().startsWith("ANDROID_PERMISSION_UNREVIEWED:")) throw expected;
                previousPermissionRejected = true;
            }
            if (!previousPermissionRejected) {
                throw new AssertionError("Previous application ID permission accepted");
            }
            passed++;
            for (String permission : new String[]{"READ_PHONE_STATE", "READ_EXTERNAL_STORAGE", "WRITE_EXTERNAL_STORAGE", "READ_CONTACTS"}) {
                Files.writeString(manifest, start + "<" + tag + " android:name=\"android.permission." + permission + "\"/></manifest>");
                try { AndroidManifestPolicy.verify(manifest); }
                catch (IllegalStateException expected) {
                    if (!expected.getMessage().startsWith("ANDROID_PERMISSION_UNREVIEWED:")) throw expected;
                    passed++;
                    continue;
                }
                throw new AssertionError("Unexpected permission accepted: " + permission);
            }
        }
        for (String expected : new String[]{"com.fuzevpn", "com.fuzevpn.recoverytest"}) {
            for (String declared : new String[]{"com.fuzevpn", "com.fuzevpn.recoverytest", "com.fuzevpn.unreviewed"}) {
                for (String permissionOwner : new String[]{"com.fuzevpn", "com.fuzevpn.recoverytest"}) {
                    Files.writeString(manifest, start.replace("package=\"com.fuzevpn\"", "package=\"" + declared + "\"")
                            + "<uses-permission android:name=\"" + permissionOwner + ".DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION\"/></manifest>");
                    boolean shouldPass = expected.equals(declared) && expected.equals(permissionOwner);
                    try {
                        AndroidManifestPolicy.verify(manifest, expected);
                        if (!shouldPass) throw new AssertionError("Cross-package manifest/permission accepted");
                    } catch (IllegalStateException rejected) {
                        if (shouldPass) throw rejected;
                    }
                    passed++;
                }
            }
        }
        Files.writeString(manifest, start + "</manifest>");
        try {
            AndroidManifestPolicy.verify(manifest, "com.fuzevpn.unreviewed");
            throw new AssertionError("Unreviewed expected package accepted");
        } catch (IllegalStateException expected) {
            if (!expected.getMessage().startsWith("ANDROID_APPLICATION_ID_UNREVIEWED:")) throw expected;
            passed++;
        }

        // The components and queries the merged manifest declares, including those of libraries.
        Files.writeString(manifest, merged(start, "", ""));
        AndroidManifestPolicy.verify(manifest);
        AndroidManifestPolicy.verify(manifest, "com.fuzevpn");
        passed++;
        String[][] rejected = {
            {"<activity android:name=\"com.example.Exported\" android:exported=\"true\"/>", "", "ANDROID_EXPORTED_COMPONENT_UNREVIEWED: com.example.Exported"},
            {"<service android:name=\"com.example.Filtered\"><intent-filter><action android:name=\"x\"/></intent-filter></service>", "", "ANDROID_EXPORTED_COMPONENT_UNREVIEWED: com.example.Filtered"},
            {"<receiver android:name=\"com.fuzevpn.android.SystemVpnUpdateReceiver\" android:exported=\"true\"><intent-filter><action android:name=\"android.intent.action.MY_PACKAGE_REPLACED\"/></intent-filter></receiver>", "", "ANDROID_EXPORTED_COMPONENT_UNREVIEWED: com.fuzevpn.android.SystemVpnUpdateReceiver"},
            {"<receiver android:name=\"com.example.Resource\" android:exported=\"@bool/exported\"/>", "", "ANDROID_EXPORTED_COMPONENT_UNREVIEWED: com.example.Resource"},
            {"<activity-alias android:name=\"com.example.Alias\" android:targetActivity=\"com.fuzevpn.android.MainActivity\" android:exported=\"true\"/>", "", "ANDROID_EXPORTED_COMPONENT_UNREVIEWED: com.example.Alias"},
            {"<provider android:name=\"com.example.Provider\" android:authorities=\"com.fuzevpn.example\" android:exported=\"true\"/>", "", "ANDROID_EXPORTED_COMPONENT_UNREVIEWED: com.example.Provider"},
            {"<receiver android:name=\"androidx.profileinstaller.ProfileInstallReceiver\" android:exported=\"true\"/>", "", "ANDROID_EXPORTED_PERMISSION_CHANGED: androidx.profileinstaller.ProfileInstallReceiver"},
            {"<service android:name=\"com.fuzevpn.android.VpnQuickTileService\" android:exported=\"true\" android:permission=\"android.permission.BIND_VPN_SERVICE\"/>", "", "ANDROID_EXPORTED_PERMISSION_CHANGED: com.fuzevpn.android.VpnQuickTileService"},
            {"", "<package android:name=\"com.example\"/>", "ANDROID_QUERY_UNREVIEWED: package com.example"},
            {"", "<provider android:authorities=\"com.example.provider\"/>", "ANDROID_QUERY_UNREVIEWED: provider com.example.provider"},
            {"", "<intent><action android:name=\"android.intent.action.VIEW\"/><data android:scheme=\"https\"/></intent>", "ANDROID_QUERY_UNREVIEWED: intent action=android.intent.action.VIEW data=scheme:https"},
            {"", "<intent><action android:name=\"android.intent.action.MAIN\"/><category android:name=\"android.intent.category.HOME\"/></intent>", "ANDROID_QUERY_UNREVIEWED: intent action=android.intent.action.MAIN category=android.intent.category.HOME"},
            {"", "<unknown/>", "ANDROID_QUERY_UNREVIEWED: <unknown>"},
        };
        for (String[] variant : rejected) {
            Files.writeString(manifest, merged(start, variant[0], variant[1]));
            try {
                AndroidManifestPolicy.verify(manifest);
                throw new AssertionError("Unreviewed manifest entry accepted: " + variant[2]);
            } catch (IllegalStateException expected) {
                if (!expected.getMessage().equals(variant[2])) throw expected;
                passed++;
            }
        }
        // MainActivity, the launcher entry, must stay callable without a permission.
        Files.writeString(manifest, merged(start, "", "").replace("android:name=\"com.fuzevpn.android.MainActivity\"",
                "android:name=\"com.fuzevpn.android.MainActivity\" android:permission=\"com.example.PERMISSION\""));
        try {
            AndroidManifestPolicy.verify(manifest);
            throw new AssertionError("Permission added to the launcher activity accepted");
        } catch (IllegalStateException expected) {
            if (!expected.getMessage().equals("ANDROID_EXPORTED_PERMISSION_CHANGED: com.fuzevpn.android.MainActivity")) throw expected;
            passed++;
        }
        System.out.println("AndroidManifestPolicy: " + passed + " checks passed.");
    }

    private static String merged(String start, String extraComponent, String extraQuery) {
        return start
                + "<queries>"
                + "<intent><action android:name=\"android.intent.action.MAIN\"/><category android:name=\"android.intent.category.LAUNCHER\"/></intent>"
                + "<intent><action android:name=\"android.intent.action.MAIN\"/><category android:name=\"android.intent.category.LEANBACK_LAUNCHER\"/></intent>"
                + "<intent><action android:name=\"com.android.vending.billing.InAppBillingService.BIND\"/></intent>"
                + "<intent><action android:name=\"com.google.android.apps.play.billingtestcompanion.BillingOverrideService.BIND\"/></intent>"
                + extraQuery + "</queries>"
                + "<application android:name=\"com.fuzevpn.android.FuzeVpnApplication\">"
                + "<activity android:name=\"com.fuzevpn.android.MainActivity\" android:exported=\"true\">"
                + "<intent-filter><action android:name=\"android.intent.action.MAIN\"/><category android:name=\"android.intent.category.LAUNCHER\"/><category android:name=\"android.intent.category.LEANBACK_LAUNCHER\"/></intent-filter></activity>"
                + "<service android:name=\"com.wireguard.android.backend.GoBackend$VpnService\" android:exported=\"false\" android:permission=\"android.permission.BIND_VPN_SERVICE\">"
                + "<intent-filter><action android:name=\"android.net.VpnService\"/></intent-filter></service>"
                + "<service android:name=\"com.fuzevpn.android.VpnQuickTileService\" android:exported=\"true\" android:permission=\"android.permission.BIND_QUICK_SETTINGS_TILE\">"
                + "<intent-filter><action android:name=\"android.service.quicksettings.action.QS_TILE\"/></intent-filter></service>"
                + "<service android:name=\"com.google.android.gms.auth.api.signin.RevocationBoundService\" android:exported=\"true\" android:permission=\"com.google.android.gms.auth.api.signin.permission.REVOCATION_NOTIFICATION\"/>"
                + "<receiver android:name=\"androidx.profileinstaller.ProfileInstallReceiver\" android:exported=\"true\" android:permission=\"android.permission.DUMP\">"
                + "<intent-filter><action android:name=\"androidx.profileinstaller.action.INSTALL_PROFILE\"/></intent-filter></receiver>"
                + "<receiver android:name=\"com.fuzevpn.android.SystemVpnUpdateReceiver\" android:exported=\"false\">"
                + "<intent-filter><action android:name=\"android.intent.action.MY_PACKAGE_REPLACED\"/></intent-filter></receiver>"
                + "<receiver android:name=\"com.google.android.datatransport.runtime.scheduling.jobscheduling.AlarmManagerSchedulerBroadcastReceiver\" android:exported=\"false\"/>"
                + "<provider android:name=\"androidx.startup.InitializationProvider\" android:authorities=\"com.fuzevpn.androidx-startup\" android:exported=\"false\"/>"
                + "<provider android:name=\"com.example.DefaultProvider\" android:authorities=\"com.fuzevpn.default\"/>"
                + "<activity android:name=\"com.android.billingclient.api.ProxyBillingActivity\" android:exported=\"false\"/>"
                + extraComponent + "</application></manifest>";
    }
}
