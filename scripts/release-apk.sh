#!/usr/bin/env bash
# Build, sign and optionally publish the SvWin arm64 release APK.
#
# Secrets are read from files (keystore password, GitHub token) and never
# echoed: subprocess output is redacted before it is shown.
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$ROOT"

# --- configuration (override through the environment) ------------------------
ANDROID_SDK="${ANDROID_SDK_ROOT:-${ANDROID_HOME:-$HOME/android-sdk}}"
NDK="${ANDROID_NDK_HOME:-$HOME/android-sdk/ndk/29.0.14206865}"
SIGNER_JAR="${UBER_APK_SIGNER:-/tmp/opencode/happ_hwid/uber-apk-signer.jar}"
# Empty means "pick from what exists on disk" (resolve_keystore below): the
# release key is the ".new" keystore, the older svwin-release.keystore has a
# different certificate and would sign an APK that cannot upgrade the app.
KEYSTORE="${SVWIN_KEYSTORE:-}"
KEYSTORE_PASS_FILE="${SVWIN_KEYSTORE_PASS_FILE:-}"
KEY_ALIAS="${SVWIN_KEY_ALIAS:-svwin}"
# Fingerprints are printed lowercase without separators; normalize an
# override so an uppercase or colon-separated value still compares equal.
EXPECTED_CERT_SHA256="${SVWIN_EXPECTED_CERT_SHA256:-e2a8a697f9fffe7e8aa36f94b0ae22b67391896ea24045631e09723c407069b7}"
EXPECTED_CERT_SHA256="$(printf '%s' "$EXPECTED_CERT_SHA256" | tr -d ': ' | tr 'A-F' 'a-f')"
GH_TOKEN_FILE="${GH_TOKEN_FILE:-$HOME/bonsai/opt/.github-token}"

MIN_SDK=24
TARGET=aarch64-linux-android
ABI=arm64-v8a
JNI_LIB=libsvwin_jni.so
DIST="$ROOT/dist"

DRY_RUN=0
UPLOAD=0
CHECK_SIGNING=0
REPO_ARG=""

# --- helpers ----------------------------------------------------------------
die() { printf 'error: %s\n' "$*" >&2; exit 1; }
log() { printf '==> %s\n' "$*"; }
warn() { printf 'warning: %s\n' "$*" >&2; }

need_cmd() {
  command -v "$1" >/dev/null 2>&1 || die "required tool not found: $1"
}

