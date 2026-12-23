#!/usr/bin/env bash
# Static installability gate for a signed APK.
#
# The phone only says "there was a problem parsing the package"; this script
# checks, before the APK is published, everything the package parser and the
# native-library loader will look at:
#
#   zip      archive integrity, no duplicate entries, resources.arsc stored
#   manifest parses (aapt2), package identity, launchable activity,
#            no debuggable/testOnly flag
#   signature v1 (verified with --min-sdk-version 21: Android skips v1 at
#            minSdk 24, but OEM installers such as vivo/MIUI still read it),
#            v2 and v3; signer certificate
#   align    4 KB and 16 KB (zipalign -P 16): 16 KB devices load the .so
#            straight from the APK when extractNativeLibs=false
#   .so      stored (not deflated), zip data offset 16 KB aligned,
#            ELF LOAD p_align >= 0x4000, p_vaddr = p_offset (mod 0x4000),
#            ELF machine matches the ABI directory
#   dex      magic/header/file_size/adler32 checksum/SHA-1 signature
#   png      every res/*.png: chunk CRCs and a full zlib decode
#
# Usage: scripts/check-apk-installable.sh [options] <apk>
#   --expect-package NAME       fail unless the manifest package matches
#   --expect-version-code N     fail unless versionCode matches
#   --expect-version-name NAME  fail unless versionName matches
#   --expect-cert SHA256        fail unless the signer certificate matches
#                               (lowercase hex, separators ignored)
#   --device [SERIAL]           also install with adb and launch the app
#   --abi ABI                   ABI for --device (default arm64-v8a)
#   -h, --help                  this help
#
# Exit code: 0 all checks pass, 1 a check failed, 2 usage/tool error.
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
SDK="${ANDROID_SDK_ROOT:-${ANDROID_HOME:-$HOME/android-sdk}}"
APK=""
EXPECT_PACKAGE=""
EXPECT_VERSION_CODE=""
EXPECT_VERSION_NAME=""
EXPECT_CERT=""
DEVICE=""
DEVICE_ABI="arm64-v8a"

die() { printf 'error: %s\n' "$*" >&2; exit 2; }

usage() {
  sed -n '2,39p' "$0" | sed 's/^# \{0,1\}//'
}

while (($#)); do
  case "$1" in
    --expect-package) EXPECT_PACKAGE="${2:?--expect-package needs a value}"; shift ;;
    --expect-version-code) EXPECT_VERSION_CODE="${2:?--expect-version-code needs a value}"; shift ;;
    --expect-version-name) EXPECT_VERSION_NAME="${2:?--expect-version-name needs a value}"; shift ;;
    --expect-cert) EXPECT_CERT="${2:?--expect-cert needs a value}"; shift ;;
    --abi) DEVICE_ABI="${2:?--abi needs a value}"; shift ;;
    --device)
      DEVICE=auto
      if (($# >= 2)) && [[ $2 != -* ]]; then DEVICE="$2"; shift; fi
      ;;
    -h | --help) usage; exit 0 ;;
    -*) die "unknown option: $1 (try --help)" ;;
    *)
      [[ -z $APK ]] || die "only one APK is accepted"
      APK="$1"
      ;;
  esac
  shift
done

[[ -n $APK ]] || die "usage: $0 [options] <apk>"
[[ -f $APK ]] || die "no such APK: $APK"
APK="$(cd "$(dirname "$APK")" && pwd)/$(basename "$APK")"

need_cmd() { command -v "$1" >/dev/null 2>&1 || die "required tool not found: $1"; }
need_cmd python3
need_cmd unzip

