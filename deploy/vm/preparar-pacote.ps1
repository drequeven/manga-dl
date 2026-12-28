# Pacote limpo por padrao. -ComEstado inclui dados privados deste computador.
param([switch]$SemGo, [switch]$Offline, [switch]$ComEstado)
$ErrorActionPreference = 'Stop'
$root = Split-Path -Parent (Split-Path -Parent (Split-Path -Parent $MyInvocation.MyCommand.Path))
Push-Location $root
try {
    $task = if ($ComEstado) { 'vmPackage' } else { 'vmPortable' }
    $archive = if ($ComEstado) { 'build\manga-dl-vm.tar.gz' } else { 'build\manga-dl-vm-portable.tar.gz' }
    $gradleArgs = @($task, '--console=plain', '--max-workers=2')
    if ($Offline) { $gradleArgs += '--offline' }
    if ($SemGo) { $gradleArgs += '-PnoGo' }
    & .\gradlew.bat @gradleArgs
    if ($LASTEXITCODE -ne 0) { throw 'Falha ao gerar o pacote da VM.' }
    Get-Item -LiteralPath $archive
} finally {
    Pop-Location
}
