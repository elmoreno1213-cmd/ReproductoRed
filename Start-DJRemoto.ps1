$ErrorActionPreference = 'Stop'

$server = Join-Path $PSScriptRoot 'DJRemoto.exe'

if (-not (Test-Path -LiteralPath $server -PathType Leaf)) {
    throw "No se encuentra DJRemoto.exe. Consulta data\README.md."
}

& $server
if ($LASTEXITCODE -ne 0) {
    throw "DJ Remoto terminó con el código $LASTEXITCODE."
}
