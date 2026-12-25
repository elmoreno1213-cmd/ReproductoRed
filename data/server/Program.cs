using System.Net;
using System.Net.NetworkInformation;
using System.Net.Sockets;
using System.Reflection;
using System.Diagnostics;
using System.Runtime.InteropServices;
using Microsoft.AspNetCore.Server.Kestrel.Https;
using Microsoft.AspNetCore.Http.Features;
using NAudio.CoreAudioApi;
using NAudio.Wave;
using QRCoder;
using Windows.Media.Control;

var builder = WebApplication.CreateBuilder(args);
const long maximumUploadBytes = 200L * 1024 * 1024;
const long maximumLibraryBytes = 5L * 1024 * 1024 * 1024;
const long minimumFreeDiskBytes = 1024L * 1024 * 1024;
var rootOverride = Environment.GetEnvironmentVariable("DJREMOTO_ROOT");
var adjacentData = Path.Combine(AppContext.BaseDirectory, "data");
var dataDirectory = !string.IsNullOrWhiteSpace(rootOverride)
    ? Path.Combine(Path.GetFullPath(rootOverride), "data")
    : Directory.Exists(adjacentData)
        ? adjacentData
        : Path.Combine(
            Environment.GetFolderPath(Environment.SpecialFolder.LocalApplicationData),
            "DJRemoto", "data");
Directory.CreateDirectory(dataDirectory);
using var certificate = ServerCertificate.LoadOrCreate(dataDirectory);
builder.WebHost.ConfigureKestrel(options =>
{
    options.AddServerHeader = false;
    options.Limits.MaxRequestBodySize = 16 * 1024;
    options.ListenAnyIP(8766, listen => listen.UseHttps(certificate));
});
var tracksDirectory = Path.Combine(dataDirectory, "Tracks");
Directory.CreateDirectory(tracksDirectory);

var player = new DjPlayer(tracksDirectory);
var systemMedia = await PcMediaController.CreateAsync();
var systemVolume = new SystemVolumeController();
var app = builder.Build();
var pairing = new PairingStore(dataDirectory);
var uploadGate = new SemaphoreSlim(1);
var searchGate = new SemaphoreSlim(1);

app.Use(async (context, next) =>
{
    var local = context.Connection.LocalIpAddress;
    var remote = context.Connection.RemoteIpAddress;
    if (local is null || remote is null || !RequestGuard.IsLocalNetwork(remote) ||
        !RequestGuard.HasTrustedHeaders(context.Request, local))
    {
        context.Response.StatusCode = StatusCodes.Status403Forbidden;
        return;
    }

    context.Response.Headers.CacheControl = "no-store";
    context.Response.Headers.XContentTypeOptions = "nosniff";
    context.Response.Headers.XFrameOptions = "DENY";
    context.Response.Headers.ContentSecurityPolicy =
        "default-src 'none'; img-src 'self' data:; style-src 'unsafe-inline'; frame-ancestors 'none'";

    var path = context.Request.Path;
    if (path.StartsWithSegments("/api") &&
        !path.Equals("/api/hello", StringComparison.OrdinalIgnoreCase) &&
        !path.Equals("/api/pair", StringComparison.OrdinalIgnoreCase) &&
        !pairing.IsAuthorized(context.Request.Headers.Authorization.ToString()))
    {
        context.Response.StatusCode = StatusCodes.Status401Unauthorized;
        await context.Response.WriteAsJsonAsync(
            new { error = "Empareja el móvil con el código que muestra el PC." });
        return;
    }

    await next();
});

app.MapGet("/logo.svg", () =>
{
    var stream = Assembly.GetExecutingAssembly()
        .GetManifestResourceStream("DJRemoto.logo.svg");
    return stream is null
        ? Results.NotFound()
        : Results.File(stream, "image/svg+xml");
});

app.MapGet("/api/hello", (string? nonce, HttpContext context) =>
{
    var endpoint = $"{context.Connection.LocalIpAddress!.MapToIPv4()}:{context.Connection.LocalPort}";
    var proof = nonce is { Length: >= 16 and <= 64 } && nonce.All(Uri.IsHexDigit)
        ? pairing.Prove(nonce, endpoint)
        : null;
    return Results.Json(new { app = "dj-remoto", proof });
});

app.MapPost("/api/pair", (PairRequest request) =>
    pairing.TryPair(request.Code, out var token) switch
    {
        PairOutcome.Paired => Results.Json(new { token }),
        PairOutcome.Blocked => Results.Json(new { error = "Demasiados intentos. Espera un minuto." },
            statusCode: StatusCodes.Status429TooManyRequests),
        _ => Results.Json(new { error = "Código incorrecto. Mira la página de DJ Remoto en el PC." },
            statusCode: StatusCodes.Status403Forbidden)
    });