# Newest build-tools entry (sort -V: 36.0.0 > 9.0.0).
build_tool() {
  ls "$SDK"/build-tools/*/"$1" 2>/dev/null | sort -V | tail -n1 || true
}
AAPT2="${AAPT2:-$(build_tool aapt2)}"
APKSIGNER="${APKSIGNER:-$(build_tool apksigner)}"
ZIPALIGN="${ZIPALIGN:-$(build_tool zipalign)}"
[[ -x $AAPT2 ]] || die "aapt2 not found under $SDK/build-tools (set AAPT2)"
[[ -x $APKSIGNER ]] || die "apksigner not found under $SDK/build-tools (set APKSIGNER)"
[[ -x $ZIPALIGN ]] || die "zipalign not found under $SDK/build-tools (set ZIPALIGN)"

status=0
ok() { printf 'OK   %s\n' "$*"; }
bad() { printf 'FAIL %s\n' "$*"; status=1; }
note() { printf 'NOTE %s\n' "$*"; }

sha256="$(python3 -c 'import hashlib,sys; print(hashlib.sha256(open(sys.argv[1],"rb").read()).hexdigest())' "$APK")"
size="$(python3 -c 'import os,sys; print(os.path.getsize(sys.argv[1]))' "$APK")"
note "apk $APK"
note "size $size bytes sha256 $sha256"

# --- zip structure, .so layout/ELF, dex headers, PNGs ------------------------
python3 - "$APK" <<'PY' || status=1
import hashlib
import struct
import sys
import zipfile
import zlib

apk = sys.argv[1]
failed = []


def ok(msg):
    print(f"OK   {msg}")


def bad(msg):
    failed.append(msg)
    print(f"FAIL {msg}")


try:
    z = zipfile.ZipFile(apk)
except Exception as exc:  # noqa: BLE001 - report any zip parse error
    bad(f"zip opens: {exc}")
    sys.exit(1)

infos = z.infolist()
names = [i.filename for i in infos]
dups = sorted({n for n in names if names.count(n) > 1})
if dups:
    bad(f"zip has duplicate entries: {dups[:3]}")
else:
    ok("zip has no duplicate entries")
corrupt = z.testzip()
if corrupt is None:
    ok("zip entries decompress (testzip)")
else:
    bad(f"zip entry is corrupt: {corrupt}")

ABI_MACHINE = {"arm64-v8a": 183, "armeabi-v7a": 40, "armeabi": 40, "x86": 3, "x86_64": 62}


def elf_loads(name, data, abi):
    if data[:4] != b"\x7fELF":
        bad(f"{name}: not an ELF file")
        return
    ei_class, ei_data = data[4], data[5]
    if ei_data != 1:
        bad(f"{name}: not little-endian")
        return
    if ei_class == 2:
        machine = struct.unpack_from("<H", data, 18)[0]
        phoff = struct.unpack_from("<Q", data, 32)[0]
        phentsize = struct.unpack_from("<H", data, 54)[0]
        phnum = struct.unpack_from("<H", data, 56)[0]
        fmt = "<IIQQQQQQ"
    elif ei_class == 1:
        machine = struct.unpack_from("<H", data, 18)[0]
        phoff = struct.unpack_from("<I", data, 28)[0]
        phentsize = struct.unpack_from("<H", data, 42)[0]
        phnum = struct.unpack_from("<H", data, 44)[0]
        fmt = "<IIIIIIII"
    else:
        bad(f"{name}: unknown ELF class {ei_class}")
        return
    want = ABI_MACHINE.get(abi)
    if want is not None and machine != want:
        bad(f"{name}: ELF machine {machine} != {want} for {abi}")
    else:
        ok(f"{name}: ELF machine matches {abi}")
    loads = 0
    for k in range(phnum):
        off = phoff + k * phentsize
        fields = struct.unpack_from(fmt, data, off)
        p_type = fields[0]
        if p_type != 1:  # PT_LOAD
            continue
        loads += 1
        if ei_class == 2:
            p_offset, p_vaddr, p_align = fields[2], fields[3], fields[7]
        else:
            p_offset, p_vaddr, p_align = fields[1], fields[2], fields[7]
        if p_align < 0x4000:
            bad(f"{name}: LOAD p_align {p_align:#x} < 0x4000 (16 KB)")
        elif (p_vaddr - p_offset) % 0x4000:
            bad(f"{name}: LOAD p_vaddr {p_vaddr:#x} != p_offset {p_offset:#x} (mod 0x4000)")
    if loads == 0:
        bad(f"{name}: no PT_LOAD segment")
    else:
        ok(f"{name}: {loads} LOAD segment(s) 16 KB aligned")


for i in infos:
    if not (i.filename.startswith("lib/") and i.filename.endswith(".so")):
        continue
    abi = i.filename.split("/")[1]
    data = z.read(i)
    if i.compress_type != 0:
        bad(f"{i.filename}: compressed in the APK (extractNativeLibs=false needs stored)")
    else:
        ok(f"{i.filename}: stored")
    # Data offset of this entry in the file (local header extra may differ
    # from the central directory one, so read the local header).
    with open(apk, "rb") as fh:
        fh.seek(i.header_offset)
        hdr = fh.read(30)
        name_len, extra_len = struct.unpack("<HH", hdr[26:30])
    off = i.header_offset + 30 + name_len + extra_len
    if off % 0x4000:
        bad(f"{i.filename}: zip data offset {off} not 16 KB aligned")
    else:
        ok(f"{i.filename}: zip data offset {off} = {off // 0x4000} x 16 KB")
    elf_loads(i.filename, data, abi)

# resources.arsc must be stored and start with RES_TABLE_TYPE.
if "resources.arsc" not in names:
    bad("resources.arsc missing")
else:
    info = z.getinfo("resources.arsc")
    if info.compress_type != 0:
        bad("resources.arsc is compressed")
    else:
        ok("resources.arsc stored")
    head = z.read("resources.arsc")[:2]
    if len(head) == 2 and struct.unpack("<H", head)[0] == 0x0002:
        ok("resources.arsc starts with RES_TABLE_TYPE")
    else:
        bad("resources.arsc does not start with RES_TABLE_TYPE")

# dex header integrity: magic, size, endianness, adler32, SHA-1.
dex_seen = 0
for i in infos:
    if not (i.filename.startswith("classes") and i.filename.endswith(".dex")):
        continue
    dex_seen += 1
    d = z.read(i)
    if d[:4] != b"dex\n" or d[7] != 0:
        bad(f"{i.filename}: bad magic")
        continue
    file_size, header_size, endian = struct.unpack_from("<III", d, 32)
    checksum = struct.unpack_from("<I", d, 8)[0]
    signature = d[12:32]
    problems = []
    if file_size != len(d):
        problems.append(f"file_size {file_size} != {len(d)}")
    if header_size != 112:
        problems.append(f"header_size {header_size}")
    if endian != 0x12345678:
        problems.append("endian tag")
    if zlib.adler32(d[12:]) & 0xFFFFFFFF != checksum:
        problems.append("adler32 checksum")
    if hashlib.sha1(d[32:]).digest() != signature:
        problems.append("SHA-1 signature")
    if problems:
        bad(f"{i.filename}: " + ", ".join(problems))
    else:
        ok(f"{i.filename}: header, checksum and signature valid")
if dex_seen == 0:
    bad("no classes*.dex in the APK")

# Every packaged res/*.png must decode: a broken launcher icon is exactly the
# kind of resource corruption that makes the installer reject a package.
png_seen = 0
for i in infos:
    if not (i.filename.startswith("res/") and i.filename.endswith(".png")):
        continue
    png_seen += 1
    d = z.read(i)
    problems = []
    if d[:8] != b"\x89PNG\r\n\x1a\n":
        problems.append("signature")
    pos = 8
    idat = b""
    while pos + 8 <= len(d) and not problems:
        length = struct.unpack(">I", d[pos:pos + 4])[0]
        ctype = d[pos + 4:pos + 8]
        payload = d[pos + 8:pos + 8 + length]
        crc = struct.unpack(">I", d[pos + 8 + length:pos + 12 + length])[0]
        if zlib.crc32(ctype + payload) & 0xFFFFFFFF != crc:
            problems.append(f"CRC of {ctype.decode('latin1')}")
            break
        if ctype == b"IDAT":
            idat += payload
        pos += 12 + length
        if ctype == b"IEND":
            break
    try:
        zlib.decompress(idat)
    except Exception as exc:  # noqa: BLE001 - any decode failure is a defect
        problems.append(f"zlib decode: {exc}")
    if problems:
        bad(f"{i.filename}: " + ", ".join(problems))
if png_seen == 0:
    note("no res/*.png entries")
else:
    ok(f"{png_seen} res/*.png entries decode")

sys.exit(1 if failed else 0)
PY

# --- manifest identity ------------------------------------------------------
if BADGING="$("$AAPT2" dump badging "$APK" 2>/dev/null)"; then
  ok "aapt2 parses the manifest"
else
  bad "aapt2 cannot parse the manifest"
  BADGING=""
fi
pkg="$(sed -n "s/^package: name='\([^']*\)'.*/\1/p" <<<"$BADGING" | head -1)"
vc="$(sed -n "s/^package:.*versionCode='\([^']*\)'.*/\1/p" <<<"$BADGING" | head -1)"
vn="$(sed -n "s/^package:.*versionName='\([^']*\)'.*/\1/p" <<<"$BADGING" | head -1)"
mine="$(sed -n "s/^minSdkVersion:'\([^']*\)'.*/\1/p" <<<"$BADGING" | head -1)"
target="$(sed -n "s/^targetSdkVersion:'\([^']*\)'.*/\1/p" <<<"$BADGING" | head -1)"
note "package $pkg versionCode $vc versionName $vn minSdk $mine targetSdk $target"
if [[ -z $pkg ]]; then bad "manifest has no package name"
elif [[ -n $EXPECT_PACKAGE && $pkg != "$EXPECT_PACKAGE" ]]; then bad "package $pkg != $EXPECT_PACKAGE"
else ok "package $pkg"; fi
if [[ -n $EXPECT_VERSION_CODE ]]; then
  if [[ $vc == "$EXPECT_VERSION_CODE" ]]; then ok "versionCode $vc"; else bad "versionCode $vc != $EXPECT_VERSION_CODE"; fi
