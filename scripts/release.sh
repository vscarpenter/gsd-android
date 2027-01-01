#!/usr/bin/env bash
set -euo pipefail

usage() {
  cat <<'TEXT'
Builds the signed Play release, checks it, and keeps a copy. It never uploads anything.

usage: bash scripts/release.sh [--out DIR]

The version comes from app/build.gradle.kts. The bundle, APK, and R8 mapping go to
build/play-release/<version>/, or to DIR, and only after every check passes. The script stops
if that folder already holds a bundle, because that may be the one Google has.

It needs keystore.properties in the repo root, a JDK, the Android SDK, and bundletool.
TEXT
}

fail() { echo "release: $*" >&2; exit 1; }

out=""
while [ $# -gt 0 ]; do
  case "$1" in
    --out)
      [ $# -ge 2 ] || fail "--out needs a folder"
      case "$2" in /*) out=$2 ;; *) out=$PWD/$2 ;; esac
      shift 2 ;;
    -h | --help) usage; exit 0 ;;
    *) usage >&2; exit 2 ;;
  esac
done

cd "$(dirname "$0")/.."

version=$(sed -n 's/^ *versionName = "\(.*\)"$/\1/p' app/build.gradle.kts)
code=$(sed -n 's/^ *versionCode = \([0-9]*\)$/\1/p' app/build.gradle.kts)
[ -n "$version" ] && [ -n "$code" ] || fail "can't read the version from app/build.gradle.kts"
out=${out:-$PWD/build/play-release/$version}

[ -f keystore.properties ] || fail "keystore.properties is missing, so the bundle would be unsigned"
git diff --quiet HEAD || fail "commit or stash your changes first, so the bundle matches a commit"
if compgen -G "$out/*.aab" > /dev/null; then
  fail "$out already holds a bundle. Raise the version, or pass --out to build somewhere else."
fi

echo "Building $version ($code) from $(git rev-parse --short HEAD)"
# --rerun makes the tests run again, so a cached pass can't stand in for a real one.
./gradlew :core:model:test --rerun testDebugUnitTest --rerun \
  :app:lintRelease :app:bundleRelease :app:assembleRelease

outputs=app/build/outputs
echo "Checking the bundle"
python3 scripts/verify_bundle.py "$outputs/bundle/release/app-release.aab" \
  "$outputs/apk/release/app-release.apk" --version "$version" --code "$code" ||
  fail "the bundle failed its checks, so nothing was kept"

name=gsd-$version
mkdir -p "$out"
cp "$outputs/bundle/release/app-release.aab" "$out/$name-versionCode$code.aab"
cp "$outputs/apk/release/app-release.apk" "$out/$name-versionCode$code.apk"
cp "$outputs/mapping/release/mapping.txt" "$out/$name-r8-mapping.txt"
(cd "$out" && shasum -a 256 "$name-versionCode$code.aab" "$name-versionCode$code.apk" \
  "$name-r8-mapping.txt" > SHA256SUMS)

echo
echo "Ready to upload: $out/$name-versionCode$code.aab"
cat "$out/SHA256SUMS"
echo "Not covered here: connectedAndroidTest, and an upgrade from the live version on an emulator."
