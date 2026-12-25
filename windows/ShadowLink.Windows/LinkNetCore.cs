using System.Collections.Concurrent;
using System.Diagnostics;
using System.Net;
using System.Net.Sockets;
using System.Text;
using System.Text.Json;
using System.Text.Json.Nodes;
using System.Text.RegularExpressions;

namespace ShadowLink.Windows;

internal sealed record LinkNetNode(string Name, string Type, string Server, int Port, string RawJson);

/// <summary>
/// Публичный список узлов Link NET (тот же, что использует Android-часть) и его кэш.
/// </summary>
internal static class LinkNetFeed
{
    private static readonly string[] Sources =
    {
        "https://raw.githubusercontent.com/confeden/nova_updates/main/Github%20list/nova-list.json",
        "https://raw.githack.com/confeden/nova_updates/main/Github%20list/nova-list.json",
        "https://cdn.jsdelivr.net/gh/confeden/nova_updates@main/Github%20list/nova-list.json",
    };

    private static readonly HttpClient Http = CreateHttp();

    private static HttpClient CreateHttp()
    {
        var handler = new SocketsHttpHandler
        {
            UseProxy = false,
            ConnectTimeout = TimeSpan.FromSeconds(8),
            AutomaticDecompression = DecompressionMethods.All,
        };
        return new HttpClient(handler) { Timeout = TimeSpan.FromSeconds(15) };
    }

    public static List<LinkNetNode> LoadCache()
    {
        try
        {
            if (!File.Exists(AppPaths.LinkNetNodesPath)) return new List<LinkNetNode>();
            return Parse(File.ReadAllText(AppPaths.LinkNetNodesPath, Encoding.UTF8));
        }
        catch
        {
            return new List<LinkNetNode>();
        }
    }

    public static async Task<List<LinkNetNode>> FetchAsync(Action<string>? log, CancellationToken ct)
    {
        Exception? last = null;
        foreach (var url in Sources)
        {
            try
            {
                using var req = new HttpRequestMessage(HttpMethod.Get, url);
                req.Headers.TryAddWithoutValidation("User-Agent", "ShadowLink/0.2");
                using var resp = await Http.SendAsync(req, HttpCompletionOption.ResponseHeadersRead, ct).ConfigureAwait(false);
                if (!resp.IsSuccessStatusCode)
                {
                    last = new HttpRequestException($"HTTP {(int)resp.StatusCode}");
                    continue;
                }
                var text = await resp.Content.ReadAsStringAsync(ct).ConfigureAwait(false);
                var nodes = Parse(text);
                if (nodes.Count == 0)
                {
                    last = new InvalidDataException("список узлов пуст");
                    continue;
                }
                SaveCache(text);
                log?.Invoke($"Список узлов Link NET загружен: {nodes.Count}.");
                return nodes;
            }
            catch (OperationCanceledException) when (ct.IsCancellationRequested)
            {
                throw;
            }
            catch (Exception ex)
            {
                last = ex;
            }
        }
        throw new InvalidOperationException("Не удалось загрузить список узлов Link NET" +
                                            (last != null ? $": {last.Message}" : "."));
    }

    private static void SaveCache(string text)
    {
        try
        {
            AppPaths.EnsureDirectories();
            var tmp = AppPaths.LinkNetNodesPath + ".tmp";
            File.WriteAllText(tmp, text, new UTF8Encoding(false));
            File.Move(tmp, AppPaths.LinkNetNodesPath, overwrite: true);
        }
        catch { }
    }