# Newest build-tools entry for a tool. A plain `ls | tail -1` is
# lexicographic and picks 9.0.0 over 36.0.0; `sort -V` compares versions.
# `|| true`: no build-tools directory must not kill the script under
# `set -e`/pipefail before the caller can fall back or report.
build_tool() { # <tool name>
  ls "$ANDROID_SDK"/build-tools/*/"$1" 2>/dev/null | sort -V | tail -n1 || true
}

usage() {
  cat <<'EOF'
Usage: scripts/release-apk.sh [--dry-run] [--check-signing] [--upload] [--repo OWNER/REPO]

Builds the arm64 Rust JNI library, assembles the release APK, checks its dex,
signs it with uber-apk-signer, copies it to dist/ and prints its sha256.

Options:
  --dry-run            Build everything but skip signing and upload.
  --check-signing      Only resolve the keystore and verify its certificate.
  --upload             Create a GitHub release and upload the APK.
  --repo OWNER/REPO    GitHub repository (default: $GH_OWNER/$GH_REPO).
  -h, --help           Show this help.

Environment overrides:
  ANDROID_NDK_HOME, ANDROID_HOME/ANDROID_SDK_ROOT, UBER_APK_SIGNER,
  SVWIN_KEYSTORE (default: ~/.svwin/svwin-release.keystore.new, falling back
  to ~/.svwin/svwin-release.keystore), SVWIN_KEYSTORE_PASS_FILE,
  SVWIN_KEY_ALIAS, SVWIN_EXPECTED_CERT_SHA256, SVWIN_ALLOW_CERT_MISMATCH,
  SVWIN_VERSION, GH_TOKEN_FILE, GH_OWNER, GH_REPO
EOF
}

# Print a log file with every occurrence of a secret replaced by ***.
redact_and_print() {
  local file=$1 secret=$2
  [[ -n $secret ]] || { cat "$file" >&2; return; }
  # Pass the secret through the environment: awk -v would interpret
  # backslash escapes and could fail to match the real password.
  SECRET="$secret" awk '
    BEGIN { secret = ENVIRON["SECRET"] }
    {
      out = ""; rest = $0
      while ((i = index(rest, secret)) > 0) {
        out = out substr(rest, 1, i - 1) "***"
        rest = substr(rest, i + length(secret))
      }
      print out rest
    }' "$file" >&2
}

# --- signing material -------------------------------------------------------
# Pick the keystore and its password file when they were not given. The
# ".new" keystore is the current release key; the plain one is kept only as a
# fallback and is called out because its certificate differs.
resolve_keystore() {
  if [[ -z $KEYSTORE ]]; then
    if [[ -f $HOME/.svwin/svwin-release.keystore.new ]]; then
      KEYSTORE="$HOME/.svwin/svwin-release.keystore.new"
    elif [[ -f $HOME/.svwin/svwin-release.keystore ]]; then
      KEYSTORE="$HOME/.svwin/svwin-release.keystore"
      warn "using the legacy keystore $KEYSTORE (different certificate); set SVWIN_KEYSTORE to override"
    else
      KEYSTORE="$HOME/.svwin/svwin-release.keystore.new"
    fi
  fi
  if [[ -z $KEYSTORE_PASS_FILE ]]; then
    if [[ $KEYSTORE == *.new && -f $HOME/.svwin/keystore.new.pass ]]; then
      KEYSTORE_PASS_FILE="$HOME/.svwin/keystore.new.pass"
    elif [[ -f $HOME/.svwin/keystore.pass ]]; then
      KEYSTORE_PASS_FILE="$HOME/.svwin/keystore.pass"
    else
      KEYSTORE_PASS_FILE="$HOME/.svwin/keystore.new.pass"
    fi
  fi
}

# SHA-256 of the signing certificate, lowercase hex without separators.
# The password goes through stdin, never argv or the environment.
cert_sha256() {
  local keystore=$1 pass=$2
  # A wrong password makes keytool fail; keep the pipeline green so the caller
  # reports the empty fingerprint instead of dying silently under `set -e`.
  { keytool -list -v -keystore "$keystore" -alias "$KEY_ALIAS" 2>/dev/null <<<"$pass" || true; } |
    sed -n 's/.*SHA256: *//p' | awk 'NR==1{print}' | tr -d ': ' | tr 'A-F' 'a-f'
}

# Resolve the keystore, read the password and verify the certificate. Sets
# PASS for the signing step. Fails before a long build rather than after it.
load_signing_material() {
  need_cmd keytool
  resolve_keystore
  log "keystore: $KEYSTORE"
  log "keystore password file: $KEYSTORE_PASS_FILE"
  [[ -f $KEYSTORE ]] || die "keystore not found: $KEYSTORE (set SVWIN_KEYSTORE)"
  [[ -f $KEYSTORE_PASS_FILE ]] || die "keystore password file not found: $KEYSTORE_PASS_FILE"
  PASS="$(tr -d '\r\n' <"$KEYSTORE_PASS_FILE")"
  [[ -n $PASS ]] || die "keystore password file is empty: $KEYSTORE_PASS_FILE"
  local fingerprint
  fingerprint="$(cert_sha256 "$KEYSTORE" "$PASS")"
  [[ -n $fingerprint ]] ||
    die "could not read a certificate from $KEYSTORE (alias $KEY_ALIAS)"
  log "signing certificate sha256: $fingerprint"
  if [[ $fingerprint != "$EXPECTED_CERT_SHA256" ]]; then
    if [[ ${SVWIN_ALLOW_CERT_MISMATCH:-0} == 1 ]]; then
      warn "keystore certificate is not the expected release certificate"
    else
      die "keystore certificate mismatch: expected $EXPECTED_CERT_SHA256
  (set SVWIN_KEYSTORE to the right key, or SVWIN_ALLOW_CERT_MISMATCH=1 to override)"
    fi
  fi
}

