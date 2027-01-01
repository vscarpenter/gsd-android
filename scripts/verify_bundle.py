#!/usr/bin/env python3
"""Checks a signed GSD release before it goes to the Play Console.

usage: scripts/verify_bundle.py AAB APK --version 1.1.0 --code 20

Prints one line per check and exits 1 if any check fails. It needs a JDK, the Android SDK build tools,
and bundletool (see find_bundletool).
"""
import argparse
import json
import os
import re
import struct
import subprocess
import sys
import tempfile
import xml.etree.ElementTree as ET
from pathlib import Path
from zipfile import ZipFile

ROOT = Path(__file__).resolve().parent.parent
PACKAGE = "dev.vinny.gsd"
# Play rejects a bundle signed with any other key. This is the start of the certificate's SHA-256.
UPLOAD_CERT = "7d88b21d7c2b6af2"
PRODUCTION_API = b"https://api.vinny.io"
EMULATOR_HOST = b"10.0.2.2"
WHATS_NEW = ROOT / "core/model/src/main/resources/whats-new.json"
PAGE_16K = 16384
ANDROID = "{http://schemas.android.com/apk/res/android}"


class CheckFailed(Exception):
    pass


def require(condition, message):
    if not condition:
        raise CheckFailed(message)


def run(*command):
    done = subprocess.run([str(part) for part in command], capture_output=True, text=True)
    if done.returncode != 0:
        lines = (done.stderr.strip() or done.stdout.strip()).splitlines()
        raise CheckFailed(f"{Path(str(command[0])).name} failed: " + " | ".join(lines[-3:]))
    return done.stdout


def find_bundletool():
    if os.environ.get("BUNDLETOOL"):
        return Path(os.environ["BUNDLETOOL"])
    jars = sorted((ROOT / "build/play-release").glob("bundletool-all-*.jar"))
    if not jars:
        sys.exit(
            "verify: bundletool is missing. Download bundletool-all from "
            "https://github.com/google/bundletool/releases into build/play-release/, or set BUNDLETOOL."
        )
    return jars[-1]


def find_build_tools():
    sdk = Path(os.environ.get("ANDROID_HOME") or Path.home() / "Library/Android/sdk")
    versions = [d for d in (sdk / "build-tools").glob("*") if re.fullmatch(r"[\d.]+", d.name)]
    if not versions:
        sys.exit(f"verify: no build tools under {sdk}. Set ANDROID_HOME to the Android SDK.")
    return max(versions, key=lambda d: [int(part) for part in d.name.split(".")])