    private static List<LinkNetNode> Parse(string json)
    {
        var result = new List<LinkNetNode>();
        var usedNames = new HashSet<string>(StringComparer.OrdinalIgnoreCase);
        try
        {
            using var doc = JsonDocument.Parse(json);
            if (!doc.RootElement.TryGetProperty("proxies", out var proxies) ||
                proxies.ValueKind != JsonValueKind.Array) return result;
            foreach (var el in proxies.EnumerateArray())
            {
                if (el.ValueKind != JsonValueKind.Object) continue;
                var name = GetString(el, "name");
                var type = GetString(el, "type");
                var server = GetString(el, "server");
                int port = GetInt(el, "port");
                if (string.IsNullOrWhiteSpace(name) || string.IsNullOrWhiteSpace(type) ||
                    string.IsNullOrWhiteSpace(server) || port is < 1 or > 65535) continue;
                // В интерфейсе и логах не должно быть брендинга Nova — чистим имена узлов из ленты.
                string clean = Regex.Replace(name.Trim(), "nova", "LN", RegexOptions.IgnoreCase);
                string unique = clean;
                int suffix = 2;
                while (!usedNames.Add(unique)) unique = $"{clean} #{suffix++}";
                string raw = el.GetRawText();
                if (!string.Equals(unique, name, StringComparison.Ordinal))
                {
                    try
                    {
                        var obj = JsonNode.Parse(raw)!.AsObject();
                        obj["name"] = unique;
                        raw = obj.ToJsonString();
                    }
                    catch { }
                }
                result.Add(new LinkNetNode(unique, type.Trim().ToLowerInvariant(), server.Trim(), port, raw));
            }
        }
        catch { }
        return result;
    }

    private static string GetString(JsonElement el, string name) =>
        el.TryGetProperty(name, out var v) && v.ValueKind == JsonValueKind.String ? v.GetString() ?? "" : "";

    private static int GetInt(JsonElement el, string name)
    {
        if (!el.TryGetProperty(name, out var v)) return 0;
        if (v.ValueKind == JsonValueKind.Number && v.TryGetInt32(out int n)) return n;
        if (v.ValueKind == JsonValueKind.String && int.TryParse(v.GetString(), out n)) return n;
        return 0;
    }
}

/// <summary>
/// Запуск/остановка ядра туннеля Link NET (Mihomo для Windows) с конфигурацией
/// из выбранного узла; локальный mixed SOCKS5/HTTP порт слушает только 127.0.0.1.
/// </summary>
internal sealed class LinkNetController : IDisposable
{
    private readonly object _sync = new();
    private readonly StringBuilder _output = new();
    private Process? _process;
    private volatile bool _isRunning;
    private volatile int _port;

    public bool IsRunning => _isRunning;
    public int Port => _port;
    public string ActiveNodeName { get; private set; } = "";

    public static int FindFreePort()
    {
        var l = new TcpListener(IPAddress.Loopback, 0);
        l.Start();
        int port = ((IPEndPoint)l.LocalEndpoint).Port;
        l.Stop();
        return port;
    }

    public static bool IsPortBusy(int port)
    {
        try
        {
            var l = new TcpListener(IPAddress.Loopback, port);
            l.Start();
            l.Stop();
            return false;
        }
        catch (SocketException)
        {
            return true;
        }
    }

    public async Task StartAsync(LinkNetNode node, int port, Action<string>? log, CancellationToken ct)
    {
        Stop();
        string core = AppPaths.LinkNetCorePath;
        if (!File.Exists(core))
            throw new FileNotFoundException("Не найден движок Link NET (engine\\mihomo.exe рядом с ShadowLink.exe).");
        if (port is < 1024 or > 65535)
            throw new InvalidOperationException("Порт Link NET должен быть в диапазоне 1024–65535.");
        if (IsPortBusy(port))
            throw new InvalidOperationException($"Порт 127.0.0.1:{port} уже занят другим приложением.");

        Directory.CreateDirectory(AppPaths.LinkNetDir);
        string configPath = Path.Combine(AppPaths.LinkNetDir, "config.json");
        File.WriteAllText(configPath, BuildConfig(node, port), new UTF8Encoding(false));

        var psi = new ProcessStartInfo
        {
            FileName = core,
            WorkingDirectory = AppPaths.LinkNetDir,
            UseShellExecute = false,
            CreateNoWindow = true,
            RedirectStandardOutput = true,
            RedirectStandardError = true,
        };
        psi.ArgumentList.Add("-d");
        psi.ArgumentList.Add(AppPaths.LinkNetDir);
        psi.ArgumentList.Add("-f");
        psi.ArgumentList.Add(configPath);

        var proc = new Process { StartInfo = psi };
        lock (_sync) _output.Clear();
        proc.OutputDataReceived += (_, e) => OnCoreLine(e.Data, log);
        proc.ErrorDataReceived += (_, e) => OnCoreLine(e.Data, log);
        try
        {
            if (!proc.Start()) throw new InvalidOperationException("процесс ядра не запустился");
        }
        catch (Exception ex)
        {
            try { proc.Dispose(); } catch { }
            throw new InvalidOperationException("Не удалось запустить движок Link NET: " + ex.Message, ex);
        }
        proc.BeginOutputReadLine();
        proc.BeginErrorReadLine();
        lock (_sync) _process = proc;

        var sw = Stopwatch.StartNew();
        bool ready = false;
        while (sw.ElapsedMilliseconds < 10000)
        {
            ct.ThrowIfCancellationRequested();
            if (proc.HasExited) break;
            if (await CanConnectAsync(port, ct).ConfigureAwait(false))
            {
                ready = true;
                break;
            }
            await Task.Delay(120, ct).ConfigureAwait(false);
        }
        if (!ready)
        {
            string tail = OutputTail();
            bool exited = proc.HasExited;
            int code = 0;
            try { if (exited) code = proc.ExitCode; } catch { }
            Stop();
            string reason = exited ? $"ядро завершилось (код {code})" : "локальный порт не открылся за 10 с";
            throw new InvalidOperationException($"Link NET не запустился: {reason}." +
                                                (tail.Length > 0 ? " " + tail : ""));
        }
        _port = port;
        ActiveNodeName = node.Name;
        _isRunning = true;
        log?.Invoke($"Ядро Link NET запущено: 127.0.0.1:{port} (узел {node.Name}).");
    }

