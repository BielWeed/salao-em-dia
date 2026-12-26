param(
  [Parameter(Mandatory=$true)][string]$HtmlPath,
  [Parameter(Mandatory=$true)][string]$JsonPath,
  [Parameter(Mandatory=$true)][string]$EnvPath,
  [Parameter(Mandatory=$true)][string]$TokenFile,
  [string]$PortFile = "",
  [int]$TimeoutMin = 15,
  [int]$Port = 0
)
# R13 — painel de decisao + recepcao de chave service_role.
# TcpListener em 127.0.0.1 (loopback) com token aleatorio por sessao:
# POST /auth valida token= no corpo (tempo constante) e emite cookie HttpOnly/SameSite=Lax;
# GET / exige cookie valido e injeta um 2o token (CSRF) em memoria (meta tag e X-Painel-Token);
# GET /decidir e POST /chave exigem cookie valido E header X-Painel-Token (tokens distintos, tempo constante).
if ([string]::IsNullOrWhiteSpace($TokenFile)) {
  throw "TokenFile obrigatorio."
}
if ($Port -lt 0 -or $Port -gt 65535) {
  throw "Porta invalida: $Port (esperado 0..65535)."
}
if ($TimeoutMin -lt 1) {
  throw "TimeoutMin invalido: $TimeoutMin (esperado >= 1)."
}

$utf8 = New-Object System.Text.UTF8Encoding($false)
$html = [System.IO.File]::ReadAllText($HtmlPath)
$maxHeaderBytes = 16384
$maxBodyBytes = 16384
$tokenMetaPlaceholder = '<meta name="painel-token" content="__PAINEL_TOKEN__">'