fi
if [[ -n $EXPECT_VERSION_NAME ]]; then
  if [[ $vn == "$EXPECT_VERSION_NAME" ]]; then ok "versionName $vn"; else bad "versionName $vn != $EXPECT_VERSION_NAME"; fi
fi
if [[ -n $mine && -n $target ]]; then ok "uses-sdk minSdk $mine targetSdk $target"; else bad "manifest has no uses-sdk min/target"; fi
if grep -q '^launchable-activity:' <<<"$BADGING"; then ok "launchable activity present"; else bad "no launchable activity"; fi
if grep -q '^application-debuggable' <<<"$BADGING"; then bad "application is debuggable"; else ok "not debuggable"; fi
native="$(sed -n "s/^native-code: \(.*\)/\1/p" <<<"$BADGING" | head -1)"
note "native-code $native"
if unzip -l "$APK" | grep -q 'lib/arm64-v8a/'; then
  if grep -q "arm64-v8a" <<<"$native"; then ok "arm64-v8a native code declared"; else bad "lib/arm64-v8a packaged but not declared in badging"; fi
fi

# The full manifest tree must parse too (badging alone does not read every
# element), and a testOnly APK cannot be installed normally.
if MANIFEST_TREE="$("$AAPT2" dump xmltree --file AndroidManifest.xml "$APK" 2>/dev/null)"; then
  ok "aapt2 parses AndroidManifest.xml as XML"
  if grep -q 'android:testOnly' <<<"$MANIFEST_TREE"; then bad "manifest sets android:testOnly"; else ok "manifest has no testOnly"; fi