app.MapGet("/api/state", async () => Results.Json(await GetFullStateAsync()));
app.MapGet("/", (HttpContext context) =>
{
    var showPairing = context.Connection.LocalIpAddress is { } local &&
                      context.Connection.RemoteIpAddress is { } remote &&
                      RequestGuard.IsLoopback(local) && RequestGuard.IsLoopback(remote);
    var pairingPanel = showPairing
        ? $"""
            <section class="pairing" aria-label="Emparejamiento">
              <h2>Empareja tu móvil</h2>
              <p>Código de emparejamiento</p>
              <p id="pairing-code" class="pairing-code">{pairing.Code}</p>
              <p>Compara esta huella SHA-256 con la que aparece en el móvil:</p>
              <p id="certificate-fingerprint" class="fingerprint">{ServerCertificate.Fingerprint(certificate)}</p>
              <p class="note">El código cambia después de emparejar o tras varios intentos fallidos.</p>
              <a href="/">Actualizar código</a>
            </section>
            """
        : """
            <p class="note">Por seguridad, el código y la huella se muestran solo en el navegador del PC.</p>
            """;
    var qrCodes = GetLanAddresses().Select(address =>
    {
        var downloadUrl = $"https://{address}:8766/download/dj-remoto.apk";
        using var generator = new QRCodeGenerator();
        using var data = generator.CreateQrCode(downloadUrl, QRCodeGenerator.ECCLevel.Q);
        var image = new SvgQRCode(data).GetGraphic(8);
        var encodedImage = Convert.ToBase64String(System.Text.Encoding.UTF8.GetBytes(image));
        return $"""
            <article class="card">
              <p>Red del PC: <strong>{address}</strong></p>
              <a href="{downloadUrl}" aria-label="Descargar DJ Remoto desde {address}">
                <img src="data:image/svg+xml;base64,{encodedImage}" alt="Código QR para descargar DJ Remoto desde {address}">
              </a>
              <a class="download" href="{downloadUrl}">Descargar APK</a>
            </article>
            """;
    });
    var page = """
        <!doctype html>
        <html lang="es">
        <head>
          <meta charset="utf-8">
          <meta name="viewport" content="width=device-width, initial-scale=1">
          <meta name="theme-color" content="#10131b">
          <link rel="icon" href="/logo.svg" type="image/svg+xml">
          <title>DJ Remoto · Instalar</title>
          <style>
            * { box-sizing: border-box; }
            body { margin: 0; padding: 36px 18px; background: #10131b; color: #f5f6fa;
              font: 16px/1.55 system-ui, sans-serif; text-align: center; }
            main { max-width: 720px; margin: 0 auto; }
            h1 { margin: 0 0 8px; }
            .brand-logo { display: block; width: 112px; height: 112px; margin: 0 auto 18px;
              border-radius: 24px; box-shadow: 0 14px 34px rgba(0,0,0,.35); }
            p { color: #aab6d5; }
            .pairing { margin: 24px auto; padding: 18px; border: 1px solid #5bdcad;
              border-radius: 20px; background: #171b26; }
            .pairing h2 { margin: 0 0 8px; }
            .pairing p { margin: 8px 0; }
            .pairing-code { color: #5bdcad; font-size: 2.4rem; font-weight: 700;
              letter-spacing: .16em; }
            .fingerprint { color: #f5f6fa; font-family: monospace; overflow-wrap: anywhere; }
            .cards { display: flex; flex-wrap: wrap; justify-content: center; gap: 18px;
              margin: 24px 0; }
            .card { width: min(100%, 270px); padding: 18px; border: 1px solid #293044;
              border-radius: 20px; background: #171b26; }
            .card p { margin: 0 0 12px; }
            img { display: block; width: 210px; height: 210px; margin: 0 auto;
              padding: 9px; border-radius: 12px; background: white; }
            a { color: #5bdcad; }
            .download { display: inline-block; margin-top: 14px; font-weight: 700; }
            .note { font-size: .9rem; }
          </style>
        </head>
        <body>
          <main>
            <img class="brand-logo" src="/logo.svg" alt="Logo DJ Remoto: DJ y altavoz">
            <h1>Instala DJ Remoto</h1>
            <p>Conecta el móvil y el PC a la misma Wi-Fi. Escanea el QR del PC con el teléfono
            y abre el enlace para descargar el APK.</p>
            {{PAIRING_PANEL}}
            <div class="cards">{{QR_CODES}}</div>
            <p class="note">Android te pedirá permiso para instalar apps descargadas desde el navegador.
            La descarga es directa desde este PC.</p>
            <p class="note">La primera vez, la app pedirá el código de 6 cifras que aparece en la
            página de DJ Remoto abierta en el PC.</p>
            <p class="note">DJ Remoto también controla audio activo del PC, como YouTube en un navegador
            compatible. Las canciones enviadas desde el móvil se reproducen por la salida que elijas.</p>
          </main>
        </body>
        </html>
        """;
    return Results.Content(page.Replace("{{PAIRING_PANEL}}", pairingPanel)
            .Replace("{{QR_CODES}}", string.Join(Environment.NewLine, qrCodes)),
        "text/html; charset=utf-8");
});

app.MapGet("/download/dj-remoto.apk", () =>
{
    var assembly = Assembly.GetExecutingAssembly();
    var stream = assembly.GetManifestResourceStream("DJRemoto.apk");
    return stream is null
        ? Results.NotFound(new { error = "El APK no está incluido en este ejecutable." })
        : Results.File(stream, "application/vnd.android.package-archive", "DJRemoto.apk",
            enableRangeProcessing: true);
});

app.MapPost("/api/tracks", async Task<IResult> (HttpRequest request) =>
{
    var name = Path.GetFileName(request.Query["name"].ToString()).Trim();
    var extension = Path.GetExtension(name).ToLowerInvariant();
    if (string.IsNullOrWhiteSpace(name) || !DjPlayer.SupportedExtensions.Contains(extension))
        return Results.BadRequest(new { error = "Formato no compatible. Usa MP3, WAV, M4A, AAC, WMA, FLAC o AIFF." });
    if (request.ContentLength is > maximumUploadBytes)
        return Results.BadRequest(new { error = "El archivo supera el límite de 200 MB." });
    request.HttpContext.Features.Get<IHttpMaxRequestBodySizeFeature>()!.MaxRequestBodySize =
        maximumUploadBytes;

    var safeTitle = string.Concat(Path.GetFileNameWithoutExtension(name)
        .Select(character => Path.GetInvalidFileNameChars().Contains(character) ? '_' : character));
    safeTitle = safeTitle.Trim();
    if (safeTitle.Length > 100)
        safeTitle = safeTitle[..100];
    if (string.IsNullOrWhiteSpace(safeTitle))
        safeTitle = "Cancion";
    var destination = Path.Combine(tracksDirectory, $"{safeTitle}-{Guid.NewGuid():N}{extension}");
    var cancellation = request.HttpContext.RequestAborted;
    await uploadGate.WaitAsync(cancellation);
    var accepted = false;
    try
    {
        var librarySize = new DirectoryInfo(tracksDirectory).EnumerateFiles().Sum(file => file.Length);
        var freeSpace = new DriveInfo(Path.GetPathRoot(tracksDirectory)!).AvailableFreeSpace;
        var allowed = Math.Min(maximumLibraryBytes - librarySize, freeSpace - minimumFreeDiskBytes);
        long fileLength = 0;
        await using (var output = File.Create(destination))
        {
            var buffer = new byte[81920];
            int count;
            while ((count = await request.Body.ReadAsync(buffer, cancellation)) > 0)
            {
                fileLength += count;
                if (fileLength > allowed)
                    return Results.Json(new { error = "La biblioteca está llena (máximo 5 GB y 1 GB libre en disco)." },
                        statusCode: StatusCodes.Status507InsufficientStorage);
                await output.WriteAsync(buffer.AsMemory(0, count), cancellation);
            }
        }
        if (fileLength == 0)
            return Results.BadRequest(new { error = "El archivo está vacío." });
        if (!DjPlayer.IsPlayable(destination))
            return Results.BadRequest(new { error = "El archivo está dañado o no es un audio compatible." });
        player.AddTrack(destination, name);
        accepted = true;
        return Results.Json(await GetFullStateAsync());
    }
    finally
    {
        if (!accepted && File.Exists(destination))
            File.Delete(destination);
        uploadGate.Release();
    }
});

