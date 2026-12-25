param(
    [switch]$SkipBuild,
    [switch]$TestAudioDevice
)

$ErrorActionPreference = "Stop"
$repository = Split-Path -Parent (Split-Path -Parent $PSScriptRoot)
$project = Join-Path $repository "data\server\Appdjremoto.Server.csproj"
$serverDll = Join-Path $repository "data\server\bin\Release\net10.0-windows10.0.19041.0\win-x64\DJRemoto.dll"
$testRoot = Join-Path ([IO.Path]::GetTempPath()) ("dj-remoto-test-" + [guid]::NewGuid().ToString("N"))
$stdout = Join-Path $testRoot "server.log"
$stderr = Join-Path $testRoot "server-error.log"
$process = $null

function Assert-Equal($actual, $expected, $message) {
    if ($actual -ne $expected) {
        throw "$message (esperado: $expected; obtenido: $actual)"
    }
}

function Invoke-Api(
    [string]$Method,
    [string]$Path,
    [string]$Body = "",
    [string]$Token = "",
    [hashtable]$ExtraHeaders = @{}
) {
    $headers = @{} + $ExtraHeaders
    if ($Token) {
        $headers.Authorization = "Bearer $Token"
    }
    if ($Body) {
        $headers["Content-Type"] = "application/json"
    }
    $result = Invoke-WebRequest -UseBasicParsing -Uri "https://127.0.0.1:8766$Path" `
        -Method $Method -Body $(if ($Body) { $Body } else { $null }) -Headers $headers `
        -SkipHttpErrorCheck -SkipCertificateCheck -TimeoutSec 15
    return $result
}

function New-TestWave([string]$Path, [double]$Seconds = 0.2) {
    $sampleRate = 8000
    $samples = [int]($sampleRate * $Seconds)
    $dataLength = $samples * 2
    $stream = [IO.File]::Create($Path)
    $writer = $null
    try {
        $writer = New-Object IO.BinaryWriter($stream, [Text.Encoding]::ASCII)
        try {
            $writer.Write([Text.Encoding]::ASCII.GetBytes("RIFF"))
            $writer.Write([int](36 + $dataLength))
            $writer.Write([Text.Encoding]::ASCII.GetBytes("WAVE"))
            $writer.Write([Text.Encoding]::ASCII.GetBytes("fmt "))
            $writer.Write([int]16)
            $writer.Write([short]1)
            $writer.Write([short]1)
            $writer.Write([int]$sampleRate)
            $writer.Write([int]($sampleRate * 2))
            $writer.Write([short]2)
            $writer.Write([short]16)
            $writer.Write([Text.Encoding]::ASCII.GetBytes("data"))
            $writer.Write([int]$dataLength)
            $writer.Write((New-Object byte[] $dataLength))
        }
        finally {
            $writer.Dispose()
        }
    }
    finally {
        $stream.Dispose()
    }
}

