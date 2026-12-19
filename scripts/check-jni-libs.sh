#!/usr/bin/env bash
# Check the committed JNI libraries under android/app/src/main/jniLibs.
#
# The .so files are build artifacts committed to git: a bare `assembleRelease`
# packages whatever is checked in, so a stale library silently ships an old
# native core (: the tracked arm64 .so predated , `banditPreferred`
# was missing at runtime;  rebuilt it).
#
# Checks per library:
#   hard     - every `external fun` of NativeCore.kt is exported as a JNI
#              symbol, and the ELF machine matches its ABI directory.
#   advisory - git history: commits touching the native source closure after
#              the .so was last committed mean the binary may lack their
#              behavior fixes. `--strict` turns this into a failure.
#
# Usage: scripts/check-jni-libs.sh [--strict] [<so>...]
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$ROOT"

JNILIBS="android/app/src/main/jniLibs"
NATIVE_CORE="android/app/src/main/java/su/svwin/core/NativeCore.kt"
# Crates linked into libsvwin_jni.so (crates/svwin-jni/Cargo.toml) plus the
# workspace inputs that can change what cargo builds.
NATIVE_PATHS=(
  crates/svwin-jni
  crates/svwin-core
  crates/svwin-identity
  crates/svwin-proto
  crates/svwin-subscription
  crates/svwin-transport
  Cargo.toml
  Cargo.lock
  .cargo
)

STRICT=0
SOS=()
for arg in "$@"; do
  case "$arg" in
    --strict) STRICT=1 ;;
    -h | --help) sed -n '2,20p' "$0" | sed 's/^# \{0,1\}//'; exit 0 ;;
    -*) echo "error: unknown option: $arg" >&2; exit 2 ;;
    *) SOS+=("$arg") ;;
  esac
done

need() { command -v "$1" >/dev/null 2>&1 || { echo "error: $1 not found" >&2; exit 2; }; }
need nm
need readelf
need awk
need git

[[ -f $NATIVE_CORE ]] || { echo "error: $NATIVE_CORE not found" >&2; exit 2; }

