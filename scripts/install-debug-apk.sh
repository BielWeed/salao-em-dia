#!/usr/bin/env bash
set -Eeuo pipefail
source "$(dirname "$0")/_common.sh"
ADB="$(command -v adb || true)"
if [[ -z "$ADB" ]]; then
  ADB="C:/Users/Gabriel/Documents/android_RN14/android/platform-tools/adb.exe"
  [[ -f "$ADB" ]] || die "adb is required"
fi
devices_out="$("$ADB" devices)"
devices_raw="$(printf '%s\n' "$devices_out" | awk '{gsub(/\r/,"")} NR>1 && $2 == "device" {print $1}')"
devices=()
if [[ -n "$devices_raw" ]]; then
  mapfile -t devices <<< "$devices_raw"
fi
if [[ -n "${ADB_SERIAL:-}" ]]; then
  found=0
  if (( ${#devices[@]} > 0 )); then
    for d in "${devices[@]}"; do
      if [[ "$d" == "$ADB_SERIAL" ]]; then found=1; break; fi
    done
  fi
  (( found == 1 )) || die "device '$ADB_SERIAL' is not connected/authorized"
  serial="$ADB_SERIAL"
else
  (( ${#devices[@]} == 1 )) || die "exactly one authorized Android device is required (found ${#devices[@]}; or set ADB_SERIAL)"
  serial="${devices[0]}"
fi
"$ROOT_DIR/scripts/generate-debug-apk.sh"
apk="$ANDROID_DIR/build/outputs/apk/debug/android-app-debug.apk"
[[ -f "$apk" ]] || die "debug APK was not generated at $apk"
"$ADB" -s "$serial" install -r "$apk"
