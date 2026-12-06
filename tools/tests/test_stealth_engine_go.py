# SPDX-License-Identifier: Apache-2.0
"""The Go tests of the stealth engine (libwg-go/stealth) run offline in CI.

They guard what only a traffic capture on a device would show otherwise: the
source filter (only 127.0.0.1:<WireGuard port> is carried), the dialer
controller (closed by default, the current candidate only, protected sockets),
the entry port that is never WireGuard's, Stop/Switch, which leave no
session, pending dial or pooled XHTTP connection towards the previous
candidate, and the count of datagrams handed to WireGuard since Start or
Switch, by which the application tells a reply of the candidate from a late
reply to a direct handshake initiation.

The package is copied with libwg-go's go.mod and go.sum into a temporary module.
Modules come only from the reviewed source distribution (prepare_go_proxy.py),
with no network access and the local toolchain (GOTOOLCHAIN=local). The
comparison with Xray's infra/conf needs modules that go.sum does not pin: it is
behind the stealth_infraconf build tag and does not run here.

A Go toolchain is required: FUZEVPN_GO names go.exe, otherwise go is looked up
on PATH.
"""
import os
from pathlib import Path
import re
import shutil
import subprocess
import sys
import tempfile
import unittest

TOOLS = Path(__file__).resolve().parents[1]
REPOSITORY = TOOLS.parent
LIBWG_GO = REPOSITORY / "android/third_party/wireguard-android/tunnel/tools/libwg-go"
STEALTH = LIBWG_GO / "stealth"
PREPARE_PROXY = REPOSITORY / "android/source-distribution/prepare_go_proxy.py"
INFRA_CONF_TAG = "stealth_infraconf"
OFFLINE_TESTS = (
    "TestStrictDecoding",
    "TestOneInstancePerProcess",
    "TestOnlyTheWireGuardSourceIsCarried",
    "TestDialerControllerRefusesAnythingButTheCandidate",
    "TestSwitchReplacesTheOutboundOnly",
    "TestStopLeavesNoSocket",
    "TestStopCancelsPendingDials",
    "TestPortInUse",
    "TestEntryPortIsNeverTheWireGuardPort",
    "TestStopAndSwitchCloseXHTTPConnections",
    "TestVersion",
    "TestDownlinkPacketsCountWhatReachesWireGuardSinceStartOrSwitch",
    "TestDownlinkCountsEachDatagramBeforeItIsWritten",
)
INFRA_CONF_TESTS = ("TestInstanceConfigIsWhatInfraConfBuildsForTheLabClient",)


def go():
    explicit = os.environ.get("FUZEVPN_GO")
    return explicit if explicit else shutil.which("go")


def build_tag(source: str):
    match = re.search(r"(?m)^//go:build (.+)$", source)
    return match[1].strip() if match else None


