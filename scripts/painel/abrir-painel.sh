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
DIR="$_ROOT/.adb/painel"
ADB_DIRW="$(cygpath -w "$_ROOT/.adb")"
DIRW="$(cygpath -w "$DIR")"
PAINEL_CHECK_ADB="$ADB_DIRW" PAINEL_CHECK_DIR="$DIRW" "$PS" -NoProfile -Command '
  $ErrorActionPreference = "Stop"
  foreach ($raw in @($env:PAINEL_CHECK_ADB, $env:PAINEL_CHECK_DIR)) {
    if ([string]::IsNullOrEmpty($raw)) {
      throw "Caminho do painel vazio."
    }
    $p = [System.IO.Path]::GetFullPath($raw)
    if ([System.IO.File]::Exists($p) -or [System.IO.Directory]::Exists($p)) {
      $attrs = [System.IO.File]::GetAttributes($p)
      if ($attrs -band [System.IO.FileAttributes]::ReparsePoint) {
        throw "Pasta do painel nao pode ser reparse point."
      }
      if (-not ($attrs -band [System.IO.FileAttributes]::Directory)) {
        throw "Caminho do painel nao e uma pasta."
      }
    } else {
      [System.IO.Directory]::CreateDirectory($p) | Out-Null
      $attrs = [System.IO.File]::GetAttributes($p)
      if ($attrs -band [System.IO.FileAttributes]::ReparsePoint) {
        throw "Pasta do painel nao pode ser reparse point."
      }
      if (-not ($attrs -band [System.IO.FileAttributes]::Directory)) {
        throw "Caminho do painel nao e uma pasta."
      }
    }
  }
  $dir = [System.IO.Path]::GetFullPath($env:PAINEL_CHECK_DIR)
  $limpar = @(
    "decisao.json",
    "painel.html",
    "session.token",
    "session.token.tmp",
    "session.port",
    "session.port.tmp",
    "abrir.html",
    "abrir.html.tmp",
    "server.stdout",
    "server.stderr",
    "server.pid",
    "launcher.stderr"
  )
  foreach ($nome in $limpar) {
    $f = [System.IO.Path]::Combine($dir, $nome)
    if ([System.IO.File]::Exists($f) -or [System.IO.Directory]::Exists($f)) {
      $attrs = [System.IO.File]::GetAttributes($f)
      if ($attrs -band [System.IO.FileAttributes]::ReparsePoint) {
        throw "Arquivo do painel nao pode ser reparse point: $nome"
      }
      if ($attrs -band [System.IO.FileAttributes]::Directory) {
        throw "Arquivo do painel nao pode ser um diretorio: $nome"
      }
      [System.IO.File]::Delete($f)
    }
  }