else
  bad "aapt2 cannot parse AndroidManifest.xml as XML"
fi

if "$AAPT2" dump resources "$APK" >/dev/null 2>&1; then ok "aapt2 parses resources.arsc"; else bad "aapt2 cannot parse resources.arsc"; fi

# --- signatures -------------------------------------------------------------
if "$APKSIGNER" verify "$APK" >/dev/null 2>&1; then ok "apksigner verify (default minSdk)"; else bad "apksigner verify (default minSdk)"; fi
# Force v1 verification: at minSdk 24+ apksigner skips it, but OEM installers
# (vivo, MIUI) still read the JAR signature.
sig_verbose="$("$APKSIGNER" verify --min-sdk-version 21 --verbose "$APK" 2>/dev/null || true)"
for scheme in v1 v2 v3; do
  case $scheme in
    v1) re='Verified using v1 scheme'; label='v1 (JAR, forced min-sdk 21)' ;;
    v2) re='Verified using v2 scheme'; label='v2' ;;
    v3) re='Verified using v3 scheme'; label='v3' ;;
  esac
  value="$(sed -n "s/^$re.*: //p" <<<"$sig_verbose" | head -1)"
  if [[ $value == true ]]; then ok "signature $label"; else bad "signature $label (got '${value:-none}')"; fi
done
cert="$("$APKSIGNER" verify --print-certs "$APK" 2>/dev/null | sed -n 's/^Signer #1 certificate SHA-256 digest: //p' | head -1)"
EXPECT_CERT_NORM="$(printf '%s' "$EXPECT_CERT" | tr -d ': ' | tr 'A-F' 'a-f')"
if [[ -n $EXPECT_CERT_NORM ]]; then
  if [[ $cert == "$EXPECT_CERT_NORM" ]]; then ok "signer certificate $cert"; else bad "signer certificate $cert != $EXPECT_CERT_NORM"; fi
else
  note "signer certificate SHA-256 ${cert:-unknown}"
fi

# --- alignment --------------------------------------------------------------
if "$ZIPALIGN" -c 4 "$APK" >/dev/null 2>&1; then ok "zipalign 4 KB"; else bad "zipalign 4 KB"; fi
if "$ZIPALIGN" -c -P 16 4 "$APK" >/dev/null 2>&1; then ok "zipalign 16 KB (.so offsets)"; else bad "zipalign 16 KB (.so offsets)"; fi

# --- device smoke test (explicitly requested only) ---------------------------
if [[ -n $DEVICE ]]; then
  ADB="${ADB:-$(command -v adb || true)}"
  [[ -n $ADB && -x $ADB ]] || ADB="$HOME/android-sdk/platform-tools/adb"
  [[ -x $ADB ]] || die "adb not found (set ADB)"
  adb_cmd=("$ADB")
  [[ $DEVICE != auto ]] && adb_cmd+=(-s "$DEVICE")
  if ! out="$("${adb_cmd[@]}" install --abi "$DEVICE_ABI" -r "$APK" 2>&1)"; then
    bad "adb install --abi $DEVICE_ABI: $out"
  else
    ok "adb install --abi $DEVICE_ABI"
    if "${adb_cmd[@]}" shell am start -W -n su.svwin/.MainActivity >/dev/null 2>&1 &&
      [[ -n "$("${adb_cmd[@]}" shell pidof su.svwin 2>/dev/null | tr -d '\r')" ]]; then
      ok "app launches and the process stays up"
    else
      bad "app did not launch or died"
    fi
  fi
fi

echo
if ((status == 0)); then
  printf 'PASS %s\n' "$APK"
else
  printf 'FAIL %s\n' "$APK"
fi
exit "$status"
