#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""Count executed validation results; reject skipped, missing or stale evidence."""
from __future__ import annotations

import argparse
from collections import Counter
from datetime import datetime, timedelta, timezone
import hashlib
import json
import math
import os
from pathlib import Path
import re
import shutil
import subprocess
import sys
import unicodedata
from urllib.parse import unquote, urlsplit
import xml.etree.ElementTree as ET


class ValidationError(ValueError):
    pass


INSTRUMENTATION_CLOCK_SKEW_SECONDS = 2.0
ISOLATED_INSTRUMENTATION_CASES = {
    ("com.fuzevpn.android.WireGuardDeferredLoadingInstrumentedTest", name)
    for name in (
        "idleAndIdentityOperationsDoNotConstructTheNativeBackend",
        "nativeBackendIsCreatedOnceOnTheWorkerWhenStartingWireGuard",
        "cancellationDuringLoadingDoesNotStartATunnel",
        "realBridgeAndOpenVpnCoreInitializeWithoutLoadingWireGuard",
    )
} | {
    ("com.fuzevpn.android.WireGuardLibrarySmokeInstrumentedTest",
     "approvedLibraryLoadsAndReportsVersionWithoutStartingATunnel"),
    ("com.fuzevpn.android.WireGuardNetworkObservationInstrumentedTest",
     "physicalOutageIsObservedWithoutFlutterOrAnActiveCommand"),
}


def suite_utc_offset(value: str | None) -> str | None:
    """Only explicit fixed offsets; no collector-local timezone or DST inference."""
    if value is None:
        return None
    if value == "UTC":
        return "Z"
    if not re.fullmatch(r"[+-](?:0[0-9]|1[0-4]):[0-5][0-9]", value) or value == "-00:00" or (
        value[1:3] == "14" and value[4:] != "00"
    ):
        raise ValidationError("--suite-utc-offset must be UTC or an explicit offset from -14:00 to +14:00")
    return value


# ASCII digits only ([0-9], never \d). Up to nine fractional digits: PowerShell's
# round-trip format "o" writes seven. Parsed without datetime.fromisoformat, whose
# Python 3.10 grammar accepts only isoformat() output (no "Z", 3 or 6 digits).
INSTANT = re.compile(r"([0-9]{4})-([0-9]{2})-([0-9]{2})T([0-9]{2}):([0-9]{2}):([0-9]{2})"
                     r"(?:\.([0-9]{1,9}))?(Z|[+-][0-9]{2}:[0-9]{2})?")


def zone_offset(text: str) -> timezone:
    if text == "Z":
        return timezone.utc
    hours, minutes = int(text[1:3]), int(text[4:6])
    if hours > 23 or minutes > 59:
        raise ValueError("UTC offset out of range")
    delta = timedelta(hours=hours, minutes=minutes)
    return timezone(-delta if text[0] == "-" else delta)


def civil_instant(year: int, month: int, day: int, hour: int, minute: int, second: int,
                  fraction: str | None, zone: str) -> float:
    stamp = datetime(year, month, day, hour, minute, second, tzinfo=zone_offset(zone))
    return stamp.timestamp() + (int(fraction.ljust(9, "0")) / 1e9 if fraction else 0.0)


def iso_instant(value: str, label: str) -> float:
    """Zoned receipt instant (Python or PowerShell writer), identical on Python 3.10+."""
    match = INSTANT.fullmatch(value) if isinstance(value, str) else None
    if match is None or match[8] is None:
        raise ValidationError(f"{label} must be an ISO-8601 instant with seconds and an explicit Z or UTC offset")
    try:
        return civil_instant(*map(int, match.groups()[:6]), match[7], match[8])
    except (ValueError, OverflowError, OSError) as error:
        raise ValidationError(f"Invalid {label}") from error


def instrumentation_timestamp(value: str, label: str, *, naive_offset: str | None = None) -> float:
    """Require an unambiguous instant; never infer the collector's local timezone."""
    match = INSTANT.fullmatch(value) if isinstance(value, str) else None
    zone = (match[8] or naive_offset) if match else None
    if zone is None:
        raise ValidationError(f"{label} must be ISO-8601 with seconds and an explicit Z or UTC offset")
    if zone == "-00:00":
        raise ValidationError(f"{label} has an unknown UTC offset (-00:00)")
    if zone != "Z" and not re.fullmatch(r"[+-](?:0[0-9]|1[0-4]):[0-5][0-9]", zone):
        raise ValidationError(f"{label} must be ISO-8601 with seconds and an explicit Z or UTC offset")
    if zone != "Z" and zone[1:3] == "14" and zone[4:] != "00":
        raise ValidationError(f"{label} UTC offset exceeds fourteen hours")
    try:
        return civil_instant(*map(int, match.groups()[:6]), match[7], zone)
    except (ValueError, OverflowError, OSError) as error:
        raise ValidationError(f"Invalid {label}") from error


