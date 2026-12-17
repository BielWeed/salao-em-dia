#!/usr/bin/env bash
# R10 — ciclo fechado de desenvolvimento: logcat -c → install -r → am start → VER → triagem de log.
# Uso: bash scripts/adb/ciclo.sh [tag]   (o build fica explícito no agente; este script não compila)
set -Eeuo pipefail
_ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
source "$_ROOT/scripts/adb/_env.sh"
garantir_1_dispositivo
TAG="${1:-posdeploy}"

# Mesmo adb do _env.sh para o install-debug-apk.sh (evita briga de servidor entre versões)
export PATH="$(dirname "$ADB"):$PATH"

echo "[ciclo] limpando buffer de logcat..."
"$ADB" logcat -c

echo "[ciclo] gerando e instalando o APK debug (install -r)..."
bash "$_ROOT/scripts/install-debug-apk.sh"

echo "[ciclo] abrindo o app..."
"$ADB" shell am start -n "$MAIN" >/dev/null
sleep 3

echo "[ciclo] regra do listener (R9): verificando ServiceRecord..."
sr=$("$ADB" shell dumpsys activity services "$PKG" | grep -c ServiceRecord || true)
if [[ "${sr:-0}" -eq 0 ]]; then
  echo "[ciclo] 0 ServiceRecord → reativando listener (R7)..."
  "$ADB" shell cmd notification disallow_listener "$LISTENER"; sleep 2
  "$ADB" shell cmd notification allow_listener "$LISTENER"; sleep 2
fi

echo "[ciclo] VER $TAG (screenshot + dump)..."
wait_stable || true
ver "$TAG"

echo "--- triagem de crash (AndroidRuntime) ---"
"$ADB" logcat -d -t 400 AndroidRuntime:E CRASH:E "*:S" || true
echo "--- erros do app / ANR ---"
"$ADB" logcat -d -t 400 "*:E" | grep -iE "salaoemdia|barberflow|ANR" || true
echo "[ciclo] concluído. Examine $DIR_VER/$TAG.png e .txt e a triagem acima antes de qualquer nova ação."
