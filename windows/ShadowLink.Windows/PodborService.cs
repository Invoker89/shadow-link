using System.Diagnostics;
using System.Net;
using System.Net.Http.Headers;
using System.Net.Sockets;
using System.Text;
using System.Text.Json;
using System.Text.RegularExpressions;

namespace ShadowLink.Windows;

internal sealed record PodborResult(
    StrategyEntry Entry,
    bool ApiOk,
    bool YoutubeOk,
    bool VideoOk,
    long VideoKbps,
    long VideoBytes,
    long Score,
    string Detail);

internal static class PodborService
{
    private const string PlayerApiUrl =
        "https://youtubei.googleapis.com/youtubei/v1/player?key=AIzaSyAO_FJ2SlqU8Q4STEHLGCilw_Y9_11qcW8&prettyPrint=false";
    private const string RedirectorUrl = "https://redirector.googlevideo.com/report_mapping?di=no";
    private const string YoutubeUrl = "https://www.youtube.com/";
    private const string VideoId = "aqz-KE-bpKQ";
    private const string BrowserUa =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0 Safari/537.36";

    private sealed record PlayerClient(
        string Name, string Version, string ClientId, string UserAgent, Dictionary<string, object> Extra);

    private static readonly PlayerClient[] Clients =
    {
        new("VISIONOS", "1.02", "101",
            "Mozilla/5.0 (Macintosh; Intel Mac OS X 15_7_3) AppleWebKit/605.1.15 (KHTML, like Gecko) Version/26.0 Safari/605.1.15",
            new() { ["deviceMake"] = "Apple", ["deviceModel"] = "RealityDevice17,1", ["osName"] = "visionOS", ["osVersion"] = "26.5.23O471" }),
        new("TVHTML5", "5.20260707", "7",
            "Mozilla/5.0 (SMART-TV; Linux; Tizen 2.4.0) AppleWebKit/538.1 (KHTML, like Gecko) Version/2.4.0 TV Safari/538.1",
            new() { ["deviceMake"] = "Samsung", ["deviceModel"] = "UKS9800", ["osName"] = "Tizen", ["osVersion"] = "2.4.0" }),
        new("IOS_PRODUCER", "0.147.945", "92",
            "com.google.ios.youtubeproducer/0.147.945 (iPhone16,2; U; CPU iOS 18_3_2 like Mac OS X;)",
            new() { ["deviceMake"] = "Apple", ["deviceModel"] = "iPhone16,2", ["osName"] = "iPhone", ["osVersion"] = "18.3.2.22D82" }),
        new("ANDROID_VR", "1.60.19", "28",
            "com.google.android.apps.youtube.vr.oculus/1.60.19 (Linux; U; Android 12; en_US; Quest 3 Build/SQ3A.220605.009.A1) gzip",
            new() { ["androidSdkVersion"] = 32, ["deviceMake"] = "Oculus", ["deviceModel"] = "Quest 3", ["osName"] = "Android", ["osVersion"] = "12" }),
    };

    public static int FindFreeTcpPort()
    {
        var l = new TcpListener(IPAddress.Loopback, 0);
        l.Start();
        int port = ((IPEndPoint)l.LocalEndpoint).Port;
        l.Stop();
        return port;
    }

    public static HttpClient CreateProxyClient(int socksPort)
    {
        var handler = new SocketsHttpHandler
        {
            Proxy = new WebProxy(new Uri($"socks5://127.0.0.1:{socksPort}")),
            UseProxy = true,
            ConnectTimeout = TimeSpan.FromSeconds(5),
            PooledConnectionLifetime = TimeSpan.FromMilliseconds(100),
            PooledConnectionIdleTimeout = TimeSpan.FromMilliseconds(100),
            AllowAutoRedirect = true,
            AutomaticDecompression = DecompressionMethods.GZip | DecompressionMethods.Deflate | DecompressionMethods.Brotli,
        };
        return new HttpClient(handler) { Timeout = Timeout.InfiniteTimeSpan };
    }