app.MapPost("/api/tracks/remove", (TrackIndexRequest request) =>
    ExecutePlayer(() => player.RemoveTrack(request.Index)));
app.MapPost("/api/tracks/clear", async Task<IResult> (HttpContext context) =>
{
    await uploadGate.WaitAsync(context.RequestAborted);
    try
    {
        return await ExecutePlayer(player.ClearQueue);
    }
    finally
    {
        uploadGate.Release();
    }
});
app.MapPost("/api/play", (PlayRequest request) =>
    ExecutePlayer(() => player.Play(request.Index)));
app.MapPost("/api/toggle", () =>
    ExecutePlayer(player.Toggle));
app.MapPost("/api/next", () =>
    ExecutePlayer(() => player.Skip(1)));
app.MapPost("/api/previous", () =>
    ExecutePlayer(() => player.Skip(-1)));
app.MapPost("/api/seek", (SeekRequest request) =>
    ExecutePlayer(() => player.Seek(request.PositionSeconds)));
app.MapPost("/api/output", (OutputRequest request) =>
    ExecutePlayer(() => player.SetOutput(request.DeviceId)));
app.MapPost("/api/system/toggle", () =>
    ExecuteSystemControl(systemMedia.ToggleAsync));
app.MapPost("/api/system/next", () =>
    ExecuteSystemControl(systemMedia.SkipNextAsync));
app.MapPost("/api/system/previous", () =>
    ExecuteSystemControl(systemMedia.SkipPreviousAsync));
app.MapPost("/api/system/seek", (SeekRequest request) =>
    double.IsFinite(request.PositionSeconds)
        ? ExecuteSystemControl(() => systemMedia.SeekAsync(request.PositionSeconds))
        : Task.FromResult<IResult>(Results.BadRequest(new { error = "La posición indicada no es válida." })));
app.MapPost("/api/system/volume", async (SystemVolumeRequest request) =>
{
    if (!double.IsFinite(request.VolumePercent) || request.VolumePercent is < 0 or > 100)
        return Results.BadRequest(new { error = "El volumen debe estar entre 0 y 100." });
    if (!systemVolume.TrySetVolume(request.VolumePercent))
        return Results.Conflict(new { error = "No se pudo cambiar el volumen general de Windows." });
    return Results.Json(await GetFullStateAsync());
});
app.MapPost("/api/system/volume/adjust", async (VolumeAdjustmentRequest request) =>
{
    if (!double.IsFinite(request.DeltaPercent) ||
        request.DeltaPercent is < -20 or > 20)
        return Results.BadRequest(new { error = "El ajuste debe estar entre -20 y 20 puntos." });
    if (!systemVolume.TryAdjustVolume(request.DeltaPercent))
        return Results.Conflict(new { error = "No se pudo ajustar el volumen general de Windows." });
    return Results.Json(await GetFullStateAsync());
});

app.MapGet("/api/computer/roots", () =>
    Results.Json(new
    {
        roots = GetComputerDrives().Select(drive => new
        {
            name = drive.Name,
            path = drive.RootDirectory.FullName
        })
    }));

app.MapGet("/api/computer/browse", IResult (string? path) =>
{
    if (string.IsNullOrWhiteSpace(path))
        return Results.BadRequest(new { error = "Selecciona una unidad o carpeta del PC." });

    string directory;
    try
    {
        directory = ResolveComputerPath(path);
    }
    catch (ArgumentException exception)
    {
        return Results.BadRequest(new { error = exception.Message });
    }
    catch (IOException exception)
    {
        return Results.BadRequest(new { error = $"La ruta indicada no es válida: {exception.Message}" });
    }

    if (!Directory.Exists(directory))
        return Results.NotFound(new { error = "La carpeta no existe o Windows no permite acceder a ella." });

    try
    {
        const int maximumEntries = 2000;
        var entries = new List<object>();
        foreach (var child in Directory.EnumerateDirectories(directory)
                     .OrderBy(Path.GetFileName, StringComparer.OrdinalIgnoreCase)
                     .Take(maximumEntries))
        {
            entries.Add(new
            {
                type = "directory",
                name = Path.GetFileName(child),
                path = child
            });
        }
        foreach (var file in Directory.EnumerateFiles(directory)
                     .Where(file => DjPlayer.SupportedExtensions.Contains(Path.GetExtension(file)))
                     .OrderBy(Path.GetFileName, StringComparer.OrdinalIgnoreCase)
                     .Take(maximumEntries - entries.Count))
        {
            entries.Add(new
            {
                type = "file",
                name = Path.GetFileName(file),
                path = file
            });
        }

        return Results.Json(new
        {
            path = directory,
            parent = Directory.GetParent(directory)?.FullName,
            entries
        });
    }
    catch (UnauthorizedAccessException)
    {
        return Results.Json(new { error = "Windows no permite leer esta carpeta." },
            statusCode: StatusCodes.Status403Forbidden);
    }
    catch (IOException exception)
    {
        return Results.Json(new { error = $"No se pudo leer la carpeta: {exception.Message}" },
            statusCode: StatusCodes.Status409Conflict);
    }
});

