param(
  [string]$Pasta = "$env:USERPROFILE\Documents\SalaoEmDia-Licencas"
)
$ErrorActionPreference = 'Stop'

function Assert-NotReparsePoint([string]$PathToCheck) {
  if ([IO.File]::Exists($PathToCheck) -or [IO.Directory]::Exists($PathToCheck)) {
    $attrs = [IO.File]::GetAttributes($PathToCheck)
    if (($attrs -band [IO.FileAttributes]::ReparsePoint) -ne 0) {
      Write-Host "O caminho $PathToCheck e uma juncao ou link simbolico (reparse point). Informe uma pasta real."
      exit 1
    }
  }
}

if ([string]::IsNullOrWhiteSpace($Pasta)) {
  Write-Host 'Informe um caminho valido para -Pasta.'
  exit 1
}
$Pasta = $ExecutionContext.SessionState.Path.GetUnresolvedProviderPathFromPSPath($Pasta)
if (Test-Path -LiteralPath $Pasta -PathType Leaf) {
  Write-Host "O caminho $Pasta ja existe e e um arquivo, nao uma pasta."
  exit 1
}
Assert-NotReparsePoint $Pasta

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

function Test-NtfsOrAclSupported([string]$PathToCheck) {
  $root = [IO.Path]::GetPathRoot($PathToCheck)
  if ([string]::IsNullOrEmpty($root) -or $root.StartsWith('\\')) { return $true }
  try {
    $drive = New-Object IO.DriveInfo($root)
    return ($drive.DriveFormat -notin @('FAT', 'FAT32', 'exFAT'))
  } catch {
    return $true
  }
}

function New-OwnerOnlyFileSecurity {
  $currentSid = [Security.Principal.WindowsIdentity]::GetCurrent().User
  if (-not $currentSid) {
    throw 'Nao foi possivel identificar o SID do usuario atual para restringir a ACL.'
  }
  $sec = New-Object System.Security.AccessControl.FileSecurity
  $sec.SetAccessRuleProtection($true, $false)
  $rule = New-Object System.Security.AccessControl.FileSystemAccessRule(
    $currentSid,
    [Security.AccessControl.FileSystemRights]::FullControl,
    [Security.AccessControl.AccessControlType]::Allow
  )
  $sec.SetAccessRule($rule)
  return $sec
}

function Set-OwnerOnlyAcl([string]$LiteralPath, [bool]$IsDirectory) {
  if ($IsDirectory) {
    $currentSid = [Security.Principal.WindowsIdentity]::GetCurrent().User
    if (-not $currentSid) {
      throw 'Nao foi possivel identificar o SID do usuario atual para restringir a ACL.'
    }
    $sec = New-Object System.Security.AccessControl.DirectorySecurity
    $sec.SetAccessRuleProtection($true, $false)
    $inherit = [Security.AccessControl.InheritanceFlags]::ContainerInherit -bor [Security.AccessControl.InheritanceFlags]::ObjectInherit
    $rule = New-Object System.Security.AccessControl.FileSystemAccessRule(
      $currentSid,
      [Security.AccessControl.FileSystemRights]::FullControl,
      $inherit,
      [Security.AccessControl.PropagationFlags]::None,
      [Security.AccessControl.AccessControlType]::Allow
    )
    $sec.SetAccessRule($rule)
  } else {
    $sec = New-OwnerOnlyFileSecurity
  }
  Set-Acl -LiteralPath $LiteralPath -AclObject $sec
}

