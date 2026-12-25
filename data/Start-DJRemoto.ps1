$ErrorActionPreference = 'Stop'

$server = Join-Path (Split-Path -Parent $PSScriptRoot) 'DJRemoto.exe'

if (-not (Test-Path -LiteralPath $server -PathType Leaf)) {
    throw "No se encuentra DJRemoto.exe. Consulta README.md en la raíz."
}

& $server
if ($LASTEXITCODE -ne 0) {
    throw "DJ Remoto terminó con el código $LASTEXITCODE."
}
