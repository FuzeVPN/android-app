# SPDX-License-Identifier: Apache-2.0
"""The host suites' JUnit runner tells a passed case from one given up by an unmet assumption.

JUnitCore prints a dot and "OK (n tests)" for both. The real HostJUnit.java runs here with
the pinned JUnit on small classes compiled in a temporary directory: no Android, no Gradle.
JAVA_HOME and the Gradle module cache are those of the host suites themselves; without them
these tests fail rather than being skipped.
"""
import importlib.util
import os
from pathlib import Path
import shutil
import subprocess
import tempfile
import unittest

ROOT = Path(__file__).resolve().parents[2]
RUNNER = ROOT / "android/app/src/test/bridge-host/HostJUnit.java"
_SPEC = importlib.util.spec_from_file_location("host_junit_support", ROOT / "tools/validation_support.py")
support = importlib.util.module_from_spec(_SPEC)
_SPEC.loader.exec_module(support)
IMPORTS = "import org.junit.*;\n"
PASSED = "    @Test public void passed{0}() {{}}\n"
CASES = {
    "Complete": PASSED.format(1) + PASSED.format(2),
    "Unmet": PASSED.format(1) + '    @Test public void unmet() { Assume.assumeTrue("fixture", false); }\n',
    "UnmetClass": '    @BeforeClass public static void before() { Assume.assumeTrue("fixture", false); }\n' + PASSED.format(1),
    "Omitted": PASSED.format(1) + '    @Ignore("fixture") @Test public void omitted() {}\n',
    "Failed": PASSED.format(1) + '    @Test public void failed() { Assert.fail("fixture"); }\n',
    "Killed": PASSED.format(1) + "    @Test public void passed2() { Runtime.getRuntime().halt(0); }\n",
}


def module_cache():
    home = os.environ.get("GRADLE_USER_HOME")
    return (Path(home) if home else Path.home() / ".gradle") / "caches/modules-2/files-2.1"


class HostJUnitRunnerTests(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        java_home = os.environ.get("JAVA_HOME", "")
        cls.java = shutil.which("java", path=str(Path(java_home) / "bin")) if java_home else None
        javac = shutil.which("javac", path=str(Path(java_home) / "bin")) if java_home else None
        jars = [next(iter((module_cache() / module).glob("*/*.jar")), None)
                for module in ("junit/junit/4.13.2", "org.hamcrest/hamcrest-core/1.3")]
        if not cls.java or not javac or None in jars:
            raise AssertionError("JDK 17 (JAVA_HOME) and the pinned JUnit of the Gradle module cache are required")
        temporary = tempfile.TemporaryDirectory()
        cls.addClassCleanup(temporary.cleanup)
        cls.root = Path(temporary.name)
        cls.classpath = os.pathsep.join(map(str, [cls.root, *jars]))
        sources = []
        for name, body in CASES.items():
            sources.append(cls.root / f"{name}.java")
            sources[-1].write_text(f"{IMPORTS}public class {name} {{\n{body}}}\n", encoding="utf-8")
        subprocess.run([javac, "-cp", cls.classpath, "-d", str(cls.root), *map(str, sources)], check=True,
                       capture_output=True, timeout=120)

    def execute(self, *classes, shards=1):
        spread = [f"-Dhost.shards={shards}", f"-Dhost.runner={RUNNER}"] if shards > 1 else []
        result = subprocess.run([self.java, *spread, "-cp", self.classpath, str(RUNNER), *classes],
                                capture_output=True, text=True, encoding="utf-8", errors="replace", timeout=120)
        log = self.root / "junit.log"
        log.write_text(result.stdout, encoding="utf-8")
        return result.returncode, log, result.stdout + result.stderr

    def test_executed_and_passed_cases_are_counted(self):
        code, log, output = self.execute("Complete")
        self.assertEqual(0, code, output)
        self.assertEqual({"total": 2, "passed": 2, "skipped": 0, "assumptionUnmet": 0}, support.host_junit_counts(log, 2))

    def test_unmet_assumption_omitted_and_failed_cases_are_told_apart_from_successes(self):
        for name, console, counts in [("Unmet", "OK (2 tests)", "run=2 failed=0 ignored=0 assumption-unmet=1"),
                                      ("UnmetClass", "OK (0 tests)", "run=0 failed=0 ignored=0 assumption-unmet=1"),
                                      ("Omitted", "OK (1 test)", "run=1 failed=0 ignored=1 assumption-unmet=0"),
                                      ("Failed", "Tests run: 2,  Failures: 1", "run=2 failed=1 ignored=0 assumption-unmet=0")]:
            with self.subTest(name=name):
                code, log, output = self.execute(name)
                self.assertIn(console, output)  # What JUnitCore prints: no trace of an unmet assumption.
                self.assertIn(f"Host cases: {counts}", output)
                self.assertEqual(1, code, output)
                with self.assertRaises(support.ValidationError) as refused:
                    support.host_junit_counts(log, 0)
                if name != "Failed":  # That log has no "OK" line at all.
                    self.assertIn(counts, str(refused.exception))

    def test_a_spread_run_counts_every_case_once(self):
        # "passed1" and "passed2" have hash codes of different parity: each share gets one case of every class.
        code, log, output = self.execute("Complete", shards=2)
        self.assertEqual(0, code, output)
        self.assertEqual({"total": 2, "passed": 2, "skipped": 0, "assumptionUnmet": 0}, support.host_junit_counts(log, 2))

    def test_a_share_without_a_case_does_not_fail_the_run(self):
        code, log, output = self.execute("Complete", shards=5)
        self.assertEqual(0, code, output)
        self.assertEqual({"total": 2, "passed": 2, "skipped": 0, "assumptionUnmet": 0}, support.host_junit_counts(log, 2))

    def test_a_spread_run_fails_and_shows_the_console_of_the_share_that_did(self):
        for name, shown in [("Failed", "java.lang.AssertionError: fixture"), ("Unmet", "assumption-unmet=1"),
                            ("Killed", "Share ")]:  # That JVM dies without a word, and with exit code 0.
            with self.subTest(name=name):
                code, log, output = self.execute("Complete", name, shards=2)
                self.assertEqual(1, code, output)
                self.assertIn(shown, output)
                with self.assertRaises(support.ValidationError):
                    support.host_junit_counts(log, 0)

    def test_a_run_without_a_class_is_refused(self):
        self.assertNotEqual(0, self.execute()[0])

    def test_every_host_suite_goes_through_this_runner(self):
        launchers = ["android/app/src/test/bridge-host/run.ps1", "android/app/src/test/command-epoch/run.ps1",
                     "tools/test_turnstile_bridge.ps1", "tools/test_wireguard_protected_start.ps1"]
        for name in launchers:
            with self.subTest(launcher=name):
                script = (ROOT / name).read_text(encoding="utf-8")
                self.assertIn("HostJUnit.java", script)
                self.assertNotIn("org.junit.runner.JUnitCore", script)


if __name__ == "__main__":
    unittest.main()
