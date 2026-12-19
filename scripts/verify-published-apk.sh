#!/usr/bin/env bash
# Verify a published SvWin release APK without rebuilding it from sources.
#
# Usage: scripts/verify-published-apk.sh <apk> [<sha256sums.txt>]
#
# Environment (all optional, each check is reported as NOTE if unset):
#   EXPECTED_SHA256       expected APK digest (otherwise read from the sums file)
#   EXPECTED_CERT_SHA256  expected signer certificate digest (full or prefix)
#   EXPECTED_VERSION_CODE expected versionCode
#   EXPECTED_VERSION_NAME expected versionName
#
# Checks:
#   1. sha256 of the APK (against the sums file or EXPECTED_SHA256)
#   2. signature: apksigner verify (+ certificate digest)
#   3. manifest: package, versionCode, versionName via aapt2
#   4. R8 keep rules for reflectively instantiated classes (check-release-dex.sh)
#   5. JNI symbol contract of the packaged libsvwin_jni.so (check-jni-libs.sh)
#
# Runtime smoke on a device/emulator is deliberately not automated here:
# it needs a booted AVD, a VPN consent and a server, and is described in
# 
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
SDK="${ANDROID_SDK_ROOT:-${ANDROID_HOME:-/home/q/android-sdk}}"
BT="$(ls -d "$SDK"/build-tools/* 2>/dev/null | tail -n1 || true)"
APK=${1:?usage: $0 <apk> [sha256sums.txt]}
SUMS=${2:-}

[[ -f $APK ]] || { echo "error: no such APK: $APK" >&2; exit 2; }
[[ -n $BT && -x $BT/apksigner && -x $BT/aapt2 ]] || {
  echo "error: apksigner/aapt2 not found under $SDK/build-tools" >&2
  exit 2
}

status=0
ok() { echo "OK   $*"; }
bad() { echo "FAIL $*"; status=1; }

# 1. Digest.
sha=$(sha256sum "$APK" | awk '{print $1}')
want=${EXPECTED_SHA256:-}
if [[ -n $SUMS ]]; then
  name=$(basename "$APK")
  from_sums=$(awk -v f="$name" '$2 == f || $2 == "*" f { print $1 }' "$SUMS")
  [[ -n $from_sums ]] || { echo "error: $name not listed in $SUMS" >&2; exit 2; }
  want=$from_sums
fi
if [[ -n $want ]]; then
  if [[ $sha == "$want" ]]; then ok "sha256 $sha"; else bad "sha256 $sha != expected $want"; fi
else
  echo "NOTE sha256 $sha (no expected digest given)"
fi

# 2. Signature.
if "$BT/apksigner" verify "$APK" >/dev/null 2>&1; then
  ok "apksigner verify"
else
  bad "apksigner verify"
fi
cert=$("$BT/apksigner" verify --print-certs "$APK" 2>/dev/null |
  sed -n 's/^Signer #1 certificate SHA-256 digest: //p')
if [[ -n ${EXPECTED_CERT_SHA256:-} ]]; then
  if [[ $cert == "$EXPECTED_CERT_SHA256"* ]]; then
    ok "signer certificate $cert"
  else
    bad "signer certificate $cert != $EXPECTED_CERT_SHA256..."
  fi
else
  echo "NOTE signer certificate SHA-256 ${cert:-?}"
fi

# 3. Manifest identity.
badging=$("$BT/aapt2" dump badging "$APK" 2>/dev/null)
pkg=$(sed -n "s/^package: name='\([^']*\)'.*/\1/p" <<<"$badging")
vc=$(sed -n "s/^package:.*versionCode='\([^']*\)'.*/\1/p" <<<"$badging")
vn=$(sed -n "s/^package:.*versionName='\([^']*\)'.*/\1/p" <<<"$badging")
if [[ $pkg == su.svwin ]]; then ok "package $pkg"; else bad "package '$pkg' != su.svwin"; fi
if [[ -n ${EXPECTED_VERSION_CODE:-} ]]; then
  if [[ $vc == "$EXPECTED_VERSION_CODE" ]]; then ok "versionCode $vc"; else bad "versionCode $vc != $EXPECTED_VERSION_CODE"; fi
else
  echo "NOTE versionCode $vc"
fi
if [[ -n ${EXPECTED_VERSION_NAME:-} ]]; then
  if [[ $vn == "$EXPECTED_VERSION_NAME" ]]; then ok "versionName $vn"; else bad "versionName $vn != $EXPECTED_VERSION_NAME"; fi
else
  echo "NOTE versionName $vn"
fi

# 4. Reflective-instantiation keep rules.
if "$ROOT/scripts/check-release-dex.sh" "$APK"; then
  ok "check-release-dex"
else
  bad "check-release-dex"
fi

# 5. JNI symbol contract of the packaged native core.
tmp=$(mktemp -d "${TMPDIR:-/tmp}/verify-apk.XXXXXX")
trap 'rm -rf "$tmp"' EXIT
unzip -q "$APK" 'lib/*' -d "$tmp"
jni=$(find "$tmp/lib" -name 'libsvwin_jni.so' | head -1)
if [[ -n $jni ]]; then
  if "$ROOT/scripts/check-jni-libs.sh" "$jni"; then
    ok "check-jni-libs"
  else
    bad "check-jni-libs"
  fi
else
  bad "libsvwin_jni.so not packaged in the APK"
fi

echo
if [[ $status == 0 ]]; then echo "PASS $APK"; else echo "FAIL $APK"; fi
exit "$status"