# ddmlib's XmlTestRunListener formats suite timestamps with
# SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss", Locale.getDefault()) in UTC. The
# producer JVM's locale may select native decimal digits (ar-SA, fa-IR, bn-BD,
# th-TH-TH...), the Thai Buddhist calendar (th-TH: Gregorian year + 543) or the
# Japanese imperial calendar (ja-JP-JP: unpadded era year, first year written
# as U+5143). The bytes are never rewritten: each candidate reading is converted
# to an instant and must still fall inside the supplied run window.
BUDDHIST_YEAR_OFFSET = 543
JAPANESE_ERAS = (  # (name, first UTC day); an era ends where the next begins.
    ("Meiji", datetime(1868, 1, 1, tzinfo=timezone.utc)),
    ("Taisho", datetime(1912, 7, 30, tzinfo=timezone.utc)),
    ("Showa", datetime(1926, 12, 25, tzinfo=timezone.utc)),
    ("Heisei", datetime(1989, 1, 8, tzinfo=timezone.utc)),
    ("Reiwa", datetime(2019, 5, 1, tzinfo=timezone.utc)),
)
PRODUCER_STAMP = re.compile(r"([0-9]{1,4}|元)-([0-9]{2})-([0-9]{2})T([0-9]{2}):([0-9]{2}):([0-9]{2})"
                            r"(?:\.([0-9]{1,9}))?(Z|[+-][0-9]{2}:[0-9]{2})?")


def latin_digits(value: str, label: str) -> tuple[str, str]:
    """Map one script's decimal digits to ASCII; refuse mixed digit systems."""
    zeros, result = set(), []
    for character in value:
        if unicodedata.category(character) == "Nd":
            digit = unicodedata.decimal(character)
            zeros.add(ord(character) - digit)
            result.append(str(digit))
        elif character in "-T:.+Z元":
            result.append(character)
        else:
            raise ValidationError(f"{label} contains a character outside the ddmlib timestamp format")
    if len(zeros) > 1:
        raise ValidationError(f"{label} mixes digit systems")
    zero = zeros.pop() if zeros else ord("0")
    return "".join(result), "latin" if zero == ord("0") else f"U+{zero:04X}"


def suite_timestamp(value: str, label: str, *, naive_offset: str | None, earliest: float,
                    latest: float) -> tuple[float, str]:
    """Read one device suite timestamp independently of the producer JVM's locale."""
    if not isinstance(value, str):
        raise ValidationError(f"{label} must be ISO-8601 with seconds and an explicit Z or UTC offset")
    normalized, digits = latin_digits(value, label)
    match = PRODUCER_STAMP.fullmatch(normalized)
    zone = (match[8] or naive_offset) if match else None
    if zone is None:
        raise ValidationError(f"{label} must be ISO-8601 with seconds and an explicit Z or UTC offset")
    # The zone policy (explicit, -00:00 refused, at most fourteen hours) is unchanged.
    instrumentation_timestamp("2000-01-01T00:00:00" + zone, label)
    year, fields = match[1], (*map(int, match.groups()[1:6]), match[7], zone)
    candidates = []
    if len(year) == 4:
        candidates += [("gregorian", int(year)), ("buddhist", int(year) - BUDDHIST_YEAR_OFFSET)]
    elif year == "元" or len(year) <= 2:
        era_year = 1 if year == "元" else int(year)
        for index, (era, start) in enumerate(JAPANESE_ERAS):
            if era_year >= 1:
                candidates.append((f"japanese-{era}", start.year + era_year - 1, start,
                                   JAPANESE_ERAS[index + 1][1] if index + 1 < len(JAPANESE_ERAS) else None))
    readable = False
    for candidate in candidates:
        calendar, gregorian_year = candidate[:2]
        try:
            instant = civil_instant(gregorian_year, *fields)
        except (ValueError, OverflowError, OSError):
            continue
        if len(candidate) == 4 and not (candidate[2].timestamp() <= instant and
                                        (candidate[3] is None or instant < candidate[3].timestamp())):
            continue  # Not a date of that era.
        readable = True
        if earliest <= instant <= latest:
            return instant, f"{calendar}/{digits}"
    if not readable:
        raise ValidationError(f"Invalid {label}")
    raise ValidationError(f"{label} is outside the supplied instrumentation run window")


def pair_flutter_cases(events: list, name: str) -> dict[int, dict]:
    """A lost or repeated end changes the count while the run still reports success: each start,
    hidden cases included, has exactly one end, after it and before the end of the run."""
    started, running, over = {}, set(), False
    for event in events:
        kind = event.get("type")
        if kind == "testStart":
            test = event.get("test")
            number = test.get("id") if type(test) is dict else None
            paired = type(number) is int and not over and number not in started
        elif kind == "testDone":
            number = event.get("testID")
            paired = type(number) is int and not over and number in running
        else:
            over = over or kind == "done"
            continue
        if not paired:
            raise ValidationError(f"Flutter case start and end events do not match in {name}: {kind} {number!r}")
        if kind == "testStart":
            started[number] = test
        running ^= {number}
    if running:
        raise ValidationError(f"Flutter case start and end events do not match in {name}: no end for {sorted(running)[:5]}")
    return started


FLUTTER_TEST_ROOT = Path(__file__).resolve().parents[1] / "test"
FONT_SUITE = "test/widget/app_ui_test.dart"
FONT_MODE = "FUZEVPN_REVIEW_FONTS=true"
FONT_SUFFIX = f" [{FONT_MODE}]"
FONT_CASES = {"APP10 recovery controls remain reachable at 320dp and 200 percent"} | {
    f"parcours widgets Android en français disconnected status keeps its word {width}-{theme} at linear 200%"
    for width in (320, 360, 800) for theme in ("light", "dark")
}