app.MapGet("/api/computer/search", IResult (
    string? path, string? query, HttpContext context) =>
{
    if (string.IsNullOrWhiteSpace(path))
        return Results.BadRequest(new { error = "Selecciona primero una unidad o carpeta." });
    if (string.IsNullOrWhiteSpace(query))
        return Results.BadRequest(new { error = "Escribe el nombre que quieres buscar." });

    string directory;
    try
    {
        directory = ResolveComputerPath(path);
    }
    catch (ArgumentException exception)
    {
        return Results.BadRequest(new { error = exception.Message });
    }
    catch (IOException exception)
    {
        return Results.BadRequest(new { error = $"La ruta indicada no es válida: {exception.Message}" });
    }

    if (!Directory.Exists(directory))
        return Results.NotFound(new { error = "La carpeta no existe o Windows no permite acceder a ella." });

    const int maximumResults = 250;
    const int maximumDirectories = 5000;
    const int maximumDepth = 8;
    const int maximumEntriesExamined = 50000;
    var results = new List<object>();
    var pending = new Stack<(string Path, int Depth)>();
    pending.Push((directory, 0));
    var directoriesVisited = 0;
    var entriesExamined = 0;
    var skippedDirectories = 0;
    var truncated = false;
    var searchText = query.Trim();

    if (!searchGate.Wait(0))
        return Results.Json(new { error = "Ya hay una búsqueda en marcha. Espera a que termine." },
            statusCode: StatusCodes.Status429TooManyRequests);
    try
    {
    while (pending.Count > 0 && results.Count < maximumResults &&
           directoriesVisited < maximumDirectories && entriesExamined < maximumEntriesExamined)
    {
        context.RequestAborted.ThrowIfCancellationRequested();
        var (current, depth) = pending.Pop();
        directoriesVisited++;

        try
        {
            foreach (var child in Directory.EnumerateDirectories(current))
            {
                context.RequestAborted.ThrowIfCancellationRequested();
                if (++entriesExamined > maximumEntriesExamined)
                {
                    truncated = true;
                    break;
                }
                var info = new DirectoryInfo(child);
                if ((info.Attributes & FileAttributes.ReparsePoint) != 0)
                    continue;
                if (info.Name.Contains(searchText, StringComparison.OrdinalIgnoreCase))
                    results.Add(new { type = "directory", name = info.Name, path = info.FullName });
                if (depth < maximumDepth)
                    pending.Push((info.FullName, depth + 1));
                else
                    truncated = true;
                if (results.Count >= maximumResults)
                {
                    truncated = true;
                    break;
                }
            }
        }
        catch (UnauthorizedAccessException)
        {
            skippedDirectories++;
        }
        catch (IOException)
        {
            skippedDirectories++;
        }

        if (results.Count >= maximumResults || entriesExamined >= maximumEntriesExamined)
            break;

        try
        {
            foreach (var file in Directory.EnumerateFiles(current))
            {
                context.RequestAborted.ThrowIfCancellationRequested();
                if (++entriesExamined > maximumEntriesExamined)
                {
                    truncated = true;
                    break;
                }
                var info = new FileInfo(file);
                if (DjPlayer.SupportedExtensions.Contains(info.Extension) &&
                    info.Name.Contains(searchText, StringComparison.OrdinalIgnoreCase))
                    results.Add(new { type = "file", name = info.Name, path = info.FullName });
                if (results.Count >= maximumResults)
                {
                    truncated = true;
                    break;
                }
            }
        }
        catch (UnauthorizedAccessException)
        {
            skippedDirectories++;
        }
        catch (IOException)
        {
            skippedDirectories++;
        }
    }

    }
    finally
    {
        searchGate.Release();
    }

    if (pending.Count > 0 || directoriesVisited >= maximumDirectories ||
        entriesExamined >= maximumEntriesExamined)
        truncated = true;

    return Results.Json(new
    {
        path = directory,
        query = searchText,
        results,
        truncated,
        skippedDirectories
    });
});

app.MapPost("/api/computer/play", async Task<IResult> (ComputerFileRequest request) =>
{
    string file;
    try
    {
        file = ResolveComputerPath(request.Path);
    }
    catch (ArgumentException exception)
    {
        return Results.BadRequest(new { error = exception.Message });
    }
    catch (IOException exception)
    {
        return Results.BadRequest(new { error = $"La ruta indicada no es válida: {exception.Message}" });
    }

    if (!File.Exists(file))
        return Results.NotFound(new { error = "El archivo ya no existe o Windows no permite acceder a él." });
    if (!DjPlayer.SupportedExtensions.Contains(Path.GetExtension(file)))
        return Results.BadRequest(new { error = "El formato de audio seleccionado no es compatible." });

    return await ExecutePlayer(() => player.PlayFile(file, Path.GetFileName(file)));
});

app.MapPost("/api/media/open", async (WebMediaRequest request) =>
{
    if (!RequestGuard.TryGetWebMediaUri(request.Url, out var uri))
        return Results.BadRequest(new
        {
            error = "Solo se permiten enlaces de YouTube, YouTube Music, Spotify o SoundCloud."
        });

    try
    {
        Process.Start(new ProcessStartInfo(uri.AbsoluteUri) { UseShellExecute = true });
        return Results.Json(await GetFullStateAsync());
    }
    catch (Exception exception)
    {
        Console.Error.WriteLine($"No se pudo abrir el enlace multimedia: {exception.Message}");
        return Results.Problem("Windows no pudo abrir el enlace en el navegador.",
            statusCode: StatusCodes.Status409Conflict);
    }
});
app.MapPost("/api/audio/stream", async Task<IResult> (HttpRequest request) =>
{
    var limit = request.HttpContext.Features.Get<IHttpMaxRequestBodySizeFeature>();
    if (limit is not null)
        limit.MaxRequestBodySize = null;
    try
    {
        await player.PlayPhoneAudioAsync(request.Body, request.HttpContext.RequestAborted);
        return Results.NoContent();
    }
    catch (OperationCanceledException)
    {
        return Results.NoContent();
    }
    catch (InvalidOperationException exception)
    {
        return Results.Conflict(new { error = exception.Message });
    }
    catch (IOException exception)
    {
        Console.Error.WriteLine($"La transmisión de audio del móvil terminó: {exception.Message}");
        return Results.NoContent();
    }
});
app.MapPost("/api/audio/stop", () =>
    ExecutePlayer(player.StopPhoneAudio));

