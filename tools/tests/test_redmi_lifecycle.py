# SPDX-License-Identifier: Apache-2.0
"""Run the host script against a private PowerShell double. No ADB or APK is used."""
import os
from pathlib import Path
import shutil
import subprocess
import tempfile
import unittest


RUNNER = Path(__file__).resolve().parents[1] / "test_redmi_vpn_lifecycle.ps1"
SHELL = shutil.which("pwsh") or shutil.which("powershell.exe")
FAKE = r"""
$request = ($args -join ' ') -replace '^-s fixture ', ''
Add-Content -LiteralPath "$PSScriptRoot/calls" -Value $request
switch -Wildcard ($request) {
    'devices' { 'fixture device' }
    'shell getprop ro.product.model' { $env:FIXTURE_MODEL }
    'shell getprop ro.product.device' { $env:FIXTURE_DEVICE }
    'shell dumpsys trust' { Get-Content -LiteralPath "$PSScriptRoot/trust" }
    'shell settings get global stay_on_while_plugged_in' {
        Get-Content -LiteralPath "$PSScriptRoot/setting"
    }
    'shell settings put global stay_on_while_plugged_in *' {
        if ($env:FIXTURE_CASE -eq 'restore-error' -and $args[-1] -eq '1') { exit 1 }
        Set-Content -LiteralPath "$PSScriptRoot/setting" -Value $args[-1]
    }
    'shell settings delete global stay_on_while_plugged_in' {
        Set-Content -LiteralPath "$PSScriptRoot/setting" -Value 'null'
    }
    'shell dumpsys package com.fuzevpn' { 'versionCode=1'; 'versionName=1' }
    'install -r -t *' { 'Success' }
    'shell am force-stop com.fuzevpn' { }
    'shell am instrument *-e redmi_lifecycle true *' {
        '[FUZEVPN] PASS lifecycle matrix completed and VPN fully stopped'
        if ($env:FIXTURE_CASE -ne 'partial') {
            '[FUZEVPN] PASS OpenVPN to WireGuard location switch without migration banner'
        }
        if ($env:FIXTURE_CASE -eq 'zero') { 'OK (0 tests)' } else { 'OK (2 tests)' }
    }
    'shell dumpsys activity services com.fuzevpn' {
        if ($env:FIXTURE_CASE -eq 'post-state-error') { exit 1 }
        Get-Content -LiteralPath "$PSScriptRoot/services"
    }
    'shell dumpsys connectivity' { Get-Content -LiteralPath "$PSScriptRoot/connectivity" }
    'shell cat /proc/net/dev' { Get-Content -LiteralPath "$PSScriptRoot/interfaces" }
    default { throw "Unrecognised fake device command $request" }
}
exit 0
"""
# A phone without any VPN left, in the form Android writes these outputs. A request for a VPN
# (SystemUI's own) is not a network, and tunl0 is a kernel placeholder.
WIFI = ("  NetworkAgentInfo{network{100}  handle{432902426637}  ni{WIFI CONNECTED extra: } lp{{InterfaceName: wlan0}}"
        "  nc{[ Transports: WIFI Capabilities: INTERNET&NOT_VPN&VALIDATED ]}}\n")
NO_VPN = {
    "trust": 'Trust manager state:\n User "Owner" (id=0, flags=0x4c13) (current): trustState=UNTRUSTED, trustManaged=0, deviceLocked=0\n',
    "services": "ACTIVITY MANAGER SERVICES (dumpsys activity services)\n  (nothing)\n",
    "connectivity": "Active default network: 100\n\nCurrent Networks:\n" + WIFI
                    + "\nNetwork Requests:\n  NetworkRequest [ LISTEN id=7, [ Transports: VPN Capabilities: FOREGROUND ] ]\n",
    "interfaces": "Inter-|   Receive                |  Transmit\n face |bytes    packets errs |bytes    packets errs\n"
                  "    lo:    1000      10    0     1000      10    0\n tunl0:       0       0    0        0       0    0\n",
}
TIMEOUT = "*** SERVICE 'x' DUMP TIMEOUT (10000ms) EXPIRED ***\n"  # dumpsys then still exits with 0.


