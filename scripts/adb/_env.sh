#!/usr/bin/env bash
# adb-copiloto: constantes e helpers. Uso OBRIGATÓRIO a cada bloco de comandos:
#   source scripts/adb/_env.sh
# O cwd do shell reseta a cada chamada do agente — por isso este arquivo é "source", nunca executado.
set -Eeuo pipefail

_ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
ADB="C:/Users/Gabriel/Documents/android_RN14/android/platform-tools/adb.exe"
[[ -f "$ADB" ]] || ADB="$(command -v adb || echo adb)"
# Serial opcional (obrigatório quando USB e Wi-Fi estão conectados ao mesmo tempo):
#   export ADB_SERIAL=192.168.1.100:5555
# Uso: adbc <comandos adb>  (envolve o binário com o serial opcional)
adbc_sh() { MSYS_NO_PATHCONV=1 "$ADB" ${ADB_SERIAL:+-s "$ADB_SERIAL"} shell "$@"; }
adbc() { "$ADB" ${ADB_SERIAL:+-s "$ADB_SERIAL"} "$@"; }

PKG="com.salaoemdia.app"
MAIN="$PKG/com.barberflow.app.MainActivity"
LISTENER="$PKG/com.barberflow.app.messaging.WhatsAppNotificationService"
DIR_VER="$_ROOT/.adb/ver"
POWERSHELL="C:/Windows/System32/WindowsPowerShell/v1.0/powershell.exe"
[[ -f "$POWERSHELL" ]] || POWERSHELL="$(command -v powershell.exe || echo powershell)"

# Pré-voo: exatamente 1 dispositivo autorizado. Se ADB_SERIAL está definido, ele é usado.
# Com 0 ou 2+ aparelhos e sem serial: PARE e rode /adb-recv ou defina ADB_SERIAL.
garantir_1_dispositivo() {
  local lista n
  lista="$("$ADB" devices | awk '{gsub(/\r/,"")} NR>1 && $2=="device" {print $1}')"
  if [[ -n "${ADB_SERIAL:-}" ]]; then
    if grep -Fxq -- "$ADB_SERIAL" <<< "$lista"; then return 0; fi
    echo "ERRO: ADB_SERIAL='$ADB_SERIAL' não está conectado/autorizado." >&2
    return 1
  fi
  n="$(awk 'NF{c++} END{print c+0}' <<< "$lista")"
  if [[ "$n" -eq 1 ]]; then return 0; fi
  echo "ERRO: $n dispositivo(s) autorizado(s) — esperado exatamente 1 (ou exporte ADB_SERIAL=serial). Rode /adb-recv." >&2
  return 1
}

# Narra em pt-BR em BACKGROUND (o & do chamador evita que o ciclo espere o áudio).
dizer() {
  local texto="${1:-}"
  [[ -n "$texto" ]] || { echo "ERRO: informe o texto — uso: dizer <texto>." >&2; return 1; }
  "$POWERSHELL" -NoProfile -ExecutionPolicy Bypass -File "$_ROOT/scripts/adb/speak.ps1" -Text "$texto" >/dev/null 2>&1 &
}

# Passo VER: screenshot + dump + extração numerada + foco. Ecoa o caminho do PNG.
ver() { bash "$_ROOT/scripts/adb/ver.sh" "${1:-$(date +%H%M%S)}"; }

# Espera a tela estabilizar: 3 screenshots com md5 idêntico (intervalo 0,4 s; timeout ~12 s).
wait_stable() { bash "$_ROOT/scripts/adb/wait-stable.sh"; }

# tocar_idx N — toca o centro do elemento N do ÚLTIMO snapshot (.idx). Nunca cache antigo.
tocar_idx() {
  local last linha n cx cy
  [[ -n "${1:-}" ]] || { echo "ERRO: informe o índice — uso: tocar_idx <n>." >&2; return 1; }
  last="$(ls -t "$DIR_VER"/*.idx 2>/dev/null | head -n 1 || true)"
  [[ -n "$last" ]] || { echo "ERRO: nenhum snapshot .idx — rode ver <tag> antes." >&2; return 1; }
  linha="$(awk -F'|' -v alvo="$1" '{gsub(/\r/,"")} $1==alvo {print $1"|"$5"|"$6; exit}' "$last")"
  IFS='|' read -r n cx cy <<< "$linha"
  [[ -n "${cx:-}" && -n "${cy:-}" ]] || { echo "ERRO: índice $1 não existe no snapshot $last" >&2; return 1; }
  adbc_sh input tap "$cx" "$cy"
}

# centro "(x1,y1)-(x2,y2)" -> "cx cy" (para input tap direto)
centro() {
  local bounds="${1:-}"
  [[ -n "$bounds" ]] || { echo "ERRO: informe os bounds — uso: centro \"(x1,y1)-(x2,y2)\"." >&2; return 1; }
  echo "$bounds" | perl -ne 'if (/\((-?\d+),(-?\d+)\)-\((-?\d+),(-?\d+)\)/){printf "%d %d\n",($1+$3)/2,($2+$4)/2}'
}

# tocar X Y — entrada única de input tap (facilita auditoria).
tocar() { adbc_sh input tap "$1" "$2"; }