    public static async Task RunAsync(
        IReadOnlyList<StrategyEntry> strategies,
        string sni,
        bool discoverDynamicGgc,
        IProgress<(int done, int total)>? progress,
        Action<StrategyEntry, string>? onStrategyStarted,
        Action<PodborResult>? onResult,
        Action<string>? log,
        CancellationToken ct)
    {
        if (strategies.Count == 0)
        {
            log?.Invoke("Подбор: не выбрано ни одной стратегии.");
            return;
        }

        AppPaths.EnsureDirectories();
        var hostMapPath = Path.Combine(AppPaths.DataDir, "podbor-hostmap.txt");
        var hosts = new List<string>
        {
            "www.youtube.com", "youtubei.googleapis.com", "redirector.googlevideo.com",
            "i.ytimg.com", "www.google.com", "googlevideo.com",
        };
        log?.Invoke($"Подбор: резолвлю {hosts.Count} хостов через DoH для host-map…");
        var (resolved, totalHosts) = await DohResolver.BuildHostMapAsync(hosts, hostMapPath, null, null, true, ct)
            .ConfigureAwait(false);
        log?.Invoke($"Подбор: host-map готов ({resolved}/{totalHosts} хостов). Стратегий: {strategies.Count}.");
        var extraHosts = new HashSet<string>(hosts, StringComparer.OrdinalIgnoreCase)
        {
            "googlevideo.com", "redirector.googlevideo.com",
        };

        int done = 0;
        for (int i = 0; i < strategies.Count; i++)
        {
            ct.ThrowIfCancellationRequested();
            var entry = strategies[i];
            onStrategyStarted?.Invoke(entry, $"[{i + 1}/{strategies.Count}] {entry.PackTitle} #{entry.Index + 1}: проверяю…");
            PodborResult result;
            try
            {
                result = await TestStrategyAsync(entry, sni, hostMapPath, discoverDynamicGgc, extraHosts, log, ct)
                    .ConfigureAwait(false);
            }
            catch (OperationCanceledException) when (ct.IsCancellationRequested)
            {
                throw;
            }
            catch (Exception ex)
            {
                log?.Invoke($"Ошибка стратегии {entry.PackTitle} #{entry.Index + 1}: {ex.Message}");
                result = new PodborResult(entry, false, false, false, 0, 0, 0, ex.Message);
            }
            done++;
            progress?.Report((done, strategies.Count));
            onResult?.Invoke(result);
        }
        log?.Invoke("Подбор завершён. Можно применить лучшую стратегию.");
    }

