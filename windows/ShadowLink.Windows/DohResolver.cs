using System.Net;
using System.Net.Sockets;
using System.Text.Json;

namespace ShadowLink.Windows;

internal static class DohResolver
{
    private static readonly (string Name, string UrlTemplate)[] Endpoints =
    {
        ("Cloudflare", "https://cloudflare-dns.com/dns-query?name={0}&type=A"),
        ("Google", "https://dns.google/resolve?name={0}&type=A"),
        ("Quad9", "https://dns.quad9.net:5053/dns-query?name={0}&type=A"),
    };

    private static readonly HttpClient DirectClient = CreateClient(null);
    private static readonly HttpClient ProxyClient = CreateClient(new WebProxy(new Uri("socks5://127.0.0.1:1080")));

    private static HttpClient CreateClient(WebProxy? proxy)
    {
        var handler = new SocketsHttpHandler
        {
            Proxy = proxy,
            UseProxy = proxy != null,
            ConnectTimeout = TimeSpan.FromSeconds(4),
            PooledConnectionLifetime = TimeSpan.FromMinutes(2),
            AutomaticDecompression = DecompressionMethods.All,
        };
        return new HttpClient(handler) { Timeout = Timeout.InfiniteTimeSpan };
    }

    private static HttpClient ClientForProxy(int? proxyPort)
    {
        if (proxyPort is int p && p != 1080)
        {
            // Отдельный клиент для нестандартного порта SOCKS.
            var handler = new SocketsHttpHandler
            {
                Proxy = new WebProxy(new Uri($"socks5://127.0.0.1:{p}")),
                UseProxy = true,
                ConnectTimeout = TimeSpan.FromSeconds(4),
            };
            return new HttpClient(handler) { Timeout = Timeout.InfiniteTimeSpan };
        }
        return ProxyClient;
    }

    public static async Task<List<string>> ResolveAsync(
        string host,
        int? proxyPort = null,
        CancellationToken ct = default)
    {
        var client = proxyPort is int ? ClientForProxy(proxyPort) : DirectClient;
        bool ownsClient = proxyPort is int p2 && p2 != 1080;
        try
        {
            // Опроса всех DoH-эндпоинтов параллельно: берём первый успешный ответ,
            // чтобы заблокированный провайдер не растягивал резолв на десятки секунд.
            var tasks = Endpoints
                .Select(ep => TryEndpointAsync(client, ep.UrlTemplate, host, ct))
                .ToList();
            while (tasks.Count > 0)
            {
                var finished = await Task.WhenAny(tasks).ConfigureAwait(false);
                tasks.Remove(finished);
                List<string> ips;
                try { ips = await finished.ConfigureAwait(false); }
                catch (OperationCanceledException) when (ct.IsCancellationRequested) { throw; }
                catch { ips = new List<string>(); }
                if (ips.Count > 0) return ips;
            }
            return new List<string>();
        }
        finally
        {
            if (ownsClient) client.Dispose();
        }
    }

    private static async Task<List<string>> TryEndpointAsync(
        HttpClient client, string template, string host, CancellationToken ct)
    {
        var results = new List<string>();
        var seen = new HashSet<string>(StringComparer.Ordinal);
        var url = string.Format(template, Uri.EscapeDataString(host));
        using var req = new HttpRequestMessage(HttpMethod.Get, url);
        req.Headers.TryAddWithoutValidation("accept", "application/dns-json");
        req.Headers.TryAddWithoutValidation("User-Agent", "ShadowLink/0.1");
        using var timeout = CancellationTokenSource.CreateLinkedTokenSource(ct);
        timeout.CancelAfter(3500);
        try
        {
            using var resp = await client.SendAsync(req, HttpCompletionOption.ResponseHeadersRead, timeout.Token)
                .ConfigureAwait(false);
            if (!resp.IsSuccessStatusCode) return results;
            await using var stream = await resp.Content.ReadAsStreamAsync(timeout.Token).ConfigureAwait(false);
            using var doc = await JsonDocument.ParseAsync(stream, cancellationToken: timeout.Token).ConfigureAwait(false);
            if (!doc.RootElement.TryGetProperty("Answer", out var answers) ||
                answers.ValueKind != JsonValueKind.Array)
                return results;
            foreach (var ans in answers.EnumerateArray())
            {
                if (!ans.TryGetProperty("type", out var typeEl) || typeEl.GetInt32() != 1) continue;
                if (!ans.TryGetProperty("data", out var dataEl)) continue;
                var ip = dataEl.GetString();
                if (IsIpv4(ip) && seen.Add(ip!)) results.Add(ip!);
            }
        }
        catch (OperationCanceledException) when (!ct.IsCancellationRequested) { }
        catch (HttpRequestException) { }
        catch (IOException) { }
        catch (JsonException) { }
        return results;
    }

