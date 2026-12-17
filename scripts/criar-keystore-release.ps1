param(
  [string]$Pasta = "$env:USERPROFILE\Documents\SalaoEmDia-Licencas"
)
$ErrorActionPreference = 'Stop'

function Find-Keytool {
  $candidatos = @()
  if ($env:JAVA_HOME) { $candidatos += (Join-Path $env:JAVA_HOME 'bin\keytool.exe') }
  $candidatos += 'C:\Program Files\Android\Android Studio\jbr\bin\keytool.exe'
  foreach ($c in $candidatos) { if (Test-Path -LiteralPath $c) { return $c } }
  $cmd = Get-Command keytool -ErrorAction SilentlyContinue
  if ($cmd) { return $cmd.Source }
  return $null
}

function New-Senha {
  $bytes = New-Object byte[] 32
  $rng = [Security.Cryptography.RandomNumberGenerator]::Create()
  try { $rng.GetBytes($bytes) } finally { $rng.Dispose() }
  return [Convert]::ToBase64String($bytes).TrimEnd('=').Replace('+', '-').Replace('/', '_')
}

$keytool = Find-Keytool
if (-not $keytool) {
  Write-Host 'Nao achei o keytool (parte do Java). Instale o Android Studio ou defina JAVA_HOME.'
  exit 1
}

$keystore = Join-Path $Pasta 'release.keystore'
$props = Join-Path $Pasta 'keystore.properties'
if ((Test-Path -LiteralPath $keystore) -or (Test-Path -LiteralPath $props)) {
  Write-Host "Ja existe uma chave em $Pasta. Nao vou sobrescrever, senao voce perde a chave que assina o app."
  exit 1
}

New-Item -ItemType Directory -Force -Path $Pasta | Out-Null

$senha = New-Senha
$env:SALAO_EM_DIA_KS_PASS = $senha
try {
  $ErrorActionPreference = 'Continue'
  $saida = & $keytool -genkeypair -keystore $keystore -storetype PKCS12 -alias salaoemdia `
    -keyalg RSA -keysize 4096 -validity 10000 -dname 'CN=Salao em Dia, O=Salao em Dia, C=BR' `
    '-storepass:env' SALAO_EM_DIA_KS_PASS '-keypass:env' SALAO_EM_DIA_KS_PASS 2>&1
  $codigo = $LASTEXITCODE
  $ErrorActionPreference = 'Stop'
  if ($codigo -ne 0 -or -not (Test-Path -LiteralPath $keystore)) {
    Write-Host 'Nao consegui criar a chave. Detalhe do keytool:'
    $saida | ForEach-Object { Write-Host $_ }
    if (Test-Path -LiteralPath $keystore) { Remove-Item -LiteralPath $keystore -Force }
    exit 1
  }
  $linhas = @(
    'storeFile=release.keystore',
    "storePassword=$senha",
    'keyAlias=salaoemdia',
    "keyPassword=$senha"
  )
  [IO.File]::WriteAllLines($props, $linhas, (New-Object Text.UTF8Encoding($false)))
} finally {
  Remove-Item Env:\SALAO_EM_DIA_KS_PASS -ErrorAction SilentlyContinue
  $senha = $null
}

Write-Host "Pronto. Copie a pasta $Pasta para um pen drive: sem ela nao da para atualizar o app."
exit 0