app.Lifetime.ApplicationStopping.Register(player.Dispose);

async Task<object> GetFullStateAsync() =>
    player.GetState(await systemMedia.GetStateAsync(), systemVolume.GetState());

DriveInfo[] GetComputerDrives() =>
    DriveInfo.GetDrives()
        .Where(drive => drive.DriveType is DriveType.Fixed or DriveType.Removable)
        .Where(drive =>
        {
            try
            {
                return drive.IsReady;
            }
            catch (IOException)
            {
                return false;
            }
        })
        .ToArray();

string ResolveComputerPath(string path)
{
    if (string.IsNullOrWhiteSpace(path))
        throw new ArgumentException("Selecciona una unidad o carpeta del PC.");
    var fullPath = Path.GetFullPath(path);
    var root = Path.GetPathRoot(fullPath);
    if (root is null || !GetComputerDrives().Any(drive =>
            string.Equals(drive.RootDirectory.FullName, root, StringComparison.OrdinalIgnoreCase)))
        throw new ArgumentException("Solo se pueden explorar unidades locales disponibles del PC.");
    return fullPath;
}

Console.WriteLine("DJ Remoto — servidor listo.");
Console.WriteLine($"Biblioteca: {tracksDirectory}");
var lanAddresses = GetLanAddresses().ToArray();
foreach (var address in lanAddresses)
    Console.WriteLine($"Conecta el móvil a: https://{address}:8766");
if (lanAddresses.Length == 0)
{
    Console.WriteLine("No se detectó una dirección LAN; conecta el PC a la red y reinicia DJ Remoto.");
}
Console.WriteLine("Usa la misma Wi-Fi y permite el acceso en el firewall solo en redes privadas.");
Console.WriteLine($"HUELLA SHA-256 DEL CERTIFICADO: {ServerCertificate.Fingerprint(certificate)}");
Console.WriteLine($"CÓDIGO DE EMPAREJAMIENTO (solo la primera vez): {pairing.Code}");

app.Lifetime.ApplicationStarted.Register(() =>
{
    if (Environment.GetEnvironmentVariable("DJREMOTO_NO_BROWSER") == "1")
        return;
    try
    {
        Process.Start(new ProcessStartInfo("https://127.0.0.1:8766/")
        {
            UseShellExecute = true
        });
        Console.WriteLine("Se abrió el QR en el navegador.");
    }
    catch (Exception exception)
    {
        Console.Error.WriteLine(
            $"No se pudo abrir el navegador: {exception.Message}. Abre https://127.0.0.1:8766/");
    }
});

app.Run();

async Task<IResult> ExecutePlayer(Action action)
{
    try
    {
        action();
        return Results.Json(await GetFullStateAsync());
    }
    catch (ArgumentException exception)
    {
        return Results.BadRequest(new { error = exception.Message });
    }
    catch (InvalidOperationException exception)
    {
        return Results.Problem(exception.Message, statusCode: StatusCodes.Status409Conflict);
    }
    catch (Exception exception)
    {
        Console.Error.WriteLine($"No se pudo reproducir el audio: {exception.Message}");
        return Results.Json(new { error = "No se pudo reproducir: archivo dañado o salida de audio no disponible." },
            statusCode: StatusCodes.Status409Conflict);
    }
}

async Task<IResult> ExecuteSystemControl(Func<Task<bool>> action)
{
    if (!await action())
    {
        var state = await systemMedia.GetStateAsync();
        var message = state.Available
            ? "La aplicación que reproduce audio no permite esta acción."
            : "No hay una sesión multimedia compatible activa en Windows.";
        return Results.Conflict(new { error = message });
    }

    return Results.Json(await GetFullStateAsync());
}

static IEnumerable<string> GetLanAddresses() =>
    NetworkInterface.GetAllNetworkInterfaces()
        .Where(adapter => adapter.OperationalStatus == OperationalStatus.Up &&
                          adapter.GetIPProperties().GatewayAddresses.Any(gateway =>
                              gateway.Address.AddressFamily == AddressFamily.InterNetwork &&
                              !IPAddress.IsLoopback(gateway.Address) &&
                              !gateway.Address.Equals(IPAddress.Any)))
        .SelectMany(adapter => adapter.GetIPProperties().UnicastAddresses)
        .Where(address => address.Address.AddressFamily == AddressFamily.InterNetwork &&
                          !IPAddress.IsLoopback(address.Address))
        .Select(address => address.Address.ToString())
        .Distinct();

internal sealed record PairRequest(string Code);
internal sealed record TrackIndexRequest(int Index);
internal sealed record PlayRequest(int Index);
internal sealed record SeekRequest(double PositionSeconds);
internal sealed record OutputRequest(int DeviceId);
internal sealed record SystemVolumeRequest(double VolumePercent);
internal sealed record VolumeAdjustmentRequest(double DeltaPercent);
internal sealed record ComputerFileRequest(string Path);
internal sealed record WebMediaRequest(string Url);

internal sealed record PcMediaState(
    bool Available,
    string Source,
    string Title,
    string Artist,
    bool Playing,
    double PositionSeconds,
    double DurationSeconds,
    bool CanSeek)
{
    internal static PcMediaState Unavailable { get; } =
        new(false, "", "", "", false, 0, 0, false);
}

internal sealed class PcMediaController
{
    private readonly GlobalSystemMediaTransportControlsSessionManager? manager;

    private PcMediaController(GlobalSystemMediaTransportControlsSessionManager? manager)
    {
        this.manager = manager;
    }

    internal static async Task<PcMediaController> CreateAsync()
    {
        try
        {
            return new(await GlobalSystemMediaTransportControlsSessionManager.RequestAsync());
        }
        catch (COMException exception)
        {
            Console.Error.WriteLine($"No se pudo conectar con los controles multimedia de Windows: {exception.Message}");
            return new(null);
        }
        catch (UnauthorizedAccessException exception)
        {
            Console.Error.WriteLine($"Windows denegó el acceso a los controles multimedia: {exception.Message}");
            return new(null);
        }
    }

