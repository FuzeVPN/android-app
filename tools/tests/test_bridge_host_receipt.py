# SPDX-License-Identifier: Apache-2.0
"""The receipts of the bridge host and command-epoch suites name every file that decided their result.

The real run.ps1 and HostJUnit.java run here with the pinned JUnit. The Kotlin compiler of the
module cache is replaced by one that compiles nothing, and each suite by one passed case: no
production source is compiled, and the receipt is the only thing under test.
"""
import hashlib
import json
import os
from pathlib import Path
import shutil
import subprocess
import tempfile
import unittest
import zipfile

ROOT = Path(__file__).resolve().parents[2]
SUITE = ROOT / "android/app/src/test/bridge-host"
EPOCHS = ROOT / "android/app/src/test/command-epoch"
PRODUCTION = ROOT / "android/app/src/main/kotlin/com/fuzevpn/android"
REAL_JARS = [("junit", "junit", "4.13.2"), ("org.hamcrest", "hamcrest-core", "1.3")]
EMPTY_JARS = [("org.jetbrains.kotlin", "kotlin-script-runtime", "2.3.20"), ("org.jetbrains.kotlin", "kotlin-reflect", "1.6.10"),
              ("org.jetbrains.kotlin", "kotlin-daemon-embeddable", "2.3.20"),
              ("org.jetbrains.kotlinx", "kotlinx-coroutines-core-jvm", "1.8.0"),
              ("org.jetbrains.kotlinx", "kotlinx-coroutines-core-jvm", "1.10.2"),
              ("org.jetbrains.kotlinx", "kotlinx-coroutines-test-jvm", "1.10.2"),
              ("org.jetbrains", "annotations", "23.0.0"), ("org.json", "json", "20240303")]
COMPILER = ("org.jetbrains.kotlin", "kotlin-compiler-embeddable", "2.3.20")
SUITE_CASES = ("org.jetbrains.kotlin", "kotlin-stdlib", "2.3.20")
COMPILER_CLASS = ("org/jetbrains/kotlin/cli/jvm/K2JVMCompiler", "package org.jetbrains.kotlin.cli.jvm;\n"
                  "public class K2JVMCompiler { public static void main(String[] arguments) {} }\n")


def cached_jar(cache, module):
    group, name, version = module
    return next(iter((cache / group / name / version).glob(f"*/{name}-{version}.jar")), None)


def sha256(path):
    return hashlib.sha256(path.read_bytes()).hexdigest()


def powershell():
    windows = Path(os.environ.get("SystemRoot", r"C:\Windows")) / "System32/WindowsPowerShell/v1.0/powershell.exe"
    return shutil.which("pwsh") or (str(windows) if windows.is_file() else None)