    private static async Task<PodborResult> TestStrategyAsync(
        StrategyEntry entry,
        string sni,
        string hostMapPath,
        bool discoverDynamicGgc,
        HashSet<string> extraHosts,
        Action<string>? log,
        CancellationToken ct)
    {
        int port = FindFreeTcpPort();
        var expanded = StrategyLibrary.ExpandCommand(entry.Command, sni);
        var args = StrategyLibrary.BuildEngineArgs(expanded, "127.0.0.1", port, hostMapPath, addDebug: false);
        var engine = new CiadpiEngine();
        var detail = new List<string>();
        try
        {
            await engine.StartAsync(AppPaths.EnginePath, args, AppPaths.BaseDir, null, port, 6000, ct)
                .ConfigureAwait(false);
            using var client = CreateProxyClient(port);

            bool youtubeOk = false;
            long youtubeBytes = 0;
            try
            {
                var page = await ProbePageAsync(client, YoutubeUrl, 8000, 8 * 1024 * 1024, ct).ConfigureAwait(false);
                youtubeOk = page.ok;
                youtubeBytes = page.bytes;
                detail.Add(page.ok ? $"YT {page.bytes / 1024}KB/{page.ms}ms" : $"YT {page.error}");
            }
            catch (OperationCanceledException) when (ct.IsCancellationRequested)
            {
                throw;
            }
            catch (Exception)
            {
                detail.Add("YT net");
            }

            bool apiOk = false;
            var videoUrls = new List<string>();
            string videoUa = Clients[0].UserAgent;
            try
            {
                var player = await ProbePlayerAsync(client, VideoId, ct).ConfigureAwait(false);
                apiOk = player.ok;
                videoUrls = player.urls;
                if (player.ok) videoUa = player.userAgent;
                detail.Add(player.ok ? $"API OK ({player.urls.Count} URL)" : $"API {player.detail}");
            }
            catch (OperationCanceledException) when (ct.IsCancellationRequested)
            {
                throw;
            }
            catch (Exception)
            {
                detail.Add("API net");
            }

            if (discoverDynamicGgc)
            {
                try
                {
                    var ggc = await DiscoverGgcHostAsync(client, ct).ConfigureAwait(false);
                    if (!string.IsNullOrEmpty(ggc))
                    {
                        await EnsureHostInMapAsync(hostMapPath, ggc, extraHosts, ct).ConfigureAwait(false);
                        // Проверяем доступность динамического GGC-хоста (TLS-хендшейк через выбранную стратегию).
                        var ggcReach = await ProbeAnyHttpAsync(client, "https://" + ggc + "/", 3500, ct).ConfigureAwait(false);
                        detail.Add(ggcReach ? $"GGC {ggc}" : $"GGC {ggc} недоступен");
                    }
                }
                catch (OperationCanceledException) when (ct.IsCancellationRequested)
                {
                    throw;
                }
                catch (Exception)
                {
                    detail.Add("GGC net");
                }
            }

            bool videoOk = false;
            long videoKbps = 0;
            long videoBytes = 0;
            if (videoUrls.Count > 0)
            {
                var sw = Stopwatch.StartNew();
                int tried = 0;
                string lastVideoError = "";
                foreach (var rawUrl in videoUrls)
                {
                    if (ct.IsCancellationRequested) throw new OperationCanceledException(ct);
                    if (sw.ElapsedMilliseconds > 14000 || tried >= 4) break;
                    tried++;
                    string url = rawUrl.Contains("range=", StringComparison.Ordinal)
                        ? rawUrl
                        : rawUrl + "&range=0-524287";
                    string vidHost = "";
                    try { vidHost = new Uri(rawUrl).Host; } catch { }
                    if (vidHost.Length > 0)
                        await EnsureHostInMapAsync(hostMapPath, vidHost, extraHosts, ct).ConfigureAwait(false);
                    var v = await ProbeStreamAsync(client, url, videoUa, 512 * 1024, 6000, 128 * 1024, 24, 13000, ct)
                        .ConfigureAwait(false);
                    if (v.bytes > videoBytes)
                    {
                        videoBytes = v.bytes;
                        videoKbps = v.kbps;
                    }
                    if (v.ok)
                    {
                        videoOk = true;
                        videoBytes = v.bytes;
                        videoKbps = v.kbps;
                        break;
                    }
                    if (!string.IsNullOrEmpty(v.error)) lastVideoError = v.error;
                }
                detail.Add(videoOk
                    ? $"Video OK {videoBytes / 1024}KB {videoKbps}КБ/с"
                    : $"Video fail {videoBytes / 1024}KB" + (lastVideoError.Length > 0 ? $" ({lastVideoError})" : ""));
            }
            else
            {
                detail.Add("Video skip");
            }

            long score = (videoOk ? 1_000_000_000L : 0) +
                         (apiOk ? 100_000_000L : 0) +
                         (youtubeOk ? 10_000_000L : 0) +
                         Math.Min(videoKbps, 9_000_000L);
            int passed = (apiOk ? 1 : 0) + (youtubeOk ? 1 : 0);
            if (!videoOk && passed == 0) score = 0;
            return new PodborResult(entry, apiOk, youtubeOk, videoOk, videoKbps, videoBytes, score,
                string.Join("; ", detail));
        }
        finally
        {
            engine.Stop();
            engine.Dispose();
        }
    }

