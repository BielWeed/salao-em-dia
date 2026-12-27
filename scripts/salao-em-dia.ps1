param(
  [Parameter(Mandatory=$true)]
  [ValidateSet('prerequisites','setup','build','test','lint','apk','install','check','clean')]
  [string]$Task
)
$ErrorActionPreference = 'Stop'
$Root = Split-Path -Parent $PSScriptRoot
$Android = Join-Path $Root 'android-app'

function Invoke-Gradle([string[]]$Arguments) {
  $wrapper = Join-Path $Root 'gradlew.bat'
  if (Test-Path -LiteralPath $wrapper) { Push-Location -LiteralPath $Root; try { & $wrapper --console=plain @Arguments } finally { Pop-Location } }
  elseif (Get-Command gradle -ErrorAction SilentlyContinue) { Push-Location -LiteralPath $Root; try { & gradle --console=plain @Arguments } finally { Pop-Location } }
  else { throw 'Gradle was not found. Install it or add the Gradle wrapper.' }
  if ($LASTEXITCODE -ne 0) { throw "Gradle failed with exit code $LASTEXITCODE" }
}

function Invoke-ContractsTests {
  $contractsDir = Join-Path $Root 'contracts\tests'
  $py = Get-Command python,python3 -ErrorAction SilentlyContinue |
    Where-Object { $_.Source -notlike '*\Microsoft\WindowsApps\*' } |
    Select-Object -First 1
  if ($py) {
    & $py.Source -B -m unittest discover -s $contractsDir -v
  } elseif (Get-Command py -ErrorAction SilentlyContinue) {
    & py -3 -B -m unittest discover -s $contractsDir -v
  } else {
    throw 'Python was not found. Install Python 3 to run contract tests.'
  }
  if ($LASTEXITCODE -ne 0) { throw "Contract tests failed with exit code $LASTEXITCODE" }
}

switch ($Task) {
  'prerequisites' {
    java --version
    if ($LASTEXITCODE -ne 0) { throw "java --version failed with exit code $LASTEXITCODE" }
    git --version
    if ($LASTEXITCODE -ne 0) { throw "git --version failed with exit code $LASTEXITCODE" }
    Invoke-Gradle @('--version')
  }
  'setup' {
    $envFile = Join-Path $Root '.env'
    if (!(Test-Path -LiteralPath $envFile)) { Copy-Item -LiteralPath (Join-Path $Root '.env.example') -Destination $envFile }
  }
  'build' { Invoke-Gradle @(':android-app:assembleDebug') }
  'test' { Invoke-Gradle @(':licensing-core:test',':license-tool:test','testDebugUnitTest'); Invoke-ContractsTests }
  'lint' { Invoke-Gradle @('lintDebug') }
  'apk' { Invoke-Gradle @(':android-app:assembleDebug'); Get-ChildItem -LiteralPath $Android -Recurse -Filter '*.apk' | Select-Object -Expand FullName }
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
