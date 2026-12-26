#!/usr/bin/env bash
# R13 — painel de decisão: pergunta + opções -> página HTML local para o Gabriel escolher.
# Uso: bash scripts/painel/abrir-painel.sh "Pergunta?" "Opção 1" "Opção 2" ... [--timeout N(min)]
# Saída: JSON {"decisao": "...", "hora": "..."} (ou TIMEOUT). A decisão fica em .adb/painel/decisao.json.
set -Eeuo pipefail
_ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
PERGUNTA="${1:?uso: abrir-painel.sh \"Pergunta?\" \"Op 1\" \"Op 2\" ... [--timeout N]}"; shift
TIMEOUT_MIN=10
OPS=()
while [[ $# -gt 0 ]]; do
  a="$1"
  if [[ "$a" == "--timeout" ]]; then TIMEOUT_MIN="$2"; shift 2
  elif [[ "$a" == --timeout=* ]]; then TIMEOUT_MIN="${a#--timeout=}"; shift
  else OPS+=("$a"); shift; fi
done
[[ ${#OPS[@]} -ge 1 ]] || { echo "ERRO: informe ao menos uma opção." >&2; exit 1; }
PS="C:/Windows/System32/WindowsPowerShell/v1.0/powershell.exe"
DIR="$_ROOT/.adb/painel"; mkdir -p "$DIR"; rm -f "$DIR/decisao.json"
TOKEN_FILE="$DIR/session.token"
rm -f "$TOKEN_FILE" "${TOKEN_FILE}.tmp"
cleanup() { rm -f "$TOKEN_FILE" "${TOKEN_FILE}.tmp"; }
trap cleanup EXIT
esc() { sed -e 's/&/\&amp;/g' -e 's/</\&lt;/g' -e 's/>/\&gt;/g' -e 's/"/\&quot;/g'; }
{
  echo '<!doctype html><html lang="pt-BR"><head><meta charset="utf-8"><title>Salão em Dia — Decisão</title>'
  echo '<style>body{margin:0;font-family:system-ui,Segoe UI,sans-serif;background:#0f1220;color:#eee;display:flex;align-items:center;justify-content:center;min-height:100vh}.card{background:#1a1f35;border-radius:16px;padding:40px;max-width:640px;width:92%;box-shadow:0 10px 40px #0008}h1{margin:0 0 6px;font-size:20px;color:#f5c26b}p{font-size:22px;line-height:1.4;margin:14px 0 28px}.ops{display:flex;flex-direction:column;gap:12px}button{font-size:18px;padding:16px;border:0;border-radius:12px;background:#2b3357;color:#fff;cursor:pointer;text-align:left}button:hover{background:#3a4478}#st{margin-top:18px;color:#7dd487;min-height:24px;font-size:16px}</style></head>'
  echo '<body><div class="card"><h1>Salão em Dia — o agente precisa de uma decisão</h1>'
  printf '<p>%s</p><div class="ops">' "$(printf '%s' "$PERGUNTA" | esc)"
  for op in "${OPS[@]}"; do
    printf '<button onclick="decidir(this.textContent)">%s</button>' "$(printf '%s' "$op" | esc)"
  done
  echo '</div><div id="st"></div><hr style="border:0;border-top:1px solid #2b3357;margin:24px 0"><div class="ops"><input id="k" type="password" inputmode="text" autocomplete="off" placeholder="Ou cole aqui a service_role key" style="font-size:16px;padding:14px;border-radius:12px;border:1px solid #2b3357;background:#111527;color:#eee;width:100%;box-sizing:border-box"><button onclick="enviarChave()">Enviar chave ao agente</button></div><div id="st2" style="margin-top:18px;color:#7dd487;min-height:24px;font-size:16px"></div></div><script>var token=new URLSearchParams(location.search).get("token")||"";function decidir(t){fetch("/decidir?op="+encodeURIComponent(t),{headers:{"X-Painel-Token":token}}).then(function(r){if(!r.ok){throw new Error("HTTP "+r.status);}document.getElementById("st").textContent="Decisão registrada: "+t+" — pode fechar esta aba."}).catch(function(){document.getElementById("st").textContent="Falha ao registrar decisão — confira o link com token e tente de novo."})}function enviarChave(){var v=document.getElementById("k").value.trim();if(!v){return}fetch("/chave",{method:"POST",headers:{"X-Painel-Token":token},body:v}).then(function(r){return r.text().then(function(t){if(r.ok&&t.replace(/<[^>]*>/g," ").indexOf("recebida")>=0){document.getElementById("st2").textContent="Chave enviada ao agente — pode fechar esta aba."}else{document.getElementById("st2").textContent="Chave inválida ou não autorizada — confira e envie de novo."}})}).catch(function(){document.getElementById("st2").textContent="Falha ao enviar chave — confira o link com token e tente de novo."})}</script></body></html>'
} > "$DIR/painel.html"
# Servidor DETACHED apenas em loopback (127.0.0.1) com token aleatório por sessão gravado em -TokenFile.
PS1W="$(cygpath -w "$_ROOT/scripts/painel/servir-painel-tcp.ps1")"
HTMLW="$(cygpath -w "$DIR/painel.html")"
JSONW="$(cygpath -w "$DIR/decisao.json")"
ENVW="$(cygpath -w "$_ROOT/.env")"
TOKENW="$(cygpath -w "$TOKEN_FILE")"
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
PAINEL_TIMEOUT_MIN="$TIMEOUT_MIN" \
"$PS" -NoProfile -Command "$PS_CMD" >/dev/null 2>&1
for _ in $(seq 1 50); do
  [[ -s "$TOKEN_FILE" ]] && break
  sleep 0.2
done
if [[ ! -s "$TOKEN_FILE" ]]; then
  echo "ERRO: servidor do painel não gravou o token de sessão." >&2
  exit 1
fi
TOKEN="$(tr -d '\r\n' < "$TOKEN_FILE")"
rm -f "$TOKEN_FILE"
if [[ ! "$TOKEN" =~ ^[0-9a-f]{64}$ ]]; then
  echo "ERRO: token de sessão inválido." >&2
  exit 1
fi
URL_PAINEL="http://127.0.0.1:8777/?token=${TOKEN}"
"$PS" -NoProfile -Command "Start-Process '$URL_PAINEL'" >/dev/null 2>&1
for _ in $(seq 1 $((TIMEOUT_MIN*120))); do
  [[ -f "$DIR/decisao.json" ]] && break
  sleep 0.5
done
if [[ -f "$DIR/decisao.json" ]]; then
  cat "$DIR/decisao.json"
else
  echo '{"decisao": "TIMEOUT — sem resposta do Gabriel", "hora": "'$(date +%H:%M:%S)'"}'
fi