class RedmiLifecycleRunnerTests(unittest.TestCase):
    def run_case(self, case, *, model="2312DRA50G", device="garnet", previous="1", allow_other=False, dumps=None):
        self.assertIsNotNone(SHELL, "The project validation needs PowerShell")
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            script = root / "tools" / RUNNER.name
            script.parent.mkdir()
            shutil.copyfile(RUNNER, script)
            fixture = root / "double.ps1"
            fixture.write_text(FAKE, encoding="ascii")
            for name, content in {**NO_VPN, **(dumps or {})}.items():
                (root / name).write_text(content, encoding="ascii")
            setting = root / "setting"
            setting.write_text(previous, encoding="ascii")
            apk = root / "build/app/outputs/apk/androidTest/debug/app-debug-androidTest.apk"
            apk.parent.mkdir(parents=True)
            apk.touch()
            command = [SHELL, "-NoProfile", "-NonInteractive", "-ExecutionPolicy", "Bypass",
                       "-File", str(script), "-AdbPath", str(fixture), "-SkipBuild"]
            if allow_other:
                command.append("-AllowAnyModel")
            env = dict(os.environ, FIXTURE_CASE=case, FIXTURE_MODEL=model, FIXTURE_DEVICE=device)
            if Path(SHELL).name.lower() == "powershell.exe":
                env.pop("PSMODULEPATH", None)
            result = subprocess.run(command, cwd=root, env=env, capture_output=True, timeout=90,
                                    text=True, encoding="utf-8", errors="replace")
            report, = (root / "build/reports/device").glob("*.txt")
            receipt = report.read_text(encoding="utf-8-sig")
            success = case == "ok"
            self.assertEqual(success, result.returncode == 0, result.stdout + result.stderr + receipt)
            self.assertEqual(success, "RESULTAT: SUCCES" in receipt)
            if case != "restore-error":
                self.assertEqual(previous, setting.read_text(encoding="utf-8-sig").strip())
            self.receipt = receipt
            return (root / "calls").read_text(encoding="utf-8-sig")

    def test_device_requires_both_model_and_codename_or_explicit_override(self):
        for model, device in [("Redmi 14", "garnet"), ("2312DRA50G", "other")]:
            with self.subTest(model=model, device=device):
                calls = self.run_case("wrong-device", model=model, device=device)
                self.assertNotIn("shell settings", calls)
                self.assertNotIn("install", calls)
        calls = self.run_case("ok", model="other", device="other", allow_other=True, previous="null")
        self.assertIn("shell settings delete global stay_on_while_plugged_in", calls)

    def test_only_both_completed_scenarios_are_accepted(self):
        for case in ("ok", "zero", "partial"):
            with self.subTest(case=case):
                calls = self.run_case(case)
                self.assertIn("shell am instrument", calls)
                self.assertIn("shell settings put global stay_on_while_plugged_in 1", calls)

    def test_unreadable_final_state_does_not_skip_restoration(self):
        calls = self.run_case("post-state-error")
        self.assertEqual(2, calls.count("shell dumpsys activity services com.fuzevpn"))
        self.assertIn("shell settings put global stay_on_while_plugged_in 1", calls)

    def test_unreadable_final_measurements_are_not_an_absence_of_vpn(self):
        listed = NO_VPN["connectivity"].partition("Current Networks:")[0]
        for name, unreadable in [
                ("services", ["", TIMEOUT, NO_VPN["services"].partition("  (")[0] + TIMEOUT,
                              "Can't find service: activity\n"]),
                ("connectivity", ["", TIMEOUT, NO_VPN["connectivity"] + TIMEOUT, listed,
                                  "Permission Denial: can't dump connectivity from pid=1, uid=2000\n"]),
                ("interfaces", ["", "no data\n", "cat: /proc/net/dev: Permission denied\n",
                                NO_VPN["interfaces"].partition("    lo:")[0]])]:
            for content in unreadable:
                with self.subTest(name=name, content=content):
                    calls = self.run_case("unreadable", dumps={name: content})
                    self.assertIn("Mesure illisible", self.receipt)
                    self.assertNotIn("detectes: 0", self.receipt)
                    self.assertIn("shell settings put global stay_on_while_plugged_in 1", calls)

    def test_each_remaining_vpn_trace_fails_the_campaign(self):
        android_10 = ("  NetworkAgentInfo{ ni{[type: VPN[], state: CONNECTED/CONNECTED]}  network{101}  lp{{InterfaceName: tun0}}"
                      "  nc{[ Transports: WIFI|VPN Capabilities: INTERNET ]}}\n")
        current = ("  NetworkAgentInfo{network{101}  handle{437197393933}  ni{VPN CONNECTED extra: }"
                   "  nc{[ Transports: VPN Capabilities: INTERNET ]}}\n")
        service = ("ACTIVITY MANAGER SERVICES (dumpsys activity services)\n  User 0 active services:\n"
                   "  * ServiceRecord{1f2e3d u0 com.fuzevpn/com.wireguard.android.backend.GoBackend$VpnService}\n")
        for name, content, line in [
                ("connectivity", NO_VPN["connectivity"].replace(WIFI, WIFI + android_10), "Reseaux VPN detectes: 1"),
                ("connectivity", NO_VPN["connectivity"].replace(WIFI, WIFI + current), "Reseaux VPN detectes: 1"),
                ("services", service, "Services VPN detectes: 1"),
                ("interfaces", NO_VPN["interfaces"] + "  tun0:      42       1    0       42       1    0\n",
                 "Interfaces TUN/WG/VPN detectees: 1")]:
            with self.subTest(name=name, content=content):
                calls = self.run_case("vpn-left", dumps={name: content})
                self.assertIn(line, self.receipt)
                # Only a running service calls for stopping the application's process.
                self.assertEqual(name == "services", "shell am force-stop com.fuzevpn" in calls)

    def test_a_running_service_is_stopped_even_if_the_networks_are_unreadable(self):
        service = NO_VPN["services"].replace("(nothing)", "* ServiceRecord{1 u0 com.fuzevpn/.GoBackend$VpnService}")
        self.assertIn("shell am force-stop com.fuzevpn",
                      self.run_case("unreadable", dumps={"services": service, "connectivity": ""}))

    def test_a_locked_or_unreadable_phone_is_refused_before_any_change(self):
        for trust in (NO_VPN["trust"].replace("deviceLocked=0", "deviceLocked=1"), "", TIMEOUT):
            with self.subTest(trust=trust):
                calls = self.run_case("locked", dumps={"trust": trust})
                self.assertNotIn("shell settings", calls)
                self.assertNotIn("install", calls)

    def test_unreadable_setting_is_left_untouched_and_restore_failure_is_reported(self):
        self.assertNotIn("shell settings put", self.run_case("invalid", previous="invalid"))
        self.assertIn("shell settings put global stay_on_while_plugged_in 1", self.run_case("restore-error"))
