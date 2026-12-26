#!/usr/bin/env bash
# R13 — painel de decisão: pergunta + opções -> página HTML local para o Gabriel escolher.
# Uso: bash scripts/painel/abrir-painel.sh "Pergunta?" "Opção 1" "Opção 2" ... [--timeout N(min)] [--port P]
# Saída: JSON {"decisao": "...", "hora": "..."} (ou TIMEOUT). A decisão fica em .adb/painel/decisao.json.
set -Eeuo pipefail
_ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
PERGUNTA="${1:?uso: abrir-painel.sh \"Pergunta?\" \"Op 1\" \"Op 2\" ... [--timeout N] [--port P]}"; shift
TIMEOUT_MIN=10
PORT=0
OPS=()
while [[ $# -gt 0 ]]; do
  a="$1"
  if [[ "$a" == "--timeout" ]]; then
    [[ $# -ge 2 ]] || { echo "ERRO: --timeout exige um inteiro positivo (minutos)." >&2; exit 1; }
    TIMEOUT_MIN="$2"; shift 2
  elif [[ "$a" == --timeout=* ]]; then
    TIMEOUT_MIN="${a#--timeout=}"; shift
  elif [[ "$a" == "--port" ]]; then
    [[ $# -ge 2 ]] || { echo "ERRO: --port exige um inteiro entre 0 e 65535." >&2; exit 1; }
    PORT="$2"; shift 2
  elif [[ "$a" == --port=* ]]; then
    PORT="${a#--port=}"; shift
  else
    OPS+=("$a"); shift
  fi
done
if [[ ! "$TIMEOUT_MIN" =~ ^[1-9][0-9]*$ ]]; then
  echo "ERRO: --timeout inválido ('$TIMEOUT_MIN'); informe um inteiro positivo." >&2
  exit 1
fi
if [[ ! "$PORT" =~ ^(0|[1-9][0-9]*)$ ]] || (( ${#PORT} > 5 )) || (( PORT > 65535 )); then
  echo "ERRO: --port inválido ('$PORT'); informe um inteiro entre 0 e 65535." >&2
  exit 1
fi
[[ ${#OPS[@]} -ge 1 ]] || { echo "ERRO: informe ao menos uma opção." >&2; exit 1; }
PS="C:/Windows/System32/WindowsPowerShell/v1.0/powershell.exe"
DIR="$_ROOT/.adb/painel"; mkdir -p "$DIR"; rm -f "$DIR/decisao.json"
TOKEN_FILE="$DIR/session.token"
PORT_FILE="$DIR/session.port"
ABRIR_HTML="$DIR/abrir.html"
rm -f "$TOKEN_FILE" "${TOKEN_FILE}.tmp" "$PORT_FILE" "${PORT_FILE}.tmp" "$ABRIR_HTML" "${ABRIR_HTML}.tmp"
cleanup() { rm -f "$TOKEN_FILE" "${TOKEN_FILE}.tmp" "$PORT_FILE" "${PORT_FILE}.tmp" "$ABRIR_HTML" "${ABRIR_HTML}.tmp"; }
trap cleanup EXIT
esc() { sed -e 's/&/\&amp;/g' -e 's/</\&lt;/g' -e 's/>/\&gt;/g' -e 's/"/\&quot;/g'; }
{
  # O servidor injeta o token em memória na resposta autenticada de GET / (tanto no header
  # X-Painel-Token quanto na meta tag abaixo, porque JS não lê headers da própria navegação).
  echo '<!doctype html><html lang="pt-BR"><head><meta charset="utf-8"><meta name="painel-token" content="__PAINEL_TOKEN__"><title>Salão em Dia — Decisão</title>'
  echo '<style>body{margin:0;font-family:system-ui,Segoe UI,sans-serif;background:#0f1220;color:#eee;display:flex;align-items:center;justify-content:center;min-height:100vh}.card{background:#1a1f35;border-radius:16px;padding:40px;max-width:640px;width:92%;box-shadow:0 10px 40px #0008}h1{margin:0 0 6px;font-size:20px;color:#f5c26b}p{font-size:22px;line-height:1.4;margin:14px 0 28px}.ops{display:flex;flex-direction:column;gap:12px}button{font-size:18px;padding:16px;border:0;border-radius:12px;background:#2b3357;color:#fff;cursor:pointer;text-align:left}button:hover{background:#3a4478}#st{margin-top:18px;color:#7dd487;min-height:24px;font-size:16px}</style></head>'
  echo '<body><div class="card"><h1>Salão em Dia — o agente precisa de uma decisão</h1>'
  printf '<p>%s</p><div class="ops">' "$(printf '%s' "$PERGUNTA" | esc)"
  for op in "${OPS[@]}"; do
    printf '<button onclick="decidir(this.textContent)">%s</button>' "$(printf '%s' "$op" | esc)"
  done
  echo '</div><div id="st"></div><hr style="border:0;border-top:1px solid #2b3357;margin:24px 0"><div class="ops"><input id="k" type="password" inputmode="text" autocomplete="off" placeholder="Ou cole aqui a service_role key" style="font-size:16px;padding:14px;border-radius:12px;border:1px solid #2b3357;background:#111527;color:#eee;width:100%;box-sizing:border-box"><button onclick="enviarChave()">Enviar chave ao agente</button></div><div id="st2" style="margin-top:18px;color:#7dd487;min-height:24px;font-size:16px"></div></div><script>var token=(document.querySelector('\''meta[name="painel-token"]'\'')||{}).content||"";if(token==="__PAINEL_TOKEN__"){token="";}function decidir(t){fetch("/decidir?op="+encodeURIComponent(t),{headers:{"X-Painel-Token":token}}).then(function(r){if(!r.ok){throw new Error("HTTP "+r.status);}document.getElementById("st").textContent="Decisão registrada: "+t+" — pode fechar esta aba."}).catch(function(err){console.error(err);var msg=(err&&err.message)?err.message:String(err);document.getElementById("st").textContent="Falha ao registrar decisão ("+msg+") — tente de novo."})}function enviarChave(){var v=document.getElementById("k").value.trim();if(!v){return}fetch("/chave",{method:"POST",headers:{"X-Painel-Token":token},body:v}).then(function(r){if(r.status===400||r.status===403){document.getElementById("st2").textContent="Chave inválida ou não autorizada (HTTP "+r.status+") — confira e envie de novo.";return}if(!r.ok){throw new Error("HTTP "+r.status);}return r.text().then(function(t){if(t.replace(/<[^>]*>/g," ").indexOf("recebida")>=0){document.getElementById("st2").textContent="Chave enviada ao agente — pode fechar esta aba."}else{document.getElementById("st2").textContent="Resposta inesperada ao enviar chave — confira e envie de novo."}})}).catch(function(err){console.error(err);var msg=(err&&err.message)?err.message:String(err);document.getElementById("st2").textContent="Falha ao enviar chave ("+msg+") — tente de novo."})}</script></body></html>'
} > "$DIR/painel.html"
# Servidor DETACHED apenas em loopback (127.0.0.1) com porta dinâmica (-Port 0) e token por sessão.
PS1W="$(cygpath -w "$_ROOT/scripts/painel/servir-painel-tcp.ps1")"
HTMLW="$(cygpath -w "$DIR/painel.html")"
JSONW="$(cygpath -w "$DIR/decisao.json")"
ENVW="$(cygpath -w "$_ROOT/.env")"
TOKENW="$(cygpath -w "$TOKEN_FILE")"
PORTW="$(cygpath -w "$PORT_FILE")"
PS_CMD="$(cat <<'PSEOF'
function q([string]$s) {
  $e = [regex]::Replace($s, '(\\*)"', '$1$1\"')
  $e = [regex]::Replace($e, '(\\+)$', '$1$1')
  return '"' + $e + '"'
}
$argString = @(
  '-NoProfile',
  '-ExecutionPolicy', 'Bypass',
  '-File', (q $env:PAINEL_PS1W),
  '-HtmlPath', (q $env:PAINEL_HTMLW),
  '-JsonPath', (q $env:PAINEL_JSONW),
  '-EnvPath', (q $env:PAINEL_ENVW),
  '-TokenFile', (q $env:PAINEL_TOKENW),
  '-PortFile', (q $env:PAINEL_PORTW),
  '-Port', (q $env:PAINEL_PORT),
  '-TimeoutMin', (q $env:PAINEL_TIMEOUT_MIN)
) -join ' '
Start-Process -FilePath 'C:\Windows\System32\WindowsPowerShell\v1.0\powershell.exe' -ArgumentList $argString
PSEOF
)"
PAINEL_PS1W="$PS1W" \
PAINEL_HTMLW="$HTMLW" \
PAINEL_JSONW="$JSONW" \
PAINEL_ENVW="$ENVW" \
PAINEL_TOKENW="$TOKENW" \
PAINEL_PORTW="$PORTW" \
PAINEL_PORT="$PORT" \
PAINEL_TIMEOUT_MIN="$TIMEOUT_MIN" \
"$PS" -NoProfile -Command "$PS_CMD" >/dev/null 2>&1
for _ in $(seq 1 50); do
  [[ -s "$TOKEN_FILE" && -s "$PORT_FILE" ]] && break
  sleep 0.2
done
if [[ ! -s "$TOKEN_FILE" || ! -s "$PORT_FILE" ]]; then
  echo "ERRO: servidor do painel não gravou token/porta de sessão." >&2
  exit 1
fi
TOKEN="$(tr -d '\r\n' < "$TOKEN_FILE")"
BOUND_PORT="$(tr -d '\r\n' < "$PORT_FILE")"
rm -f "$TOKEN_FILE" "$PORT_FILE"
if [[ ! "$TOKEN" =~ ^[0-9a-f]{64}$ ]]; then
  echo "ERRO: token de sessão inválido." >&2
  exit 1
fi
if [[ ! "$BOUND_PORT" =~ ^[1-9][0-9]*$ ]] || (( ${#BOUND_PORT} > 5 )) || (( BOUND_PORT > 65535 )); then
  echo "ERRO: porta de sessão inválida." >&2
  exit 1
fi
PAINEL_LAUNCH="$(cygpath -w "$ABRIR_HTML")"
: > "$ABRIR_HTML"
PAINEL_ACL_PATH="$PAINEL_LAUNCH" "$PS" -NoProfile -Command '
  $ErrorActionPreference = "Stop"
  $p = [System.IO.Path]::GetFullPath($env:PAINEL_ACL_PATH)
  $attrs = [System.IO.File]::GetAttributes($p)
  if ($attrs -band [System.IO.FileAttributes]::ReparsePoint) {
    throw "abrir.html nao pode ser reparse point."
  }
  $sid = [System.Security.Principal.WindowsIdentity]::GetCurrent().User
  if ($null -eq $sid) {
    throw "Nao foi possivel obter SID do usuario atual."
  }
  $acl = New-Object System.Security.AccessControl.FileSecurity
  $acl.SetAccessRuleProtection($true, $false)
  $rule = New-Object System.Security.AccessControl.FileSystemAccessRule(
    $sid,
    [System.Security.AccessControl.FileSystemRights]::FullControl,
    [System.Security.AccessControl.AccessControlType]::Allow
  )
  $acl.AddAccessRule($rule)
  [System.IO.File]::SetAccessControl($p, $acl)
'
printf '<!doctype html><html lang="pt-BR"><head><meta charset="utf-8"><title>Abrindo painel...</title></head><body><form id="f" method="POST" action="http://127.0.0.1:%s/auth"><input type="hidden" name="token" value="%s"></form><p>Abrindo painel seguro...</p><script>document.getElementById("f").submit();</script></body></html>\n' "$BOUND_PORT" "$TOKEN" > "$ABRIR_HTML"
PAINEL_LAUNCH="$PAINEL_LAUNCH" "$PS" -NoProfile -Command 'Start-Process -FilePath $env:PAINEL_LAUNCH' >/dev/null 2>&1
for _ in $(seq 1 $((TIMEOUT_MIN*120))); do
  [[ -f "$DIR/decisao.json" ]] && break
  sleep 0.5
done
if [[ -f "$DIR/decisao.json" ]]; then
  cat "$DIR/decisao.json"
else
  echo '{"decisao": "TIMEOUT — sem resposta do Gabriel", "hora": "'$(date +%H:%M:%S)'"}'
fi
