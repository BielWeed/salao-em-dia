#!/usr/bin/env bash
# Setup one-shot: cmdline-tools (sdkmanager/avdmanager) + system-image do AVD existente.
# SDK alvo: $ANDROID_HOME (C:/Users/Gabriel/Documents/android_RN14/android). Idempotente.
set -Eeuo pipefail

SDK="${ANDROID_HOME:-C:/Users/Gabriel/Documents/android_RN14/android}"
export JAVA_HOME="${JAVA_HOME:-C:/Program Files/Android/Android Studio/jbr}"
SDKMANAGER="$SDK/cmdline-tools/latest/bin/sdkmanager.bat"
PS="C:/Windows/System32/WindowsPowerShell/v1.0/powershell.exe"

if [[ ! -f "$SDKMANAGER" ]]; then
  # curl com retomada (-C -): Invoke-WebRequest fica ~55x mais lento (barra de progresso).
  TMPD_U="${TEMP:-${TMP:-/tmp}}"; [[ -d "$TMPD_U" ]] || TMPD_U="/tmp"
  TMPD_W="$(cygpath -w "$TMPD_U" 2>/dev/null || echo "$TMPD_U")"
  echo "[setup] baixando cmdline-tools (~156 MB) via curl (retomando se houver parcial)..."
  curl -L -C - --retry 3 -sS -o "$TMPD_U/ct.zip" "https://dl.google.com/android/repository/commandlinetools-win-15859902_latest.zip"
  "$PS" -NoProfile -Command "Expand-Archive '$TMPD_W\\ct.zip' -DestinationPath '$TMPD_W\\ct' -Force"
  mkdir -p "$SDK/cmdline-tools"
  rm -rf "$SDK/cmdline-tools/.tmp-latest"
  mv "$TMPD_U/ct/cmdline-tools" "$SDK/cmdline-tools/.tmp-latest"
  mv "$SDK/cmdline-tools/.tmp-latest" "$SDK/cmdline-tools/latest"
  echo "[setup] cmdline-tools instalado em $SDK/cmdline-tools/latest"
else
  echo "[setup] cmdline-tools já existe — pulando download."
fi

echo "[setup] aceitando licenças..."
yes | "$SDKMANAGER" --licenses || true

echo "[setup] instalando system-image do AVD existente (android-34 google_apis x86_64, ~1,3 GB)..."
"$SDKMANAGER" "system-images;android-34;google_apis;x86_64"

echo "[setup] OK. Verificação:"
ls "$SDK/system-images/android-34/google_apis/x86_64" 2>/dev/null | head -5
"$SDK/cmdline-tools/latest/bin/avdmanager.bat" list avd 2>/dev/null || true