function Test-DirectoryAclOpen([string]$DirPath) {
  try {
    $acl = Get-Acl -LiteralPath $DirPath
    $allowed = @('S-1-5-18', 'S-1-5-32-544', 'S-1-3-0')
    $currentSid = [Security.Principal.WindowsIdentity]::GetCurrent().User
    if ($currentSid) { $allowed += $currentSid.Value }
    $ownerSid = $acl.GetOwner([Security.Principal.SecurityIdentifier])
    if ($ownerSid -and ($allowed -notcontains $ownerSid.Value)) { return $true }
    foreach ($rule in $acl.Access) {
      if ($rule.AccessControlType -ne [Security.AccessControl.AccessControlType]::Allow) { continue }
      try {
        $sid = $rule.IdentityReference.Translate([Security.Principal.SecurityIdentifier]).Value
      } catch {
        return $true
      }
      if ($allowed -notcontains $sid) { return $true }
    }
  } catch {
    Write-Warning "Nao foi possivel verificar as permissoes da pasta $DirPath : $($_.Exception.Message)"
    return $false
  }
  return $false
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

$pastaExistia = Test-Path -LiteralPath $Pasta -PathType Container
if ($pastaExistia) {
  if (Test-DirectoryAclOpen $Pasta) {
    Write-Warning "A pasta $Pasta ja existia com permissoes abertas para outros usuarios. Os arquivos criados serao protegidos, mas revise as permissoes da pasta."
  }
} else {
  $parent = Split-Path -Parent $Pasta
  if ($parent -and -not (Test-Path -LiteralPath $parent)) {
    New-Item -ItemType Directory -Force -Path $parent | Out-Null
  }
  New-Item -ItemType Directory -Path $Pasta | Out-Null
  if (Test-NtfsOrAclSupported $Pasta) {
    Set-OwnerOnlyAcl -LiteralPath $Pasta -IsDirectory $true
  }
}

$senha = New-Senha
$env:SALAO_EM_DIA_KS_PASS = $senha
$keystoreCriado = $false
$propsCriado = $false
$stageDir = $null
try {
  Assert-NotReparsePoint $Pasta
  $keytoolTarget = $keystore
  if ($pastaExistia) {
    $stageDir = Join-Path $Pasta ('.tmp-ks-' + [guid]::NewGuid().ToString('N'))
    New-Item -ItemType Directory -Path $stageDir | Out-Null
    if (Test-NtfsOrAclSupported $stageDir) {
      Set-OwnerOnlyAcl -LiteralPath $stageDir -IsDirectory $true
    }
    $keytoolTarget = Join-Path $stageDir 'release.keystore'
  }

  $ErrorActionPreference = 'Continue'
  $saida = & $keytool -genkeypair -keystore $keytoolTarget -storetype PKCS12 -alias salaoemdia `
    -keyalg RSA -keysize 4096 -validity 10000 -dname 'CN=Salao em Dia, O=Salao em Dia, C=BR' `
    '-storepass:env' SALAO_EM_DIA_KS_PASS '-keypass:env' SALAO_EM_DIA_KS_PASS 2>&1
  $codigo = $LASTEXITCODE
  $ErrorActionPreference = 'Stop'
  if ($codigo -ne 0 -or -not (Test-Path -LiteralPath $keytoolTarget)) {
    Write-Host 'Nao consegui criar a chave. Detalhe do keytool:'
    $saida | ForEach-Object { Write-Host $_ }
    if (-not $pastaExistia -and (Test-Path -LiteralPath $keytoolTarget)) {
      Remove-Item -LiteralPath $keytoolTarget -Force
    }
    exit 1
  }

  if (-not $pastaExistia) {
    $keystoreCriado = $true
  }
  if (Test-NtfsOrAclSupported $keytoolTarget) {
    Set-OwnerOnlyAcl -LiteralPath $keytoolTarget -IsDirectory $false
  }
  if ($pastaExistia) {
    Move-Item -LiteralPath $keytoolTarget -Destination $keystore
    $keystoreCriado = $true
  }

  $linhas = @(
    'storeFile=release.keystore',
    "storePassword=$senha",
    'keyAlias=salaoemdia',
    "keyPassword=$senha"
  )
  $conteudo = ($linhas -join [Environment]::NewLine) + [Environment]::NewLine
  $bytes = (New-Object Text.UTF8Encoding($false)).GetBytes($conteudo)
  $usarAclProps = Test-NtfsOrAclSupported $props
  $fileSec = if ($usarAclProps) { New-OwnerOnlyFileSecurity } else { $null }
  $hasSecCtor = $usarAclProps -and ($null -ne ([IO.FileStream].GetConstructor(@(
    [string],
    [IO.FileMode],
    [Security.AccessControl.FileSystemRights],
    [IO.FileShare],
    [int],
    [IO.FileOptions],
    [Security.AccessControl.FileSecurity]
  ))))
  if ($hasSecCtor) {
    $fs = New-Object IO.FileStream($props, [IO.FileMode]::CreateNew, [Security.AccessControl.FileSystemRights]::Write, [IO.FileShare]::None, 4096, [IO.FileOptions]::None, $fileSec)
  } else {
    $fs = New-Object IO.FileStream($props, [IO.FileMode]::CreateNew, [IO.FileAccess]::Write, [IO.FileShare]::None)
  }
  $propsCriado = $true
  try {
    if ($usarAclProps -and -not $hasSecCtor) {
      Set-Acl -LiteralPath $props -AclObject $fileSec
    }
    $fs.Write($bytes, 0, $bytes.Length)
    $fs.Flush()
  } finally {
    $fs.Dispose()
  }
} catch {
  $ErrorActionPreference = 'Stop'
  if ($propsCriado -and (Test-Path -LiteralPath $props)) {
    Remove-Item -LiteralPath $props -Force -ErrorAction SilentlyContinue
  }
  if ($keystoreCriado -and (Test-Path -LiteralPath $keystore)) {
    Remove-Item -LiteralPath $keystore -Force -ErrorAction SilentlyContinue
  }
  throw
} finally {
  $ErrorActionPreference = 'Stop'
  if ($stageDir -and (Test-Path -LiteralPath $stageDir)) {
    Remove-Item -LiteralPath $stageDir -Recurse -Force -ErrorAction SilentlyContinue
  }
  Remove-Item Env:\SALAO_EM_DIA_KS_PASS -ErrorAction SilentlyContinue
  $senha = $null
}

Write-Host "Pronto. Copie a pasta $Pasta para um pen drive: sem ela nao da para atualizar o app."
exit 0
