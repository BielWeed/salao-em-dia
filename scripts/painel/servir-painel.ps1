# [OBSOLETO] Legado sem token substituído por scripts/painel/servir-painel-tcp.ps1.
# Nenhuma automação do repositório referencia este arquivo; mantido apenas por compatibilidade manual.
param(
  [Parameter(Mandatory=$true)][string]$HtmlPath,
  [Parameter(Mandatory=$true)][string]$JsonPath,
  [int]$TimeoutMin = 15
)
# R13 — servidor mínimo do painel de decisão (HttpListener, só loopback).
# GET /        -> serve o HTML do painel
# GET /decidir -> grava a decisão em JSON e encerra
$listener = [System.Net.HttpListener]::new()
$listener.Prefixes.Add("http://127.0.0.1:8777/")
$html = [System.IO.File]::ReadAllText($HtmlPath)
$utf8 = New-Object System.Text.UTF8Encoding($false)
$sw = [System.Diagnostics.Stopwatch]::StartNew()
$done = $false
try {
  $listener.Start()
  while (-not $done -and $sw.Elapsed.TotalMinutes -lt $TimeoutMin) {
    $ctx = $listener.GetContext()
    $path = $ctx.Request.Url.AbsolutePath
    $resp = $ctx.Response
    try {
      if ($path -eq "/decidir") {
        $opValues = $ctx.Request.QueryString.GetValues("op")
        $op = if ($opValues -and $opValues.Length -gt 0) { [string]$opValues[0] } else { "" }
        $json = ([ordered]@{
          decisao = $op
          hora    = (Get-Date -Format "yyyy-MM-dd HH:mm:ss")
        } | ConvertTo-Json -Compress)
        [System.IO.File]::WriteAllText($JsonPath, $json, $utf8)
        $msg = $utf8.GetBytes("<html><body style='font-family:system-ui,sans-serif;background:#0f1220;color:#7dd487;text-align:center;padding-top:20vh'><h1>Decisao registrada!</h1><p>Pode fechar esta aba.</p></body></html>")
        $resp.ContentType = "text/html; charset=utf-8"
        $resp.ContentLength64 = $msg.Length
        $resp.OutputStream.Write($msg, 0, $msg.Length)
        $done = $true
      } else {
        $bytes = $utf8.GetBytes($html)
        $resp.ContentType = "text/html; charset=utf-8"
        $resp.ContentLength64 = $bytes.Length
        $resp.OutputStream.Write($bytes, 0, $bytes.Length)
      }
    } finally {
      try { $resp.OutputStream.Close() } catch {}
    }
  }
} finally {
  $listener.Stop()
}