    internal async Task<PcMediaState> GetStateAsync()
    {
        try
        {
            var session = manager?.GetCurrentSession();
            if (session is null)
                return PcMediaState.Unavailable;

            var media = await session.TryGetMediaPropertiesAsync();
            var playback = session.GetPlaybackInfo();
            var timeline = session.GetTimelineProperties();
            var duration = Math.Max(0, (timeline.EndTime - timeline.StartTime).TotalSeconds);
            var position = Math.Clamp(
                (timeline.Position - timeline.StartTime).TotalSeconds,
                0,
                duration);
            return new PcMediaState(
                true,
                GetSourceName(session.SourceAppUserModelId),
                media.Title,
                media.Artist,
                playback.PlaybackStatus == GlobalSystemMediaTransportControlsSessionPlaybackStatus.Playing,
                position,
                duration,
                playback.Controls.IsPlaybackPositionEnabled && duration > 0);
        }
        catch (Exception exception) when (exception is COMException or InvalidOperationException)
        {
            Console.Error.WriteLine($"No se pudo leer la sesión multimedia de Windows: {exception.Message}");
            return PcMediaState.Unavailable;
        }
    }

    internal Task<bool> ToggleAsync() =>
        RunCommandAsync(session => session.TryTogglePlayPauseAsync().AsTask());

    internal Task<bool> SkipNextAsync() =>
        RunCommandAsync(session => session.TrySkipNextAsync().AsTask());

    internal Task<bool> SkipPreviousAsync() =>
        RunCommandAsync(session => session.TrySkipPreviousAsync().AsTask());

    internal Task<bool> SeekAsync(double positionSeconds) =>
        RunCommandAsync(async session =>
        {
            var timeline = session.GetTimelineProperties();
            var duration = Math.Max(0, (timeline.EndTime - timeline.StartTime).TotalSeconds);
            var position = Math.Clamp(positionSeconds, 0, duration);
            var target = timeline.StartTime + TimeSpan.FromSeconds(position);
            return await session.TryChangePlaybackPositionAsync(target.Ticks).AsTask();
        });

    private async Task<bool> RunCommandAsync(
        Func<GlobalSystemMediaTransportControlsSession, Task<bool>> command)
    {
        try
        {
            var session = manager?.GetCurrentSession();
            return session is not null && await command(session);
        }
        catch (COMException exception)
        {
            Console.Error.WriteLine($"No se pudo controlar la sesión multimedia de Windows: {exception.Message}");
            return false;
        }
    }

    private static string GetSourceName(string source)
    {
        if (source.StartsWith("Brave.", StringComparison.OrdinalIgnoreCase))
            return "Brave";
        if (source.StartsWith("Google.Chrome", StringComparison.OrdinalIgnoreCase) ||
            source.StartsWith("Chrome", StringComparison.OrdinalIgnoreCase))
            return "Chrome";
        if (source.StartsWith("Microsoft.MicrosoftEdge", StringComparison.OrdinalIgnoreCase))
            return "Microsoft Edge";
        if (source.StartsWith("Mozilla.Firefox", StringComparison.OrdinalIgnoreCase))
            return "Firefox";
        if (source.StartsWith("SpotifyAB.SpotifyMusic", StringComparison.OrdinalIgnoreCase))
            return "Spotify";

        var separator = source.IndexOf('.');
        return separator > 0 ? source[..separator] : source;
    }
}

internal sealed record SystemVolumeState(bool Available, double VolumePercent)
{
    internal static SystemVolumeState Unavailable { get; } = new(false, 0);
}

internal sealed class SystemVolumeController
{
    private readonly object gate = new();

    internal SystemVolumeState GetState()
    {
        lock (gate)
        {
            try
            {
                using var enumerator = new MMDeviceEnumerator();
                using var device = enumerator.GetDefaultAudioEndpoint(DataFlow.Render, Role.Multimedia);
                return new SystemVolumeState(true,
                    device.AudioEndpointVolume.MasterVolumeLevelScalar * 100);
            }
            catch (COMException exception)
            {
                Console.Error.WriteLine($"No se pudo leer el volumen general de Windows: {exception.Message}");
                return SystemVolumeState.Unavailable;
            }
        }
    }

    internal bool TrySetVolume(double volumePercent)
    {
        lock (gate)
        {
            try
            {
                using var enumerator = new MMDeviceEnumerator();
                using var device = enumerator.GetDefaultAudioEndpoint(DataFlow.Render, Role.Multimedia);
                device.AudioEndpointVolume.MasterVolumeLevelScalar = (float)(volumePercent / 100);
                return true;
            }
            catch (COMException exception)
            {
                Console.Error.WriteLine($"No se pudo cambiar el volumen general de Windows: {exception.Message}");
                return false;
            }
        }
    }

    internal bool TryAdjustVolume(double deltaPercent)
    {
        lock (gate)
        {
            try
            {
                using var enumerator = new MMDeviceEnumerator();
                using var device = enumerator.GetDefaultAudioEndpoint(DataFlow.Render, Role.Multimedia);
                var current = device.AudioEndpointVolume.MasterVolumeLevelScalar;
                var adjusted = Math.Clamp(current + (float)(deltaPercent / 100), 0, 1);
                device.AudioEndpointVolume.MasterVolumeLevelScalar = adjusted;
                return true;
            }
            catch (COMException exception)
            {
                Console.Error.WriteLine($"No se pudo ajustar el volumen general de Windows: {exception.Message}");
                return false;
            }
        }
    }
}

internal sealed class DjPlayer : IDisposable
{
    internal static readonly HashSet<string> SupportedExtensions =
        new(StringComparer.OrdinalIgnoreCase)
        {
            ".mp3", ".wav", ".m4a", ".aac", ".wma", ".flac", ".aif", ".aiff"
        };

    private readonly object gate = new();
    private readonly List<Track> tracks = [];
    private readonly string libraryDirectory;
    private WaveOutEvent? output;
    private WaveStream? reader;
    private int currentIndex = -1;
    private int deviceId = -1;
    private bool paused;
    private bool disposed;
    private bool phoneAudioStreaming;
    private CancellationTokenSource? phoneAudioCancellation;
    private WaveOutEvent? phoneAudioOutput;
    private AudioDevice[] cachedDevices = [];
    private long devicesReadAt;