    public void Stop()
    {
        Process? p;
        lock (_sync)
        {
            p = _process;
            _process = null;
        }
        _isRunning = false;
        _port = 0;
        if (p == null) return;
        try
        {
            if (!p.HasExited)
            {
                p.Kill(entireProcessTree: true);
                p.WaitForExit(2000);
            }
        }
        catch { }
        finally
        {
            try { p.Dispose(); } catch { }
        }
    }

    private void OnCoreLine(string? line, Action<string>? log)
    {
        if (string.IsNullOrWhiteSpace(line)) return;
        lock (_sync)
        {
            if (_output.Length > 16000) _output.Remove(0, 8000);
            _output.AppendLine(line);
        }
        if (line.Contains("level=error", StringComparison.OrdinalIgnoreCase) ||
            line.Contains("level=fatal", StringComparison.OrdinalIgnoreCase))
            log?.Invoke("Ядро Link NET: " + line.Trim());
    }

    private string OutputTail()
    {
        string text;
        lock (_sync) text = _output.ToString().Trim();
        if (text.Length == 0) return "";
        string[] lines = text.Split('\n', StringSplitOptions.RemoveEmptyEntries | StringSplitOptions.TrimEntries);
        string tail = string.Join(" ", lines.TakeLast(3));
        return tail.Length > 500 ? tail[..500] + "…" : tail;
    }

    private static async Task<bool> CanConnectAsync(int port, CancellationToken ct)
    {
        using var tcp = new TcpClient();
        using var cts = CancellationTokenSource.CreateLinkedTokenSource(ct);
        cts.CancelAfter(300);
        try
        {
            await tcp.ConnectAsync(IPAddress.Loopback, port, cts.Token).ConfigureAwait(false);
            return true;
        }
        catch (OperationCanceledException) when (ct.IsCancellationRequested)
        {
            throw;
        }
        catch
        {
            return false;
        }
    }

    private static string BuildConfig(LinkNetNode node, int port)
    {
        int ctlPort = FindFreePort();
        var sb = new StringBuilder();
        sb.AppendLine("{");
        sb.Append("  \"mixed-port\": ").Append(port).AppendLine(",");
        sb.AppendLine("  \"allow-lan\": false,");
        sb.AppendLine("  \"bind-address\": \"127.0.0.1\",");
        sb.AppendLine("  \"mode\": \"rule\",");
        sb.AppendLine("  \"log-level\": \"info\",");
        sb.AppendLine("  \"ipv6\": false,");
        sb.Append("  \"external-controller\": \"127.0.0.1:").Append(ctlPort).AppendLine("\",");
        sb.AppendLine("  \"proxies\": [");
        sb.Append("    ").Append(node.RawJson).AppendLine();
        sb.AppendLine("  ],");
        sb.AppendLine("  \"proxy-groups\": [");
        sb.Append("    {\"name\": \"LINKNET\", \"type\": \"select\", \"proxies\": [")
            .Append(JsonSerializer.Serialize(node.Name)).AppendLine("]}");
        sb.AppendLine("  ],");
        sb.AppendLine("  \"rules\": [\"MATCH,LINKNET\"]");
        sb.AppendLine("}");
        return sb.ToString();
    }

