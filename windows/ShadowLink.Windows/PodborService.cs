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
    int HostsOk,
    int HostsTested,
    int HostsStable,
    long VideoKbps,
    long VideoBytes,
    long Score,
    string Detail);

internal sealed record CanaryProbeResult(bool Ok, bool ApiOk, bool VideoOk, long Kbps, string Detail);

internal static class PodborService
{
    private const string PlayerApiUrl =
        "https://youtubei.googleapis.com/youtubei/v1/player?key=AIzaSyAO_FJ2SlqU8Q4STEHLGCilw_Y9_11qcW8&prettyPrint=false";
    private const string RedirectorUrl = "https://redirector.googlevideo.com/report_mapping?di=no";
    private const string YoutubeUrl = "https://www.youtube.com/";
    // Разные videoId дают URLs на разные GGC-хосты. Берём выборку и с рабочих кластеров
    // (i5h7lnl6, h0jelne6/7 — Shorts, i5h7lner/i5heen7s), и с заблокированных у провайдера
    // (2oi5h5-*), чтобы оценка стратегии отражала реальные видео/Shorts, а не один узел.
    private static readonly string[] VideoIds =
    {
        "jNQXAC9IVRw", // sn-i5h7lnl6
        "7xpppXTU9R4", // sn-h0jelne6 (Shorts)
        "W4AsghiVyik", // sn-h0jelne7
        "S-NDSnqxYRE", // sn-i5h7lner / sn-i5heen7s
        "aqz-KE-bpKQ", // sn-2oi5h5-5j (недоступен)
        "M7lc1UVf-VE", // sn-2oi5h5-54 (недоступен)
    };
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
        try
        {
            string baseline = await BaselineProbeAsync(ct).ConfigureAwait(false);
            log?.Invoke("Подбор: baseline без DPI: " + baseline);
        }
        catch (OperationCanceledException) when (ct.IsCancellationRequested) { throw; }
        catch { }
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
                result = new PodborResult(entry, false, false, false, 0, 0, 0, 0, 0, 0, ex.Message);
            }
            done++;
            progress?.Report((done, strategies.Count));
            onResult?.Invoke(result);
            string hostSummary = result.HostsTested > 0
                ? $"хосты {result.HostsOk}/{result.HostsTested} ({(result.VideoOk ? "все доступны" : result.HostsOk > 0 ? "часть недоступна" : "все недоступны")})"
                : "видео не проверено";
            log?.Invoke($"{entry.PackTitle} #{entry.Index + 1}: {hostSummary}, API {(result.ApiOk ? "OK" : "fail")}, YouTube {(result.YoutubeOk ? "OK" : "fail")}.");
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
        var ggcDetails = new List<string>();
        string ytDetail = "";
        try
        {
            var probeLog = Environment.GetEnvironmentVariable("SHADOW_LINK_PODBOR_LOG");
            await engine.StartAsync(AppPaths.EnginePath, args, AppPaths.BaseDir,
                    string.IsNullOrWhiteSpace(probeLog) ? null : probeLog, port, 6000, ct)
                .ConfigureAwait(false);
            using var client = CreateProxyClient(port);

            bool youtubeOk = false;
            long youtubeBytes = 0;
            try
            {
                var page = await ProbePageAsync(client, YoutubeUrl, 6000, 8 * 1024 * 1024, ct).ConfigureAwait(false);
                youtubeOk = page.ok;
                youtubeBytes = page.bytes;
                ytDetail = page.ok ? $"YT {page.bytes / 1024}KB/{page.ms}ms" : $"YT {page.error}";
            }
            catch (OperationCanceledException) when (ct.IsCancellationRequested)
            {
                throw;
            }
            catch (Exception)
            {
                ytDetail = "YT net";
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
                        ggcDetails.Add(ggcReach ? $"GGC {ggc}" : $"GGC {ggc} недоступен");
                    }
                }
                catch (OperationCanceledException) when (ct.IsCancellationRequested)
                {
                    throw;
                }
                catch (Exception)
                {
                    ggcDetails.Add("GGC net");
                }
            }

            bool apiOk = false;
            long videoKbps = 0;
            long videoBytes = 0;
            int hostsOk = 0;
            int hostsTested = 0;
            int hostsStable = 0;
            long worstKbps = long.MaxValue;
            const int videoBudgetMs = 28000;
            string apiDetail = "";
            int idsTried = 0;
            int emptyIds = 0;
            var videoSw = Stopwatch.StartNew();
            var triedHosts = new HashSet<string>(StringComparer.OrdinalIgnoreCase);
            var passedHosts = new List<string>();
            var failedHosts = new List<string>();

            for (int vi = 0; vi < VideoIds.Length; vi++)
            {
                if (videoSw.ElapsedMilliseconds >= videoBudgetMs) break;
                // Если API вообще не отвечает, остальные videoId бессмысленны.
                if (vi > 0 && !apiOk && idsTried > 0) break;
                idsTried++;
                (bool apiOk, List<(string Url, string UserAgent)> Candidates, string Detail) player;
                try
                {
                    player = await ProbePlayerAsync(client, VideoIds[vi], ct).ConfigureAwait(false);
                }
                catch (OperationCanceledException) when (ct.IsCancellationRequested) { throw; }
                catch (Exception) { player = (false, new List<(string, string)>(), "net"); }

                if (player.apiOk) apiOk = true;
                if (apiDetail.Length == 0 && player.Detail.Length > 0) apiDetail = player.Detail;
                if (player.Candidates.Count == 0)
                {
                    emptyIds++;
                    if (!apiOk || emptyIds >= 2) break;
                    continue;
                }
                emptyIds = 0;

                // Проверяем КАЖДЫЙ уникальный GGC-хост из кандидатов всех videoId, а не
                // останавливаемся на первом успешном: иначе стратегия получала полный OK,
                // хотя видео реально идёт только через один доступный узел (i5h7lnl6).
                var perHost = new HashSet<string>(StringComparer.OrdinalIgnoreCase);
                foreach (var cand in player.Candidates)
                {
                    if (videoSw.ElapsedMilliseconds >= videoBudgetMs) break;
                    string vidHost;
                    try { vidHost = new Uri(cand.Url).Host.ToLowerInvariant(); } catch { continue; }
                    if (vidHost.Length == 0 || !perHost.Add(vidHost)) continue;
                    if (!triedHosts.Add(vidHost)) continue;

                    await EnsureHostInMapAsync(hostMapPath, vidHost, extraHosts, ct).ConfigureAwait(false);
                    int remain = (int)Math.Max(1200, videoBudgetMs - videoSw.ElapsedMilliseconds);
                    hostsTested++;
                    var v = await ProbeStreamAsync(client, cand.Url, cand.UserAgent, 512 * 1024, Math.Min(4000, remain), 128 * 1024, 24, 12000, ct)
                        .ConfigureAwait(false);
                    if (v.bytes > videoBytes) videoBytes = v.bytes;
                    if (v.ok)
                    {
                        hostsOk++;
                        passedHosts.Add(ShortHost(vidHost));
                        var stability = await ProbeStabilityAsync(port, client, cand.Url, cand.UserAgent, v.kbps, ct)
                            .ConfigureAwait(false);
                        if (stability.ok) hostsStable++;
                        worstKbps = Math.Min(worstKbps, Math.Min(v.kbps, stability.kbps > 0 ? stability.kbps : v.kbps));
                        videoKbps = worstKbps;
                        continue;
                    }
                    string err = v.error;

                    // HTTP-ошибка (не таймаут) — пробуем вариант с Range в query.
                    if (err.StartsWith("HTTP", StringComparison.Ordinal) &&
                        !cand.Url.Contains("range=", StringComparison.Ordinal) &&
                        videoSw.ElapsedMilliseconds < videoBudgetMs - 500)
                    {
                        int remain2 = (int)Math.Max(1200, videoBudgetMs - videoSw.ElapsedMilliseconds);
                        var v2 = await ProbeStreamAsync(client, cand.Url + "&range=0-524287", cand.UserAgent, 512 * 1024, Math.Min(4000, remain2), 128 * 1024, 24, 12000, ct)
                            .ConfigureAwait(false);
                        if (v2.bytes > videoBytes) videoBytes = v2.bytes;
                        if (v2.ok)
                        {
                            hostsOk++;
                            passedHosts.Add(ShortHost(vidHost));
                            string okUrl = cand.Url + "&range=0-524287";
                            var stability = await ProbeStabilityAsync(port, client, okUrl, cand.UserAgent, v2.kbps, ct)
                                .ConfigureAwait(false);
                            if (stability.ok) hostsStable++;
                            worstKbps = Math.Min(worstKbps, Math.Min(v2.kbps, stability.kbps > 0 ? stability.kbps : v2.kbps));
                            videoKbps = worstKbps;
                            continue;
                        }
                        if (!string.IsNullOrEmpty(v2.error)) err = v2.error;
                    }
                    if (!string.IsNullOrEmpty(err)) failedHosts.Add($"{ShortHost(vidHost)}: {err}");
                }
            }

            if (worstKbps == long.MaxValue) worstKbps = 0;
            bool videoOk = hostsTested > 0 && hostsOk == hostsTested;
            if (hostsTested == 0) videoKbps = 0;

            // Сначала самое важное — видео и GGC-хосты: в узком столбце «Детали» видно именно его.
            if (hostsTested > 0)
            {
                string head = videoOk ? "Video OK" : (hostsOk > 0 ? "Video част." : "Video fail");
                string videoDetail = $"{head} {hostsOk}/{hostsTested} хостов";
                if (hostsOk > 0 && hostsOk <= 4)
                    videoDetail += $" [работают: {string.Join(", ", passedHosts)}]";
                if (hostsOk > 0) videoDetail += $" {videoBytes / 1024}KB {videoKbps}КБ/с";
                if (hostsOk > 0) videoDetail += $" [стабильно {hostsStable}/{hostsOk}]";
                if (failedHosts.Count > 0)
                    videoDetail += $" (не прошли: {string.Join(", ", failedHosts.Take(4))}{(failedHosts.Count > 4 ? " …" : "")})";
                if (idsTried > 1) videoDetail += $" [{idsTried} видео]";
                detail.Add(videoDetail);
            }
            else
            {
                detail.Add("Video fail 0KB" + (idsTried > 1 ? $" [{idsTried} видео]" : ""));
            }

            if (apiDetail.Length > 0)
                detail.Add((apiOk ? "API OK" : "API fail") + $" ({apiDetail})");
            else
                detail.Add(apiOk ? "API OK" : "API fail");
            if (ytDetail.Length > 0) detail.Add(ytDetail);
            detail.AddRange(ggcDetails);

            // Blockcheck-подобная классификация причины, чтобы «Подбор» объяснял, что именно не прошло.
            string diagnosis = "";
            if (hostsTested == 0)
                diagnosis = apiOk ? "API не вернул ссылки на видео" : "API YouTube недоступен (таймаут/сеть)";
            else if (hostsOk == 0)
            {
                if (failedHosts.Any(x => x.Contains("таймаут", StringComparison.OrdinalIgnoreCase)))
                    diagnosis = "все GGC-хосты не ответили (TLS/HTTP таймаут — блокировка или троттлинг)";
                else if (failedHosts.Any(x => x.Contains("HTTP 403", StringComparison.OrdinalIgnoreCase)))
                    diagnosis = "GGC отвечает HTTP 403 (подпись/IP или desync)";
                else if (failedHosts.Any(x => x.Contains("HTTP 400", StringComparison.OrdinalIgnoreCase)))
                    diagnosis = "GGC отвечает HTTP 400 (несовместимый запрос/узел)";
                else
                    diagnosis = "видео недоступно на всех проверенных GGC-хостах";
            }
            else if (hostsOk < hostsTested)
                diagnosis = $"часть GGC-хостов недоступна ({hostsTested - hostsOk} из {hostsTested}) — блокировка узлов провайдером";
            else if (hostsOk > 0 && hostsStable < hostsOk)
                diagnosis = $"часть хостов нестабильна ({hostsOk - hostsStable} из {hostsOk})";
            if (!apiOk && !diagnosis.Contains("API", StringComparison.OrdinalIgnoreCase))
                diagnosis = diagnosis.Length > 0 ? diagnosis + "; API YouTube недоступен" : "API YouTube недоступен";
            if (diagnosis.Length > 0) detail.Add("Причина: " + diagnosis);

            // Полный проход по всем хостам всегда выше частичного; частичный — пропорционально
            // доле рабочих хостов и скорости самого медленного рабочего узла. Малое число
            // проверенных хостов (например 1/1 после сбоя API) не даёт полный бонус.
            long score = ComputeScore(apiOk, youtubeOk, hostsOk, hostsTested, worstKbps, hostsStable);
            return new PodborResult(entry, apiOk, youtubeOk, videoOk, hostsOk, hostsTested, hostsStable,
                videoKbps, videoBytes, score, string.Join("; ", detail));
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

    private static async Task<(bool apiOk, List<(string Url, string UserAgent)> Candidates, string Detail)> ProbePlayerAsync(
        HttpClient client, string videoId, CancellationToken ct)
    {
        var tasks = Clients.Select(c => TryPlayerClientAsync(client, c, videoId, ct)).ToList();
        var results = await Task.WhenAll(tasks).ConfigureAwait(false);
        var details = new List<string>();
        var candidates = new List<(string Url, string UserAgent)>();
        var seen = new HashSet<string>(StringComparer.Ordinal);
        bool apiOk = false;
        foreach (var r in results)
        {
            details.Add($"{r.client.Name}:{r.detail}");
            if (r.httpOk) apiOk = true;
            if (!r.ok || r.urls.Count == 0) continue;
            foreach (var url in r.urls)
            {
                if (seen.Add(url)) candidates.Add((url, r.client.UserAgent));
            }
        }
        return (apiOk, candidates, string.Join(", ", details));
    }

    private static async Task<(PlayerClient client, bool ok, bool httpOk, List<string> urls, string detail)> TryPlayerClientAsync(
        HttpClient client, PlayerClient pc, string videoId, CancellationToken ct)
    {
        using var cts = CancellationTokenSource.CreateLinkedTokenSource(ct);
        cts.CancelAfter(4500);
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
            if (ips.Count == 0 && !DohResolver.IsGoogleVideoHost(host))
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

    private const int MinHostsForFullScore = 4;

    /// <summary>
    /// Оценка стратегии для «Подбора». Полный бонус за видео — только при проверке не менее
    /// 4 уникальных GGC-хостов; иначе 1/1 после сбоя API получал 1e9 и перебивал 4/6.
    /// </summary>
    public static long ComputeScore(bool apiOk, bool youtubeOk, int hostsOk, int hostsTested, long worstKbps,
        int hostsStable = 0)
    {
        long score = 0;
        if (hostsTested > 0 && hostsOk > 0)
        {
            if (hostsOk == hostsTested && hostsTested >= MinHostsForFullScore)
            {
                score += 1_000_000_000L;
            }
            else
            {
                double ratio = (double)hostsOk / hostsTested;
                double coverage = Math.Min(1.0, (double)hostsTested / MinHostsForFullScore);
                score += (long)(800_000_000.0 * ratio * coverage);
            }
            score += Math.Min(Math.Max(0, worstKbps), 9_000_000L);
            score += Math.Min(Math.Max(0, hostsStable), hostsOk) * 1_000_000L;
        }
        if (apiOk) score += 100_000_000L;
        if (youtubeOk) score += 10_000_000L;
        int passed = (apiOk ? 1 : 0) + (youtubeOk ? 1 : 0) + (hostsOk > 0 ? 1 : 0);
        if (passed == 0) score = 0;
        return score;
    }

    private static async Task<(bool ok, long kbps)> ProbeStabilityAsync(int socksPort, HttpClient client, string url,
        string userAgent, long firstKbps, CancellationToken ct)
    {
        // Повторная загрузка тем же стеком + проверка curl/Schannel (другой ClientHello).
        var repeat = await ProbeStreamAsync(client, url, userAgent, 256 * 1024, 3000, 64 * 1024, 20, 9000, ct)
            .ConfigureAwait(false);
        if (!repeat.ok) return (false, 0);
        bool? curlOk = await CurlProbeAsync(socksPort, url, userAgent, ct).ConfigureAwait(false);
        if (curlOk == false) return (false, 0);
        return (true, Math.Min(firstKbps, repeat.kbps));
    }

    private static async Task<bool?> CurlProbeAsync(int socksPort, string url, string userAgent, CancellationToken ct)
    {
        try
        {
            string curl = Path.Combine(Environment.SystemDirectory, "curl.exe");
            if (!File.Exists(curl)) return null;
            var psi = new ProcessStartInfo
            {
                FileName = curl, UseShellExecute = false, CreateNoWindow = true,
                RedirectStandardOutput = true, RedirectStandardError = true,
            };
            psi.ArgumentList.Add("--silent");
            psi.ArgumentList.Add("--show-error");
            psi.ArgumentList.Add("--max-time"); psi.ArgumentList.Add("6");
            psi.ArgumentList.Add("--socks5-hostname"); psi.ArgumentList.Add("127.0.0.1:" + socksPort);
            psi.ArgumentList.Add("--range"); psi.ArgumentList.Add("0-262143");
            psi.ArgumentList.Add("-H"); psi.ArgumentList.Add("User-Agent: " + userAgent);
            psi.ArgumentList.Add("-o"); psi.ArgumentList.Add("NUL");
            psi.ArgumentList.Add("-w"); psi.ArgumentList.Add("%{http_code}|%{size_download}");
            psi.ArgumentList.Add(url);
            using var proc = Process.Start(psi);
            if (proc == null) return null;
            using var timeout = CancellationTokenSource.CreateLinkedTokenSource(ct);
            timeout.CancelAfter(7500);
            var outTask = proc.StandardOutput.ReadToEndAsync(timeout.Token);
            var errTask = proc.StandardError.ReadToEndAsync(timeout.Token);
            try
            {
                await proc.WaitForExitAsync(timeout.Token).ConfigureAwait(false);
            }
            catch (OperationCanceledException) when (!ct.IsCancellationRequested)
            {
                try { proc.Kill(entireProcessTree: true); } catch { }
                return false;
            }
            string stdout = await outTask.ConfigureAwait(false);
            _ = await errTask.ConfigureAwait(false);
            if (proc.ExitCode != 0) return false;
            var parts = stdout.Trim().Split('|');
            if (parts.Length >= 2 && int.TryParse(parts[0], out int code) && long.TryParse(parts[1], out long size))
                return code is >= 200 and <= 299 && size >= 64 * 1024;
            return false;
        }
        catch (OperationCanceledException) when (ct.IsCancellationRequested) { throw; }
        catch { return null; }
    }

    private static readonly HttpClient DirectProbeClient = CreateDirectClient();

    private static HttpClient CreateDirectClient()
    {
        var handler = new SocketsHttpHandler
        {
            UseProxy = false,
            ConnectTimeout = TimeSpan.FromSeconds(4),
            PooledConnectionLifetime = TimeSpan.FromMilliseconds(100),
            PooledConnectionIdleTimeout = TimeSpan.FromMilliseconds(100),
        };
        return new HttpClient(handler) { Timeout = Timeout.InfiniteTimeSpan };
    }

    private static async Task<string> BaselineProbeAsync(CancellationToken ct)
    {
        var page = await ProbePageAsync(DirectProbeClient, YoutubeUrl, 4500, 1024 * 1024, ct).ConfigureAwait(false);
        string yt = page.ok ? $"YT {page.bytes / 1024}KB/{page.ms}ms" : $"YT fail ({page.error})";
        var player = await ProbePlayerAsync(DirectProbeClient, "jNQXAC9IVRw", ct).ConfigureAwait(false);
        string api = player.apiOk
            ? $"API OK ({player.Detail})"
            : $"API fail ({player.Detail})";
        return yt + "; " + api;
    }

    /// <summary>Быстрая canary-проверка текущей стратегии через локальный SOCKS-порт ciadpi.</summary>
    public static async Task<CanaryProbeResult> CanaryProbeAsync(int socksPort, CancellationToken ct)
    {
        using var client = CreateProxyClient(socksPort);
        try
        {
            var player = await ProbePlayerAsync(client, "jNQXAC9IVRw", ct).ConfigureAwait(false);
            if (!player.apiOk)
                return new CanaryProbeResult(false, false, false, 0, "API недоступен: " + player.Detail);
            if (player.Candidates.Count == 0)
                return new CanaryProbeResult(false, true, false, 0, "API не вернул ссылки на видео");
            var cand = player.Candidates[0];
            var v = await ProbeStreamAsync(client, cand.Url, cand.UserAgent, 256 * 1024, 5000,
                128 * 1024, 20, 10000, ct).ConfigureAwait(false);
            return v.ok
                ? new CanaryProbeResult(true, true, true, v.kbps, $"видео {v.bytes / 1024}КБ, {v.kbps} КБ/с")
                : new CanaryProbeResult(false, true, false, v.kbps, "видео: " + v.error);
        }
        catch (OperationCanceledException) when (ct.IsCancellationRequested) { throw; }
        catch (Exception ex)
        {
            return new CanaryProbeResult(false, false, false, 0, ex.GetType().Name + ": " + ex.Message);
        }
    }

    private static string ShortHost(string host)
    {
        int cut = host.IndexOf(".googlevideo.com", StringComparison.OrdinalIgnoreCase);
        if (cut > 0) return host[..cut];
        cut = host.IndexOf(".c.youtube.com", StringComparison.OrdinalIgnoreCase);
        if (cut > 0) return host[..cut];
        return host;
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
