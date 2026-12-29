param(
  [Parameter(Mandatory=$true)]
  [ValidateSet('prerequisites','setup','build','test','lint','apk','install','check','clean')]
  [string]$Task
)
$ErrorActionPreference = 'Stop'
$Root = Split-Path -Parent $PSScriptRoot
$Android = Join-Path $Root 'android-app'

function Invoke-Native([string]$FilePath, [string[]]$Arguments = @(), [string]$Label = '') {
  $prevEap = $ErrorActionPreference
  try {
    $ErrorActionPreference = 'Continue'
    $global:LASTEXITCODE = 1
    & $FilePath @Arguments
    $exitCode = $global:LASTEXITCODE
  } finally {
    $ErrorActionPreference = $prevEap
  }
  if ($exitCode -ne 0) {
    $name = if ($Label) { $Label } else { $FilePath }
    throw "$name failed with exit code $exitCode"
  }
}

function Invoke-Gradle([string[]]$Arguments) {
  $wrapper = Join-Path $Root 'gradlew.bat'
  if (Test-Path -LiteralPath $wrapper) {
    Push-Location -LiteralPath $Root
    try { Invoke-Native -FilePath $wrapper -Arguments (@('--console=plain') + $Arguments) -Label 'Gradle' }
    finally { Pop-Location }
  } elseif (Get-Command gradle -ErrorAction SilentlyContinue) {
    Push-Location -LiteralPath $Root
    try { Invoke-Native -FilePath 'gradle' -Arguments (@('--console=plain') + $Arguments) -Label 'Gradle' }
    finally { Pop-Location }
  } else {
    throw 'Gradle was not found. Install it or add the Gradle wrapper.'
  }
}

function Test-Python3([string]$CommandPath, [string[]]$PrefixArgs = @()) {
  $prevEap = $ErrorActionPreference
  try {
    $ErrorActionPreference = 'Continue'
    $global:LASTEXITCODE = 1
    & $CommandPath @PrefixArgs -c 'import sys; raise SystemExit(0 if sys.version_info[0]==3 else 1)' *> $null
    return ($global:LASTEXITCODE -eq 0)
  } catch {
    return $false
  } finally {
    $ErrorActionPreference = $prevEap
  }
}

function Invoke-ContractsTests {
  $contractsDir = Join-Path $Root 'contracts\tests'
  $py = $null
  $candidates = Get-Command python,python3 -All -ErrorAction SilentlyContinue |
    Where-Object { $_.Source -and ($_.Source -notlike '*\Microsoft\WindowsApps\*') }
  foreach ($cmd in $candidates) {
    if (Test-Python3 -CommandPath $cmd.Source) {
      $py = $cmd.Source
      break
    }
  }
  if ($py) {
    Invoke-Native -FilePath $py -Arguments @('-B', '-m', 'unittest', 'discover', '-s', $contractsDir, '-v') -Label 'Contract tests'
  } elseif ((Get-Command py -ErrorAction SilentlyContinue) -and (Test-Python3 -CommandPath 'py' -PrefixArgs @('-3'))) {
    Invoke-Native -FilePath 'py' -Arguments @('-3', '-B', '-m', 'unittest', 'discover', '-s', $contractsDir, '-v') -Label 'Contract tests'
  } else {
    throw 'Python was not found. Install Python 3 to run contract tests.'
  }
}

switch ($Task) {
  'prerequisites' {
    Invoke-Native -FilePath 'java' -Arguments @('--version') -Label 'java --version'
    Invoke-Native -FilePath 'git' -Arguments @('--version') -Label 'git --version'
    Invoke-Gradle @('--version')
  }
  'setup' {
    $envFile = Join-Path $Root '.env'
    if (!(Test-Path -LiteralPath $envFile)) { Copy-Item -LiteralPath (Join-Path $Root '.env.example') -Destination $envFile }
  }
  'build' { Invoke-Gradle @(':android-app:assembleDebug') }
  'test' { Invoke-Gradle @(':licensing-core:test',':license-tool:test','testDebugUnitTest'); Invoke-ContractsTests }
  'lint' { Invoke-Gradle @('lintDebug') }
  'apk' {
    Invoke-Gradle @(':android-app:assembleDebug')
    $debugApkDir = Join-Path $Android 'build\outputs\apk\debug'
    if (Test-Path -LiteralPath $debugApkDir) {
      Get-ChildItem -LiteralPath $debugApkDir -Filter '*.apk' -File | Select-Object -Expand FullName
    }
  }
  'install' { Invoke-Gradle @(':android-app:installDebug') }
  'check' { Invoke-Gradle @(':licensing-core:test',':license-tool:test','testDebugUnitTest','lintDebug',':android-app:assembleDebug'); Invoke-ContractsTests }
  'clean' {
    Invoke-Gradle @('clean')
    foreach ($folder in @('reports','coverage')) {
      $target = [IO.Path]::GetFullPath((Join-Path $Root $folder))
      $workspacePrefix = [IO.Path]::GetFullPath($Root).TrimEnd('\') + '\'
      if (!$target.StartsWith($workspacePrefix, [StringComparison]::OrdinalIgnoreCase)) { throw 'Unsafe cleanup path' }
      if (Test-Path -LiteralPath $target) { Remove-Item -LiteralPath $target -Recurse -Force }
    }
  }
}