EXPLICIT=0
if ((${#SOS[@]} == 0)); then
  while IFS= read -r -d '' so; do SOS+=("$so"); done < <(find "$JNILIBS" -name '*.so' -print0 | sort -z)
else
  EXPLICIT=1
fi
((${#SOS[@]})) || { echo "error: no .so files found under $JNILIBS" >&2; exit 2; }

# Kotlin is the Java-side contract: one external declaration per JNI entry.
mapfile -t EXPECTED < <(
  grep -oE 'external fun [A-Za-z0-9_]+' "$NATIVE_CORE" | awk '{print $3}' | sort -u
)
((${#EXPECTED[@]})) || { echo "error: no external fun declarations in $NATIVE_CORE" >&2; exit 2; }

abi_machine() {
  case "$1" in
    arm64-v8a) echo "AArch64" ;;
    x86_64) echo "X86-64" ;;
    *) echo "" ;;
  esac
}

status=0
for so in "${SOS[@]}"; do
  name=${so#"$ROOT"/}
  abi=$(basename "$(dirname "$so")")
  # `|| true`: a corrupt/non-ELF .so makes readelf fail; under `set -e` and
  # pipefail that killed the script silently instead of reporting the FAIL
  # below and the missing JNI symbols.
  machine=$(LC_ALL=C readelf -h "$so" | sed -n 's/^ *Machine: *//p' || true)
  want=$(abi_machine "$abi")
  if [[ -z $want ]]; then
    echo "WARN $name: unknown ABI directory '$abi' (no machine check)"
  elif [[ $machine != *"$want"* ]]; then
    echo "FAIL $name: ELF machine '$machine', expected '$want' for $abi"
    status=1
  fi

  mapfile -t ACTUAL < <(
    nm -D --defined-only "$so" |
      grep -oE 'Java_su_svwin_core_NativeCore_[A-Za-z0-9_]+' |
      sed 's/^Java_su_svwin_core_NativeCore_//' | sort -u
  )
  declare -A HAVE=() EXPECT=()
  for sym in "${ACTUAL[@]}"; do HAVE[$sym]=1; done
  for sym in "${EXPECTED[@]}"; do EXPECT[$sym]=1; done
  missing=()
  for sym in "${EXPECTED[@]}"; do [[ -n ${HAVE[$sym]:-} ]] || missing+=("$sym"); done
  extras=()
  for sym in "${ACTUAL[@]}"; do [[ -n ${EXPECT[$sym]:-} ]] || extras+=("$sym"); done
  unset HAVE EXPECT
  if ((${#missing[@]})); then
    echo "FAIL $name: missing JNI symbol(s): ${missing[*]} (stale .so: rebuild with scripts/release-apk.sh --dry-run)"
    status=1
  else
    echo "OK   $name: all ${#EXPECTED[@]} JNI symbols exported (${machine:-unknown machine})"
  fi
  if ((${#extras[@]})); then
    echo "NOTE $name: exported but no longer declared in NativeCore.kt: ${extras[*]}"
  fi

  if ! git ls-files --error-unmatch -- "$so" >/dev/null 2>&1; then
    echo "NOTE $name: not tracked by git (local ABI build, e.g. x86_64 for the emulator)"
    continue
  fi
  so_commit=$(git log -1 --format=%H -- "$so")
  if [[ -z $so_commit ]]; then
    # A shallow clone (fetch-depth: 1 in CI) has no history for an untouched
    # file: there is nothing to compare, not a stale library.
    echo "NOTE $name: no commit history for the .so (shallow clone?) - staleness not checked"
    continue
  fi
  if [[ -n $(git status --porcelain -- "$so") ]]; then
    echo "NOTE $name: uncommitted changes (rebuilt locally)"
    continue
  fi
  newer=$(git log -5 --format='%h %s' "$so_commit..HEAD" -- "${NATIVE_PATHS[@]}")
  if [[ -n $newer ]]; then
    echo "WARN $name: native sources changed after the .so was last committed (at $(git log -1 --format=%h -- "$so")); rebuild to include:"
    printf '       %s\n' "$newer"
    if ((STRICT)); then status=1; fi
  else
    echo "OK   $name: no native source commits since $(git log -1 --format=%h -- "$so")"
  fi
done

# Artifact sync: the .so is committed because a bare `assembleRelease`
# packages it.  When the release APK of the same version sits in dist/, the
# tracked binary must be the one inside it.  A difference means either the
# tree has native changes newer than the release (rebuild the APK) or
# jniLibs was never refreshed from the release (//); a hash
# cannot tell which, so this is a WARN that --strict turns into a failure.
if ((EXPLICIT == 0)) && [[ -d $ROOT/dist ]] && command -v unzip >/dev/null 2>&1; then
  version=$(sed -n 's/.*versionName *= *"\([^"]*\)".*/\1/p' "$ROOT/android/app/build.gradle.kts" | sed -n '1p')
  apk="$ROOT/dist/SvWin-$version-arm64.apk"
  if [[ -n $version && -f $apk ]]; then
    tmp=$(mktemp -d "${TMPDIR:-/tmp}/jni-libs.XXXXXX")
    # Remove it on any exit, not only the normal path at the end of the block.
    trap 'rm -rf "$tmp"' EXIT
    for so in "${SOS[@]}"; do
      name=${so#"$ROOT"/}
      abi=$(basename "$(dirname "$so")")
      entry="lib/$abi/$(basename "$so")"
      unzip -p "$apk" "$entry" >"$tmp/so" 2>/dev/null || continue
      [[ -s $tmp/so ]] || continue
      tracked_sha=$(sha256sum "$so" | cut -d' ' -f1)
      apk_sha=$(sha256sum "$tmp/so" | cut -d' ' -f1)
      if [[ $tracked_sha == "$apk_sha" ]]; then
        echo "OK   $name: matches $(basename "$apk")"
      else
        echo "WARN $name: differs from $(basename "$apk") (tracked $tracked_sha, apk $apk_sha)"
        echo "       newer native code in the tree? rebuild the APK. Stale jniLibs? commit the release .so."
        if ((STRICT)); then status=1; fi
      fi
    done
    rm -rf "$tmp"
  fi
fi

exit "$status"
