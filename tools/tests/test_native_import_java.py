# SPDX-License-Identifier: MPL-2.0
"""The native importer names the JDK it needs instead of guessing a personal folder."""
import os
from pathlib import Path
import re
import shutil
import subprocess
import tempfile
import unittest

ROOT = Path(__file__).resolve().parents[2]
IMPORTER = ROOT / "tools/import_openvpn3_openssl.ps1"
IMPLEMENTATION = ROOT / "android/app/src/main/cpp/tools/import_openvpn3_openssl.ps1"
SHELL = shutil.which("pwsh") or shutil.which("powershell")


class NativeImportJavaTest(unittest.TestCase):
    @unittest.skipUnless(SHELL, "PowerShell is not installed")
    def test_missing_jdk_is_named_before_anything_is_read(self):
        with tempfile.TemporaryDirectory() as directory:
            destination = Path(directory) / "third_party"
            absent = str(Path(directory) / "absent")
            environment = {k: v for k, v in os.environ.items() if k.upper() != "JAVA_HOME"}
            for script in (IMPORTER, IMPLEMENTATION):
                with self.subTest(script=script.relative_to(ROOT).as_posix()):
                    run = subprocess.run(
                        [SHELL, "-NoProfile", "-NonInteractive", "-File", str(script),
                         "-OpenVpn3Source", absent, "-DependenciesSource", absent,
                         "-OpenSslPrefixSource", absent, "-OpenSslSourceArchive", absent,
                         "-DependenciesManifestSha256", "0" * 64, "-DestinationRoot", str(destination)],
                        env=environment, capture_output=True, text=True, encoding="utf-8", errors="replace", timeout=120)
                    message = re.sub(r"\x1b\[[0-9;]*m", "", run.stdout + run.stderr)
                    self.assertNotEqual(run.returncode, 0, message)
                    self.assertIn("Set JAVA_HOME to JDK 17 or pass -JavaHome.", message)
                    self.assertFalse(destination.exists())

    def test_scripts_do_not_default_to_a_personal_toolchain(self):
        scripts = [p for folder in ("tools", "android/app/src") for p in (ROOT / folder).rglob("*.ps1")]
        self.assertGreater(len(scripts), 10)
        personal = re.compile(r"\.\w+[\\/]toolchains", re.IGNORECASE)
        self.assertEqual([], [p.relative_to(ROOT).as_posix() for p in scripts
                              if personal.search(p.read_text(encoding="utf-8-sig"))])


if __name__ == "__main__":
    unittest.main()
