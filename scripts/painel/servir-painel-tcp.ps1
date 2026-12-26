param(
  [Parameter(Mandatory=$true)][string]$HtmlPath,
  [Parameter(Mandatory=$true)][string]$JsonPath,
  [Parameter(Mandatory=$true)][string]$EnvPath,
  [string]$TokenFile = "",
  [int]$TimeoutMin = 15,
  [int]$Port = 8777
)
# R13/R15 — painel de decisão + recepção de chave service_role.
# TcpListener em 127.0.0.1 (loopback) com token aleatório por sessão (query token=... ou header X-Painel-Token):
# GET / serve o HTML; GET /decidir grava a decisão; POST /chave grava SUPABASE_SERVICE_ROLE_KEY= no .env (com backup).
$utf8 = New-Object System.Text.UTF8Encoding($false)
$html = [System.IO.File]::ReadAllText($HtmlPath)
$maxHeaderBytes = 16384
$maxBodyBytes = 16384

$tokenBytes = New-Object byte[] 32
$rng = [System.Security.Cryptography.RandomNumberGenerator]::Create()
try { $rng.GetBytes($tokenBytes) } finally { $rng.Dispose() }
$sessionToken = ([System.BitConverter]::ToString($tokenBytes) -replace '-', '').ToLowerInvariant()
Write-Host "Painel local (127.0.0.1): http://127.0.0.1:$Port/?token=$sessionToken"

function Send-Body($sock, [string]$corpo, [int]$statusCode = 200, [string]$statusText = "OK") {
  $bodyBytes = $utf8.GetBytes($corpo)
  $cab = "HTTP/1.1 $statusCode $statusText`r`nContent-Type: text/html; charset=utf-8`r`nCache-Control: no-store`r`nX-Content-Type-Options: nosniff`r`nContent-Length: " + $bodyBytes.Length + "`r`nConnection: close`r`n`r`n"
  $cabBytes = [System.Text.Encoding]::ASCII.GetBytes($cab)
  try {
    $s = $sock.GetStream()
    $s.Write($cabBytes, 0, $cabBytes.Length)
    $s.Write($bodyBytes, 0, $bodyBytes.Length)
    $s.Flush()
  } catch {}
}

function Test-TokenIgual([string]$esperado, [string]$recebido) {
  if ([string]::IsNullOrEmpty($recebido) -or $esperado.Length -ne $recebido.Length) { return $false }
  $diff = 0
  for ($i = 0; $i -lt $esperado.Length; $i++) {
    $diff = $diff -bor ([int]$esperado[$i] -bxor [int]$recebido[$i])
  }
  return $diff -eq 0
}

function Find-HeaderEnd([byte[]]$bytes, [int]$length) {
  for ($i = 0; $i -le ($length - 4); $i++) {
    if ($bytes[$i] -eq 13 -and $bytes[$i + 1] -eq 10 -and $bytes[$i + 2] -eq 13 -and $bytes[$i + 3] -eq 10) {
      return $i
    }
  }
  return -1
}

function Parse-QueryString([string]$query) {
  $map = @{}
  $tokenDuplicado = $false
  if (-not [string]::IsNullOrEmpty($query)) {
    foreach ($par in $query.Split('&')) {
      if ([string]::IsNullOrEmpty($par)) { continue }
      $eq = $par.IndexOf('=')
      if ($eq -lt 0) {
        $k = [System.Uri]::UnescapeDataString($par)
        $v = ""
      } else {
        $k = [System.Uri]::UnescapeDataString($par.Substring(0, $eq))
        $v = [System.Uri]::UnescapeDataString($par.Substring($eq + 1))
      }
      if ($k -eq "token" -and $map.ContainsKey("token")) {
        $tokenDuplicado = $true
      } elseif (-not $map.ContainsKey($k)) {
        $map[$k] = $v
      }
    }
  }
  return @{ Map = $map; TokenDuplicado = $tokenDuplicado }
}

function Grava-Chave([string]$chave) {
  $linhas = @()
  if ([System.IO.File]::Exists($EnvPath)) {
    $linhas = [System.IO.File]::ReadAllLines($EnvPath)
    Copy-Item $EnvPath ($EnvPath + ".bak") -Force
  }
  $achou = $false
  for ($i = 0; $i -lt $linhas.Count; $i++) {
    if ($linhas[$i] -like "SUPABASE_SERVICE_ROLE_KEY=*") { $linhas[$i] = "SUPABASE_SERVICE_ROLE_KEY=$chave"; $achou = $true }
  }
  if (-not $achou) { $linhas += "SUPABASE_SERVICE_ROLE_KEY=$chave" }
  [System.IO.File]::WriteAllLines($EnvPath, $linhas, $utf8)
}