    public static async Task<List<string>> ResolveWithSystemDnsAsync(string host, CancellationToken ct)
    {
        try
        {
            var addresses = await Dns.GetHostAddressesAsync(host, ct).ConfigureAwait(false);
            return addresses.Where(a => a.AddressFamily == AddressFamily.InterNetwork)
                .Select(a => a.ToString()).Distinct().ToList();
        }
        catch
        {
            return new List<string>();
        }
    }

    public static bool IsIpv4(string? s) =>
        !string.IsNullOrWhiteSpace(s) && IPAddress.TryParse(s, out var ip) &&
        ip.AddressFamily == AddressFamily.InterNetwork;

    public static bool IsIpLiteral(string host) =>
        IPAddress.TryParse(host.Trim('[', ']'), out _);

    /// <summary>
    /// Хосты GGC/видео YouTube: для них нельзя брать ответ из системного DNS как fallback —
    /// у провайдера он подменяется (64.233.16x.198), и такой IP в host-map только вредит.
    /// </summary>
    public static bool IsGoogleVideoHost(string host)
    {
        host = host.Trim().TrimEnd('.').ToLowerInvariant();
        return host == "googlevideo.com" ||
               host.EndsWith(".googlevideo.com", StringComparison.Ordinal) ||
               host.EndsWith(".c.youtube.com", StringComparison.Ordinal);
    }

    /// <summary>
    /// Резолвит набор доменов через DoH (с фолбэком на системный DNS) и пишет host-map
    /// в формате "host ip" (по строке на IP), который понимает --host-map в ciadpi.
    /// </summary>
    public static async Task<(int resolved, int total)> BuildHostMapAsync(
        IEnumerable<string> rawHosts,
        string outputPath,
        IProgress<(int done, int total)>? progress = null,
        int? proxyPort = null,
        bool systemDnsFallback = true,
        CancellationToken ct = default)
    {
        var hosts = rawHosts
            .Select(StrategyLibrary.ExtractSiteHost)
            .Where(h => h.Length > 0 && !IsIpLiteral(h))
            .Distinct(StringComparer.OrdinalIgnoreCase)
            .ToList();
        if (hosts.Count == 0)
        {
            try { File.WriteAllText(outputPath, ""); } catch { }
            return (0, 0);
        }

        var map = new System.Collections.Concurrent.ConcurrentDictionary<string, List<string>>(
            StringComparer.OrdinalIgnoreCase);
        int done = 0;
        using var sem = new SemaphoreSlim(12);
        var tasks = hosts.Select(async h =>
        {
            await sem.WaitAsync(ct).ConfigureAwait(false);
            try
            {
                var ips = await ResolveAsync(h, proxyPort, ct).ConfigureAwait(false);
                if (ips.Count == 0 && systemDnsFallback && !IsGoogleVideoHost(h))
                    ips = await ResolveWithSystemDnsAsync(h, ct).ConfigureAwait(false);
                if (ips.Count > 0) map[h] = ips;
            }
            finally
            {
                sem.Release();
                int d = Interlocked.Increment(ref done);
                progress?.Report((d, hosts.Count));
            }
        }).ToList();
        await Task.WhenAll(tasks).ConfigureAwait(false);

        var lines = new List<string>();
        foreach (var kv in map.OrderBy(k => k.Key, StringComparer.OrdinalIgnoreCase))
        {
            foreach (var ip in kv.Value) lines.Add($"{kv.Key} {ip}");
        }
        Directory.CreateDirectory(Path.GetDirectoryName(outputPath)!);
        var tmp = outputPath + ".tmp";
        await File.WriteAllLinesAsync(tmp, lines, ct).ConfigureAwait(false);
        File.Move(tmp, outputPath, overwrite: true);
        return (map.Count, hosts.Count);
    }
}