try {
    New-Item -ItemType Directory -Force $testRoot | Out-Null
    if (-not $SkipBuild) {
        & dotnet build $project -c Release
        if ($LASTEXITCODE) {
            throw "La compilación del servidor falló."
        }
    }

    $env:DJREMOTO_ROOT = $testRoot
    $env:DJREMOTO_NO_BROWSER = "1"
    $process = Start-Process "dotnet" `
        -ArgumentList @("`"$serverDll`"") `
        -WorkingDirectory (Split-Path -Parent $project) `
        -RedirectStandardOutput $stdout `
        -RedirectStandardError $stderr `
        -PassThru

    $hello = $null
    for ($attempt = 0; $attempt -lt 60; $attempt++) {
        Start-Sleep -Milliseconds 250
        if ($process.HasExited) {
            throw "El servidor terminó antes de iniciar. " +
                (Get-Content $stdout, $stderr -ErrorAction SilentlyContinue)
        }
        try {
            $candidate = Invoke-Api "GET" "/api/hello"
            if ($candidate.StatusCode -eq 200) {
                $hello = $candidate
                break
            }
        }
        catch {
            # The server needs a moment to bind the test port.
        }
    }
    if ($null -eq $hello) {
        throw "El servidor no abrió el puerto de pruebas en 15 segundos."
    }

    Assert-Equal $hello.StatusCode 200 "El endpoint público hello no responde"
    try {
        Invoke-WebRequest -UseBasicParsing -Uri "https://127.0.0.1:8766/api/hello" `
            -TimeoutSec 5 | Out-Null
        throw "Se aceptó el certificado autofirmado sin verificarlo."
    }
    catch {
        if ($_.Exception.Message -eq "Se aceptó el certificado autofirmado sin verificarlo.") {
            throw
        }
    }
    try {
        Invoke-WebRequest -UseBasicParsing -Uri "http://127.0.0.1:8766/api/hello" `
            -TimeoutSec 5 | Out-Null
        throw "El servidor aceptó una conexión HTTP sin cifrar."
    }
    catch {
        if ($_.Exception.Message -eq "El servidor aceptó una conexión HTTP sin cifrar.") {
            throw
        }
    }
    Assert-Equal (Invoke-Api "GET" "/api/state").StatusCode 401 `
        "Un cliente no emparejado pudo leer el estado"
    Assert-Equal (Invoke-Api "GET" "/" -ExtraHeaders @{ Origin = "http://ejemplo.invalid" }).StatusCode 403 `
        "Una página ajena no fue rechazada"

    $log = Get-Content $stdout -Raw
    $certPath = Join-Path $testRoot "data\server-certificate.pfx"
    $certificate = [System.Security.Cryptography.X509Certificates.X509CertificateLoader]::LoadPkcs12FromFile(
        $certPath, $null)
    try {
        Assert-Equal $certificate.Subject "CN=DJ Remoto" "El certificado contiene un sujeto inesperado"
        $fingerprint = $certificate.GetCertHashString(
            [System.Security.Cryptography.HashAlgorithmName]::SHA256)
        if ($log -notmatch [regex]::Escape("HUELLA SHA-256 DEL CERTIFICADO: $fingerprint")) {
            throw "La huella mostrada no coincide con el certificado local."
        }
    }
    finally {
        $certificate.Dispose()
    }
    $match = [regex]::Match($log, "solo la primera vez\):\s*(\d{6})")
    if (-not $match.Success) {
        throw "No se encontró el código de emparejamiento en el registro."
    }
    $pair = Invoke-Api "POST" "/api/pair" `
        -Body ('{"code":"' + $match.Groups[1].Value + '"}')
    Assert-Equal $pair.StatusCode 200 "No se pudo emparejar el cliente"
    $token = ($pair.Content | ConvertFrom-Json).token

    $state = Invoke-Api "GET" "/api/state" -Token $token
    Assert-Equal $state.StatusCode 200 "El cliente emparejado no pudo leer el estado"
    Assert-Equal (Invoke-Api "POST" "/api/media/open" `
            -Body '{"url":"https://ejemplo.invalid/audio"}' -Token $token).StatusCode 400 `
        "Se aceptó un dominio multimedia no permitido"

    if ($TestAudioDevice) {
        $pcmFile = Join-Path $testRoot "pcm.raw"
        [IO.File]::WriteAllBytes($pcmFile, (New-Object byte[] 96000))
        $stream = Invoke-WebRequest -UseBasicParsing `
            -Uri "https://127.0.0.1:8766/api/audio/stream" `
            -Method Post -InFile $pcmFile `
            -ContentType "audio/l16; rate=48000; channels=2" `
            -Headers @{ Authorization = "Bearer $token" } `
            -TimeoutSec 20 -SkipHttpErrorCheck -SkipCertificateCheck
        Assert-Equal $stream.StatusCode 204 "El PCM del móvil no llegó al reproductor del PC"
    }

    $corruptAudio = Join-Path $testRoot "bad.mp3"
    [IO.File]::WriteAllText($corruptAudio, "esto no es audio")
    $badUpload = Invoke-WebRequest -UseBasicParsing `
        -Uri "https://127.0.0.1:8766/api/tracks?name=bad.mp3" `
        -Method Post -InFile $corruptAudio `
        -Headers @{ Authorization = "Bearer $token" } `
        -SkipHttpErrorCheck -SkipCertificateCheck
    Assert-Equal $badUpload.StatusCode 400 "El audio corrupto fue aceptado"

    $waveOne = Join-Path $testRoot "uno.wav"
    $waveTwo = Join-Path $testRoot "dos.wav"
    New-TestWave $waveOne 0.15
    New-TestWave $waveTwo 0.15
    foreach ($wave in @($waveOne, $waveTwo)) {
        $upload = Invoke-WebRequest -UseBasicParsing `
            -Uri ("https://127.0.0.1:8766/api/tracks?name=" +
                [uri]::EscapeDataString([IO.Path]::GetFileName($wave))) `
            -Method Post -InFile $wave `
            -Headers @{ Authorization = "Bearer $token" } `
            -SkipHttpErrorCheck -SkipCertificateCheck
        Assert-Equal $upload.StatusCode 200 "No se pudo subir una pista válida"
    }

    $remove = Invoke-Api "POST" "/api/tracks/remove" -Body '{"index":0}' -Token $token
    Assert-Equal $remove.StatusCode 200 "No se pudo quitar una pista"
    Assert-Equal (($remove.Content | ConvertFrom-Json).tracks.Count) 1 `
        "La cola no quedó con una pista tras quitarla"

    $clear = Invoke-Api "POST" "/api/tracks/clear" -Body "{}" -Token $token
    Assert-Equal $clear.StatusCode 200 "No se pudo vaciar la cola"
    Assert-Equal (($clear.Content | ConvertFrom-Json).tracks.Count) 0 `
        "La cola no quedó vacía"
    Assert-Equal @(Get-ChildItem (Join-Path $testRoot "data\Tracks") -File).Count 0 `
        "Los archivos subidos no se borraron de la biblioteca"

    "INTEGRATION_OK"
}
finally {
    if ($process -and -not $process.HasExited) {
        Stop-Process -Id $process.Id
        $process.WaitForExit(5000) | Out-Null
    }
    if ($testRoot -and (Test-Path $testRoot)) {
        Remove-Item $testRoot -Recurse -Force
    }
    $env:DJREMOTO_ROOT = $null
    $env:DJREMOTO_NO_BROWSER = $null
}
