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
  if (Test-Path $wrapper) { Push-Location $Root; try { & $wrapper --console=plain @Arguments } finally { Pop-Location } }
  elseif (Get-Command gradle -ErrorAction SilentlyContinue) { Push-Location $Root; try { & gradle --console=plain @Arguments } finally { Pop-Location } }
  else { throw 'Gradle was not found. Install it or add the Gradle wrapper.' }
  if ($LASTEXITCODE -ne 0) { throw "Gradle failed with exit code $LASTEXITCODE" }
}

switch ($Task) {
  'prerequisites' { java --version; git --version; Invoke-Gradle @('--version') }
  'setup' { if (!(Test-Path (Join-Path $Root '.env'))) { Copy-Item (Join-Path $Root '.env.example') (Join-Path $Root '.env') } }
  'build' { Invoke-Gradle @(':android-app:assembleDebug') }
  'test' { Invoke-Gradle @(':licensing-core:test',':license-tool:test','testDebugUnitTest') }
  'lint' { Invoke-Gradle @('lintDebug') }
  'apk' { Invoke-Gradle @(':android-app:assembleDebug'); Get-ChildItem $Android -Recurse -Filter '*.apk' | Select-Object -Expand FullName }
  'install' { Invoke-Gradle @(':android-app:installDebug') }
  'check' { Invoke-Gradle @(':licensing-core:test',':license-tool:test','testDebugUnitTest','lintDebug',':android-app:assembleDebug') }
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