    public void Dispose() => Stop();
}

internal sealed record LinkNetProbeResult(bool Ok, bool ApiOk, bool VideoOk, long Kbps, string ExitIp,
    string VideoHost, string Detail);

/// <summary>
/// Проверка узла Link NET: выходной IP, InnerTube API и реальная загрузка 256 КБ видео с googlevideo.
/// </summary>
internal static class LinkNetProbe
{
    private const string PlayerApiUrl =
        "https://youtubei.googleapis.com/youtubei/v1/player?key=AIzaSyAO_FJ2SlqU8Q4STEHLGCilw_Y9_11qcW8&prettyPrint=false";
    private const string IosUa = "com.google.ios.youtubeproducer/0.147.945 (iPhone16,2; U; CPU iOS 18_3_2 like Mac OS X;)";

    public static async Task<LinkNetProbeResult> TestNodeAsync(LinkNetNode node, CancellationToken ct)
    {
        int port = LinkNetController.FindFreePort();
        using var core = new LinkNetController();
        try
        {
            await core.StartAsync(node, port, null, ct).ConfigureAwait(false);
        }
        catch (OperationCanceledException) when (ct.IsCancellationRequested) { throw; }
        catch (Exception ex)
        {
            return new LinkNetProbeResult(false, false, false, 0, "", "", ex.Message);
        }

        using var client = PodborService.CreateProxyClient(port);
        string exitIp = "";
        try
        {
            using var req = new HttpRequestMessage(HttpMethod.Get, "https://api.ipify.org");
            using var cts = CancellationTokenSource.CreateLinkedTokenSource(ct);
            cts.CancelAfter(8000);
            using var resp = await client.SendAsync(req, HttpCompletionOption.ResponseContentRead, cts.Token)
                .ConfigureAwait(false);
            if (resp.IsSuccessStatusCode)
            {
                exitIp = (await resp.Content.ReadAsStringAsync(cts.Token).ConfigureAwait(false)).Trim();
                if (exitIp.Length > 64) exitIp = exitIp[..64];
            }
        }
        catch (OperationCanceledException) when (ct.IsCancellationRequested) { throw; }
        catch { }

        bool apiOk = false, videoOk = false;
        long kbps = 0;
        string host = "", detail = "";
        try
        {
            var payload = "{\"context\":{\"client\":{" +
                          "\"clientName\":\"IOS_PRODUCER\",\"clientVersion\":\"0.147.945\",\"hl\":\"en\",\"gl\":\"US\"," +
                          "\"userAgent\":\"" + IosUa + "\",\"deviceMake\":\"Apple\",\"deviceModel\":\"iPhone16,2\"," +
                          "\"osName\":\"iPhone\",\"osVersion\":\"18.3.2.22D82\"}}," +
                          "\"videoId\":\"aqz-KE-bpKQ\",\"contentCheckOk\":true,\"racyCheckOk\":true}";
            using var req = new HttpRequestMessage(HttpMethod.Post, PlayerApiUrl)
            {
                Content = new StringContent(payload, Encoding.UTF8, "application/json"),
            };
            req.Headers.TryAddWithoutValidation("Accept", "application/json");
            req.Headers.TryAddWithoutValidation("User-Agent", IosUa);
            req.Headers.TryAddWithoutValidation("X-YouTube-Client-Name", "92");
            req.Headers.TryAddWithoutValidation("X-YouTube-Client-Version", "0.147.945");
            req.Headers.TryAddWithoutValidation("Origin", "https://www.youtube.com");
            using var cts = CancellationTokenSource.CreateLinkedTokenSource(ct);
            cts.CancelAfter(10000);
            using var resp = await client.SendAsync(req, HttpCompletionOption.ResponseHeadersRead, cts.Token)
                .ConfigureAwait(false);
            int code = (int)resp.StatusCode;
            if (code is < 200 or > 299)
            {
                detail = $"API HTTP {code}";
            }
            else
            {
                apiOk = true;
                using var doc = JsonDocument.Parse(await resp.Content.ReadAsStringAsync(cts.Token).ConfigureAwait(false));
                var root = doc.RootElement;
                string status = "";
                if (root.TryGetProperty("playabilityStatus", out var pl) &&
                    pl.TryGetProperty("status", out var st) && st.ValueKind == JsonValueKind.String)
                    status = st.GetString() ?? "";
                if (status != "OK")
                {
                    detail = $"API {status}";
                }
                else
                {
                    string? url = FindVideoUrl(root);
                    if (url == null)
                    {
                        detail = "API OK, но нет ссылки на видео";
                    }
                    else
                    {
                        host = new Uri(url).Host.ToLowerInvariant();
                        var sw = Stopwatch.StartNew();
                        using var vreq = new HttpRequestMessage(HttpMethod.Get, url);
                        vreq.Headers.TryAddWithoutValidation("User-Agent", IosUa);
                        vreq.Headers.TryAddWithoutValidation("Range", "bytes=0-262143");
                        vreq.Headers.TryAddWithoutValidation("Connection", "close");
                        using var vcts = CancellationTokenSource.CreateLinkedTokenSource(ct);
                        vcts.CancelAfter(12000);
                        using var vresp = await client.SendAsync(vreq, HttpCompletionOption.ResponseHeadersRead, vcts.Token)
                            .ConfigureAwait(false);
                        int vcode = (int)vresp.StatusCode;
                        if (vcode is < 200 or > 299)
                        {
                            detail = $"видео HTTP {vcode} ({ShortHost(host)})";
                        }
                        else
                        {
                            await using var stream = await vresp.Content.ReadAsStreamAsync(vcts.Token).ConfigureAwait(false);
                            var buf = new byte[16384];
                            long total = 0;
                            while (total < 256 * 1024)
                            {
                                int n = await stream.ReadAsync(buf, vcts.Token).ConfigureAwait(false);
                                if (n <= 0) break;
                                total += n;
                            }
                            long ms = Math.Max(1, sw.ElapsedMilliseconds);
                            kbps = total * 1000L / ms / 1024L;
                            videoOk = total >= 128 * 1024;
                            detail = videoOk
                                ? $"видео {total / 1024}КБ за {ms / 1000.0:0.0}с (~{kbps} КБ/с), узел {ShortHost(host)}"
                                : $"мало данных {total / 1024}КБ ({ShortHost(host)})";
                        }
                    }
                }
            }
        }
        catch (OperationCanceledException) when (ct.IsCancellationRequested) { throw; }
        catch (OperationCanceledException) { detail = "таймаут API/видео"; }
        catch (Exception ex) { detail = ex.GetType().Name + ": " + ex.Message; }
        if (exitIp.Length > 0) detail += $"; выход {exitIp}";
        return new LinkNetProbeResult(apiOk && videoOk, apiOk, videoOk, kbps, exitIp, host, detail);
    }