    private static async Task<(bool ok, long bytes, long ms, string error)> ProbePageAsync(
        HttpClient client, string url, int timeoutMs, int maxBytes, CancellationToken ct)
    {
        var sw = Stopwatch.StartNew();
        using var cts = CancellationTokenSource.CreateLinkedTokenSource(ct);
        cts.CancelAfter(timeoutMs);
        try
        {
            using var req = new HttpRequestMessage(HttpMethod.Get, url);
            req.Headers.TryAddWithoutValidation("User-Agent", BrowserUa);
            req.Headers.TryAddWithoutValidation("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8");
            req.Headers.TryAddWithoutValidation("Accept-Language", "en-US,en;q=0.9");
            using var resp = await client.SendAsync(req, HttpCompletionOption.ResponseHeadersRead, cts.Token).ConfigureAwait(false);
            int code = (int)resp.StatusCode;
            if (code is < 200 or > 299) return (false, 0, sw.ElapsedMilliseconds, $"HTTP {code}");
            long declared = resp.Content.Headers.ContentLength ?? -1;
            await using var stream = await resp.Content.ReadAsStreamAsync(cts.Token).ConfigureAwait(false);
            var buf = new byte[16384];
            long total = 0;
            while (total < maxBytes)
            {
                int n = await stream.ReadAsync(buf, cts.Token).ConfigureAwait(false);
                if (n <= 0) break;
                total += n;
            }
            long ms = Math.Max(1, sw.ElapsedMilliseconds);
            bool ok = declared > 0 ? total >= declared : total >= 1024;
            return (ok, total, ms, ok ? "" : $"неполный ответ {total}/{declared}");
        }
        catch (OperationCanceledException) when (!ct.IsCancellationRequested)
        {
            return (false, 0, sw.ElapsedMilliseconds, "таймаут");
        }
        catch (Exception ex) when (ex is not OperationCanceledException)
        {
            return (false, 0, sw.ElapsedMilliseconds, "сеть: " + ex.GetType().Name);
        }
    }

    private static async Task<bool> ProbeAnyHttpAsync(HttpClient client, string url, int timeoutMs, CancellationToken ct)
    {
        using var cts = CancellationTokenSource.CreateLinkedTokenSource(ct);
        cts.CancelAfter(timeoutMs);
        try
        {
            using var req = new HttpRequestMessage(HttpMethod.Get, url);
            req.Headers.TryAddWithoutValidation("User-Agent", BrowserUa);
            using var resp = await client.SendAsync(req, HttpCompletionOption.ResponseHeadersRead, cts.Token).ConfigureAwait(false);
            return (int)resp.StatusCode is >= 200 and < 500;
        }
        catch (OperationCanceledException) when (!ct.IsCancellationRequested) { return false; }
        catch { return false; }
    }

    private static async Task<string> DiscoverGgcHostAsync(HttpClient client, CancellationToken ct)
    {
        using var cts = CancellationTokenSource.CreateLinkedTokenSource(ct);
        cts.CancelAfter(3500);
        try
        {
            using var req = new HttpRequestMessage(HttpMethod.Get, RedirectorUrl);
            req.Headers.TryAddWithoutValidation("User-Agent", BrowserUa);
            using var resp = await client.SendAsync(req, HttpCompletionOption.ResponseHeadersRead, cts.Token).ConfigureAwait(false);
            if (!resp.IsSuccessStatusCode) return "";
            var body = await resp.Content.ReadAsStringAsync(cts.Token).ConfigureAwait(false);
            var m = Regex.Match(body, @"sn-[a-z0-9]+(?:-[a-z0-9]+)*", RegexOptions.IgnoreCase);
            if (!m.Success) return "";
            return "rr1---" + m.Value.ToLowerInvariant() + ".googlevideo.com";
        }
        catch (OperationCanceledException) when (!ct.IsCancellationRequested)
        {
            // Таймаут redirector — не отменяем весь «Подбор», просто идём дальше без GGC-хоста.
            return "";
        }
        catch (Exception) when (!ct.IsCancellationRequested)
        {
            return "";
        }
    }

    private static async Task<(bool ok, List<string> urls, string userAgent, string detail)> ProbePlayerAsync(
        HttpClient client, string videoId, CancellationToken ct)
    {
        var tasks = Clients.Select(c => TryPlayerClientAsync(client, c, videoId, ct)).ToList();
        var results = await Task.WhenAll(tasks).ConfigureAwait(false);
        var details = new List<string>();
        foreach (var r in results)
        {
            details.Add($"{r.client.Name}:{r.detail}");
            if (r.ok && r.urls.Count > 0)
            {
                return (true, r.urls, r.client.UserAgent, r.detail);
            }
        }
        // Валидный ответ API без ссылок (например, требуется PO Token) всё равно означает,
        // что youtubei.googleapis.com доступен; но видео проверить нельзя.
        var reachable = results.FirstOrDefault(r => r.httpOk);
        if (reachable.httpOk)
            return (false, new List<string>(), reachable.client.UserAgent, string.Join(", ", details));
        return (false, new List<string>(), Clients[0].UserAgent, string.Join(", ", details));
    }