# --- arguments --------------------------------------------------------------
while (($#)); do
  case "$1" in
    --dry-run) DRY_RUN=1 ;;
    --check-signing) CHECK_SIGNING=1 ;;
    --upload) UPLOAD=1 ;;
    --repo)
      [[ $# -ge 2 ]] || die "--repo requires OWNER/REPO"
      REPO_ARG="$2"
      shift
      ;;
    --repo=*) REPO_ARG="${1#*=}" ;;
    -h | --help)
      usage
      exit 0
      ;;
    *) die "unknown argument: $1 (try --help)" ;;
  esac
  shift
done

# --- resolve version and GitHub target ---------------------------------------
VERSION="${SVWIN_VERSION:-$(sed -n 's/.*versionName *= *"\([^"]*\)".*/\1/p' android/app/build.gradle.kts | sed -n '1p')}"
[[ -n $VERSION ]] || die "could not determine app version (set SVWIN_VERSION)"

if ((CHECK_SIGNING)); then
  load_signing_material
  log "signing material OK for v$VERSION"
  exit 0
fi

GH_OWNER_RESOLVED="${GH_OWNER:-}"
GH_REPO_RESOLVED="${GH_REPO:-}"
if [[ -n $REPO_ARG ]]; then
  [[ $REPO_ARG == */* ]] || die "--repo must be OWNER/REPO, got: $REPO_ARG"
  GH_OWNER_RESOLVED="${REPO_ARG%%/*}"
  GH_REPO_RESOLVED="${REPO_ARG#*/}"
elif [[ -n $GH_REPO_RESOLVED && $GH_REPO_RESOLVED == */* ]]; then
  GH_OWNER_RESOLVED="${GH_REPO_RESOLVED%%/*}"
  GH_REPO_RESOLVED="${GH_REPO_RESOLVED#*/}"
fi
if ((UPLOAD)) && ! ((DRY_RUN)); then
  [[ -n $GH_OWNER_RESOLVED && -n $GH_REPO_RESOLVED ]] ||
    die "--upload needs GH_OWNER and GH_REPO (or --repo OWNER/REPO)"
fi

# --- toolchain checks -------------------------------------------------------
need_cmd cargo
need_cmd java
if ((UPLOAD)) && ! ((DRY_RUN)); then
  need_cmd curl
fi

TOOLCHAIN="$NDK/toolchains/llvm/prebuilt/linux-x86_64/bin"
CLANG="$TOOLCHAIN/aarch64-linux-android${MIN_SDK}-clang"
AR="$TOOLCHAIN/llvm-ar"
STRIP="$TOOLCHAIN/llvm-strip"
[[ -x $CLANG ]] || die "NDK clang not found: $CLANG (set ANDROID_NDK_HOME)"
[[ -x $AR ]] || die "NDK llvm-ar not found: $AR (set ANDROID_NDK_HOME)"
[[ -x $STRIP ]] || die "NDK llvm-strip not found: $STRIP (set ANDROID_NDK_HOME)"
[[ -d $ANDROID_SDK ]] || die "Android SDK not found: $ANDROID_SDK (set ANDROID_HOME)"

export ANDROID_HOME="$ANDROID_SDK"
export ANDROID_SDK_ROOT="$ANDROID_SDK"
export ANDROID_NDK_HOME="$NDK"

# --- pre-build gates --------------------------------------------------------
# A committed credential blocks a release no matter how good the APK is.
log "checking for committed secrets"
"$ROOT/scripts/check-secrets.sh"

# Resolve and verify the signing key before spending minutes on the build:
# a wrong keystore is caught here, not after assembleRelease.
if ((!DRY_RUN)); then
  load_signing_material
fi

# --- build the native library ----------------------------------------------
log "building $JNI_LIB for $TARGET (release)"
export CC_aarch64_linux_android="$CLANG"
export AR_aarch64_linux_android="$AR"
export CARGO_TARGET_AARCH64_LINUX_ANDROID_LINKER="$CLANG"
# tikv-jemalloc-sys (the default allocator) unconditionally passes
# -lgcc when linking for Android, but NDK r29 ships only compiler-rt, no
# libgcc.a. The jemalloc objects are compiled by the NDK clang via cc-rs,
# so their intrinsics resolve from compiler-rt/compiler_builtins; an
# empty archive satisfies the linker flag (verified: no libgcc-style
# symbols remain undefined in the .so).
# RUSTFLAGS is whitespace-split by cargo: keep the stub path free of spaces.
# A unique private directory per run: a fixed path under shared /tmp could be
# pre-created by another user (symlink -> write elsewhere) and would be a
# world-writable -L search path where anyone could plant a libgcc.a that gets
# linked into the release .so.
STUB_LIB="$(mktemp -d "${TMPDIR:-/tmp}/svwin-stublib-$TARGET.XXXXXX")"
CLEANUP_DIRS=("$STUB_LIB")
cleanup() {
  local dir
  for dir in "${CLEANUP_DIRS[@]}"; do
    rm -rf -- "$dir"
  done
}
trap cleanup EXIT
"$AR" rcs "$STUB_LIB/libgcc.a"
# +neon restated here (): NEON is mandatory in the ARMv8-A baseline, and
# this RUSTFLAGS would otherwise override the target rustflags pinned in
# .cargo/config.toml. NOT +aes/+sha2 — optional on ARMv8.0 (SIGILL risk on
# minSdk-24 devices without Crypto Extensions); aws-lc/RustCrypto dispatch
# at runtime instead. See 
export RUSTFLAGS="${RUSTFLAGS:-} -C target-feature=+neon -L $STUB_LIB"
# `android-release` profile (workspace Cargo.toml): same fat-LTO tuning as
# release, but panic=unwind so the JNI guard can convert panics into Java
# exceptions instead of aborting the app process ().
cargo build --profile android-release --target "$TARGET" -p svwin-jni

SO="${CARGO_TARGET_DIR:-$ROOT/target}/$TARGET/android-release/$JNI_LIB"
[[ -f $SO ]] || die "cargo did not produce $SO"

log "installing into android/app/src/main/jniLibs/$ABI"
mkdir -p "$DIST/symbols/$ABI"
rm -f "$DIST/symbols/$ABI/$JNI_LIB"
cp "$SO" "$DIST/symbols/$ABI/$JNI_LIB"
if [[ ${SVWIN_KEEP_SYMBOLS:-0} == 1 ]]; then
  log "keeping debug symbols in APK (profiling build)"
else
  "$STRIP" --strip-unneeded "$SO"
fi
install -D -m 644 "$SO" "android/app/src/main/jniLibs/$ABI/$JNI_LIB"

# The APK packages this file as-is: make sure the Kotlin/JNI surface and the
# binary agree (a missing symbol only surfaces as a LinkageError on device).
"$ROOT/scripts/check-jni-libs.sh" "android/app/src/main/jniLibs/$ABI/$JNI_LIB"

# --- assemble the unsigned release APK --------------------------------------
log "assembling release APK (gradle)"
(cd android && ./gradlew assembleRelease)

APK_DIR="android/app/build/outputs/apk/release"
shopt -s nullglob
APKS=("$APK_DIR"/*.apk)
shopt -u nullglob
((${#APKS[@]})) || die "no APK produced in $APK_DIR"

# Prefer a signed build if gradle ever gains a signingConfig, else the unsigned one.
APK=""
for candidate in "${APKS[@]}"; do
  case "$candidate" in
    *-unsigned.apk) [[ -n $APK ]] || APK="$candidate" ;;
    *) APK="$candidate" ;;
  esac
done
[[ -n $APK ]] || die "no release APK found in $APK_DIR"

# The artifact must be the version this script builds: the tag v$VERSION and
# the dist/ file name depend on it.
# `|| true` inside build_tool: under pipefail a missing tool would otherwise
# make the substitution (and with `set -e` the whole script) fail instead of
# reaching the fallback below.
AAPT2="${AAPT2:-$(build_tool aapt2)}"
if [[ -x ${AAPT2:-} ]]; then
  # `|| true`: a failing aapt2 (corrupt APK) must reach the package/version
  # checks below with a clear message, not kill the script silently -
  # its stderr is discarded here, so without this nothing would be printed.
  BADGING="$("$AAPT2" dump badging "$APK" 2>/dev/null | sed -n '1p' || true)"
  APK_PACKAGE="$(sed -n "s/^package: name='\([^']*\)'.*/\1/p" <<<"$BADGING")"
  APK_VERSION="$(sed -n "s/.*versionName='\([^']*\)'.*/\1/p" <<<"$BADGING")"
  [[ $APK_PACKAGE == su.svwin ]] || die "APK package is '$APK_PACKAGE', expected su.svwin"
  [[ $APK_VERSION == "$VERSION" ]] ||
    die "APK versionName '$APK_VERSION' != '$VERSION' (stale build? bump android/app/build.gradle.kts or set SVWIN_VERSION)"
else
  warn "aapt2 not found: APK version/package not checked"
fi

# The APK must package the .so this run just installed: a stale tracked
# library silently shipped an old native core before (/).
need_cmd unzip
SO_SHA="$(sha256sum "android/app/src/main/jniLibs/$ABI/$JNI_LIB" | cut -d' ' -f1)"
APK_SO_SHA="$(unzip -p "$APK" "lib/$ABI/$JNI_LIB" | sha256sum | cut -d' ' -f1)"
[[ $SO_SHA == "$APK_SO_SHA" ]] ||
  die "APK packages a stale $JNI_LIB (apk $APK_SO_SHA != jniLibs $SO_SHA)"

# X-App-Version is computed at runtime, so it cannot be checked as a value in
# the artifact; both halves of the wiring must be present: the Android side
# puts the app version into identityJson.device.app_version and the native
# core maps it to the X-App-Version header. Without either half the header
# silently falls back to the Rust crate version 0.1.0, not the app version.
# No `grep -q` here: it exits on the first match and unzip then dies of SIGPIPE,
# which `pipefail` turns into a failed pipeline for a perfectly good APK.
if unzip -p "$APK" 'classes*.dex' | grep -a 'app_version' >/dev/null &&
  unzip -p "$APK" "lib/$ABI/$JNI_LIB" | grep -a 'X-App-Version' >/dev/null; then
  log "X-App-Version wiring present (device.app_version -> X-App-Version)"
else
  die "APK is missing the X-App-Version wiring (device.app_version in the dex and/or the header in $JNI_LIB)"
fi

# R8 can strip constructors that only reflection uses (Room,  Glance):
# check the unsigned APK's dex before it is signed.
log "checking dex of $(basename "$APK")"
"$ROOT/scripts/check-release-dex.sh" "$APK"

if ((DRY_RUN)); then
  log "dry run: built $APK"
  log "dry run: would sign it with $SIGNER_JAR"
  log "dry run: would write $DIST/SvWin-$VERSION-arm64.apk"
  if ((UPLOAD)); then
    log "dry run: would upload to github.com/${GH_OWNER_RESOLVED:-OWNER}/${GH_REPO_RESOLVED:-REPO} tag v$VERSION"
  fi
  exit 0
fi

# --- sign -------------------------------------------------------------------
# build_tool carries `|| true`: without it a missing apksigner kills the
# script here under `set -e`/pipefail, and the uber-apk-signer fallback below
# is unreachable.
APKSIGNER="${APKSIGNER:-$(build_tool apksigner)}"
if [[ ! -x ${APKSIGNER:-} && ! -f $SIGNER_JAR ]]; then
  die "neither apksigner nor uber-apk-signer found (set APKSIGNER or UBER_APK_SIGNER)"
fi

TMP="$(mktemp -d "${TMPDIR:-/tmp}/svwin-release.XXXXXX")"
CLEANUP_DIRS+=("$TMP")
SIGNED_DIR="$TMP/signed"
mkdir -p "$SIGNED_DIR"
LOG="$TMP/uber-apk-signer.log"

log "signing $(basename "$APK")"
if [[ -n $APKSIGNER && -x $APKSIGNER ]]; then
  # Sign with every scheme the platform understands: some OEM installers
  # (vivo, MIUI) reject v2-only APKs as "invalid package".
  SIGNED_APK="$SIGNED_DIR/app-release-signed.apk"
  # The passwords go through stdin, never argv (visible in `ps`): apksigner
  # reads one line per password, keystore first, then key.
  if ! printf '%s\n%s\n' "$PASS" "$PASS" | "$APKSIGNER" sign \
    --ks "$KEYSTORE" --ks-key-alias "$KEY_ALIAS" \
    --ks-pass stdin --key-pass stdin \
    --v1-signing-enabled true --v2-signing-enabled true \
    --v3-signing-enabled true \
    --out "$SIGNED_APK" "$APK" >"$LOG" 2>&1; then
    redact_and_print "$LOG" "$PASS"
    die "APK signing failed"
  fi
else
  # uber-apk-signer has no password-file or env option: its CLI only knows
  # --ksPass/--ksKeyPass, which would put the keystore password into argv
  # (visible in `ps`). Without those flags it prompts, and with no console it
  # reads the passwords from stdin (SigningConfigGen: Scanner(System.in)), so
  # feed them exactly like apksigner: keystore password, then key password.
  if ! printf '%s\n%s\n' "$PASS" "$PASS" | java -jar "$SIGNER_JAR" \
    --ks "$KEYSTORE" --ksAlias "$KEY_ALIAS" \
    --allowResign -a "$APK" -o "$SIGNED_DIR" >"$LOG" 2>&1; then
    redact_and_print "$LOG" "$PASS"
    die "APK signing failed"
  fi

  shopt -s nullglob
  SIGNED_APKS=("$SIGNED_DIR"/*.apk)
  shopt -u nullglob
  ((${#SIGNED_APKS[@]} == 1)) ||
    die "expected one signed APK in $SIGNED_DIR, found ${#SIGNED_APKS[@]}"
  SIGNED_APK="${SIGNED_APKS[0]}"
fi

log "verifying signature"
if [[ -n $APKSIGNER && -x $APKSIGNER ]]; then
  if ! "$APKSIGNER" verify --print-certs "$SIGNED_APK" >"$LOG.verify" 2>&1; then
    redact_and_print "$LOG.verify" "$PASS"
    die "signature verification failed"
  fi
  # Verify the certificate that actually signed the APK, not just the key file.
  SIGNED_CERT="$(sed -n 's/.*certificate SHA-256 digest: *//p' "$LOG.verify" | awk 'NR==1{print}' | tr -d ': ' | tr 'A-F' 'a-f')"
  # An unparseable verify output must not turn the gate into a no-op: a
  # changed apksigner message format would silently skip the certificate
  # check that catches signing with the wrong key.
  if [[ -z $SIGNED_CERT ]]; then
    if [[ ${SVWIN_ALLOW_CERT_MISMATCH:-0} == 1 ]]; then
      warn "could not parse the signed APK certificate from apksigner output"
    else
      die "could not parse the signed APK certificate from apksigner verify output"
    fi
  elif [[ $SIGNED_CERT != "$EXPECTED_CERT_SHA256" ]]; then
    if [[ ${SVWIN_ALLOW_CERT_MISMATCH:-0} == 1 ]]; then
      warn "signed APK certificate is not the expected release certificate"
    else
      die "signed APK certificate $SIGNED_CERT != expected $EXPECTED_CERT_SHA256"
    fi
  fi
elif ! java -jar "$SIGNER_JAR" -y -a "$SIGNED_APK" >"$LOG.verify" 2>&1; then
  redact_and_print "$LOG.verify" "$PASS"
  die "signature verification failed"
fi

# The signed APK must pass the full installability gate (zip structure,
# manifest, v1/v2/v3, 4 KB and 16 KB alignment, ELF, dex, PNG) before it can
# reach dist/: a package the phone cannot parse is worse than no release.
log "checking installability of $(basename "$SIGNED_APK")"
"$ROOT/scripts/check-apk-installable.sh" \
  --expect-package su.svwin \
  --expect-version-name "$VERSION" \
  "$SIGNED_APK"

# --- publish to dist/ -------------------------------------------------------
need_cmd sha256sum
mkdir -p "$DIST"
DEST="$DIST/SvWin-$VERSION-arm64.apk"
# Write a fresh file and rename it over DEST: `cp`/`>` would follow a
# symlink at DEST (a stale link in dist/ would overwrite its target), while
# rename replaces the link itself.
tmp_dest="$(mktemp "$DIST/.SvWin-$VERSION-arm64.XXXXXX")"
CLEANUP_DIRS+=("$tmp_dest")
cp "$SIGNED_APK" "$tmp_dest"
chmod 644 "$tmp_dest"
mv -f "$tmp_dest" "$DEST"
HASH="$(sha256sum "$DEST" | cut -d' ' -f1)"
rm -f "$DEST.sha256"
printf '%s  %s\n' "$HASH" "$(basename "$DEST")" >"$DEST.sha256"
log "wrote $DEST"
log "sha256: $HASH"

# --- optional GitHub release ------------------------------------------------
upload_release() {
  [[ -f $GH_TOKEN_FILE ]] || die "GitHub token file not found: $GH_TOKEN_FILE"
  local token
  token="$(tr -d '\r\n' <"$GH_TOKEN_FILE")"
  [[ -n $token ]] || die "GitHub token file is empty: $GH_TOKEN_FILE"

  # Keep the token out of the process list: curl reads the header from a
  # private config file instead of argv.
  local auth_config="$TMP/curl-auth.conf"
  (umask 077 && printf 'header = "Authorization: Bearer %s"\n' "$token" >"$auth_config")

  local tag="v$VERSION"
  local api="https://api.github.com/repos/$GH_OWNER_RESOLVED/$GH_REPO_RESOLVED"
  local asset
  asset="$(basename "$DEST")"
  local response="$TMP/github-response.json"
  local http_code payload

  payload="$(printf '{"tag_name":"%s","name":"SvWin %s","body":"arm64 release\\n\\nsha256: %s"}' \
    "$tag" "$tag" "$HASH")"

  log "creating GitHub release $tag in $GH_OWNER_RESOLVED/$GH_REPO_RESOLVED"
  http_code="$(curl -sS -o "$response" -w '%{http_code}' --config "$auth_config" \
    -H "Accept: application/vnd.github+json" \
    -H "X-GitHub-Api-Version: 2022-11-28" \
    -X POST --data "$payload" "$api/releases")" ||
    die "GitHub API request failed (network error)"

  case "$http_code" in
    201) ;;
    422)
      log "release $tag already exists, reusing it"
      http_code="$(curl -sS -o "$response" -w '%{http_code}' --config "$auth_config" \
        -H "Accept: application/vnd.github+json" \
        -H "X-GitHub-Api-Version: 2022-11-28" \
        "$api/releases/tags/$tag")" || die "GitHub API request failed (network error)"
      [[ $http_code == 200 ]] ||
        die "could not fetch existing release $tag (HTTP $http_code): $(head -c 500 "$response")"
      ;;
    *) die "GitHub release creation failed (HTTP $http_code): $(head -c 500 "$response")" ;;
  esac

  local upload_url
  upload_url="$(sed -n 's/.*"upload_url": *"\([^"]*\)".*/\1/p' "$response" | sed -n '1p')"
  [[ -n $upload_url ]] || die "could not parse upload_url from GitHub response"
  upload_url="${upload_url%%\{*}"

  log "uploading $asset"
  http_code="$(curl -sS -o "$response" -w '%{http_code}' --config "$auth_config" \
    -H "Accept: application/vnd.github+json" \
    -H "Content-Type: application/vnd.android.package-archive" \
    -X POST --data-binary "@$DEST" "$upload_url?name=$asset")" ||
    die "asset upload failed (network error)"

  case "$http_code" in
    201) ;;
    422) warn "asset $asset already exists, left it untouched" ;;
    *) die "asset upload failed (HTTP $http_code): $(head -c 500 "$response")" ;;
  esac

  printf 'Download: https://github.com/%s/%s/releases/download/%s/%s\n' \
    "$GH_OWNER_RESOLVED" "$GH_REPO_RESOLVED" "$tag" "$asset"
}

if ((UPLOAD)); then
  upload_release
fi

log "done"
