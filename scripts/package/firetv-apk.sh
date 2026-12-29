#!/usr/bin/env bash
# Turns the unsigned APK of the Fire TV app (`./gradlew :app:assembleRelease`
# in firetv/) into the one a release attaches, flux-<version>-firetv.apk:
# checks that it is the release build of that version, signs it and verifies
# the signature. Signing happens here, not in Gradle, so that no build plugin
# ever sees the key.
#
# Android installs an update only when it has the signature of the app it
# replaces, so every release needs the same key (docs/RELEASING.md, Signing).
# With --test-key, a key made for this run signs flux-<version>-firetv-test.apk
# instead: good for testing, never for a release.
#
# Usage: scripts/package/firetv-apk.sh --version <version> --out <dir>
#          [--test-key] <unsigned.apk>
# Environment: ANDROID_HOME, and without --test-key FIRETV_KEYSTORE (a PKCS #12
#   keystore, in base64, whose key is called "flux") and
#   FIRETV_KEYSTORE_PASSWORD.
set -euo pipefail

version="" out="" apk="" test_key=false
die() { echo "firetv-apk.sh: $*" >&2; exit 1; }

while [ $# -gt 0 ]; do
  case "$1" in
    --version) version=${2:?}; shift 2 ;;
    --out) out=${2:?}; shift 2 ;;
    --test-key) test_key=true; shift ;;
    -h | --help) sed -n '2,18p' "$0"; exit 0 ;;
    -*) die "unknown argument: $1" ;;
    *) apk=$1; shift ;;
  esac
done
if [ -z "$version" ] || [ -z "$out" ] || [ ! -f "$apk" ]; then
  die "usage: firetv-apk.sh --version <version> --out <dir> [--test-key] <unsigned.apk>"
fi

tools=$(find "${ANDROID_HOME:?}/build-tools" -mindepth 1 -maxdepth 1 -name '[0-9]*' | sort -V | tail -n 1)
[ -x "$tools/apksigner" ] || die "no build tools in $ANDROID_HOME"

badging=$("$tools/aapt2" dump badging "$apk")
name=$(sed -n "s/^package: .* versionName='\([^']*\)'.*/\1/p" <<< "$badging")
[ "$name" = "$version" ] || die "the APK is version $name, not $version (fluxVersion in firetv/app/build.gradle.kts)"
if grep -q '^application-debuggable' <<< "$badging"; then die "this is a debug build"; fi

tmp=$(mktemp -d "${RUNNER_TEMP:-${TMPDIR:-/tmp}}/flux-apk.XXXXXX")
trap 'rm -rf "$tmp"' EXIT

if [ "$test_key" = true ]; then
  signed="$out/flux-$version-firetv-test.apk"
  KEYSTORE_PASSWORD=$(openssl rand -hex 24)
  export KEYSTORE_PASSWORD
  keytool -genkeypair -keystore "$tmp/key.p12" -storetype PKCS12 -storepass:env KEYSTORE_PASSWORD \
    -alias flux -keyalg RSA -keysize 2048 -validity 30 -dname "CN=Flux test" 2> /dev/null
else
  signed="$out/flux-$version-firetv.apk"
  [ -n "${FIRETV_KEYSTORE:-}" ] || die "FIRETV_KEYSTORE is not set"
  export KEYSTORE_PASSWORD=${FIRETV_KEYSTORE_PASSWORD:?}
  (umask 077 && base64 --decode <<< "$FIRETV_KEYSTORE" > "$tmp/key.p12")
fi

mkdir -p "$out"
"$tools/apksigner" sign --ks "$tmp/key.p12" --ks-type PKCS12 --ks-key-alias flux \
  --ks-pass env:KEYSTORE_PASSWORD --in "$apk" --out "$tmp/signed.apk"
"$tools/zipalign" -c -P 16 4 "$tmp/signed.apk" || die "the APK isn't aligned"
mv "$tmp/signed.apk" "$signed"
echo "$signed"
sed -n 1p <<< "$badging"
"$tools/apksigner" verify --print-certs "$signed" | sed -n 's/^.*certificate SHA-256 digest: /Certificate SHA-256: /p' | sort -u
