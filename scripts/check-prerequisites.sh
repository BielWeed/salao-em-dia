#!/usr/bin/env bash
set -Eeuo pipefail
source "$(dirname "$0")/_common.sh"

missing=0
for tool in java git; do
  if command -v "$tool" >/dev/null 2>&1; then
    if tool_out="$("$tool" --version 2>&1)"; then
      tool_line="${tool_out%%$'\n'*}"
      note "$tool: ${tool_line%$'\r'}"
    else
      tool_line="${tool_out%%$'\n'*}"
      printf 'broken: %s (%s)\n' "$tool" "${tool_line%$'\r'}" >&2
      missing=1
    fi
  else
    printf 'missing: %s\n' "$tool" >&2; missing=1
  fi
done

if [[ -n "${ANDROID_HOME:-}" && -d "$ANDROID_HOME" ]]; then
  note "Android SDK: $ANDROID_HOME"
elif [[ -n "${ANDROID_SDK_ROOT:-}" && -d "$ANDROID_SDK_ROOT" ]]; then
  note "Android SDK: $ANDROID_SDK_ROOT"
else
  printf 'warning: ANDROID_HOME/ANDROID_SDK_ROOT does not identify an installed SDK\n' >&2
fi

(gradle_cmd) >/dev/null || missing=1
for optional in adb; do
  command -v "$optional" >/dev/null 2>&1 && note "$optional: available" || printf 'optional: %s not found\n' "$optional"
done
(( missing == 0 )) || die "required prerequisites are missing"