'
PS1W="$(cygpath -w "$_ROOT/scripts/painel/servir-painel-tcp.ps1")"
TOKEN_FILE="$DIR/session.token"
PORT_FILE="$DIR/session.port"
ABRIR_HTML="$DIR/abrir.html"
SERVER_OUT_FILE="$DIR/server.stdout"
SERVER_ERR_FILE="$DIR/server.stderr"
SERVER_PID_FILE="$DIR/server.pid"
LAUNCHER_ERR_FILE="$DIR/launcher.stderr"
SERVER_PID=""
cleanup() {
  if [[ -n "$SERVER_PID" && ! -f "$DIR/decisao.json" ]]; then
    PAINEL_SERVER_PID="$SERVER_PID" PAINEL_PS1W="$PS1W" "$PS" -NoProfile -Command '
      $ErrorActionPreference = "SilentlyContinue"
      [int]$targetPid = 0
      if ([int]::TryParse($env:PAINEL_SERVER_PID, [ref]$targetPid) -and $targetPid -gt 0 -and
          -not [string]::IsNullOrEmpty($env:PAINEL_PS1W)) {
        $proc = Get-CimInstance Win32_Process -Filter "ProcessId = $targetPid"
        if ($null -ne $proc -and -not [string]::IsNullOrEmpty($proc.CommandLine) -and
            $proc.CommandLine.IndexOf($env:PAINEL_PS1W, [System.StringComparison]::OrdinalIgnoreCase) -ge 0) {
          Stop-Process -Id $targetPid -Force -ErrorAction SilentlyContinue
          Wait-Process -Id $targetPid -Timeout 2 -ErrorAction SilentlyContinue
        }
      }
    ' >/dev/null 2>&1 || true
  fi
  SERVER_PID=""
  rm -f "$TOKEN_FILE" "${TOKEN_FILE}.tmp" "$PORT_FILE" "${PORT_FILE}.tmp" "$ABRIR_HTML" "${ABRIR_HTML}.tmp" "$SERVER_OUT_FILE" "$SERVER_ERR_FILE" "$SERVER_PID_FILE" "$LAUNCHER_ERR_FILE" 2>/dev/null || true
}
trap cleanup EXIT
trap 'cleanup; trap - INT; kill -INT $$' INT
trap 'cleanup; trap - TERM; kill -TERM $$' TERM
esc() { sed -e 's/&/\&amp;/g' -e 's/</\&lt;/g' -e 's/>/\&gt;/g' -e 's/"/\&quot;/g'; }
HTMLW="$(cygpath -w "$DIR/painel.html")"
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
  echo '</div><div id="st"></div></div><script>var token=(document.querySelector('\''meta[name="painel-token"]'\'')||{}).content||"";if(token==="__PAINEL_TOKEN__"){token="";}function decidir(t){fetch("/decidir?op="+encodeURIComponent(t),{headers:{"X-Painel-Token":token}}).then(function(r){if(!r.ok){throw new Error("HTTP "+r.status);}document.getElementById("st").textContent="Decisão registrada: "+t+" — pode fechar esta aba."}).catch(function(err){console.error(err);var msg=(err&&err.message)?err.message:String(err);document.getElementById("st").textContent="Falha ao registrar decisão ("+msg+") — tente de novo."})}</script></body></html>'
} | PAINEL_CHECK_ADB="$ADB_DIRW" PAINEL_CHECK_DIR="$DIRW" PAINEL_HTMLW="$HTMLW" "$PS" -NoProfile -Command '
  $ErrorActionPreference = "Stop"
  foreach ($raw in @($env:PAINEL_CHECK_ADB, $env:PAINEL_CHECK_DIR)) {
    if ([string]::IsNullOrEmpty($raw)) {
      throw "Pasta do painel vazia."
    }
    $d = [System.IO.Path]::GetFullPath($raw)
    if (-not ([System.IO.File]::Exists($d) -or [System.IO.Directory]::Exists($d))) {
      throw "Pasta do painel ausente."
    }
    $dattrs = [System.IO.File]::GetAttributes($d)
    if ($dattrs -band [System.IO.FileAttributes]::ReparsePoint) {
      throw "Pasta do painel nao pode ser reparse point."
    }
    if (-not ($dattrs -band [System.IO.FileAttributes]::Directory)) {
      throw "Caminho do painel nao e uma pasta."
    }
  }
  $p = [System.IO.Path]::GetFullPath($env:PAINEL_HTMLW)
  if ([System.IO.File]::Exists($p) -or [System.IO.Directory]::Exists($p)) {
    $attrs = [System.IO.File]::GetAttributes($p)
    if ($attrs -band [System.IO.FileAttributes]::ReparsePoint) {
      throw "painel.html nao pode ser reparse point."
    }
    throw "painel.html ja existe."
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
  $stdin = [System.Console]::OpenStandardInput()
  $mem = New-Object System.IO.MemoryStream
  try {
    $stdin.CopyTo($mem)
    $bytes = $mem.ToArray()
  } finally {
    $mem.Dispose()
    $stdin.Dispose()
  }
  $fs = New-Object System.IO.FileStream(
    $p,
    [System.IO.FileMode]::CreateNew,
    [System.Security.AccessControl.FileSystemRights]::WriteData,
    [System.IO.FileShare]::None,
    4096,
    [System.IO.FileOptions]::None,
    $acl
  )
  $written = $false
  try {
    $fs.Write($bytes, 0, $bytes.Length)
    $fs.Flush($true)
    $written = $true
  } finally {
    $fs.Dispose()
    if (-not $written) {
      Remove-Item -LiteralPath $p -Force -ErrorAction SilentlyContinue
    }
  }
'
# Servidor DETACHED apenas em loopback (127.0.0.1) com porta dinâmica (-Port 0) e token por sessão.
JSONW="$(cygpath -w "$DIR/decisao.json")"
TOKENW="$(cygpath -w "$TOKEN_FILE")"
PORTW="$(cygpath -w "$PORT_FILE")"
SERVER_OUTW="$(cygpath -w "$SERVER_OUT_FILE")"
SERVER_ERRW="$(cygpath -w "$SERVER_ERR_FILE")"
SERVER_PIDW="$(cygpath -w "$SERVER_PID_FILE")"
PS_CMD="$(cat <<'PSEOF'
$ErrorActionPreference = 'Stop'
function q([string]$s) {
  $e = [regex]::Replace($s, '(\\*)"', '$1$1\"')
  $e = [regex]::Replace($e, '(\\+)$', '$1$1')
  return '"' + $e + '"'
}
function Assert-DirReal([string]$raw) {
  if ([string]::IsNullOrEmpty($raw)) { throw "Pasta do painel vazia." }
  $d = [System.IO.Path]::GetFullPath($raw)
  if (-not ([System.IO.File]::Exists($d) -or [System.IO.Directory]::Exists($d))) {
    throw "Pasta do painel ausente."
  }
  $attrs = [System.IO.File]::GetAttributes($d)
  if ($attrs -band [System.IO.FileAttributes]::ReparsePoint) {
    throw "Pasta do painel nao pode ser reparse point."
  }
  if (-not ($attrs -band [System.IO.FileAttributes]::Directory)) {
    throw "Caminho do painel nao e uma pasta."
  }
}
function Assert-FileAbsent([string]$raw, [string]$label) {
  $p = [System.IO.Path]::GetFullPath($raw)
  if ([System.IO.File]::Exists($p) -or [System.IO.Directory]::Exists($p)) {
    $attrs = [System.IO.File]::GetAttributes($p)
    if ($attrs -band [System.IO.FileAttributes]::ReparsePoint) {
      throw "$label nao pode ser reparse point."
    }
    throw "$label ja existe."
  }
}
$argString = @(
  '-NoProfile',
  '-ExecutionPolicy', 'Bypass',
  '-File', (q $env:PAINEL_PS1W),
  '-HtmlPath', (q $env:PAINEL_HTMLW),
  '-JsonPath', (q $env:PAINEL_JSONW),
  '-TokenFile', (q $env:PAINEL_TOKENW),
  '-PortFile', (q $env:PAINEL_PORTW),
  '-Port', (q $env:PAINEL_PORT),
  '-TimeoutMin', (q $env:PAINEL_TIMEOUT_MIN)
) -join ' '
Assert-DirReal $env:PAINEL_CHECK_ADB
Assert-DirReal $env:PAINEL_CHECK_DIR
Assert-FileAbsent $env:PAINEL_OUTW "server.stdout"
Assert-FileAbsent $env:PAINEL_ERRW "server.stderr"
Assert-FileAbsent $env:PAINEL_PIDW "server.pid"
$p = Start-Process -FilePath 'C:\Windows\System32\WindowsPowerShell\v1.0\powershell.exe' -ArgumentList $argString -RedirectStandardOutput $env:PAINEL_OUTW -RedirectStandardError $env:PAINEL_ERRW -PassThru
$pidPath = [System.IO.Path]::GetFullPath($env:PAINEL_PIDW)
$pidBytes = [System.Text.Encoding]::ASCII.GetBytes([string]$p.Id)
$pidWritten = $false
try {
  Assert-DirReal $env:PAINEL_CHECK_ADB
  Assert-DirReal $env:PAINEL_CHECK_DIR
  Assert-FileAbsent $pidPath "server.pid"
  $fsPid = [System.IO.File]::Open($pidPath, [System.IO.FileMode]::CreateNew, [System.IO.FileAccess]::Write, [System.IO.FileShare]::None)
  try {
    $fsPid.Write($pidBytes, 0, $pidBytes.Length)
    $fsPid.Flush($true)
    $pidWritten = $true
  } finally {
    $fsPid.Dispose()
    if (-not $pidWritten) {
      Remove-Item -LiteralPath $pidPath -Force -ErrorAction SilentlyContinue
    }
  }
} catch {
  try { Stop-Process -Id $p.Id -Force -ErrorAction SilentlyContinue } catch {}
  throw
}
PSEOF
)"
start_rc=0
(
  set -C
  PAINEL_CHECK_ADB="$ADB_DIRW" \
  PAINEL_CHECK_DIR="$DIRW" \
  PAINEL_PS1W="$PS1W" \
  PAINEL_HTMLW="$HTMLW" \
  PAINEL_JSONW="$JSONW" \
  PAINEL_TOKENW="$TOKENW" \
  PAINEL_PORTW="$PORTW" \
  PAINEL_PORT="$PORT" \
  PAINEL_TIMEOUT_MIN="$TIMEOUT_MIN" \
  PAINEL_OUTW="$SERVER_OUTW" \
  PAINEL_ERRW="$SERVER_ERRW" \
  PAINEL_PIDW="$SERVER_PIDW" \
  "$PS" -NoProfile -Command "$PS_CMD" >/dev/null 2>"$LAUNCHER_ERR_FILE"
) || start_rc=$?
if [[ -s "$SERVER_PID_FILE" ]]; then
  SERVER_PID="$(tr -d '\r\n' < "$SERVER_PID_FILE")"
