#!/usr/bin/env bash
# Setup one-shot: cmdline-tools (sdkmanager/avdmanager) + system-image do AVD existente.
# SDK alvo: $ANDROID_HOME (C:/Users/Gabriel/Documents/android_RN14/android). Idempotente.
set -Eeuo pipefail

SDK="${ANDROID_HOME:-C:/Users/Gabriel/Documents/android_RN14/android}"
JAVA_HOME="${JAVA_HOME:-C:/Program Files/Android/Android Studio/jbr}"
if [[ "$(uname -s 2>/dev/null || true)" =~ ^(MINGW|MSYS|CYGWIN) ]] && command -v cygpath >/dev/null 2>&1; then
  JAVA_HOME="$(cygpath -w "$JAVA_HOME")"
fi
export JAVA_HOME
SDKMANAGER="$SDK/cmdline-tools/latest/bin/sdkmanager.bat"
PS="C:/Windows/System32/WindowsPowerShell/v1.0/powershell.exe"
EXPECTED_SHA256="90ae805d20434428bffcb699c290860f19bb5f66a67e6b330067e3de801fb04a"

TMP_WORK=""
cleanup() {
  if [[ -n "${TMP_WORK:-}" ]]; then
    rm -rf "$TMP_WORK"
  fi
}
trap cleanup EXIT
trap 'cleanup; trap - INT; kill -INT $$' INT
trap 'cleanup; trap - TERM; kill -TERM $$' TERM

if [[ ! -f "$SDKMANAGER" ]]; then
  if [[ -d "$SDK/cmdline-tools/latest" ]]; then
    rmdir "$SDK/cmdline-tools/latest" 2>/dev/null || true
  fi
  if [[ -e "$SDK/cmdline-tools/latest" ]]; then
    echo "[setup] ERRO: $SDK/cmdline-tools/latest já existe e está incompleto (sem $SDKMANAGER). Remova ou mova-o antes de tentar novamente." >&2
    exit 1
  fi
  TMP_WORK="$(mktemp -d)"
  echo "[setup] baixando cmdline-tools (~156 MB) via curl..."
  curl -fL --retry 3 -sS -o "$TMP_WORK/ct.zip" "https://dl.google.com/android/repository/commandlinetools-win-15859902_latest.zip"
  ACTUAL_SHA256="$(sha256sum "$TMP_WORK/ct.zip" | awk '{print tolower($1)}')"
  if [[ "$ACTUAL_SHA256" != "$EXPECTED_SHA256" ]]; then
    echo "[setup] ERRO: SHA-256 de cmdline-tools diverge! esperado=$EXPECTED_SHA256 obtido=$ACTUAL_SHA256" >&2
    exit 1
  fi
  CT_ZIP_W="$(cygpath -w "$TMP_WORK/ct.zip" 2>/dev/null || printf '%s' "$TMP_WORK/ct.zip")"
  CT_DIR_W="$(cygpath -w "$TMP_WORK/ct" 2>/dev/null || printf '%s' "$TMP_WORK/ct")"
  CT_ZIP_W="$CT_ZIP_W" CT_DIR_W="$CT_DIR_W" \
    "$PS" -NoProfile -Command 'Expand-Archive -LiteralPath $env:CT_ZIP_W -DestinationPath $env:CT_DIR_W -Force'
  mkdir -p "$SDK/cmdline-tools"
  rm -rf "$SDK/cmdline-tools/.tmp-latest"
  mv "$TMP_WORK/ct/cmdline-tools" "$SDK/cmdline-tools/.tmp-latest"
  mv -T "$SDK/cmdline-tools/.tmp-latest" "$SDK/cmdline-tools/latest"
  echo "[setup] cmdline-tools instalado em $SDK/cmdline-tools/latest"
else
  echo "[setup] cmdline-tools já existe — pulando download."
fi

echo "[setup] aceitando licenças..."
rc=1
set +e +o pipefail
yes | "$SDKMANAGER" --licenses
rc=${PIPESTATUS[1]}
set -e -o pipefail
if [[ $rc -ne 0 ]]; then
  echo "[setup] ERRO: sdkmanager --licenses falhou (exit $rc)." >&2
  exit "$rc"
fi

echo "[setup] instalando system-image do AVD existente (android-34 google_apis x86_64, ~1,3 GB)..."
"$SDKMANAGER" "system-images;android-34;google_apis;x86_64"

echo "[setup] OK. Verificação:"
if [[ -d "$SDK/system-images/android-34/google_apis/x86_64" ]]; then
  ls "$SDK/system-images/android-34/google_apis/x86_64" 2>/dev/null | head -n 5 || true
fi
"$SDK/cmdline-tools/latest/bin/avdmanager.bat" list avd 2>/dev/null || true