function Format-DecisaoJson([string]$decisao) {
  return ([ordered]@{
    decisao = $decisao
    hora    = (Get-Date -Format "yyyy-MM-dd HH:mm:ss")
  } | ConvertTo-Json -Compress)
}

$listener = [System.Net.Sockets.TcpListener]::new([System.Net.IPAddress]::Loopback, $Port)
$sw = [System.Diagnostics.Stopwatch]::StartNew()
$done = $false
try {
  $listener.Start()
  if (-not [string]::IsNullOrWhiteSpace($TokenFile)) {
    $tokenDir = [System.IO.Path]::GetDirectoryName([System.IO.Path]::GetFullPath($TokenFile))
    if (-not [string]::IsNullOrEmpty($tokenDir) -and -not [System.IO.Directory]::Exists($tokenDir)) {
      [System.IO.Directory]::CreateDirectory($tokenDir) | Out-Null
    }
    $tokenTmp = "$TokenFile.tmp"
    [System.IO.File]::WriteAllText($tokenTmp, $sessionToken, $utf8)
    Move-Item -Path $tokenTmp -Destination $TokenFile -Force
  }
  while (-not $done -and $sw.Elapsed.TotalMinutes -lt $TimeoutMin) {
    if (-not $listener.Pending()) {
      Start-Sleep -Milliseconds 100
      continue
    }
    $client = $listener.AcceptTcpClient()
    $mem = $null
    try {
      $stream = $client.GetStream()
      $stream.ReadTimeout = 5000
      $stream.WriteTimeout = 5000

      $buf = New-Object byte[] 4096
      $mem = New-Object System.IO.MemoryStream
      $headerEnd = -1
      while ($headerEnd -lt 0 -and $mem.Length -le ($maxHeaderBytes + 4)) {
        $limite = [Math]::Min($buf.Length, ($maxHeaderBytes + 4) - [int]$mem.Length)
        if ($limite -le 0) { break }
        $n = $stream.Read($buf, 0, $limite)
        if ($n -le 0) { break }
        $mem.Write($buf, 0, $n)
        $snapshot = $mem.ToArray()
        $headerEnd = Find-HeaderEnd $snapshot $snapshot.Length
      }
      if ($headerEnd -lt 0) {
        if ($mem.Length -ge $maxHeaderBytes) {
          Send-Body $client "Cabecalho excede o limite" 431 "Request Header Fields Too Large"
        }
        continue
      }
      if ($headerEnd -gt $maxHeaderBytes) {
        Send-Body $client "Cabecalho excede o limite" 431 "Request Header Fields Too Large"
        continue
      }

      $rawBytes = $mem.ToArray()
      $headerText = [System.Text.Encoding]::ASCII.GetString($rawBytes, 0, $headerEnd)
      $linhasHeader = $headerText -split "`r`n"
      if ($linhasHeader.Count -eq 0 -or $linhasHeader[0] -notmatch '^([A-Z]+) (\S+) HTTP/\d\.\d$') {
        Send-Body $client "Requisicao invalida" 400 "Bad Request"
        continue
      }
      $metodo = $Matches[1]
      $alvo = $Matches[2]

      $hasContentLength = $false
      [int64]$contentLength = 0
      $tokenHeader = $null
      $headerInvalido = $false
      $corpoGrandeDemais = $false
      for ($i = 1; $i -lt $linhasHeader.Count; $i++) {
        $linha = $linhasHeader[$i]
        $colon = $linha.IndexOf(':')
        if ($colon -le 0) { $headerInvalido = $true; break }
        $nome = $linha.Substring(0, $colon).Trim().ToLowerInvariant()
        $valor = $linha.Substring($colon + 1).Trim()
        if ($nome -eq "transfer-encoding") {
          $headerInvalido = $true
          break
        } elseif ($nome -eq "content-length") {
          if ($hasContentLength -or $valor -notmatch '^\d+$') { $headerInvalido = $true; break }
          $hasContentLength = $true
          $contentLength = [int64]$valor
          if ($contentLength -gt $maxBodyBytes) { $corpoGrandeDemais = $true; break }
        } elseif ($nome -eq "x-painel-token") {
          if ($null -ne $tokenHeader) { $headerInvalido = $true; break }
          $tokenHeader = $valor
        }
      }
      if ($corpoGrandeDemais) {
        Send-Body $client "Corpo excede o limite" 413 "Payload Too Large"
        continue
      }
      if ($headerInvalido) {
        Send-Body $client "Cabecalho invalido" 400 "Bad Request"
        continue
      }

      $bodyText = ""
      if ($contentLength -gt 0) {
        $bodyStart = $headerEnd + 4
        $jaLidos = $rawBytes.Length - $bodyStart
        $bodyBytes = New-Object byte[] ([int]$contentLength)
        $lido = [Math]::Min($jaLidos, [int]$contentLength)
        if ($lido -gt 0) {
          [System.Buffer]::BlockCopy($rawBytes, $bodyStart, $bodyBytes, 0, $lido)
        }
        while ($lido -lt $contentLength) {
          $falta = [int]$contentLength - $lido
          $n = $stream.Read($buf, 0, [Math]::Min($buf.Length, $falta))
          if ($n -le 0) { break }
          [System.Buffer]::BlockCopy($buf, 0, $bodyBytes, $lido, $n)
          $lido += $n
        }
        if ($lido -lt $contentLength) {
          Send-Body $client "Corpo incompleto" 400 "Bad Request"
          continue
        }
        $bodyText = $utf8.GetString($bodyBytes, 0, [int]$contentLength)
      }

      $qIdx = $alvo.IndexOf('?')
      $path = if ($qIdx -ge 0) { $alvo.Substring(0, $qIdx) } else { $alvo }
      $query = if ($qIdx -ge 0) { $alvo.Substring($qIdx + 1) } else { "" }
      $parsedQuery = Parse-QueryString $query
      if ($parsedQuery.TokenDuplicado) {
        Send-Body $client "Token duplicado" 400 "Bad Request"
        continue
      }
      $tokenQuery = if ($parsedQuery.Map.ContainsKey("token")) { [string]$parsedQuery.Map["token"] } else { $null }
      if (-not [string]::IsNullOrEmpty($tokenHeader) -and -not [string]::IsNullOrEmpty($tokenQuery) -and -not (Test-TokenIgual $tokenHeader $tokenQuery)) {
        Send-Body $client "Nao autorizado" 403 "Forbidden"
        continue
      }
      $tokenRecebido = if ($null -ne $tokenHeader) { $tokenHeader } else { $tokenQuery }
      if (-not (Test-TokenIgual $sessionToken $tokenRecebido)) {
        Send-Body $client "Nao autorizado" 403 "Forbidden"
        continue
      }

      if ($metodo -eq "POST" -and $path -eq "/chave") {
        if (-not $hasContentLength) {
          Send-Body $client "Content-Length obrigatorio" 411 "Length Required"
          continue
        }
        $chave = $bodyText.Trim()
        if ($chave.Length -ge 20 -and $chave -notmatch '[\s\x00-\x1F\x7F]') {
          Grava-Chave $chave
          $json = Format-DecisaoJson "service_role recebida e gravada no .env"
          [System.IO.File]::WriteAllText($JsonPath, $json, $utf8)
          $corpo = "<html><body style='font-family:system-ui,sans-serif;background:#0f1220;color:#7dd487;text-align:center;padding-top:20vh'><h1>Chave recebida!</h1><p>O agente ja tem controle do Supabase. Pode fechar esta pagina.</p></body></html>"
          $done = $true
          Send-Body $client $corpo 200 "OK"
        } else {
          $corpo = "<html><body style='font-family:system-ui,sans-serif;background:#0f1220;color:#f5c26b;text-align:center;padding-top:20vh'><h1>Chave invalida</h1><p>Cole a chave completa (sem espacos) e envie de novo.</p></body></html>"
          Send-Body $client $corpo 400 "Bad Request"
        }
      } elseif ($metodo -eq "GET" -and $path -eq "/decidir") {
        $op = if ($parsedQuery.Map.ContainsKey("op")) { [string]$parsedQuery.Map["op"] } else { "" }
        $json = Format-DecisaoJson $op
        [System.IO.File]::WriteAllText($JsonPath, $json, $utf8)
        $corpo = "<html><body style='font-family:system-ui,sans-serif;background:#0f1220;color:#7dd487;text-align:center;padding-top:20vh'><h1>Decisao registrada!</h1><p>Pode fechar esta pagina.</p></body></html>"
        $done = $true
        Send-Body $client $corpo 200 "OK"
      } elseif ($metodo -eq "GET" -and $path -eq "/") {
        Send-Body $client $html 200 "OK"
      } else {
        Send-Body $client "Nao encontrado" 404 "Not Found"
      }
    } catch {
      try { Send-Body $client "Requisicao invalida" 400 "Bad Request" } catch {}
    } finally {
      if ($null -ne $mem) { $mem.Dispose() }
      try { $client.Close() } catch {}
    }
  }
} finally {
  $listener.Stop()
}