    internal DjPlayer(string directory)
    {
        libraryDirectory = Path.GetFullPath(directory);
        foreach (var path in Directory.EnumerateFiles(directory)
                     .Where(path => SupportedExtensions.Contains(Path.GetExtension(path)))
                     .OrderBy(File.GetCreationTimeUtc))
            tracks.Add(new Track(path, GetStoredTrackName(path)));
    }

    internal void AddTrack(string path, string name)
    {
        lock (gate)
            tracks.Add(new Track(path, name));
    }

    internal void RemoveTrack(int index)
    {
        lock (gate)
        {
            if (index < 0 || index >= tracks.Count)
                throw new ArgumentException("La pista seleccionada no existe.");

            var removed = tracks[index];
            var wasCurrent = index == currentIndex;
            var wasPlaying = wasCurrent && output?.PlaybackState == PlaybackState.Playing;
            if (wasCurrent)
                StopCurrent();

            tracks.RemoveAt(index);
            if (index < currentIndex)
                currentIndex--;
            if (wasCurrent)
            {
                currentIndex = -1;
                if (tracks.Count > 0)
                    StartTrack(Math.Min(index, tracks.Count - 1), TimeSpan.Zero, wasPlaying);
            }

            TryDeleteLibraryTrack(removed.Path);
        }
    }

    internal void ClearQueue()
    {
        lock (gate)
        {
            StopCurrent();
            currentIndex = -1;
            var libraryTracks = tracks
                .Where(track => IsLibraryTrack(track.Path))
                .Select(track => track.Path)
                .ToArray();
            tracks.Clear();
            foreach (var path in libraryTracks)
                TryDeleteLibraryTrack(path);
        }
    }

    internal void PlayFile(string path, string name)
    {
        lock (gate)
        {
            var index = tracks.FindIndex(track =>
                string.Equals(Path.GetFullPath(track.Path), path, StringComparison.OrdinalIgnoreCase));
            var added = index < 0;
            if (index < 0)
            {
                index = tracks.Count;
                tracks.Add(new Track(path, name));
            }

            try
            {
                StartTrack(index, TimeSpan.Zero, true);
            }
            catch
            {
                if (added)
                    tracks.RemoveAt(index);
                throw;
            }
        }
    }

    internal object GetState(
        PcMediaState? pcMedia = null,
        SystemVolumeState? systemVolume = null)
    {
        lock (gate)
        {
            // Enumerating outputs on every poll is wasteful; they rarely change.
            if (cachedDevices.Length == 0 || Environment.TickCount64 - devicesReadAt > 5000)
            {
                cachedDevices = GetDevices();
                devicesReadAt = Environment.TickCount64;
            }
            var devices = cachedDevices;
            var selected = devices.FirstOrDefault(device => device.Id == deviceId);
            return new
            {
                tracks = tracks.Select((track, index) => new { index, name = track.Name }).ToArray(),
                currentIndex,
                playing = output?.PlaybackState == PlaybackState.Playing,
                phoneAudioStreaming,
                paused,
                positionSeconds = reader?.CurrentTime.TotalSeconds ?? 0,
                durationSeconds = reader?.TotalTime.TotalSeconds ?? 0,
                outputId = deviceId,
                outputName = selected?.Name ?? "Salida predeterminada",
                devices,
                pcMedia = pcMedia ?? PcMediaState.Unavailable,
                systemVolume = systemVolume ?? SystemVolumeState.Unavailable
            };
        }
    }

    internal void Play(int index)
    {
        lock (gate)
        {
            if (index < 0 || index >= tracks.Count)
                throw new ArgumentException("La pista seleccionada no existe.");
            StartTrack(index, TimeSpan.Zero, true);
        }
    }

    internal void Toggle()
    {
        lock (gate)
        {
            if (phoneAudioStreaming)
            {
                StopPhoneAudio();
                return;
            }
            if (reader is null)
            {
                if (tracks.Count == 0)
                    throw new InvalidOperationException("Añade canciones desde el móvil primero.");
                StartTrack(Math.Max(0, currentIndex), TimeSpan.Zero, true);
            }
            else if (output?.PlaybackState == PlaybackState.Playing)
            {
                output.Pause();
                paused = true;
            }
            else if (output?.PlaybackState == PlaybackState.Stopped &&
                     reader.CurrentTime >= reader.TotalTime - TimeSpan.FromMilliseconds(300))
            {
                StartTrack(currentIndex, TimeSpan.Zero, true);
            }
            else
            {
                output!.Play();
                paused = false;
            }
        }
    }

    internal void Skip(int direction)
    {
        lock (gate)
        {
            if (tracks.Count == 0)
                throw new InvalidOperationException("Añade canciones desde el móvil primero.");
            var start = currentIndex < 0 ? 0 : currentIndex;
            var next = (start + direction + tracks.Count) % tracks.Count;
            StartTrack(next, TimeSpan.Zero, true);
        }
    }

    internal void Seek(double positionSeconds)
    {
        lock (gate)
        {
            if (reader is null)
                throw new InvalidOperationException("No hay ninguna canción cargada.");
            if (!double.IsFinite(positionSeconds))
                throw new ArgumentException("La posición indicada no es válida.");
            reader.CurrentTime = TimeSpan.FromSeconds(
                Math.Clamp(positionSeconds, 0, reader.TotalTime.TotalSeconds));
        }
    }

    internal void SetOutput(int selectedDevice)
    {
        lock (gate)
        {
            if (selectedDevice < -1 || selectedDevice >= WaveOut.DeviceCount)
                throw new ArgumentException("La salida de audio seleccionada no está disponible.");
            if (deviceId == selectedDevice)
                return;

            var position = reader?.CurrentTime ?? TimeSpan.Zero;
            var wasPlaying = output?.PlaybackState == PlaybackState.Playing;
            deviceId = selectedDevice;
            if (currentIndex >= 0)
                StartTrack(currentIndex, position, wasPlaying);
        }
    }

