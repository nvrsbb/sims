#!/usr/bin/env bash
# Disposable emulator only. Checks the minified release APK really runs: it is not debuggable, it starts, the welcome screen
# shows, "Allow access" leads to the inbox (Room, the provider and the list screens work after shrinking) and nothing crashes.
set -euo pipefail
serial=emulator-5554
app=com.axiomstead.foldsms
apk=app/build/outputs/apk/release/app-release.apk
mkdir -p app/build/reports
[[ "$(adb -s "$serial" shell getprop ro.kernel.qemu | tr -d '\r')" == 1 ]]

dump() { # dump the screen to a file and print its path
  adb -s "$serial" shell uiautomator dump /sdcard/ui.xml >/dev/null
  adb -s "$serial" pull /sdcard/ui.xml "$1" >/dev/null
}
tap_text() { # tap the centre of a node whose exact text matches $2 in dump file $1
  local coords
  coords=$(python3 - "$1" "$2" <<'PY'
import re, sys
xml = open(sys.argv[1], encoding="utf-8").read()
label = re.escape(sys.argv[2])
node = re.search(rf'<node[^>]*text="{label}"[^>]*bounds="\[(\d+),(\d+)\]\[(\d+),(\d+)\]"', xml) or \
       re.search(rf'<node[^>]*bounds="\[(\d+),(\d+)\]\[(\d+),(\d+)\]"[^>]*text="{label}"', xml)
if node:
    x1, y1, x2, y2 = map(int, node.groups())
    print((x1 + x2) // 2, (y1 + y2) // 2)
PY
  )
  [[ -n "$coords" ]] || return 1
  # shellcheck disable=SC2086
  adb -s "$serial" shell input tap $coords
}
dismiss_unrelated_anr() { # emulator's launcher occasionally ANRs on top of FoldSMS; dismiss it, never FoldSMS itself
  if grep -q 'text="Close app"' "$1" && ! grep -q "FoldSMS isn" "$1"; then
    tap_text "$1" "Close app" || true
    sleep 1
    adb -s "$serial" shell am start -W -n "$app/.MainActivity" >/dev/null || true
  fi
}
# Waits up to $3 seconds for the screen dump $2 to match the pattern $1, dumping again every 3 seconds.
wait_for() {
  local deadline=$((SECONDS + $3))
  while (( SECONDS < deadline )); do
    dump "$2" || true
    if grep -qE "$1" "$2"; then return 0; fi
    dismiss_unrelated_anr "$2"
    if [[ -n "${4:-}" ]] && grep -q "text=\"$4\"" "$2"; then
      tap_text "$2" "$4" || true
    fi
    sleep 3
  done
  return 1
}
fail() {
  echo "RELEASE SMOKE FAILED: $1"
  echo "--- what was in front:"; adb -s "$serial" shell dumpsys window | grep -E "mCurrentFocus|mFocusedApp" | head -3 || true
  echo "--- last screen dump:"; cat app/build/reports/release-welcome.xml app/build/reports/release-inbox.xml 2>/dev/null | head -c 6000 || true
  echo "--- log:"; adb -s "$serial" logcat -d | grep -E "FATAL EXCEPTION|AndroidRuntime|ClassNotFound|NoSuchMethod|NoClassDef|$app" | tail -40 || true
  exit 1
}

adb -s "$serial" uninstall "$app" >/dev/null 2>&1 || true
adb -s "$serial" install -r "$apk"
if adb -s "$serial" shell dumpsys package "$app" | grep -q "DEBUGGABLE"; then fail "the release APK is debuggable"; fi
for permission in READ_SMS RECEIVE_SMS SEND_SMS READ_PHONE_STATE RECEIVE_MMS READ_CONTACTS; do
  adb -s "$serial" shell pm grant "$app" "android.permission.$permission" || true
done
adb -s "$serial" logcat -c
adb -s "$serial" shell am start -W -n "$app/.MainActivity" >/dev/null
wait_for "Allow access" app/build/reports/release-welcome.xml 45 || fail "the welcome screen did not show"

tap_text app/build/reports/release-welcome.xml "Allow access" || fail "could not locate Allow access button"
wait_for "Search messages|Search unread|No messages yet|No unread conversations|Allow SMS access" app/build/reports/release-inbox.xml 45 "Allow access" || fail "the inbox did not show after Allow access"
if adb -s "$serial" logcat -d | grep -E "FATAL EXCEPTION|AndroidRuntime: .*$app|ClassNotFoundException|NoSuchMethodError|NoClassDefFoundError"; then fail "a crash was logged"; fi
adb -s "$serial" uninstall "$app" >/dev/null 2>&1 || true
echo "Release smoke test passed"