@unittest.skipUnless(os.name == "nt", "the host suites run on Windows")
class HostSuiteReceiptTests(unittest.TestCase):
    def receipt(self, suite, case):
        """Runs [suite]'s own run.ps1 on one passed [case] and returns the receipt it wrote."""
        classes = {COMPILER: COMPILER_CLASS,
                   SUITE_CASES: (f"com/fuzevpn/android/{case}", "package com.fuzevpn.android;\n"
                                 f"public class {case} {{ @org.junit.Test public void passed() {{}} }}\n")}
        java_home, shell = os.environ.get("JAVA_HOME", ""), powershell()
        gradle = os.environ.get("GRADLE_USER_HOME")
        cache = (Path(gradle) if gradle else Path.home() / ".gradle") / "caches/modules-2/files-2.1"
        real = {module: cached_jar(cache, module) for module in REAL_JARS}
        javac = shutil.which("javac", path=str(Path(java_home) / "bin")) if java_home else None
        if not javac or not shell or None in real.values():
            self.fail("PowerShell, JDK 17 (JAVA_HOME) and the pinned JUnit of the Gradle module cache are required")
        with tempfile.TemporaryDirectory() as temporary:
            root = Path(temporary)

            def place(module, write):
                group, name, version = module
                jar = root / "cache" / group / name / version / "0000" / f"{name}-{version}.jar"
                jar.parent.mkdir(parents=True)
                write(jar)

            def pack(jar, entry=None):
                with zipfile.ZipFile(jar, "w") as archive:
                    if entry:
                        archive.write(root / "classes" / f"{entry}.class", f"{entry}.class")
                    else:
                        archive.writestr("META-INF/fixture", "")

            for name, body in classes.values():
                source = root / "java" / f"{name}.java"
                source.parent.mkdir(parents=True)
                source.write_text(body, encoding="utf-8")
                subprocess.run([javac, "-cp", str(real[REAL_JARS[0]]), "-d", str(root / "classes"), str(source)],
                               check=True, capture_output=True, timeout=120)
            for module, jar in real.items():
                place(module, lambda target, jar=jar: shutil.copyfile(jar, target))
            for module in EMPTY_JARS:
                place(module, pack)
            for module, (name, _) in classes.items():
                place(module, lambda target, name=name: pack(target, name))
            run = subprocess.run([shell, "-NoProfile", "-NonInteractive", "-ExecutionPolicy", "Bypass", "-File",
                                  str(suite / "run.ps1"), "-OutputDirectory", str(root / "output"), "-JavaHome", java_home,
                                  "-ModuleCache", str(root / "cache")],
                                 capture_output=True, text=True, encoding="utf-8", errors="replace", timeout=300)
            self.assertEqual(0, run.returncode, run.stdout + run.stderr)
            self.assertIn("Host cases: run=1 failed=0", run.stdout)
            receipt = json.loads((root / "output/execution.json").read_text(encoding="utf-8-sig"))
        self.assertEqual(sha256(suite / "run.ps1"), receipt["runner_sha256"])
        return receipt

    def assert_named(self, named, receipt):
        recorded = receipt.get("sources_sha256", {})
        for name, path in named.items():
            with self.subTest(source=name):
                self.assertEqual(sha256(path), recorded.get(name))

    def test_the_receipt_names_each_source_and_the_junit_runner(self):
        receipt = self.receipt(SUITE, "AndroidVpnBridgeHostTest")
        named = {path.name: path for folder in (SUITE, SUITE / "stubs", SUITE / "fakes") for path in folder.glob("*.kt")}
        named |= {name: PRODUCTION / name for name in (
            "AndroidVpnBridge.kt", "VpnQuickTileService.kt", "BridgeArguments.kt", "SessionStorage.kt",
            "DeviceProfiles.kt", "VpnActivityRequests.kt", "BridgePreferences.kt", "WireGuardRound.kt",
            "AndroidVpnProtection.kt", "VpnChannels.kt", "ResumeDisplay.kt", "SystemRestoreAttempt.kt", "SystemRestoreHost.kt", "OpenVpnRenewal.kt", "PhysicalNetworkMonitor.kt",
        )}
        named["HostJUnit.java"] = SUITE / "HostJUnit.java"  # Counts the cases and decides the exit code.
        self.assert_named(named, receipt)

    def test_the_command_epoch_receipt_names_each_source_and_the_junit_runner(self):
        receipt = self.receipt(EPOCHS, "SystemVpnCommandEpochTest")
        named = {name: PRODUCTION / name for name in (
            "QuickTileAction.kt", "SystemVpnNetworkWait.kt", "VpnState.kt", "SecureStorageFailures.kt",
            "ResumeDisplay.kt", "SystemRestoreAttempt.kt", "SystemRestoreHost.kt", "AndroidVpnProtection.kt",
        )}
        named["HostJUnit.java"] = SUITE / "HostJUnit.java"  # The same runner counts its cases.
        self.assert_named(named, receipt)
        self.assertEqual(sha256(PRODUCTION / "AndroidVpnBridge.kt"), receipt["bridge_sha256"])
        self.assertEqual(sha256(EPOCHS / "SystemVpnCommandEpoch.template.kt"), receipt["template_sha256"])


if __name__ == "__main__":
    unittest.main()
