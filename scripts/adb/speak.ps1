param(
  [Parameter(Mandatory = $true)][string]$Text,
  [ValidateRange(-10, 10)][int]$Rate = 1
)
$ErrorActionPreference = 'Stop'
# adb-copiloto — narração pt-BR (SAPI "Microsoft Maria Desktop"). Bloqueante DE PROPÓSITO:
# quem roda em background é o chamador (o & do Git Bash em _env.sh:dizer).
Add-Type -AssemblyName System.Speech
$synth = New-Object System.Speech.Synthesis.SpeechSynthesizer
$voz = $synth.GetInstalledVoices() | Where-Object { $_.VoiceInfo.Name -like '*Maria*' } | Select-Object -First 1
if ($voz) { $synth.SelectVoice($voz.VoiceInfo.Name) }
$synth.Rate = $Rate
$synth.Speak($Text)
$synth.Dispose()