def approved_flutter_cases(suites: set[str]) -> dict[str, list[str]]:
    """Use the independently reviewed inventory in the checkout, never one in the run directory."""
    manifest = FLUTTER_TEST_ROOT.parent / "tools/flutter_cases.json"

    def unique_suites(items: list) -> dict:
        result = dict(items)
        if len(result) != len(items):
            raise ValidationError("Duplicate Flutter suite in flutter_cases.json")
        return result

    try:
        approved = json.loads(manifest.read_text(encoding="utf-8-sig"), object_pairs_hook=unique_suites)
    except (OSError, UnicodeError, json.JSONDecodeError) as error:
        raise ValidationError(f"Missing or unreadable Flutter case inventory: {manifest}") from error
    if type(approved) is not dict or approved.keys() != suites:
        raise ValidationError("Flutter suites in flutter_cases.json disagree with the checkout")
    for path, names in approved.items():
        if type(names) is not list or not names or any(
            not isinstance(name, str) or not name.strip() or name.endswith(FONT_SUFFIX) for name in names
        ):
            raise ValidationError(f"Invalid standard Flutter cases in flutter_cases.json for {path}")
    return approved


def verify_flutter_modes(steps: dict) -> None:
    """Require the mode in both the recorded command and the executed case identities."""
    for step, defines in (("flutter-test", []), ("flutter-fonts", ["--dart-define=" + FONT_MODE])):
        args = steps[step].get("arguments")
        if (type(args) is not list or args[:1] != ["test"] or any(type(arg) is not str for arg in args)
                or [arg for arg in args if "FUZEVPN_REVIEW_FONTS" in arg] != defines):
            raise ValidationError(f"Unexpected or missing FUZEVPN_REVIEW_FONTS mode for {step}")


def flutter_suite_path(raw: str) -> str:
    """Keep the test-relative identity when replaying logs from another checkout."""
    if not isinstance(raw, str):
        raise ValidationError("Missing Flutter suite path")
    if raw.lower().startswith("file:"):
        raw = unquote(urlsplit(raw).path, errors="strict")
    path = raw.replace("\\", "/")
    _, marker, relative = ("/" + path).rpartition("/test/")
    if not marker or not relative.endswith("_test.dart") or ".." in path.split("/"):
        raise ValidationError(f"Invalid Flutter suite path: {raw!r}")
    return "test/" + relative


def verify_flutter_suites(events: list, executed: list[dict], *, font_subset: bool) -> None:
    expected = {FONT_SUITE} if font_subset else {
        path.relative_to(FLUTTER_TEST_ROOT.parent).as_posix()
        for path in FLUTTER_TEST_ROOT.rglob("*_test.dart") if path.is_file()
    }
    suites, declared = {}, {}
    for event in events:
        if event.get("type") == "suite":
            suite = event.get("suite")
            number = suite.get("id") if type(suite) is dict else None
            if type(number) is not int or number in suites:
                raise ValidationError(f"Invalid or duplicate Flutter suite identifier: {number!r}")
            suites[number] = flutter_suite_path(suite.get("path"))
        elif event.get("type") == "group":
            group = event.get("group")
            if type(group) is not dict:
                raise ValidationError("Invalid Flutter group")
            if group.get("parentID") is None:
                number = group.get("suiteID")
                if type(number) is not int or number in declared or type(group.get("testCount")) is not int:
                    raise ValidationError(f"Invalid Flutter root group: {number!r}")
                declared[number] = group["testCount"]
    actual = set(suites.values())
    if actual != expected or len(suites) != len(actual):
        raise ValidationError(f"Missing, unexpected or duplicate Flutter suites: missing {sorted(expected - actual)}, "
                              f"unexpected {sorted(actual - expected)}, duplicates {len(suites) - len(actual)}")
    totals = [event.get("count") for event in events if event.get("type") == "allSuites"]
    if totals != [len(expected)] or type(totals[0]) is not int:
        raise ValidationError("Flutter suite count disagrees with the checkout")
    cases = {number: [] for number in suites}
    for test in executed:
        number = test.get("suiteID")
        if type(number) is not int or number not in suites:
            raise ValidationError(f"Unknown Flutter suite identifier: {number!r}")
        name = test.get("name")
        if type(name) is not str or not name.strip():
            raise ValidationError(f"Missing Flutter case name: {suites[number]}")
        cases[number].append(name)
    if any(not names for names in cases.values()) or {key: len(names) for key, names in cases.items()} != declared:
        raise ValidationError("Missing or incomplete Flutter suite results")
    if font_subset:
        names = next(iter(cases.values()))
        if len(names) != len(FONT_CASES) or set(names) != {case + FONT_SUFFIX for case in FONT_CASES}:
            raise ValidationError("The mandatory seven bundled-font regressions did not all execute in font mode")
        return
    approved = approved_flutter_cases(expected)
    for number, path in suites.items():
        wanted, observed = Counter(approved[path]), Counter(cases[number])
        if observed != wanted:
            raise ValidationError(f"Flutter case inventory mismatch in {path}: "
                                  f"missing {list((wanted - observed).items())[:3]}, "
                                  f"unexpected {list((observed - wanted).items())[:3]}")