class StealthEngineGoTests(unittest.TestCase):
    def test_only_the_infra_conf_comparison_is_behind_its_build_tag(self):
        sources = {path.name: path.read_text(encoding="utf-8") for path in sorted(STEALTH.glob("*.go"))}
        self.assertIn("infraconf_test.go", sources)
        for name, source in sources.items():
            with self.subTest(file=name):
                tagged = build_tag(source) == INFRA_CONF_TAG
                self.assertEqual(name == "infraconf_test.go", tagged)
                self.assertEqual(tagged, '"github.com/xtls/xray-core/infra/conf"' in source)
                declared = set(re.findall(r"(?m)^func (Test\w+)\(t \*testing\.T\)", source))
                self.assertEqual(set(INFRA_CONF_TESTS) if tagged else set(), declared & set(INFRA_CONF_TESTS))
        declared = {test for source in sources.values() for test in re.findall(r"(?m)^func (Test\w+)\(t \*testing\.T\)", source)}
        self.assertEqual(set(OFFLINE_TESTS) | set(INFRA_CONF_TESTS), declared, "update the lists of this test")

    def test_engine_security_tests_pass_offline(self):
        toolchain = go()
        self.assertTrue(toolchain and Path(toolchain).is_file(), "a Go toolchain is required: set FUZEVPN_GO or put go on PATH")
        temporary = tempfile.TemporaryDirectory(ignore_cleanup_errors=True)
        self.addCleanup(temporary.cleanup)
        root = Path(temporary.name)
        proxy = subprocess.run([sys.executable, "-B", str(PREPARE_PROXY), str(root / "proxy")],
                               capture_output=True, text=True, check=True).stdout.strip()
        module = root / "module"
        (module / "stealth").mkdir(parents=True)
        for name in ("go.mod", "go.sum"):
            shutil.copyfile(LIBWG_GO / name, module / name)
        for source in STEALTH.glob("*.go"):
            shutil.copyfile(source, module / "stealth" / source.name)
        go_sum = (module / "go.sum").read_bytes()
        environment = {key: value for key, value in os.environ.items() if not key.startswith("GO")}
        environment.update({
            "GOPROXY": proxy, "GOSUMDB": "off", "GOFLAGS": "-mod=readonly -modcacherw", "GOTOOLCHAIN": "local",
            "GOWORK": "off", "GOENV": "off", "CGO_ENABLED": "0", "GOMAXPROCS": "2",
            "GOPATH": str(root / "gopath"), "GOMODCACHE": str(root / "modcache"), "GOCACHE": str(root / "gocache"),
        })

        def run(*arguments):
            result = subprocess.run([toolchain, *arguments], cwd=module, env=environment, capture_output=True,
                                    text=True, encoding="utf-8", errors="replace", timeout=1500)
            return result.returncode, result.stdout + result.stderr

        code, output = run("vet", "./stealth")
        self.assertEqual(0, code, "go vet ./stealth:\n" + output)
        code, output = run("test", "-count=1", "-p", "2", "-v", "./stealth")
        self.assertEqual(0, code, "go test ./stealth:\n" + output)
        for test in OFFLINE_TESTS:
            self.assertRegex(output, rf"(?m)^--- PASS: {test} ", output)
        for test in INFRA_CONF_TESTS:
            self.assertNotIn(test, output)
        self.assertNotRegex(output, r"(?m)^--- (FAIL|SKIP)")
        self.assertEqual(go_sum, (module / "go.sum").read_bytes(), "go.sum changed: a module is missing from it")


class UpstreamMakefileTests(unittest.TestCase):
    """The upstream Makefile (CMake/Gradle path of wireguard-android) builds in
    module mode, without the vendored overlay of xray-udp-queue.patch: its
    libwg-go.so target must refuse rather than link the unpatched Xray-core."""

    MAKEFILE = LIBWG_GO / "Makefile"

    def recipe(self):
        text = self.MAKEFILE.read_text(encoding="utf-8")
        rules = re.findall(r"(?m)^\$\(DESTDIR\)/libwg-go\.so:(.*)\n((?:\t.*\n)*)", text)
        self.assertEqual(1, len(rules), "one rule for $(DESTDIR)/libwg-go.so")
        return rules[0]

    def test_libwg_go_target_refuses_and_names_the_reviewed_build(self):
        prerequisites, commands = self.recipe()
        self.assertEqual("", prerequisites.strip(), "the refusal must come before any Go download")
        self.assertNotIn("go build", commands)
        self.assertIn("xray-udp-queue.patch", commands)
        self.assertIn("tools/build_wireguard_native.ps1", commands)
        self.assertRegex(commands, r"(?m)^\t@?(exit 1|false)\s*$")

    @unittest.skipUnless(shutil.which("make"), "make is unavailable on this platform")
    def test_make_fails_without_downloading_or_building(self):
        temporary = tempfile.TemporaryDirectory(ignore_cleanup_errors=True)
        self.addCleanup(temporary.cleanup)
        root = Path(temporary.name)
        shutil.copyfile(self.MAKEFILE, root / "Makefile")
        arguments = [shutil.which("make"), "-C", str(root), f"GRADLE_USER_HOME={root / 'gradle'}",
                     "ANDROID_ARCH_NAME=arm64", f"DESTDIR={root / 'out'}", f"BUILDDIR={root / 'build'}"]
        planned = subprocess.run([*arguments, "-n"], capture_output=True, text=True, timeout=120)
        self.assertNotIn("curl", planned.stdout)
        self.assertNotIn("go build", planned.stdout)
        result = subprocess.run(arguments, capture_output=True, text=True, timeout=120)
        self.assertNotEqual(0, result.returncode)
        self.assertIn("tools/build_wireguard_native.ps1", result.stderr)
        self.assertEqual(["Makefile"], sorted(path.name for path in root.iterdir()))


if __name__ == "__main__":
    unittest.main()