class Release:
    def __init__(self, args):
        self.aab, self.apk = args.aab, args.apk
        self.version, self.code = args.version, args.code
        self.bundletool = ["java", "-jar", find_bundletool()]
        self.build_tools = find_build_tools()

    def check_bundle_is_valid(self):
        run(*self.bundletool, "validate", f"--bundle={self.aab}")
        with tempfile.TemporaryDirectory() as folder:
            run(*self.bundletool, "build-apks", f"--bundle={self.aab}", f"--output={folder}/gsd.apks")
        return "bundletool validates it and builds its APKs"

    def check_version(self):
        manifest = ET.fromstring(run(*self.bundletool, "dump", "manifest", f"--bundle={self.aab}"))
        found = (manifest.get("package"), manifest.get(ANDROID + "versionName"), manifest.get(ANDROID + "versionCode"))
        expected = (PACKAGE, self.version, self.code)
        require(found == expected, f"expected {expected}, but the bundle is {found}")
        badging = run(self.build_tools / "aapt2", "dump", "badging", self.apk).splitlines()[0]
        for part in (f"name='{PACKAGE}'", f"versionName='{self.version}'", f"versionCode='{self.code}'"):
            require(part in badging, f"expected {part}, but the APK is {badging}")
        return f"{PACKAGE} {self.version} ({self.code}), bundle and APK"

    def check_signature(self):
        require("jar verified." in run("jarsigner", "-verify", self.aab), "jarsigner can't verify the bundle")
        bundle_cert = re.search(r"SHA256: ([0-9A-F:]+)", run("keytool", "-printcert", "-jarfile", self.aab))
        require(bundle_cert, "the bundle isn't signed")
        signer = run(self.build_tools / "apksigner", "verify", "--print-certs", self.apk)
        apk_cert = re.search(r"certificate SHA-256 digest: ([0-9a-f]+)", signer)
        require(apk_cert, "the APK isn't signed")
        bundle_sha = bundle_cert.group(1).replace(":", "").lower()
        require(bundle_sha.startswith(UPLOAD_CERT), f"signed with {bundle_sha[:16]}, not the upload key {UPLOAD_CERT}")
        require(apk_cert.group(1) == bundle_sha, "the APK and the bundle have different certificates")
        return f"signed with the upload key {UPLOAD_CERT[:8]}"

    def check_page_size(self):
        config = run(*self.bundletool, "dump", "config", f"--bundle={self.aab}")
        require("PAGE_ALIGNMENT_16K" in config, "the bundle config doesn't ask for 16 KB alignment")
        run(self.build_tools / "zipalign", "-c", "-P", "16", "4", self.apk)
        with ZipFile(self.aab) as bundle:
            libraries = [name for name in bundle.namelist() if name.endswith(".so")]
            for name in libraries:
                alignment = load_alignment_64(bundle.read(name))
                require(alignment is None or alignment >= PAGE_16K, f"{name} loads at {alignment} bytes")
        return f"16 KB pages, {len(libraries)} native libraries"

    def check_backend(self):
        for path in (self.aab, self.apk):
            with ZipFile(path) as archive:
                dex = b"".join(archive.read(name) for name in archive.namelist() if name.endswith(".dex"))
            require(PRODUCTION_API in dex, f"{path.name} doesn't mention {PRODUCTION_API.decode()}")
            require(EMULATOR_HOST not in dex, f"{path.name} mentions the emulator host {EMULATOR_HOST.decode()}")
        return f"talks to {PRODUCTION_API.decode()}"

    def check_whats_new(self):
        with ZipFile(self.aab) as bundle:
            packaged = bundle.read("base/root/whats-new.json")
        require(packaged == WHATS_NEW.read_bytes(), "the packaged whats-new.json differs from the source file")
        releases = json.loads(packaged)["releases"]
        listed = any(r["platform"] == "android" and r["version"] == self.version for r in releases)
        require(listed, f"whats-new.json has no Android {self.version} entry")
        return f"What's new lists Android {self.version}"


def load_alignment_64(elf):
    """The smallest PT_LOAD alignment in a 64-bit library, or None for a 32-bit one."""
    require(elf[:4] == b"\x7fELF", "a .so file isn't an ELF library")
    if elf[4] != 2:
        return None
    table, entry_size, count = struct.unpack_from("<Q", elf, 32)[0], *struct.unpack_from("<HH", elf, 54)
    headers = [struct.unpack_from("<IIQQQQQQ", elf, table + i * entry_size) for i in range(count)]
    return min(header[7] for header in headers if header[0] == 1)


def main():
    parser = argparse.ArgumentParser(description="Checks a signed GSD release before it goes to the Play Console.")
    parser.add_argument("aab", type=Path)
    parser.add_argument("apk", type=Path)
    parser.add_argument("--version", required=True)
    parser.add_argument("--code", required=True)
    release = Release(parser.parse_args())
    failures = 0
    for check in (
        release.check_version,
        release.check_signature,
        release.check_whats_new,
        release.check_backend,
        release.check_page_size,
        release.check_bundle_is_valid,
    ):
        try:
            print(f"  ok    {check()}")
        except CheckFailed as problem:
            failures += 1
            print(f"  FAIL  {problem}")
    return 1 if failures else 0


if __name__ == "__main__":
    sys.exit(main())