def flutter_counts(path: Path, *, font_subset: bool = False) -> dict:
    events = []
    for line in path.read_text(encoding="utf-8-sig").splitlines():
        if line.lstrip().startswith("{"):
            try:
                events.append(json.loads(line))
            except json.JSONDecodeError as error:
                raise ValidationError(f"Malformed Flutter event in {path.name}") from error
    done = [event for event in events if event.get("type") == "done"]
    if len(done) != 1 or done[0].get("success") is not True:
        raise ValidationError(f"Flutter run incomplete or failed: {path.name}")
    started = pair_flutter_cases(events, path.name)
    tests = [event for event in events if event.get("type") == "testDone" and not event.get("hidden")]
    counts = {"total": len(tests), "passed": 0, "failed": 0, "skipped": 0}
    for test in tests:
        if test.get("skipped"):
            counts["skipped"] += 1
        elif test.get("result") == "success":
            counts["passed"] += 1
        else:
            counts["failed"] += 1
    if not tests or counts["failed"] or counts["skipped"]:
        raise ValidationError(f"Flutter has no executed cases, failures or skips: {counts}")
    executed = [started[test["testID"]] for test in tests]
    verify_flutter_suites(events, executed, font_subset=font_subset)
    return counts


def fresh_file(path: Path, started_at: float) -> None:
    if not path.is_file() or path.stat().st_mtime + 2 < started_at:
        raise ValidationError(f"Missing or stale result: {path}")


def finished_duration(element: ET.Element, label: str, *, required: bool) -> None:
    """ddmlib writes a case its run never ended without any failure child: only its duration tells,
    computed from an end instant left at zero, hence negative."""
    value = element.get("time")
    if value is None and not required:
        return
    try:
        duration = float(value)
    except (TypeError, ValueError):
        duration = math.nan
    if not math.isfinite(duration) or duration < 0:
        raise ValidationError(f"{label} did not finish: its duration is {value!r}")


def junit_counts(directory: Path, started_at: float, *, isolated: bool = False,
                 checked_at: float | None = None, suite_offset: str | None = None) -> dict:
    # Canonical host JUnit retains its existing mtime contract. Device XML is
    # transported separately: its suite timestamps must identify this run window.
    if isolated:
        naive_offset = suite_utc_offset(suite_offset)
        checked_at = datetime.now(timezone.utc).timestamp() if checked_at is None else checked_at
        if not math.isfinite(started_at) or not math.isfinite(checked_at):
            raise ValidationError("Instrumentation run bounds must be finite instants")
        if started_at > checked_at + INSTRUMENTATION_CLOCK_SKEW_SECONDS:
            raise ValidationError("Instrumentation start is in the future beyond the two-second clock allowance")
    files = sorted(directory.glob("*.xml"))
    if not files:
        raise ValidationError(f"No JUnit XML results in {directory}")
    counts = {"total": 0, "passed": 0, "failures": 0, "errors": 0, "skipped": 0, "classes": 0}
    identities, readings = set(), set()
    for path in files:
        fresh_file(path, started_at)
        try:
            root = ET.parse(path).getroot()
        except ET.ParseError as error:
            raise ValidationError(f"Malformed JUnit XML: {path}") from error
        suites = [root] if root.tag == "testsuite" else list(root.iter("testsuite"))
        if not suites:
            raise ValidationError(f"No test suites in {path}")
        for element in (root, *suites):
            finished_duration(element, f"JUnit {element.tag} {element.get('name', '')!r} in {path.name}",
                              required=isolated and element.tag == "testsuite")
        for suite in suites:
            if isolated:
                _, reading = suite_timestamp(suite.get("timestamp", ""), f"JUnit suite timestamp in {path.name}",
                                             naive_offset=naive_offset,
                                             earliest=started_at - INSTRUMENTATION_CLOCK_SKEW_SECONDS,
                                             latest=checked_at + INSTRUMENTATION_CLOCK_SKEW_SECONDS)
                readings.add(reading)
            cases = suite.findall("testcase")
            actual = len(cases)
            if int(suite.get("tests", "0")) != actual:
                raise ValidationError(f"JUnit declared/actual test counts disagree: {path}")
            failures = sum(case.find("failure") is not None for case in cases)
            errors = sum(case.find("error") is not None for case in cases)
            skipped = sum(case.find("skipped") is not None for case in cases)
            for key, value in (("failures", failures), ("errors", errors), ("skipped", skipped)):
                if int(suite.get(key, "0")) != value:
                    raise ValidationError(f"JUnit declared/actual {key} disagree: {path}")
                counts[key] += value
            counts["total"] += actual
            counts["passed"] += actual - failures - errors - skipped
            counts["classes"] += 1
            for case in cases:
                name = case.get("classname", suite.get("name", ""))
                identity = (name, case.get("name"))
                finished_duration(case, f"JUnit case {identity}", required=isolated)
                if identity in identities:
                    raise ValidationError(f"Duplicate JUnit case counted twice: {identity}")
                identities.add(identity)
    if not counts["total"] or counts["failures"] or counts["errors"] or counts["skipped"]:
        raise ValidationError(f"JUnit has no executed cases, failures, errors or skips: {counts}")
    if isolated and not ISOLATED_INSTRUMENTATION_CASES <= identities:
        raise ValidationError("The six isolated WireGuard instrumentation cases are missing")
    if isolated:
        counts["suiteTimestampReadings"] = sorted(readings)
    return counts


def lint_counts(path: Path, started_at: float) -> dict:
    fresh_file(path, started_at)
    root = ET.parse(path).getroot()
    issues = [{"id": issue.get("id"), "severity": issue.get("severity")} for issue in root.findall("issue")]
    errors = sum(issue["severity"] in {"Error", "Fatal"} for issue in issues)
    if errors:
        raise ValidationError(f"Lint contains {errors} Error/Fatal findings")
    return {"errors": errors, "warnings": sum(issue["severity"] == "Warning" for issue in issues), "issues": issues}


