using System.Net;
using System.Net.Sockets;
using System.Security.Cryptography;
using System.Text;

internal enum PairOutcome { Paired, WrongCode, Blocked }

internal sealed class PairingStore
{
    private const int MaximumFailures = 5;
    private static readonly TimeSpan BlockDuration = TimeSpan.FromMinutes(1);

    private readonly object gate = new();
    private readonly string token;
    private string code;
    private int failures;
    private DateTime blockedUntil;

    internal PairingStore(string dataDirectory)
    {
        var path = Path.Combine(dataDirectory, "pairing.token");
        var stored = File.Exists(path) ? File.ReadAllText(path).Trim() : "";
        if (stored.Length != 64 || !stored.All(Uri.IsHexDigit))
        {
            stored = Convert.ToHexString(RandomNumberGenerator.GetBytes(32));
            File.WriteAllText(path, stored);
        }
        token = stored;
        code = NewCode();
    }

    internal string Code
    {
        get { lock (gate) return code; }
    }

    internal bool IsAuthorized(string authorization) =>
        CryptographicOperations.FixedTimeEquals(
            Encoding.UTF8.GetBytes(authorization),
            Encoding.UTF8.GetBytes($"Bearer {token}"));

    // Lets the phone check that a server already knows the token before sending it.
    internal string Prove(string nonce, string endpoint) =>
        Convert.ToHexString(HMACSHA256.HashData(
            Encoding.UTF8.GetBytes(token), Encoding.UTF8.GetBytes($"{nonce}|{endpoint}")));

    internal PairOutcome TryPair(string? candidate, out string issuedToken)
    {
        lock (gate)
        {
            issuedToken = "";
            if (DateTime.UtcNow < blockedUntil)
                return PairOutcome.Blocked;

            var matches = CryptographicOperations.FixedTimeEquals(
                Encoding.UTF8.GetBytes(candidate ?? ""), Encoding.UTF8.GetBytes(code));
            if (!matches)
            {
                if (++failures >= MaximumFailures)
                {
                    failures = 0;
                    blockedUntil = DateTime.UtcNow + BlockDuration;
                    code = NewCode();
                    Console.WriteLine($"Demasiados códigos incorrectos. Nuevo código de emparejamiento: {code}");
                }
                return PairOutcome.WrongCode;
            }

            failures = 0;
            issuedToken = token;
            code = NewCode();
            Console.WriteLine($"Móvil emparejado. Código para emparejar otro: {code}");
            return PairOutcome.Paired;
        }
    }

    private static string NewCode() =>
        RandomNumberGenerator.GetInt32(0, 1_000_000).ToString("D6");
}

internal static class RequestGuard
{
    internal static bool IsLoopback(IPAddress address) =>
        IPAddress.IsLoopback(address.IsIPv4MappedToIPv6 ? address.MapToIPv4() : address);

    internal static bool TryGetWebMediaUri(string? value, out Uri uri)
    {
        uri = null!;
        if (!Uri.TryCreate(value?.Trim(), UriKind.Absolute, out var parsed) ||
            parsed.Scheme is not ("http" or "https") ||
            !string.IsNullOrEmpty(parsed.UserInfo) ||
            (parsed.Port is not 80 and not 443))
            return false;

        var host = parsed.IdnHost.TrimEnd('.');
        var allowed = host.Equals("youtu.be", StringComparison.OrdinalIgnoreCase) ||
                      host.Equals("youtube.com", StringComparison.OrdinalIgnoreCase) ||
                      host.EndsWith(".youtube.com", StringComparison.OrdinalIgnoreCase) ||
                      host.Equals("open.spotify.com", StringComparison.OrdinalIgnoreCase) ||
                      host.Equals("soundcloud.com", StringComparison.OrdinalIgnoreCase) ||
                      host.EndsWith(".soundcloud.com", StringComparison.OrdinalIgnoreCase);
        if (!allowed)
            return false;
        uri = parsed;
        return true;
    }

    internal static bool IsLocalNetwork(IPAddress address)
    {
        if (address.IsIPv4MappedToIPv6)
            address = address.MapToIPv4();
        if (IPAddress.IsLoopback(address))
            return true;
        if (address.AddressFamily != AddressFamily.InterNetwork)
            return false;
        var bytes = address.GetAddressBytes();
        return bytes[0] == 10 ||
               (bytes[0] == 172 && bytes[1] is >= 16 and <= 31) ||
               (bytes[0] == 192 && bytes[1] == 168) ||
               (bytes[0] == 169 && bytes[1] == 254);
    }

    // Rejects DNS rebinding (foreign Host) and requests made by other web pages (foreign Origin).
    internal static bool HasTrustedHeaders(HttpRequest request, IPAddress localAddress)
    {
        var host = request.Host.Host;
        var hostIsTrusted = host == localAddress.MapToIPv4().ToString() ||
                            (host == "localhost" && IPAddress.IsLoopback(localAddress));
        if (!hostIsTrusted)
            return false;
        var origin = request.Headers.Origin.ToString();
        return origin.Length == 0 || origin == $"{request.Scheme}://{request.Host}";
    }
}
