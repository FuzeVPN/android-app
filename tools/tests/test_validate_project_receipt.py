# SPDX-License-Identifier: Apache-2.0
"""tools/validate_project.ps1 leaves a failure receipt whatever the moment it stops, including its preparation.

The real script runs from a copy of the checkout's outline, with empty files instead of the SDKs: no Flutter,
Gradle or device is started.
"""
import json
import os
from pathlib import Path
import shutil
import subprocess
import tempfile
import unittest

RUNNER = Path(__file__).resolve().parents[1] / "validate_project.ps1"
SHELL = shutil.which("pwsh")
SDK_FILES = ("flutter/bin/flutter.bat", "jdk/bin/java.exe", "sdk/platforms/android-36/android.jar",
             "sdk/build-tools/36.0.0/aapt2.exe", "sdk/ndk/28.2.13676358/source.properties", "sdk/cmake/3.22.1/bin/cmake.exe")
CHECKOUT_FILES = (".flutter-version", "pubspec.lock", "android/gradle/verification-metadata.xml",
                  "android/gradle/dependency-locks/app-patched.lockfile")
SETTINGS = ("FLUTTER_ROOT", "JAVA_HOME", "ANDROID_SDK_ROOT", "ANDROID_HOME", "NODE_BINARY", "FUZEVPN_GO",
            "PUB_CACHE", "GRADLE_USER_HOME")


class ValidationReceiptTests(unittest.TestCase):
    def setUp(self):
        self.assertIsNotNone(SHELL, "The project validation needs PowerShell 7")
        temporary = tempfile.TemporaryDirectory()
        self.addCleanup(temporary.cleanup)
        self.root = Path(temporary.name)
        self.checkout = self.root / "checkout"
        for name in (*SDK_FILES, *(f"checkout/{name}" for name in CHECKOUT_FILES)):
            path = self.root / name
            path.parent.mkdir(parents=True, exist_ok=True)
            path.write_text("3.47.8\n", encoding="ascii")
        (self.root / SDK_FILES[0]).write_text("@exit /b 3\n", encoding="ascii")
        script = self.checkout / "tools" / RUNNER.name
        script.parent.mkdir()
        shutil.copyfile(RUNNER, script)
        self.script = script
        self.output = self.root / "receipts"

    def run_script(self, *arguments, output=True, **changes):
        # cmd.exe stands for Python and Node: found by the preparation, never reached by these failures.
        parameters = {"FlutterRoot": self.root / "flutter", "JavaHome": self.root / "jdk", "AndroidSdk": self.root / "sdk",
                      "PythonExecutable": "cmd.exe", "NodeExecutable": "cmd.exe", **changes}
        if output:
            parameters["OutputDirectory"] = self.output
        command = [SHELL, "-NoProfile", "-NonInteractive", "-File", str(self.script), *arguments]
        for name, value in parameters.items():
            command += [f"-{name}", str(value)] if value is not None else []
        environment = {key: value for key, value in os.environ.items() if key.upper() not in SETTINGS}
        return subprocess.run(command, cwd=self.root, env=environment, capture_output=True, text=True,
                              encoding="utf-8", errors="replace", timeout=120)

    def receipt(self, result, directory=None):
        self.assertNotEqual(0, result.returncode, result.stdout + result.stderr)
        summary = (directory or self.output) / "summary.json"
        self.assertTrue(summary.is_file(), result.stdout + result.stderr)
        record = json.loads(summary.read_text(encoding="utf-8-sig"))
        self.assertEqual(("failed", "not executed"), (record["status"], record["instrumentation"]))
        self.assertTrue(record["finishedAt"])
        return record

    def test_each_preparation_failure_leaves_a_receipt_in_the_new_directory(self):
        (self.root / "empty").mkdir()
        for label, changes, message in [
                ("no SDK given", {"AndroidSdk": None}, "Set FLUTTER_ROOT, JAVA_HOME and ANDROID_SDK_ROOT"),
                ("absent SDK", {"AndroidSdk": self.root / "absent"}, "Required pinned toolchain input is missing"),
                ("absent Python", {"PythonExecutable": "absent-python"}, "absent-python"),
                ("absent Node.js", {"NodeExecutable": "absent-node"}, "absent-node")]:
            with self.subTest(label=label):
                self.output = self.root / "receipts" / label
                record = self.receipt(self.run_script(**changes))
                self.assertIn(message, record["error"])
                self.assertEqual(("preparation", []), (record["stage"], record["steps"]))
        self.output = self.root / "empty"  # An existing but empty directory is as good as a new one.
        self.assertEqual("preparation", self.receipt(self.run_script(AndroidSdk=self.root / "absent"))["stage"])

    def test_an_incomplete_checkout_leaves_a_receipt_too(self):
        for name in CHECKOUT_FILES[:3]:
            with self.subTest(name=name):
                path = self.checkout / name
                content = path.read_bytes()
                path.unlink()
                self.output = self.root / "receipts" / path.name
                result = self.run_script()
                path.write_bytes(content)
                record = self.receipt(result)
                self.assertEqual(("preparation", []), (record["stage"], record["steps"]))
                self.assertIn(path.name, record["error"])

    def test_the_default_directory_receives_the_receipt(self):
        result = self.run_script(output=False, AndroidSdk=None)
        directory, = (self.checkout / "build/reports/validation").iterdir()
        self.assertEqual("preparation", self.receipt(result, directory)["stage"])

    def test_a_failed_step_keeps_its_own_receipt(self):
        record = self.receipt(self.run_script())
        self.assertEqual("steps", record["stage"])
        self.assertEqual([("toolchain", 3)], [(step["name"], step["exitCode"]) for step in record["steps"]])
        self.assertIn("toolchain failed (3)", record["error"])

    def test_existing_receipts_are_never_overwritten(self):
        self.output.mkdir()
        (self.output / "summary.json").write_text("earlier receipt", encoding="ascii")
        for changes in ({}, {"AndroidSdk": None}):
            with self.subTest(changes=changes):
                result = self.run_script(**changes)
                self.assertNotEqual(0, result.returncode)
                self.assertIn("Choose a new empty validation output directory", result.stderr)
                self.assertEqual(["summary.json"], [path.name for path in self.output.iterdir()])
                self.assertEqual("earlier receipt", (self.output / "summary.json").read_text(encoding="ascii"))

    def test_plan_writes_nothing(self):
        result = self.run_script("-PlanOnly", AndroidSdk=None)
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertEqual(("planned", "3.47.8"), tuple(json.loads(result.stdout)[key] for key in ("status", "flutter")))
        self.assertFalse(self.output.exists())


if __name__ == "__main__":
    unittest.main()