# The only skips a Python run may report: an environment prerequisite the test
# cannot create itself, identified by module.Class.method and the start of the
# reason it prints. Each one is listed in the receipt; any other skip refuses.
ACCEPTED_PYTHON_SKIPS = {
    "test_package_android_sources.SourcePackageTests.test_filesystem_link_outside_root_is_refused":
        "Creating filesystem links and junctions is unavailable",
    # The runner itself is Windows-only; these only skip outside Windows.
    **{f"test_turnstile_runner.TurnstileRunnerShellTests.{name}": "Windows PowerShell 5.1 is unavailable on this platform"
       for name in ("test_runner_completes_under_windows_powershell_and_pwsh_with_native_stderr",
                    "test_failures_still_stop_the_runner_without_a_receipt")},
}


def python_counts(path: Path) -> dict:
    text = path.read_text(encoding="utf-8-sig")
    counts = re.findall(r"(?m)^Ran ([0-9]+) tests? in ", text)
    outcome = re.findall(r"(?m)^OK(?: \(skipped=([0-9]+)\))?\s*$", text)
    if len(counts) != 1 or int(counts[0]) == 0 or len(outcome) != 1:
        raise ValidationError("Python unittest did not execute successfully without skips")
    total, skipped = int(counts[0]), int(outcome[0] or 0)
    # Verbose (-v) lines name each skip: "test_x (module.Class[.test_x]) ... skipped 'reason'".
    reported = re.findall(r"(?m)^(test\w*) \(([\w.]+)\)(?:\r?\n[^\r\n]*)? \.\.\. skipped '(.*)'\s*$", text)
    accepted = []
    for method, owner, reason in reported:
        identity = owner if owner.endswith("." + method) else f"{owner}.{method}"
        # Discovery names the module "test_x"; a package import names it "tools.tests.test_x".
        prefix = next((reason for name, reason in ACCEPTED_PYTHON_SKIPS.items()
                       if identity == name or identity.endswith("." + name)), None)
        if prefix is None or not reason.startswith(prefix):
            raise ValidationError(f"Python unittest skipped a test without an accepted prerequisite: {identity}")
        accepted.append({"test": identity, "reason": reason})
    if skipped != len(accepted) or skipped >= total:
        raise ValidationError("Python unittest did not execute successfully without skips")
    return {"total": total, "passed": total - skipped, "skipped": skipped, "acceptedSkips": accepted}


HOST_BOUNDARY_FILES = {
    "turnstile-bridge": ("result.json", "junit.log", "javascript.log"),
    "command-epochs": ("execution.json", "result.log"),
    "bridge-host": ("execution.json", "result.log"),
}
# Cases each host suite executed on 29/10/2026 (corrections-20261029; bridge-host
# on 6/12/2026 with the stealth mode; both raised on 9/12/2026 with the wait of
# Android's own start before its reservation, audit A3; bridge-host again that day
# with the stealth recovery that keeps its tunnel, audit A1, and on 10/12/2026 with
# the connection refused before its stop and the disclosure before VpnService.prepare,
# audit B5 and B6, then on 11/12/2026 with the user stop whose Android VPN settings
# cannot open, VM campaign of 11/12), then on 12/12 for tile permission, diagnostics,
# guest renewal, system resume and stealth recovery, and on 13/12 for prepared
# profiles and automatic selection, and on 25/12 for the audit of 24/12 (1.4.3).
# tools/tests pins each floor to its @Test count.
HOST_JUNIT_MINIMUMS = {"turnstile-bridge": 44, "command-epochs": 31, "bridge-host": 879}
TURNSTILE_JAVASCRIPT_MINIMUM = 20
# Just under the 7134 Flutter, 971 Gradle JVM and 362 Python cases the complete local
# validation of 30/12/2026 executed: a run with fewer has lost tests or ran a subset. The
# margin lets a few obsolete cases go; raise these floors at each version. tools/tests
# checks that the JVM and Python floors do not exceed the cases versioned in their sources.
SUITE_MINIMUMS = {"flutter": 7000, "jvm": 950, "python": 350}
# Named cases of tools/test_wireguard_release_gate.ps1, which the runner runs
# without -Only. native-libraries-approved proves that the AAR's wireguard-tools
# executables are not packaged (A17-supply-chain-05).
WIREGUARD_GATE_CASES = (
    "release-config-no-flag", "release-config-false", "profile-config-no-flag", "profile-config-false",
    "release-apk-no-flag", "release-bundle-false", "profile-apk-false", "profile-bundle-no-flag",
    "debug-config-maven", "release-config-approved", "profile-config-approved", "debug-config-approved",
    "warm-release-false", "combined-debug-release-no-flag", "dependencies-no-flag", "dependencies-approved",
    "native-libraries-approved")
WIREGUARD_TOOLS_LIBRARIES = ("libwg.so", "libwg-quick.so")
DEPENDENCY_INTEGRITY_CASES = ("approved-dependency", "altered-checksum", "changed-lock-version", "missing-lock-state")


def gate_results(path: Path, gate: str, required: tuple[str, ...]) -> dict[str, dict]:
    """Each mandatory probe must pass once. Additional named probes count too."""
    results = json.loads(path.read_text(encoding="utf-8-sig"))
    failure = ValidationError(f"Incomplete or failed integration gate: {gate}")
    if type(results) is not list:
        raise failure
    by_name = {}
    for result in results:
        if type(result) is not dict or result.get("passed") is not True:
            raise failure
        name = result.get("name")
        if type(name) is not str or not name.strip() or name in by_name:
            raise failure
        by_name[name] = result
    if set(required) - by_name.keys():
        raise failure
    return by_name