fi
if (( start_rc != 0 )) || [[ ! "$SERVER_PID" =~ ^[1-9][0-9]*$ ]]; then
  echo "ERRO: falha ao iniciar servidor do painel." >&2
  [[ -s "$LAUNCHER_ERR_FILE" ]] && cat "$LAUNCHER_ERR_FILE" >&2
  [[ -s "$SERVER_ERR_FILE" ]] && cat "$SERVER_ERR_FILE" >&2
  SERVER_PID=""
  exit 1
fi
for _ in $(seq 1 50); do
  [[ -s "$TOKEN_FILE" && -s "$PORT_FILE" ]] && break
  sleep 0.2
done
if [[ ! -s "$TOKEN_FILE" || ! -s "$PORT_FILE" ]]; then
  echo "ERRO: servidor do painel não gravou token/porta de sessão." >&2
  [[ -s "$LAUNCHER_ERR_FILE" ]] && cat "$LAUNCHER_ERR_FILE" >&2
  [[ -s "$SERVER_ERR_FILE" ]] && cat "$SERVER_ERR_FILE" >&2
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
PAINEL_ACL_PATH="$PAINEL_LAUNCH" \
PAINEL_PORT="$BOUND_PORT" \
PAINEL_TOKEN="$TOKEN" \
"$PS" -NoProfile -Command '
  $ErrorActionPreference = "Stop"
  $p = [System.IO.Path]::GetFullPath($env:PAINEL_ACL_PATH)
  $parent = [System.IO.Path]::GetDirectoryName($p)
  if (-not [string]::IsNullOrEmpty($parent) -and [System.IO.Directory]::Exists($parent)) {
    $parentAttrs = [System.IO.File]::GetAttributes($parent)
    if ($parentAttrs -band [System.IO.FileAttributes]::ReparsePoint) {
      throw "Pasta do painel nao pode ser reparse point."
    }
  }
  if ([System.IO.File]::Exists($p) -or [System.IO.Directory]::Exists($p)) {
    $attrs = [System.IO.File]::GetAttributes($p)
    if ($attrs -band [System.IO.FileAttributes]::ReparsePoint) {
      throw "abrir.html nao pode ser reparse point."
    }
    throw "abrir.html ja existe."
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
  $html = "<!doctype html><html lang=`"pt-BR`"><head><meta charset=`"utf-8`"><title>Abrindo painel...</title></head><body><form id=`"f`" method=`"POST`" action=`"http://127.0.0.1:$($env:PAINEL_PORT)/auth`"><input type=`"hidden`" name=`"token`" value=`"$($env:PAINEL_TOKEN)`"></form><p>Abrindo painel seguro...</p><script>document.getElementById(`"f`").submit();</script></body></html>`n"
  $bytes = (New-Object System.Text.UTF8Encoding($false)).GetBytes($html)
  $fs = New-Object System.IO.FileStream(
    $p,
    [System.IO.FileMode]::CreateNew,
    [System.Security.AccessControl.FileSystemRights]::WriteData,
    [System.IO.FileShare]::None,
    4096,
    [System.IO.FileOptions]::None,
    $acl
  )
  $written = $false
  try {
    $fs.Write($bytes, 0, $bytes.Length)
    $fs.Flush($true)
    $written = $true
  } finally {
    $fs.Dispose()
    if (-not $written) {
      Remove-Item -LiteralPath $p -Force -ErrorAction SilentlyContinue
    }
  }
'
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