    private static string? FindVideoUrl(JsonElement root)
    {
        if (!root.TryGetProperty("streamingData", out var streaming) || streaming.ValueKind != JsonValueKind.Object)
            return null;
        foreach (var arrName in new[] { "formats", "adaptiveFormats" })
        {
            if (!streaming.TryGetProperty(arrName, out var arr) || arr.ValueKind != JsonValueKind.Array) continue;
            foreach (var fmt in arr.EnumerateArray())
            {
                if (!fmt.TryGetProperty("mimeType", out var mimeEl)) continue;
                var mime = mimeEl.GetString() ?? "";
                if (!mime.StartsWith("video/", StringComparison.OrdinalIgnoreCase)) continue;
                if (fmt.TryGetProperty("url", out var urlEl) &&
                    urlEl.ValueKind == JsonValueKind.String &&
                    (urlEl.GetString() ?? "").StartsWith("http", StringComparison.OrdinalIgnoreCase))
                    return urlEl.GetString();
            }
        }
        return null;
    }

    private static string ShortHost(string host)
    {
        int cut = host.IndexOf(".googlevideo.com", StringComparison.OrdinalIgnoreCase);
        if (cut > 0) return host[..cut];
        cut = host.IndexOf(".c.youtube.com", StringComparison.OrdinalIgnoreCase);
        if (cut > 0) return host[..cut];
        return host;
    }
}