def wireguard_gate_counts(path: Path) -> dict:
    """Require each named gate case once, passed, and the inventory of native-libraries-approved."""
    results = gate_results(path, "wireguard-gate", WIREGUARD_GATE_CASES)
    packaged = results["native-libraries-approved"].get("nativeLibraries")
    if type(packaged) is str:
        packaged = [packaged]
    if (type(packaged) is not list or any(type(library) is not str for library in packaged)
            or "libwg-go.so" not in packaged or set(packaged) & set(WIREGUARD_TOOLS_LIBRARIES)):
        raise ValidationError("Incomplete or failed integration gate: wireguard-gate")
    return {"passed": len(results)}


def dependency_integrity_counts(path: Path) -> dict:
    results = gate_results(path, "dependency-integrity", DEPENDENCY_INTEGRITY_CASES)
    for name in DEPENDENCY_INTEGRITY_CASES:
        result = results[name]
        rejected = name != "approved-dependency"
        code = result.get("exitCode")
        if result.get("expectedRejection") is not rejected or type(code) is not int or (code != 0) != rejected:
            raise ValidationError(f"Inconsistent dependency-integrity result: {name}")
    return {"passed": len(results)}


def buildsrc_counts(path: Path) -> dict:
    suites = {"AndroidManifestPolicy", "NativeBundlePolicy", "DebugApiBaseUrl", "WireGuard AAR policy"}
    matches = re.findall(r"(?m)^([A-Za-z ]+): ([0-9]+) (?:checks|tests) passed\b", path.read_text(encoding="utf-8-sig"))
    counts = {name: int(count) for name, count in matches}
    if counts.keys() != suites or len(matches) != len(suites) or min(counts.values()) < 1:
        raise ValidationError("The four executable buildSrc policy suites did not all execute exactly once")
    return {"assertions": sum(counts.values()), "suites": len(suites)}


# Last line of android/app/src/test/bridge-host/HostJUnit.java, which runs every host suite.
HOST_JUNIT_CASES = re.compile(r"(?m)^Host cases: (run=([0-9]+) failed=([0-9]+) ignored=([0-9]+) assumption-unmet=([0-9]+))\s*$")


def host_junit_counts(path: Path, minimum: int) -> dict:
    """Count JUnitCore's actual progress, rejecting ignores and repeated summaries. A case given up
    by an unmet assumption is one of its dots and "OK" tests: only HostJUnit's own counts tell."""
    text = path.read_text(encoding="utf-8-sig")
    totals = re.findall(r"(?m)^OK \((\d+) tests?\)\s*$", text)
    progress = re.findall(r"(?ms)^JUnit version [^\r\n]+\r?\n(.*?)^Time: ", text)
    cases = HOST_JUNIT_CASES.findall(text)
    if len(totals) != 1 or len(progress) != 1 or len(cases) != 1:
        raise ValidationError(f"Missing or repeated successful JUnitCore run: {path.name}")
    summary, *numbers = cases[0]
    run, failed, ignored, unmet = map(int, numbers)
    if failed or ignored or unmet:
        raise ValidationError(f"Host JUnit cases failed, were ignored or were given up by an unmet assumption: {path.name} ({summary})")
    dots = re.sub(r"\s", "", progress[0])
    count = int(totals[0])
    if count < minimum or dots != "." * count or run != count:
        raise ValidationError(f"JUnitCore has missing cases, skips, errors or inconsistent counts: {path.name}")
    return {"total": count, "passed": count, "skipped": ignored, "assumptionUnmet": unmet}


def host_boundary_counts(directory: Path, name: str, step: dict) -> dict:
    def instant(value: str) -> float:
        return iso_instant(value, f"Host boundary timestamp ({name})")

    begin, end = instant(step["startedAt"]), instant(step["finishedAt"])
    if begin > end:
        raise ValidationError(f"Host boundary step clock bounds are invalid: {name}")
    folder = directory / name
    for filename in HOST_BOUNDARY_FILES[name]:
        fresh_file(folder / filename, begin)
    record = json.loads((folder / HOST_BOUNDARY_FILES[name][0]).read_text(encoding="utf-8-sig"))
    first, last = ("startedAt", "finishedAt") if name == "turnstile-bridge" else ("started_utc", "ended_utc")
    started, finished = instant(record[first]), instant(record[last])
    if not begin - 2 <= started <= finished <= end + 2:
        raise ValidationError(f"Host boundary receipt belongs to another run: {name}")
    fields = ("compileExitCode", "junitExitCode", "javascriptExitCode") if name == "turnstile-bridge" else ("junit_exit_code",)
    if any(type(record.get(key)) is not int or record[key] != 0 for key in fields):
        raise ValidationError(f"Host boundary command failed or has no exit receipt: {name}")
    if name != "turnstile-bridge" and record.get("expect_failure") is not False:
        raise ValidationError(f"A negative control cannot qualify {name}")
    counts = {"junit": host_junit_counts(folder / ("junit.log" if name == "turnstile-bridge" else "result.log"),
                                       HOST_JUNIT_MINIMUMS[name])}
    if name == "turnstile-bridge":
        javascript = (folder / "javascript.log").read_text(encoding="utf-8-sig").strip()
        match = re.fullmatch(r"Generated HTML/JavaScript: PASS \((\d+) scenarios, no network\)", javascript)
        if not match or int(match[1]) < TURNSTILE_JAVASCRIPT_MINIMUM:
            raise ValidationError("Turnstile generated-document scenarios are missing, skipped or incomplete")
        counts["javascript"] = {"total": int(match[1]), "passed": int(match[1]), "skipped": 0}
    return counts


