#!/usr/bin/env bash
# Install an APK on the vivo test phone through its "SuperProtection" dialog.
#
# Usage: SWVIN_DEVICE_PIN=123123 scripts/install-apk.sh dist/SvWin-*.apk [serial]
#
# Flow handled automatically:
#   push APK -> pm install-create/write/commit -> security warning dialog ->
#   tap the blue "разрешить установку" link -> biometric prompt ->
#   "Проверка с помощью пароля экрана блокировки" -> PIN -> verify install.
set -euo pipefail

apk=${1:?usage: SWVIN_DEVICE_PIN=<pin> install-apk.sh <apk> [serial]}
serial=${2:-${ANDROID_SERIAL:-}}
pin=${SVWIN_DEVICE_PIN:-}
[ -n "$pin" ] || { echo "SVWIN_DEVICE_PIN не задан" >&2; exit 2; }
adb=${ADB:-$HOME/android-sdk/platform-tools/adb}
[ -n "$serial" ] && adb="$adb -s $serial"

pkg=su.svwin
work=/tmp/install-apk-$$
mkdir -p "$work"

ui() { $adb shell uiautomator dump /sdcard/ui.xml >/dev/null 2>&1; $adb pull /sdcard/ui.xml "$work/ui.xml" >/dev/null 2>&1; }
center() { # bounds="[x1,y1][x2,y2]" -> "x y"
  python3 - "$1" <<'PY'
import re,sys
b=re.search(r'\[(\d+),(\d+)\]\[(\d+),(\d+)\]', sys.argv[1])
x1,y1,x2,y2=map(int,b.groups()); print((x1+x2)//2, (y1+y2)//2)
PY
}

before=$($adb shell dumpsys package $pkg | grep lastUpdateTime | tr -d '\r' || true)
size=$($adb shell stat -c %s /data/local/tmp/sv.apk 2>/dev/null | tr -d '\r' || true)
$adb shell rm -f /data/local/tmp/sv.apk
$adb push "$apk" /data/local/tmp/sv.apk >/dev/null
size=$($adb shell stat -c %s /data/local/tmp/sv.apk | tr -d '\r')
sid=$($adb shell pm install-create -r -d -S "$size" | tr -d '\r' | grep -oE '[0-9]+' | tail -1)
$adb shell pm install-write -S "$size" "$sid" base /data/local/tmp/sv.apk >/dev/null
$adb shell pm install-commit "$sid" >"$work/commit.log" 2>&1 &
commit_pid=$!

deadline=$((SECONDS + 120))
handler_done=0
while [ $SECONDS -lt $deadline ]; do
  ui
  if grep -q "Проверка с помощью пароля экрана блокировки" "$work/ui.xml" 2>/dev/null; then
    bounds=$(python3 - "$work/ui.xml" <<'PY'
import re,sys
x=open(sys.argv[1],errors='replace').read()
m=re.search(r'text="Проверка с помощью пароля экрана блокировки"[^>]*bounds="([^"]+)"', x)
print(m.group(1) if m else "")
PY
)
    read -r px py <<<"$(center "$bounds")"
    $adb shell input tap "$px" "$py"; sleep 1
    $adb shell input text "$pin"; sleep 1
    $adb shell input keyevent 66
    handler_done=1; sleep 4; continue
  fi
  # Security warning dialog: tap the blue "разрешить установку" link by colour.
  $adb exec-out screencap -p >"$work/screen.png" 2>/dev/null || true
  coords=$(python3 - "$work/screen.png" <<'PY'
import sys
try:
    from PIL import Image
except Exception:
    raise SystemExit(0)
im=Image.open(sys.argv[1]).convert('RGB'); w,h=im.size; px=im.load()
rows={}
for y in range(1300, 2300, 4):
    for x in range(0, w, 4):
        r,g,b=px[x,y]
        if b>140 and b-r>50 and b-g>25 and g>60:
            rows.setdefault(y, []).append(x)
if not rows: raise SystemExit(0)
y=max(rows, key=lambda k: len(rows[k]))
xs=sorted(rows[y]); print((xs[0]+xs[-1])//2, y)
PY
)
  if [ -n "$coords" ]; then
    read -r px py <<<"$coords"
    $adb shell input tap "$px" "$py"
    sleep 3
  else
    sleep 2
  fi
done

wait $commit_pid || true
cat "$work/commit.log" | tail -2
after=$($adb shell dumpsys package $pkg | grep lastUpdateTime | tr -d '\r' || true)
echo "before: $before"
echo "after:  $after"
[ "$before" != "$after" ] && echo "OK: installed" || echo "FAIL: version not updated (handler_done=$handler_done)"
rm -rf "$work"
