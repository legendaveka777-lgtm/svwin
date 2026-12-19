#!/usr/bin/env bash
# Check an APK's dex for classes that the app instantiates reflectively.
#
# R8 full mode cannot see reflective instantiation and will happily remove a
# no-arg constructor that only Class.newInstance() uses. That already shipped
# once (: WorkManager crashed while InitializationProvider was created
# because androidx.work.impl.WorkDatabase_Impl lost its constructor), so the
# release APK is checked before it is signed.
#
# Usage: scripts/check-release-dex.sh <apk> [<apk>...]
#   DEXDUMP=/path/to/dexdump overrides the dexdump binary.
#   ANDROID_SDK_ROOT / ANDROID_HOME pick it from the newest build-tools.
set -euo pipefail

APKS=("$@")
((${#APKS[@]})) || { echo "usage: $0 <apk>..." >&2; exit 2; }

SDK="${ANDROID_SDK_ROOT:-${ANDROID_HOME:-$HOME/android-sdk}}"
# `|| true`: without it a missing dexdump kills the script under `set -e`
# (and pipefail) before the readable error below can run. `sort -V`: a plain
# `ls | tail -1` is lexicographic and would pick 9.0.0 over 36.0.0.
DEXDUMP="${DEXDUMP:-$(ls "$SDK"/build-tools/*/dexdump 2>/dev/null | sort -V | tail -n1 || true)}"
[[ -x $DEXDUMP ]] || { echo "error: dexdump not found (set DEXDUMP)" >&2; exit 2; }
command -v unzip >/dev/null || { echo "error: unzip not found" >&2; exit 2; }

TMP="$(mktemp -d "${TMPDIR:-/tmp}/svwin-dex-check.XXXXXX")"
trap 'rm -rf "$TMP"' EXIT

status=0
for APK in "${APKS[@]}"; do
  [[ -f $APK ]] || { echo "error: no such APK: $APK" >&2; exit 2; }
  rm -rf "$TMP/x" && mkdir -p "$TMP/x"
  unzip -q "$APK" 'classes*.dex' -d "$TMP/x"
  : >"$TMP/dump.txt"
  for dex in "$TMP"/x/classes*.dex; do
    "$DEXDUMP" "$dex" >>"$TMP/dump.txt" 2>/dev/null
  done

  # Two reflective-instantiation shapes are checked in every APK:
  #
  # - Room calls Class.forName("<Database>_Impl").newInstance(). The generated
  #   implementation is a concrete class whose name ends in _Impl and which has
  #   no parameterized constructor (the DAO implementations take the database
  #   as a constructor argument, the database itself takes nothing); it must
  #   keep a public no-arg constructor. Names may be obfuscated, so this checks
  #   the shape rather than the RoomDatabase hierarchy.
  # - Glance calls Class.forName(callbackClass)
  #   .getDeclaredConstructor().newInstance() (RunCallbackAction in
  #   glance-appwidget). Its consumer rule keeps the class name of every
  #   ActionCallback implementation but not its members, so the widget action
  #   callback must keep a public no-arg constructor too (). The callback
  #   interface itself is obfuscated, so the class is checked by the name the
  #   consumer rule keeps.
  if awk '
    /^  Class descriptor  : / {
      cls = $0; sub(/.*: /, "", cls)
      sub(/^[^A-Za-z0-9]+/, "", cls); sub(/^L/, "", cls)
      sub(/[^A-Za-z0-9_$]+$/, "", cls)
      next
    }
    /^  Access flags      : / { class_acc[cls] = $0; next }
    /^  (Static|Instance) fields/ { in_direct = 0; next }
    /^  Direct methods/          { in_direct = 1; next }
    /^  Virtual methods/         { in_direct = 0; next }
    in_direct && /^      name          : / { is_init = ($0 ~ /<init>/); next }
    in_direct && is_init && /^      type          : / {
      is_noarg = ($0 ~ /\(\)V/)
      if (!is_noarg) has_arg_ctor[cls] = 1
      next
    }
    in_direct && is_noarg && /^      access        : / {
      if ($0 ~ /PUBLIC/) public_ctor[cls] = 1
      is_init = 0; is_noarg = 0; next
    }
    END {
      bad = 0; checked = 0
      for (c in class_acc) {
        if (c ~ /_Impl$/ && class_acc[c] !~ /ABSTRACT/ && !(c in has_arg_ctor)) {
          checked++
          if (!(c in public_ctor)) {
            printf "FAIL %s: %s has no public no-arg constructor (instantiated reflectively)\n", apk, c
            bad = 1
          }
        }
      }
      if (checked == 0) {
        printf "FAIL %s: no concrete *_Impl class found (reflective database implementation missing)\n", apk
        bad = 1
      }
      callback = "su/svwin/widget/ToggleVpnAction"
      if (!(callback in class_acc)) {
        printf "FAIL %s: %s missing (Glance instantiates it by name)\n", apk, callback
        bad = 1
      } else if (!(callback in public_ctor)) {
        printf "FAIL %s: %s has no public no-arg constructor (Glance instantiates it reflectively)\n", apk, callback
        bad = 1
      }
      exit bad
    }' apk="$APK" "$TMP/dump.txt"; then
    echo "OK   $APK"
  else
    status=1
  fi
done
exit "$status"