# tools/tests/test_wireguard_ipv6_length.py (python-tests) builds the pinned
# wireguard-go with GOTOOLCHAIN=local: Go must satisfy the "go" directive of
# android/third_party/wireguard-android/tunnel/tools/libwg-go/go.mod.
GO_MINIMUM = (1, 27, 0)
GO_VERSION = re.compile(r"go version go([0-9]+)\.([0-9]+)(?:\.([0-9]+))?((?:rc|beta)[0-9]+)?(?: X:\S+)? \S+/\S+")


def go_executable() -> str | None:
    """The lookup of tools/tests/test_wireguard_ipv6_length.py: FUZEVPN_GO, else go on PATH."""
    explicit = os.environ.get("FUZEVPN_GO")
    return explicit if explicit else shutil.which("go")


def go_version(output: str) -> str:
    """Read `go version`; refuse an unreadable toolchain or one below GO_MINIMUM."""
    lines = output.strip().splitlines()
    match = GO_VERSION.fullmatch(lines[0].strip()) if lines else None
    if match is None:
        raise ValidationError(f"Unreadable Go version: {output.strip()!r}")
    release = (int(match[1]), int(match[2]), int(match[3] or 0))
    # A pre-release (go1.24rc1) precedes its release (1.24.0).
    if release + (0 if match[4] else 1,) < GO_MINIMUM + (1,):
        minimum = ".".join(map(str, GO_MINIMUM))
        raise ValidationError(f"Go {minimum} or newer is required (libwg-go/go.mod); found {lines[0].strip()}")
    return f"{match[1]}.{match[2]}" + (f".{match[3]}" if match[3] else "") + (match[4] or "")


def go_toolchain(output: Path) -> dict:
    """Check the Go toolchain python-tests will use and record go-version.txt."""
    executable = go_executable()
    if not executable or not Path(executable).is_file():
        raise ValidationError(f"A Go toolchain is required: set FUZEVPN_GO or put go on PATH (found {executable!r})")
    executable = os.path.abspath(executable)
    # As the test does: no GO* override of the caller, never a toolchain switch or download.
    environment = {key: value for key, value in os.environ.items() if not key.startswith("GO")}
    environment.update({"GOTOOLCHAIN": "local", "GOENV": "off", "GOWORK": "off"})
    result = subprocess.run([executable, "version"], env=environment, capture_output=True, text=True,
                            encoding="utf-8", errors="replace", timeout=120)
    if result.returncode != 0:
        raise ValidationError(f"{executable} version exited with {result.returncode}: {(result.stdout + result.stderr).strip()}")
    version = go_version(result.stdout)
    output.write_text(f"{result.stdout.strip()}\nexecutable: {executable}\n", encoding="utf-8")
    return {"status": "passed", "executable": executable, "version": version,
            "minimum": ".".join(map(str, GO_MINIMUM)), "receipt": str(output)}


def tree_fingerprint(directory: Path) -> dict:
    """SHA-256 of every file below directory, keyed by POSIX relative path."""
    if not directory.is_dir():
        raise ValidationError(f"Missing directory: {directory}")
    files = {path.relative_to(directory).as_posix(): hashlib.sha256(path.read_bytes()).hexdigest()
             for path in sorted(directory.rglob("*")) if path.is_file()}
    if not files:
        raise ValidationError(f"No files to fingerprint in {directory}")
    return files


def fingerprint_changes(before: dict, after: dict) -> list[str]:
    return ([f"added {name}" for name in sorted(after.keys() - before.keys())]
            + [f"removed {name}" for name in sorted(before.keys() - after.keys())]
            + [f"changed {name}" for name in sorted(before.keys() & after.keys()) if before[name] != after[name]])


def compare_fingerprint(directory: Path, fingerprint: Path) -> dict:
    recorded = json.loads(fingerprint.read_text(encoding="utf-8-sig"))
    if recorded.get("directory") != str(directory.resolve()) or type(recorded.get("files")) is not dict:
        raise ValidationError(f"{fingerprint.name} does not fingerprint {directory}")
    changes = fingerprint_changes(recorded["files"], tree_fingerprint(directory))
    if changes:
        raise ValidationError(f"{directory} differs from its state before pub get ({'; '.join(changes)}): "
                              "the versioned generated files are stale; regenerate and commit them")
    return {"status": "unchanged", "directory": str(directory.resolve()), "files": len(recorded["files"])}