    private static async Task<(PlayerClient client, bool ok, bool httpOk, List<string> urls, string detail)> TryPlayerClientAsync(
        HttpClient client, PlayerClient pc, string videoId, CancellationToken ct)
    {
        using var cts = CancellationTokenSource.CreateLinkedTokenSource(ct);
        cts.CancelAfter(6500);
        try
        {
            var clientObj = new Dictionary<string, object?>
            {
                ["clientName"] = pc.Name,
                ["clientVersion"] = pc.Version,
                ["hl"] = "en",
                ["gl"] = "US",
                ["userAgent"] = pc.UserAgent,
            };
            foreach (var kv in pc.Extra) clientObj[kv.Key] = kv.Value;
            var payload = new Dictionary<string, object?>
            {
                ["context"] = new Dictionary<string, object?> { ["client"] = clientObj },
                ["videoId"] = videoId,
                ["contentCheckOk"] = true,
                ["racyCheckOk"] = true,
            };
            var json = JsonSerializer.Serialize(payload);
            using var req = new HttpRequestMessage(HttpMethod.Post, PlayerApiUrl)
            {
                Content = new StringContent(json, Encoding.UTF8, "application/json"),
            };
            req.Headers.TryAddWithoutValidation("Accept", "application/json");
            req.Headers.TryAddWithoutValidation("User-Agent", pc.UserAgent);
            req.Headers.TryAddWithoutValidation("X-YouTube-Client-Name", pc.ClientId);
            req.Headers.TryAddWithoutValidation("X-YouTube-Client-Version", pc.Version);
            req.Headers.TryAddWithoutValidation("Origin", "https://www.youtube.com");
            using var resp = await client.SendAsync(req, HttpCompletionOption.ResponseHeadersRead, cts.Token).ConfigureAwait(false);
            int code = (int)resp.StatusCode;
            if (code is < 200 or > 299) return (pc, false, false, new List<string>(), $"HTTP {code}");
            var body = await resp.Content.ReadAsStringAsync(cts.Token).ConfigureAwait(false);
            using var doc = JsonDocument.Parse(body);
            var root = doc.RootElement;
            string status = "";
            if (root.TryGetProperty("playabilityStatus", out var pl) &&
                pl.TryGetProperty("status", out var st) && st.ValueKind == JsonValueKind.String)
                status = st.GetString() ?? "";
            if (status.Length > 0 && status != "OK")
                return (pc, false, true, new List<string>(), $"status={status}");
            if (!root.TryGetProperty("streamingData", out var streaming) || streaming.ValueKind != JsonValueKind.Object)
                return (pc, false, true, new List<string>(), "no_streamingData");
            var urls = new List<string>();
            AddVideoUrls(streaming, "formats", urls);
            AddVideoUrls(streaming, "adaptiveFormats", urls);
            return (pc, urls.Count > 0, true, urls, urls.Count > 0 ? $"ok({urls.Count})" : "no_urls");
        }
        catch (OperationCanceledException) when (!ct.IsCancellationRequested)
        {
            return (pc, false, false, new List<string>(), "timeout");
        }
        catch (Exception ex) when (ex is not OperationCanceledException)
        {
            return (pc, false, false, new List<string>(), ex.GetType().Name);
        }
    }

    private static void AddVideoUrls(JsonElement streaming, string arrayName, List<string> urls)
    {
        if (!streaming.TryGetProperty(arrayName, out var arr) || arr.ValueKind != JsonValueKind.Array) return;
        foreach (var fmt in arr.EnumerateArray())
        {
            if (!fmt.TryGetProperty("mimeType", out var mimeEl)) continue;
            var mime = mimeEl.GetString() ?? "";
            if (!mime.StartsWith("video/", StringComparison.OrdinalIgnoreCase)) continue;
            if (!fmt.TryGetProperty("url", out var urlEl)) continue;
            var url = urlEl.GetString();
            if (string.IsNullOrWhiteSpace(url) || !url.StartsWith("http", StringComparison.OrdinalIgnoreCase)) continue;
            if (!urls.Contains(url)) urls.Add(url);
            if (urls.Count >= 8) return;
        }
    }

