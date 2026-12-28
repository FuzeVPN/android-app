# SPDX-License-Identifier: Apache-2.0
"""Exercise the Android page-size fallback with the reviewed Go source and fake syscalls."""
import hashlib
import json
import os
from pathlib import Path
import subprocess
import tarfile
import tempfile
import unittest


ROOT = Path(__file__).resolve().parents[2]
RUNTIME = ROOT / "android/third_party/wireguard-android/tunnel/tools/libwg-go"
ARCHIVES = ROOT / "android/source-distribution/archives"


class AndroidPageSizeTest(unittest.TestCase):
    def test_alignment_with_and_without_page_emulation(self):
        manifest = json.loads((RUNTIME / "goruntime-go1.27.4-boottime.json").read_text("utf8"))
        entry = next(f for f in manifest["files"] if f["path"] == "src/runtime/os_linux.go")
        with tarfile.open(ARCHIVES / "go1.27.4.src.tar.gz") as archive:
            source = archive.extractfile("go/" + entry["path"]).read()
        self.assertEqual(hashlib.sha256(source).hexdigest(), entry["original_sha256"])
        text = source.decode("utf8")
        for change in entry["substitutions"]:
            self.assertEqual(text.count(change["before"]), change["count"])
            text = text.replace(change["before"], change["after"])
        self.assertEqual(hashlib.sha256(text.encode()).hexdigest(), entry["patched_sha256"])
        start = text.index("var n uintptr", text.index("func sysargs("))
        end = text.index("munmap(p, size)", start)
        program = PRELUDE + text[start:end] + TESTS
        with tempfile.TemporaryDirectory() as work:
            Path(work, "pages_test.go").write_text(program, encoding="utf8")
            env = dict(os.environ, GOTOOLCHAIN="local", GOWORK="off", GOPROXY="off", GOFLAGS="")
            result = subprocess.run(
                [env.get("FUZEVPN_GO") or "go", "test", "pages_test.go"], env=env, cwd=work,
                stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True, timeout=120,
            )
        self.assertEqual(result.returncode, 0, result.stdout)


PRELUDE = """
package pages

import ("testing"; "unsafe")

func detect(t *testing.T, GOOS, GOARCH string, page uintptr, emulate bool, failure int32) uintptr {
    const size = 256 << 10
    const _EINVAL, _MADV_DONTNEED = 22, 4
    scratch := make([]byte, size)
    p := unsafe.Pointer(&scratch[0])
    var addrspace_vec [1]byte
    var physPageSize uintptr
    add := func(ptr unsafe.Pointer, n uintptr) unsafe.Pointer { return unsafe.Add(ptr, n) }
    mincore := func(q unsafe.Pointer, length uintptr, dst *byte) int32 {
        if emulate || (uintptr(q) - uintptr(p)) % page == 0 { return 0 }
        return -_EINVAL
    }
    madvise := func(q unsafe.Pointer, length uintptr, flags int32) int32 {
        offset := uintptr(q) - uintptr(p)
        if GOOS != "android" || GOARCH != "amd64" || offset >= size || length != 1 || flags != _MADV_DONTNEED {
            t.Fatal("unexpected alignment check")
        }
        if failure != 0 { return failure }
        if offset % page != 0 { return -_EINVAL }
        return 0
    }
"""

TESTS = """
    return physPageSize
}

func TestPageSize(t *testing.T) {
    for _, c := range []struct {
        os, arch string
        page uintptr
        emulate bool
        failure int32
    }{
        {"android", "amd64", 16384, true, 0},
        {"android", "amd64", 16384, false, 0},
        {"android", "amd64", 4096, false, 0},
        {"android", "amd64", 4096, false, -22},
        {"android", "amd64", 4096, false, -38},
        {"android", "arm64", 16384, false, 0},
        {"android", "arm64", 4096, false, 0},
        {"linux", "amd64", 4096, false, 0},
    } {
        if got := detect(t, c.os, c.arch, c.page, c.emulate, c.failure); got != c.page {
            t.Errorf("%+v => %d", c, got)
        }
    }
}
"""


if __name__ == "__main__":
    unittest.main()