def summarize(directory: Path) -> dict:
    steps = json.loads((directory / "steps.json").read_text(encoding="utf-8-sig"))
    by_name = {step["name"]: step for step in steps}
    required = {"toolchain", "pub-offline", "translations", "google-sdk-notices", "flutter-analyze", "flutter-test", "flutter-fonts",
                "python-tests", "buildsrc", "android-test-lint", "wireguard-gate", "dependency-integrity",
                "build-provenance", "wireguard-protected-start", "openvpn-state", "openvpn-network",
                "openvpn-boundaries", "source-export", "evidence-registry", "isolated-configuration",
                "turnstile-bridge", "command-epochs", "bridge-host"}
    if len(by_name) != len(steps) or required - by_name.keys() or any(step["exitCode"] != 0 for step in steps):
        raise ValidationError("Validation is incomplete or a command failed")
    verify_flutter_modes(by_name)
    started = iso_instant(by_name["android-test-lint"]["startedAt"], "android-test-lint startedAt")
    checks = {
        "flutter": flutter_counts(directory / "flutter-test.log"),
        "fonts": flutter_counts(directory / "flutter-fonts.log", font_subset=True),
        "jvm": junit_counts(directory / "junit", started),
        "lint": lint_counts(directory / "lint-results-debug.xml", started),
        "python": python_counts(directory / "python-tests.log"),
    }
    for name, minimum in SUITE_MINIMUMS.items():
        if checks[name]["passed"] < minimum:
            raise ValidationError(f"The {name} suite executed {checks[name]['passed']} cases; at least {minimum} are required")
    checks["buildSrc"] = buildsrc_counts(directory / "buildsrc.log")
    checks["wireguard-gate"] = wireguard_gate_counts(directory / "wireguard-gate" / "results.json")
    checks["dependency-integrity"] = dependency_integrity_counts(directory / "dependency-integrity" / "results.json")
    for name in HOST_BOUNDARY_FILES:
        checks[name] = host_boundary_counts(directory, name, by_name[name])
    vital = directory / "lint-vital-release.txt"
    fresh_file(vital, started)
    if vital.read_text(encoding="utf-8-sig").strip() != "No issues found.":
        raise ValidationError("Unexpected Vital Release lint findings")
    return {"status": "passed", "scope": "local automated checks", "instrumentation": "not executed",
            "generatedAt": datetime.now(timezone.utc).isoformat(), "checks": checks, "steps": steps,
            "note": "The seven font cases repeat existing Flutter cases with additional font assertions; no device or production qualification is implied."}


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    sub = parser.add_subparsers(dest="command", required=True)
    local = sub.add_parser("summarize")
    local.add_argument("--directory", type=Path, required=True)
    instrument = sub.add_parser("check-instrumentation")
    instrument.add_argument("--xml-directory", type=Path, required=True)
    instrument.add_argument("--started-at", required=True,
        help="Actual run start, ISO-8601 with seconds and Z/UTC offset. Every suite needs its own timestamp; allowance is fixed at two seconds.")
    instrument.add_argument("--suite-utc-offset",
        help="Declare the producer's actual fixed UTC offset (UTC or +/-HH:MM) for suite timestamps lacking a timezone. Never changes XML; omitted means reject ambiguous suite timestamps.")
    toolchain = sub.add_parser("go-toolchain", help="Check the Go toolchain of the wireguard-go test (FUZEVPN_GO, else go on PATH) and record its version.")
    toolchain.add_argument("--output", type=Path, required=True)
    snapshot = sub.add_parser("fingerprint", help="Record the SHA-256 of every file below a directory.")
    snapshot.add_argument("--directory", type=Path, required=True)
    snapshot.add_argument("--output", type=Path, required=True)
    compare = sub.add_parser("compare-fingerprint", help="Fail unless a directory still has exactly its recorded files.")
    compare.add_argument("--directory", type=Path, required=True)
    compare.add_argument("--fingerprint", type=Path, required=True)
    args = parser.parse_args()
    try:
        if args.command == "summarize":
            result = summarize(args.directory)
            (args.directory / "summary.json").write_text(json.dumps(result, indent=2) + "\n", encoding="utf-8")
        elif args.command == "go-toolchain":
            result = go_toolchain(args.output)
        elif args.command == "fingerprint":
            files = tree_fingerprint(args.directory)
            args.output.write_text(json.dumps({"directory": str(args.directory.resolve()), "files": files}, indent=2) + "\n",
                                   encoding="utf-8")
            result = {"status": "recorded", "directory": str(args.directory.resolve()), "files": len(files)}
        elif args.command == "compare-fingerprint":
            result = compare_fingerprint(args.directory, args.fingerprint)
        else:
            started = instrumentation_timestamp(args.started_at, "--started-at")
            checked = datetime.now(timezone.utc)
            result = {"status": "passed", "scope": "supplied isolated instrumentation XML",
                      "counts": junit_counts(args.xml_directory, started, isolated=True, checked_at=checked.timestamp(),
                                             suite_offset=args.suite_utc_offset),
                      "freshness": {"source": "each testsuite timestamp and file mtime",
                          "startedAt": datetime.fromtimestamp(started, timezone.utc).isoformat(),
                          "checkedAt": checked.isoformat(), "clockSkewSeconds": INSTRUMENTATION_CLOCK_SKEW_SECONDS,
                          "timezone": "suite Z/offset or explicit producer offset required; compared as UTC instants",
                          "producerLocale": "native digits, Buddhist and Japanese era years are read, never rewritten; every reading must fall inside the window",
                          "declaredNaiveSuiteUtcOffset": args.suite_utc_offset},
                      "note": "Only supplied XML is checked. This command does not execute instrumentation or authenticate locally supplied results. "
                              "A run that fails after its last case writes the same XML as a complete one: keep the launcher's own exit status with it."}
        print(json.dumps(result, indent=2))
        return 0
    except (OSError, ValueError, KeyError, ET.ParseError) as error:
        print(f"FAIL: {error}", file=sys.stderr)
        return 1


if __name__ == "__main__":
    raise SystemExit(main())