    private static readonly object HostMapAppendLock = new();

    /// <summary>
    /// Добавляет в host-map IP-адреса хоста (например, реального GGC-узла из videoplayback URL),
    /// чтобы ciadpi не зависел от системного DNS. host_map_lookup читает файл при каждом
    /// подключении, поэтому перезапуск движка не нужен.
    /// </summary>
    private static async Task EnsureHostInMapAsync(
        string hostMapPath, string rawHost, HashSet<string> knownHosts, CancellationToken ct)
    {
        var host = StrategyLibrary.ExtractSiteHost(rawHost);
        if (host.Length == 0 || DohResolver.IsIpLiteral(host)) return;
        lock (HostMapAppendLock)
        {
            if (!knownHosts.Add(host)) return;
        }
        List<string> ips;
        try
        {
            ips = await DohResolver.ResolveAsync(host, null, ct).ConfigureAwait(false);
            if (ips.Count == 0)
                ips = await DohResolver.ResolveWithSystemDnsAsync(host, ct).ConfigureAwait(false);
        }
        catch (OperationCanceledException)
        {
            lock (HostMapAppendLock) knownHosts.Remove(host);
            throw;
        }
        catch
        {
            lock (HostMapAppendLock) knownHosts.Remove(host);
            return;
        }
        if (ips.Count == 0) return;
        try
        {
            var lines = ips.Select(ip => $"{host} {ip}").ToArray();
            lock (HostMapAppendLock) File.AppendAllLines(hostMapPath, lines);
        }
        catch { }
    }

    private static async Task<(bool ok, long bytes, long kbps, string error)> ProbeStreamAsync(
        HttpClient client, string url, string userAgent, int maxBytes, int timeoutMs,
        int minOkBytes, long minOkKbps, long budgetMs, CancellationToken ct)
    {
        var sw = Stopwatch.StartNew();
        using var cts = CancellationTokenSource.CreateLinkedTokenSource(ct);
        cts.CancelAfter(Math.Min(timeoutMs, (int)Math.Max(1500, budgetMs)));
        long total = 0;
        try
        {
            using var req = new HttpRequestMessage(HttpMethod.Get, url);
            req.Headers.TryAddWithoutValidation("User-Agent", userAgent);
            req.Headers.TryAddWithoutValidation("Range", $"bytes=0-{maxBytes - 1}");
            req.Headers.TryAddWithoutValidation("Connection", "close");
            using var resp = await client.SendAsync(req, HttpCompletionOption.ResponseHeadersRead, cts.Token).ConfigureAwait(false);
            int code = (int)resp.StatusCode;
            if (code is < 200 or > 299) return (false, 0, 0, $"HTTP {code}");
            await using var stream = await resp.Content.ReadAsStreamAsync(cts.Token).ConfigureAwait(false);
            var buf = new byte[16384];
            while (total < maxBytes)
            {
                int n = await stream.ReadAsync(buf, cts.Token).ConfigureAwait(false);
                if (n <= 0) break;
                total += n;
            }
            long ms = Math.Max(1, sw.ElapsedMilliseconds);
            long kbps = total * 1000L / ms / 1024L;
            bool ok = total >= minOkBytes && kbps >= minOkKbps;
            return (ok, total, kbps, ok ? "" : $"мало данных {total / 1024}KB {kbps}КБ/с");
        }
        catch (OperationCanceledException) when (!ct.IsCancellationRequested)
        {
            return (false, total, 0, total > 0 ? $"таймаут {total / 1024}KB" : "таймаут");
        }
        catch (Exception ex) when (ex is not OperationCanceledException)
        {
            long ms = Math.Max(1, sw.ElapsedMilliseconds);
            return (false, total, total > 0 ? total * 1000L / ms / 1024L : 0, ex.GetType().Name);
        }
    }
}