    internal async Task PlayPhoneAudioAsync(
        Stream input, CancellationToken requestCancellation)
    {
        CancellationTokenSource source;
        int streamDevice;
        lock (gate)
        {
            if (disposed)
                throw new InvalidOperationException("El reproductor está cerrado.");
            if (phoneAudioStreaming)
                throw new InvalidOperationException(
                    "Ya hay una transmisión de audio del móvil en curso.");
            StopCurrent();
            currentIndex = -1;
            source = new CancellationTokenSource();
            phoneAudioCancellation = source;
            phoneAudioStreaming = true;
            streamDevice = deviceId;
        }

        using var linked = CancellationTokenSource.CreateLinkedTokenSource(
            requestCancellation, source.Token);
        var provider = new BufferedWaveProvider(new WaveFormat(48000, 16, 2))
        {
            BufferDuration = TimeSpan.FromSeconds(2),
            DiscardOnBufferOverflow = true,
            ReadFully = true
        };
        using var phoneOutput = new WaveOutEvent { DeviceNumber = streamDevice };
        try
        {
            phoneOutput.Init(provider);
            lock (gate)
            {
                phoneAudioOutput = phoneOutput;
            }
            phoneOutput.Play();
            var buffer = new byte[16384];
            while (!linked.IsCancellationRequested)
            {
                var count = await input.ReadAsync(buffer, linked.Token);
                if (count == 0)
                    break;
                while (provider.BufferedBytes > provider.BufferLength / 2 &&
                       !linked.IsCancellationRequested)
                    await Task.Delay(10, linked.Token);
                provider.AddSamples(buffer, 0, count);
            }

            while (provider.BufferedBytes > 0 && !linked.IsCancellationRequested)
                await Task.Delay(20, linked.Token);
        }
        finally
        {
            phoneOutput.Stop();
            lock (gate)
            {
                if (ReferenceEquals(phoneAudioOutput, phoneOutput))
                    phoneAudioOutput = null;
                if (ReferenceEquals(phoneAudioCancellation, source))
                {
                    phoneAudioCancellation = null;
                    phoneAudioStreaming = false;
                }
            }
            source.Dispose();
        }
    }

    internal void StopPhoneAudio()
    {
        lock (gate)
        {
            phoneAudioCancellation?.Cancel();
            phoneAudioOutput?.Stop();
        }
    }

    private static AudioDevice[] GetDevices()
    {
        var devices = new List<AudioDevice>
        {
            new(-1, "Salida predeterminada de Windows")
        };
        for (var index = 0; index < WaveOut.DeviceCount; index++)
        {
            var capabilities = WaveOut.GetCapabilities(index);
            devices.Add(new(index, capabilities.ProductName));
        }
        return [.. devices];
    }

    private bool IsLibraryTrack(string path)
    {
        var fullPath = Path.GetFullPath(path);
        var prefix = Path.TrimEndingDirectorySeparator(libraryDirectory) +
                     Path.DirectorySeparatorChar;
        return fullPath.StartsWith(prefix, StringComparison.OrdinalIgnoreCase);
    }

    private void TryDeleteLibraryTrack(string path)
    {
        if (!IsLibraryTrack(path))
            return;
        try
        {
            File.Delete(path);
        }
        catch (Exception exception) when (
            exception is IOException or UnauthorizedAccessException)
        {
            Console.Error.WriteLine(
                $"No se pudo borrar el archivo de la biblioteca: {exception.Message}");
        }
    }

    private static string GetStoredTrackName(string path)
    {
        var name = Path.GetFileNameWithoutExtension(path);
        var separator = name.LastIndexOf('-');
        if (separator >= 0 && Guid.TryParseExact(name[(separator + 1)..], "N", out _))
            name = name[..separator];
        return name + Path.GetExtension(path);
    }

    private void StartTrack(int index, TimeSpan position, bool play)
    {
        StopCurrent();
        var nextReader = OpenReader(tracks[index].Path);
        WaveOutEvent? nextOutput = null;
        try
        {
            nextReader.CurrentTime = TimeSpan.FromSeconds(
                Math.Clamp(position.TotalSeconds, 0, nextReader.TotalTime.TotalSeconds));
            nextOutput = new WaveOutEvent { DeviceNumber = deviceId };
            nextOutput.Init(nextReader);
            nextOutput.PlaybackStopped += OnPlaybackStopped;
            reader = nextReader;
            output = nextOutput;
            currentIndex = index;
            paused = !play;
            if (play)
                nextOutput.Play();
        }
        catch
        {
            output = null;
            reader = null;
            nextOutput?.Dispose();
            nextReader.Dispose();
            throw;
        }
    }

    internal static bool IsPlayable(string path)
    {
        try
        {
            using var stream = OpenReader(path);
            return stream.TotalTime > TimeSpan.Zero;
        }
        catch (Exception exception)
        {
            Console.Error.WriteLine($"Audio rechazado: {exception.Message}");
            return false;
        }
    }

    private static WaveStream OpenReader(string path) =>
        Path.GetExtension(path).ToLowerInvariant() switch
        {
            ".m4a" or ".aac" or ".wma" or ".flac" => new MediaFoundationReader(path),
            _ => new AudioFileReader(path)
        };

    private void OnPlaybackStopped(object? sender, StoppedEventArgs args)
    {
        lock (gate)
        {
            if (disposed || !ReferenceEquals(sender, output) || args.Exception is not null ||
                reader is null || reader.CurrentTime < reader.TotalTime - TimeSpan.FromMilliseconds(300))
                return;

            // This runs on the playback thread: an escaping exception would close the server.
            var start = currentIndex;
            for (var step = 1; step < tracks.Count; step++)
            {
                try
                {
                    StartTrack((start + step) % tracks.Count, TimeSpan.Zero, true);
                    return;
                }
                catch (Exception exception)
                {
                    Console.Error.WriteLine($"Pista omitida: {exception.Message}");
                }
            }
        }
    }

    private void StopCurrent()
    {
        StopPhoneAudio();
        var oldOutput = output;
        var oldReader = reader;
        output = null;
        reader = null;
        paused = false;
        if (oldOutput is not null)
        {
            oldOutput.PlaybackStopped -= OnPlaybackStopped;
            oldOutput.Stop();
            oldOutput.Dispose();
        }
        oldReader?.Dispose();
    }

    public void Dispose()
    {
        lock (gate)
        {
            disposed = true;
            StopCurrent();
        }
    }

    private sealed record Track(string Path, string Name);
    private sealed record AudioDevice(int Id, string Name);
}