function Send-Body($sock, [string]$corpo, [int]$statusCode = 200, [string]$statusText = "OK", [string[]]$extraHeaders = @()) {
  $bodyBytes = $utf8.GetBytes($corpo)
  $linhas = @(
    "HTTP/1.1 $statusCode $statusText",
    "Content-Type: text/html; charset=utf-8",
    "Cache-Control: no-store",
    "X-Content-Type-Options: nosniff"
  )
  foreach ($h in $extraHeaders) {
    if ($null -eq $h) { continue }
    if ($h.IndexOf("`r") -ge 0 -or $h.IndexOf("`n") -ge 0) {
      throw "Header de resposta contem quebra de linha invalida."
    }
    $linhas += $h
  }
  $linhas += "Content-Length: $($bodyBytes.Length)"
  $linhas += "Connection: close"
  $cab = ($linhas -join "`r`n") + "`r`n`r`n"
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

function New-HexToken {
  $tokenBytes = New-Object byte[] 32
  $rng = [System.Security.Cryptography.RandomNumberGenerator]::Create()
  try { $rng.GetBytes($tokenBytes) } finally { $rng.Dispose() }
  return ([System.BitConverter]::ToString($tokenBytes) -replace '-', '').ToLowerInvariant()
}

$sessionToken = New-HexToken
do {
  $csrfToken = New-HexToken
} while (Test-TokenIgual $sessionToken $csrfToken)

function Find-HeaderEnd([byte[]]$bytes, [int]$length) {
  for ($i = 0; $i -le ($length - 4); $i++) {
    if ($bytes[$i] -eq 13 -and $bytes[$i + 1] -eq 10 -and $bytes[$i + 2] -eq 13 -and $bytes[$i + 3] -eq 10) {
      return $i
    }
  }
  return -1
}

function Parse-FormPairs([string]$raw, [bool]$plusAsSpace = $false) {
  $map = @{}
  $tokenDuplicado = $false
  $invalido = $false
  if (-not [string]::IsNullOrEmpty($raw)) {
    foreach ($par in $raw.Split('&')) {
      if ([string]::IsNullOrEmpty($par)) { continue }
      $eq = $par.IndexOf('=')
      if ($eq -lt 0) {
        $kRaw = $par
        $vRaw = ""
      } else {
        $kRaw = $par.Substring(0, $eq)
        $vRaw = $par.Substring($eq + 1)
      }
      if ($plusAsSpace) {
        $kRaw = $kRaw.Replace('+', ' ')
        $vRaw = $vRaw.Replace('+', ' ')
      }
      if ($kRaw -match '%(?![0-9A-Fa-f]{2})' -or $vRaw -match '%(?![0-9A-Fa-f]{2})') {
        $invalido = $true
        break
      }
      try {
        $k = [System.Uri]::UnescapeDataString($kRaw)
        $v = [System.Uri]::UnescapeDataString($vRaw)
      } catch {
        $invalido = $true
        break
      }
      if ($k -eq "token" -and $map.ContainsKey("token")) {
        $tokenDuplicado = $true
      } elseif (-not $map.ContainsKey($k)) {
        $map[$k] = $v
      }
    }
  }
  return @{ Map = $map; TokenDuplicado = $tokenDuplicado; Invalido = $invalido }
}

function Parse-PainelCookie([string]$cookieHeader) {
  $token = $null
  $duplicado = $false
  if (-not [string]::IsNullOrEmpty($cookieHeader)) {
    foreach ($parte in $cookieHeader.Split(';')) {
      $item = $parte.Trim()
      if ([string]::IsNullOrEmpty($item)) { continue }
      $eq = $item.IndexOf('=')
      if ($eq -le 0) { continue }
      $nome = $item.Substring(0, $eq).Trim()
      $valor = $item.Substring($eq + 1).Trim()
      if ($nome -ceq "painel_token") {
        if ($null -ne $token) {
          $duplicado = $true
        } else {
          $token = $valor
        }
      }
    }
  }
  return @{ Token = $token; Duplicado = $duplicado }
}

function Set-OwnerOnlyAcl([string]$filePath) {
  $currentSid = [System.Security.Principal.WindowsIdentity]::GetCurrent().User
  if ($null -eq $currentSid) {
    throw "Nao foi possivel obter o SID do usuario atual para restringir ACL."
  }
  $acl = New-Object System.Security.AccessControl.FileSecurity
  $acl.SetAccessRuleProtection($true, $false)
  $rule = New-Object System.Security.AccessControl.FileSystemAccessRule(
    $currentSid,
    [System.Security.AccessControl.FileSystemRights]::FullControl,
    [System.Security.AccessControl.AccessControlType]::Allow
  )
  $acl.AddAccessRule($rule)
  if ($PSVersionTable.PSVersion.Major -ge 6) {
    [System.IO.FileSystemAclExtensions]::SetAccessControl([System.IO.FileInfo]::new($filePath), $acl)
  } else {
    [System.IO.File]::SetAccessControl($filePath, $acl)
  }
}

function Assert-NotReparsePoint([string]$path) {
  if ([System.IO.File]::Exists($path) -or [System.IO.Directory]::Exists($path)) {
    $attrs = [System.IO.File]::GetAttributes($path)
    if ($attrs -band [System.IO.FileAttributes]::ReparsePoint) {
      throw "Caminho nao pode ser reparse point: $path"
    }
  }
}

function Write-AtomicFile([string]$destPath, [string]$content, [bool]$restrictAcl = $false) {
  $fullDest = [System.IO.Path]::GetFullPath($destPath)
  Assert-NotReparsePoint $fullDest
  if ([System.IO.Directory]::Exists($fullDest)) {
    throw "Caminho de destino e um diretorio: $fullDest"
  }
  $dir = [System.IO.Path]::GetDirectoryName($fullDest)
  if (-not [string]::IsNullOrEmpty($dir) -and -not [System.IO.Directory]::Exists($dir)) {
    [System.IO.Directory]::CreateDirectory($dir) | Out-Null
  }
  $tmpPath = "$fullDest.tmp." + [guid]::NewGuid().ToString('N')
  try {
    $fsEmpty = [System.IO.File]::Open($tmpPath, [System.IO.FileMode]::CreateNew, [System.IO.FileAccess]::Write, [System.IO.FileShare]::None)
    $fsEmpty.Dispose()
    if ($restrictAcl) {
      Set-OwnerOnlyAcl $tmpPath
    }
    Assert-NotReparsePoint $tmpPath
    $bytes = $utf8.GetBytes($content)
    $fsWrite = [System.IO.File]::Open($tmpPath, [System.IO.FileMode]::Truncate, [System.IO.FileAccess]::Write, [System.IO.FileShare]::None)
    try {
      $fsWrite.Write($bytes, 0, $bytes.Length)
      $fsWrite.Flush()
    } finally {
      $fsWrite.Dispose()
    }
    Assert-NotReparsePoint $fullDest
    if ([System.IO.Directory]::Exists($fullDest)) {
      throw "Caminho de destino e um diretorio: $fullDest"
    }
    Move-Item -LiteralPath $tmpPath -Destination $fullDest -Force -ErrorAction Stop
    if ($restrictAcl) {
      Set-OwnerOnlyAcl $fullDest
    }
  } finally {
    if (Test-Path -LiteralPath $tmpPath) {
      Remove-Item -LiteralPath $tmpPath -Force -ErrorAction SilentlyContinue
    }
  }
}

function Grava-Chave([string]$chave) {
  $linhas = @()
  if ([System.IO.File]::Exists($EnvPath)) {
    $linhas = @([System.IO.File]::ReadAllLines($EnvPath))
  }
  $achou = $false
  for ($i = 0; $i -lt $linhas.Count; $i++) {
    if ($linhas[$i] -like "SUPABASE_SERVICE_ROLE_KEY=*") {
      $linhas[$i] = "SUPABASE_SERVICE_ROLE_KEY=$chave"
      $achou = $true
    }
  }
  if (-not $achou) { $linhas += "SUPABASE_SERVICE_ROLE_KEY=$chave" }
  $conteudo = if ($linhas.Count -gt 0) { ($linhas -join [Environment]::NewLine) + [Environment]::NewLine } else { "" }
  Write-AtomicFile $EnvPath $conteudo $true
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
  $boundPort = ([System.Net.IPEndPoint]$listener.LocalEndpoint).Port
  if (-not [string]::IsNullOrWhiteSpace($PortFile)) {
    Write-AtomicFile $PortFile ([string]$boundPort) $false
  }
  Write-AtomicFile $TokenFile $sessionToken $true
  Write-Host "Painel local (127.0.0.1): http://127.0.0.1:$boundPort/"
  while (-not $done -and $sw.Elapsed.TotalMinutes -lt $TimeoutMin) {
    if (-not $listener.Pending()) {
      Start-Sleep -Milliseconds 100
      continue
    }
    $client = $listener.AcceptTcpClient()
    $mem = $null
    $chave = $null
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
      $cookieHeader = $null
      $contentType = $null
      $hostHeader = $null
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
          [int64]$parsedLen = 0
          if (-not [int64]::TryParse($valor, [System.Globalization.NumberStyles]::None, [System.Globalization.CultureInfo]::InvariantCulture, [ref]$parsedLen)) {
            $corpoGrandeDemais = $true
            break
          }
          $hasContentLength = $true
          $contentLength = $parsedLen
          if ($contentLength -gt $maxBodyBytes) { $corpoGrandeDemais = $true; break }
        } elseif ($nome -eq "x-painel-token") {
          if ($null -ne $tokenHeader) { $headerInvalido = $true; break }
          $tokenHeader = $valor
        } elseif ($nome -eq "cookie") {
          if ($null -ne $cookieHeader) { $headerInvalido = $true; break }
          $cookieHeader = $valor
        } elseif ($nome -eq "content-type") {
          if ($null -ne $contentType) { $headerInvalido = $true; break }
          $contentType = $valor
        } elseif ($nome -eq "host") {
          if ($null -ne $hostHeader) { $headerInvalido = $true; break }
          $hostHeader = $valor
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
      if ([string]::IsNullOrWhiteSpace($hostHeader)) {
        Send-Body $client "Host obrigatorio" 400 "Bad Request"
        continue
      }
      $expectedHost = "127.0.0.1:$boundPort"
      if (-not [string]::Equals($hostHeader, $expectedHost, [System.StringComparison]::OrdinalIgnoreCase)) {
        Send-Body $client "Host invalido" 403 "Forbidden"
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

      if ($metodo -eq "POST" -and $path -eq "/auth") {
        if (-not $hasContentLength) {
          Send-Body $client "Content-Length obrigatorio" 411 "Length Required"
          continue
        }
        if ([string]::IsNullOrEmpty($contentType) -or $contentType -notmatch '^application/x-www-form-urlencoded(\s*;|$)') {
          Send-Body $client "Content-Type nao suportado" 415 "Unsupported Media Type"
          continue
        }
        $parsedBody = Parse-FormPairs $bodyText $true
        if ($parsedBody.Invalido -or $parsedBody.TokenDuplicado) {
          Send-Body $client "Requisicao invalida" 400 "Bad Request"
          continue
        }
        $tokenBody = if ($parsedBody.Map.ContainsKey("token")) { [string]$parsedBody.Map["token"] } else { $null }
        if (-not (Test-TokenIgual $sessionToken $tokenBody)) {
          Send-Body $client "Nao autorizado" 403 "Forbidden"
          continue
        }
        $authHeaders = @(
          "Location: /",
          "Set-Cookie: painel_token=$sessionToken; HttpOnly; SameSite=Lax; Path=/"
        )
        Send-Body $client "<!doctype html><html lang='pt-BR'><body>Redirecionando...</body></html>" 303 "See Other" $authHeaders
        continue
      }

      $parsedCookie = Parse-PainelCookie $cookieHeader
      if ($parsedCookie.Duplicado -or -not (Test-TokenIgual $sessionToken $parsedCookie.Token)) {
        Send-Body $client "Nao autorizado" 403 "Forbidden"
        continue
      }

      if ($metodo -eq "POST" -and $path -eq "/chave") {
        if (-not (Test-TokenIgual $csrfToken $tokenHeader)) {
          Send-Body $client "Nao autorizado" 403 "Forbidden"
          continue
        }
        if (-not $hasContentLength) {
          Send-Body $client "Content-Length obrigatorio" 411 "Length Required"
          continue
        }
        $chave = $bodyText.Trim()
        if ($chave.Length -ge 20 -and $chave -notmatch '[\s\x00-\x1F\x7F]') {
          Grava-Chave $chave
          $json = Format-DecisaoJson "service_role recebida e gravada no .env"
          Write-AtomicFile $JsonPath $json $false
          $corpo = "<html><body style='font-family:system-ui,sans-serif;background:#0f1220;color:#7dd487;text-align:center;padding-top:20vh'><h1>Chave recebida!</h1><p>O agente ja tem controle do Supabase. Pode fechar esta pagina.</p></body></html>"
          $done = $true
          Send-Body $client $corpo 200 "OK"
        } else {
          $corpo = "<html><body style='font-family:system-ui,sans-serif;background:#0f1220;color:#f5c26b;text-align:center;padding-top:20vh'><h1>Chave invalida</h1><p>Cole a chave completa (sem espacos) e envie de novo.</p></body></html>"
          Send-Body $client $corpo 400 "Bad Request"
        }
      } elseif ($metodo -eq "GET" -and $path -eq "/decidir") {
        if (-not (Test-TokenIgual $csrfToken $tokenHeader)) {
          Send-Body $client "Nao autorizado" 403 "Forbidden"
          continue
        }
        $parsedQuery = Parse-FormPairs $query $false
        if ($parsedQuery.Invalido) {
          Send-Body $client "Query invalida" 400 "Bad Request"
          continue
        }
        $op = if ($parsedQuery.Map.ContainsKey("op")) { [string]$parsedQuery.Map["op"] } else { "" }
        $json = Format-DecisaoJson $op
        Write-AtomicFile $JsonPath $json $false
        $corpo = "<html><body style='font-family:system-ui,sans-serif;background:#0f1220;color:#7dd487;text-align:center;padding-top:20vh'><h1>Decisao registrada!</h1><p>Pode fechar esta pagina.</p></body></html>"
        $done = $true
        Send-Body $client $corpo 200 "OK"
      } elseif ($metodo -eq "GET" -and $path -eq "/") {
        $htmlSessao = $html.Replace($tokenMetaPlaceholder, ('<meta name="painel-token" content="' + $csrfToken + '">'))
        Send-Body $client $htmlSessao 200 "OK" @("X-Painel-Token: $csrfToken")
      } else {
        Send-Body $client "Nao encontrado" 404 "Not Found"
      }
    } catch {
      $errMsg = [string]$_.Exception.Message
      foreach ($segredo in @($sessionToken, $csrfToken, $chave)) {
        if (-not [string]::IsNullOrEmpty($segredo)) {
          $errMsg = $errMsg.Replace($segredo, "[REDACTED]")
        }
      }
      [Console]::Error.WriteLine("Erro interno no servidor do painel: $errMsg")
      try { Send-Body $client "Erro interno" 500 "Internal Server Error" } catch {}
    } finally {
      if ($null -ne $mem) { $mem.Dispose() }
      try { $client.Close() } catch {}
    }
  }
} finally {
  $listener.Stop()
}
