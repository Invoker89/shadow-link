using System.Collections.Concurrent;
using System.ComponentModel;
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

    /// <summary>Разбор JSON-конфига Clash/Mihomo (массив "proxies") — например, подписки.</summary>
    internal static List<LinkNetNode> ParseProxiesJson(string json) => Parse(json);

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
    private string? _workDir;
    private volatile bool _isRunning;
    private volatile int _port;
    private int _ctlPort;
    private bool _tunMode;
    private bool _tunAllTraffic;

    private static readonly object PortLock = new();
    private static readonly HashSet<int> ReservedPorts = new();

    public bool IsRunning => _isRunning;
    public int Port => _port;
    public bool TunMode => _tunMode;
    public bool TunAllTraffic => _tunAllTraffic;
    public string ActiveNodeName { get; private set; } = "";

    /// <summary>Выделяет свободный локальный порт и держит его в резерве до ReleaseFreePort.</summary>
    public static int ReserveFreePort()
    {
        lock (PortLock)
        {
            for (int attempt = 0; attempt < 60; attempt++)
            {
                int port;
                var l = new TcpListener(IPAddress.Loopback, 0);
                try
                {
                    l.Start();
                    port = ((IPEndPoint)l.LocalEndpoint).Port;
                }
                finally
                {
                    try { l.Stop(); } catch { }
                }
                // Mihomo mixed-port слушает и TCP, и UDP: порт должен быть свободен в обоих
                // протоколах и не попадать в исключённые диапазоны Windows (Hyper-V/WSL и т.п.).
                try
                {
                    using var udp = new UdpClient(new IPEndPoint(IPAddress.Loopback, port));
                }
                catch (SocketException)
                {
                    continue;
                }
                if (ReservedPorts.Add(port)) return port;
            }
        }
        throw new InvalidOperationException("Не удалось выделить свободный локальный порт.");
    }

    public static void ReleaseFreePort(int port)
    {
        if (port <= 0) return;
        lock (PortLock) ReservedPorts.Remove(port);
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

    public async Task StartAsync(LinkNetNode node, int port, Action<string>? log, CancellationToken ct,
        bool useTun = false, bool tunAllTraffic = false, string? dnsProvider = null, string? dnsCustomUrl = null,
        IReadOnlyList<string>? includeDomains = null, IReadOnlyList<string>? bypassDomains = null,
        IReadOnlyList<string>? bypassProcesses = null, IReadOnlyList<string>? tunnelProcesses = null)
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
        // У каждого запущенного ядра (включая параллельные проверки узлов) свой рабочий
        // каталог и config.json, иначе процессы перезаписывают конфиг друг друга.
        string workDir = Path.Combine(AppPaths.LinkNetDir, "run-" + Guid.NewGuid().ToString("N")[..12]);
        Directory.CreateDirectory(workDir);
        _workDir = workDir;
        _tunMode = useTun;
        _tunAllTraffic = useTun && tunAllTraffic;
        string configPath = Path.Combine(workDir, "config.json");
        int ctlPort = ReserveFreePort();
        _ctlPort = ctlPort;
        try
        {
            if (useTun)
            {
                string wintun = AppPaths.WinTunPath;
                if (!File.Exists(wintun))
                    throw new FileNotFoundException("Не найден wintun.dll (engine\\wintun.dll) для TUN-режима Link NET.");
                File.Copy(wintun, Path.Combine(workDir, "wintun.dll"), overwrite: true);
            }
            File.WriteAllText(configPath, BuildConfig(node, port, ctlPort, useTun, tunAllTraffic,
                dnsProvider, dnsCustomUrl, includeDomains, bypassDomains, bypassProcesses, tunnelProcesses),
                new UTF8Encoding(false));
        }
        catch
        {
            _ctlPort = 0;
            ReleaseFreePort(ctlPort);
            CleanupWorkDir();
            throw;
        }

        lock (_sync) _output.Clear();
        if (useTun)
        {
            try
            {
                await StartTunProcessAsync(core, workDir, configPath, port, log, ct).ConfigureAwait(false);
            }
            catch
            {
                Stop();
                throw;
            }
        }
        else
        {
            var psi = new ProcessStartInfo
            {
                FileName = core,
                WorkingDirectory = workDir,
                UseShellExecute = false,
                CreateNoWindow = true,
                RedirectStandardOutput = true,
                RedirectStandardError = true,
            };
            psi.ArgumentList.Add("-d");
            psi.ArgumentList.Add(workDir);
            psi.ArgumentList.Add("-f");
            psi.ArgumentList.Add(configPath);

            var proc = new Process { StartInfo = psi };
            proc.OutputDataReceived += (_, e) => OnCoreLine(e.Data, log);
            proc.ErrorDataReceived += (_, e) => OnCoreLine(e.Data, log);
            try
            {
                if (!proc.Start()) throw new InvalidOperationException("процесс ядра не запустился");
            }
            catch (Exception ex)
            {
                try { proc.Dispose(); } catch { }
                Stop();
                throw new InvalidOperationException("Не удалось запустить движок Link NET: " + ex.Message, ex);
            }
            proc.BeginOutputReadLine();
            proc.BeginErrorReadLine();
            lock (_sync) _process = proc;

            var sw = Stopwatch.StartNew();
            bool ready = false;
            try
            {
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
            }
            catch (OperationCanceledException)
            {
                Stop();
                throw;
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
        }
        _port = port;
        ActiveNodeName = node.Name;
        _isRunning = true;
        log?.Invoke(useTun
            ? $"Link NET TUN запущен: 127.0.0.1:{port} (узел {node.Name}, режим {(tunAllTraffic ? "весь трафик" : "YouTube через Link NET")})."
            : $"Ядро Link NET запущено: 127.0.0.1:{port} (узел {node.Name}).");
    }

    private async Task StartTunProcessAsync(string core, string workDir, string configPath, int port,
        Action<string>? log, CancellationToken ct)
    {
        string runner = Path.Combine(AppPaths.BaseDir, "windivert", "runner.ps1");
        if (!File.Exists(runner))
            throw new FileNotFoundException("Не найден хелпер запуска windivert\\runner.ps1 для TUN-режима.");
        Directory.CreateDirectory(AppPaths.LogsDir);
        string statusPath = Path.Combine(workDir, "tun-status.json");
        string stopPath = Path.Combine(workDir, "tun-stop.flag");
        string launchPath = Path.Combine(workDir, "tun-launch.json");
        string logPath = Path.Combine(AppPaths.LogsDir, "linknet-tun.log");
        string errPath = logPath + ".err";
        try { if (File.Exists(statusPath)) File.Delete(statusPath); } catch { }
        try { if (File.Exists(stopPath)) File.Delete(stopPath); } catch { }
        var cfg = new Dictionary<string, object?>
        {
            ["exe"] = core,
            ["cwd"] = workDir,
            ["args"] = new[] { "-d", workDir, "-f", configPath },
            ["stopFile"] = stopPath,
            ["statusFile"] = statusPath,
            ["logFile"] = logPath,
            ["errFile"] = errPath,
            ["parentPid"] = Environment.ProcessId,
        };
        File.WriteAllText(launchPath, JsonSerializer.Serialize(cfg), new UTF8Encoding(false));
        string psArgs = $"-NoProfile -ExecutionPolicy Bypass -WindowStyle Hidden -File \"{runner}\" -ConfigPath \"{launchPath}\"";
        var psi = new ProcessStartInfo
        {
            FileName = "powershell.exe",
            Arguments = psArgs,
            UseShellExecute = true,
            Verb = "runas",
            WindowStyle = ProcessWindowStyle.Hidden,
        };
        try
        {
            using var helper = Process.Start(psi);
        }
        catch (Win32Exception ex) when (ex.NativeErrorCode == 1223)
        {
            throw new InvalidOperationException("Запуск TUN-режима Link NET отменён в окне UAC.", ex);
        }
        catch (Exception ex)
        {
            throw new InvalidOperationException("Не удалось запросить права администратора для TUN Link NET: " + ex.Message, ex);
        }

        var sw = Stopwatch.StartNew();
        bool processRunning = false;
        while (sw.ElapsedMilliseconds < 20000)
        {
            ct.ThrowIfCancellationRequested();
            if (File.Exists(statusPath))
            {
                try
                {
                    using var doc = JsonDocument.Parse(File.ReadAllText(statusPath, Encoding.UTF8));
                    var r = doc.RootElement;
                    string state = r.TryGetProperty("state", out var st) ? st.GetString() ?? "" : "";
                    if (state == "running")
                    {
                        processRunning = true;
                        break;
                    }
                    if (state is "exited" or "error")
                    {
                        string msg = r.TryGetProperty("message", out var me) ? me.GetString() ?? "" : "";
                        string tail = (ReadFileTail(logPath, 800) + " " + ReadFileTail(errPath, 800)).Trim();
                        throw new InvalidOperationException("TUN Link NET не запустился: " +
                            (msg.Length > 0 ? msg : "ядро завершилось") +
                            (tail.Length > 0 ? ". " + tail : ""));
                    }
                }
                catch (JsonException) { }
            }
            await Task.Delay(200, ct).ConfigureAwait(false);
        }
        if (!processRunning)
            throw new InvalidOperationException("TUN Link NET не запустился: таймаут ожидания (проверьте UAC и linknet-tun.log).");
        while (sw.ElapsedMilliseconds < 25000)
        {
            ct.ThrowIfCancellationRequested();
            if (await CanConnectAsync(port, ct).ConfigureAwait(false)) return;
            await Task.Delay(200, ct).ConfigureAwait(false);
        }
        throw new InvalidOperationException("TUN Link NET запущен, но локальный порт не открылся за 25 с.");
    }

    private static string ReadFileTail(string path, int maxChars)
    {
        try
        {
            if (!File.Exists(path)) return "";
            string text = File.ReadAllText(path, Encoding.UTF8).Trim();
            return text.Length > maxChars ? text[^maxChars..] : text;
        }
        catch
        {
            return "";
        }
    }

    public void Stop()
    {
        Process? p;
        lock (_sync)
        {
            p = _process;
            _process = null;
        }
        bool tun = _tunMode;
        _tunMode = false;
        _tunAllTraffic = false;
        _isRunning = false;
        _port = 0;
        int ctl = _ctlPort;
        _ctlPort = 0;
        if (ctl > 0) ReleaseFreePort(ctl);
        if (tun && _workDir != null)
        {
            try { File.WriteAllText(Path.Combine(_workDir, "tun-stop.flag"), "stop", Encoding.ASCII); } catch { }
            var sw = Stopwatch.StartNew();
            string statusPath = Path.Combine(_workDir, "tun-status.json");
            while (sw.ElapsedMilliseconds < 6000)
            {
                if (!File.Exists(statusPath)) break;
                try
                {
                    using var doc = JsonDocument.Parse(File.ReadAllText(statusPath, Encoding.UTF8));
                    string state = doc.RootElement.TryGetProperty("state", out var st) ? st.GetString() ?? "" : "";
                    if (state != "running") break;
                }
                catch { break; }
                Thread.Sleep(150);
            }
        }
        if (p != null)
        {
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
        CleanupWorkDir();
    }

    private void CleanupWorkDir()
    {
        string? dir = _workDir;
        _workDir = null;
        if (string.IsNullOrEmpty(dir)) return;
        try { Directory.Delete(dir, recursive: true); } catch { }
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

    private static string BuildConfig(LinkNetNode node, int port, int ctlPort, bool useTun = false,
        bool tunAllTraffic = false, string? dnsProvider = null, string? dnsCustomUrl = null,
        IReadOnlyList<string>? includeDomains = null, IReadOnlyList<string>? bypassDomains = null,
        IReadOnlyList<string>? bypassProcesses = null, IReadOnlyList<string>? tunnelProcesses = null)
    {
        var sb = new StringBuilder();
        sb.AppendLine("{");
        sb.Append("  \"mixed-port\": ").Append(port).AppendLine(",");
        sb.AppendLine("  \"allow-lan\": false,");
        sb.AppendLine("  \"bind-address\": \"127.0.0.1\",");
        sb.AppendLine("  \"mode\": \"rule\",");
        sb.AppendLine("  \"log-level\": \"info\",");
        sb.AppendLine("  \"ipv6\": false,");
        sb.AppendLine("  \"find-process-mode\": \"strict\",");
        sb.Append("  \"external-controller\": \"127.0.0.1:").Append(ctlPort).AppendLine("\",");
        sb.AppendLine("  \"proxies\": [");
        sb.Append("    ").Append(node.RawJson).AppendLine();
        sb.AppendLine("  ],");
        sb.AppendLine("  \"proxy-groups\": [");
        sb.Append("    {\"name\": \"LINKNET\", \"type\": \"select\", \"proxies\": [")
            .Append(JsonSerializer.Serialize(node.Name)).AppendLine("]}");
        sb.AppendLine("  ],");
        if (useTun)
        {
            string[] dnsServers = LinkNetDnsPresets.Resolve(dnsProvider, dnsCustomUrl);
            sb.AppendLine("  \"dns\": {");
            sb.AppendLine("    \"enable\": true,");
            sb.AppendLine("    \"ipv6\": false,");
            sb.AppendLine("    \"enhanced-mode\": \"fake-ip\",");
            sb.AppendLine("    \"fake-ip-range\": \"198.18.0.1/16\",");
            sb.AppendLine("    \"fake-ip-filter\": [\"*.lan\", \"*.local\", \"+.msftconnecttest.com\", \"+.msftncsi.com\", \"+.pool.ntp.org\"],");
            sb.Append("    \"default-nameserver\": [\"1.1.1.1\", \"8.8.8.8\"],").AppendLine();
            sb.Append("    \"nameserver\": [")
                .Append(string.Join(", ", dnsServers.Select(s => JsonSerializer.Serialize(s))))
                .AppendLine("]");
            sb.AppendLine("  },");
            sb.AppendLine("  \"tun\": {");
            sb.AppendLine("    \"enable\": true,");
            sb.AppendLine("    \"stack\": \"system\",");
            sb.AppendLine("    \"device\": \"ShadowLink\",");
            sb.AppendLine("    \"auto-route\": true,");
            sb.AppendLine("    \"auto-detect-interface\": true,");
            sb.AppendLine("    \"strict-route\": false,");
            sb.AppendLine("    \"dns-hijack\": [\"any:53\", \"tcp://any:53\"],");
            sb.AppendLine("    \"mtu\": 1500");
            sb.AppendLine("  },");
            var rules = new List<string>
            {
                "IP-CIDR,127.0.0.0/8,DIRECT,no-resolve",
                "IP-CIDR,10.0.0.0/8,DIRECT,no-resolve",
                "IP-CIDR,172.16.0.0/12,DIRECT,no-resolve",
                "IP-CIDR,192.168.0.0/16,DIRECT,no-resolve",
                "IP-CIDR,169.254.0.0/16,DIRECT,no-resolve",
                "IP-CIDR,224.0.0.0/4,DIRECT,no-resolve",
                "DOMAIN-SUFFIX,local,DIRECT",
                "DOMAIN-SUFFIX,lan,DIRECT",
                "DOMAIN-SUFFIX,msftconnecttest.com,DIRECT",
                "DOMAIN-SUFFIX,msftncsi.com,DIRECT",
            };
            var seenRules = new HashSet<string>(StringComparer.OrdinalIgnoreCase);
            var userBypass = LinkNetDomainRules.Parse(string.Join("\n", bypassDomains ?? Array.Empty<string>()));
            foreach (var d in userBypass)
            {
                string rule = $"DOMAIN-SUFFIX,{d},DIRECT";
                if (seenRules.Add(rule)) rules.Add(rule);
            }
            // Split tunneling по приложениям (Mihomo PROCESS-NAME, работает в TUN-режиме):
            // список «в обход» имеет приоритет над туннелем и доменными правилами.
            var bypassProcs = LinkNetProcessRules.NormalizeList(bypassProcesses);
            var tunnelProcsAll = LinkNetProcessRules.NormalizeList(tunnelProcesses);
            var tunnelProcs = tunnelProcsAll
                .Where(p => !bypassProcs.Contains(p, StringComparer.OrdinalIgnoreCase))
                .ToList();
            foreach (var proc in bypassProcs)
            {
                string rule = $"PROCESS-NAME,{proc},DIRECT";
                if (seenRules.Add(rule)) rules.Add(rule);
            }
            // Приложения из «только эти через туннель»: весь их трафик идёт через LINKNET
            // (в режиме «весь трафик» остальные приложения при этом пускаются напрямую).
            foreach (var proc in tunnelProcs)
            {
                string rule = $"PROCESS-NAME,{proc},LINKNET";
                if (seenRules.Add(rule)) rules.Add(rule);
            }
            if (tunAllTraffic)
            {
                if (tunnelProcsAll.Count > 0)
                {
                    // Whitelist приложений: всё, что не перечислено, — напрямую
                    // (даже если все перечисленные оказались в списке обхода).
                    rules.Add("MATCH,DIRECT");
                }
                else
                {
                    rules.Add("MATCH,LINKNET");
                }
            }
            else
            {
                var userInclude = LinkNetDomainRules.Parse(string.Join("\n", includeDomains ?? Array.Empty<string>()));
                var include = new List<string>();
                var seenInclude = new HashSet<string>(StringComparer.OrdinalIgnoreCase);
                foreach (var d in LinkNetDomainRules.YouTubeDomains)
                    if (seenInclude.Add(d)) include.Add(d);
                foreach (var d in userInclude)
                    if (seenInclude.Add(d)) include.Add(d);
                foreach (var d in include)
                {
                    string rule = string.Equals(d, LinkNetDomainRules.YouTubeApiHost, StringComparison.OrdinalIgnoreCase)
                        ? $"DOMAIN,{d},LINKNET"
                        : $"DOMAIN-SUFFIX,{d},LINKNET";
                    if (seenRules.Add(rule)) rules.Add(rule);
                }
                rules.Add("MATCH,DIRECT");
            }
            sb.AppendLine("  \"rules\": [");
            for (int i = 0; i < rules.Count; i++)
                sb.Append("    ").Append(JsonSerializer.Serialize(rules[i])).Append(i == rules.Count - 1 ? "\n" : ",\n");
            sb.AppendLine("  ]");
        }
        else
        {
            sb.AppendLine("  \"rules\": [\"MATCH,LINKNET\"]");
        }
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
        int port = LinkNetController.ReserveFreePort();
        using var core = new LinkNetController();
        try
        {
            return await TestNodeOnPortAsync(node, core, port, ct).ConfigureAwait(false);
        }
        finally
        {
            core.Stop();
            LinkNetController.ReleaseFreePort(port);
        }
    }

    private static async Task<LinkNetProbeResult> TestNodeOnPortAsync(LinkNetNode node, LinkNetController core,
        int port, CancellationToken ct)
    {
        try
        {
            await core.StartAsync(node, port, null, ct).ConfigureAwait(false);
        }
        catch (OperationCanceledException) when (ct.IsCancellationRequested) { throw; }
        catch (Exception ex)
        {
            return new LinkNetProbeResult(false, false, false, 0, "", "", ex.Message);
        }

        return await TestOnPortAsync(port, ct).ConfigureAwait(false);
    }

    /// <summary>Проверка уже запущенного локального SOCKS-порта Link NET (canary-автопилот).</summary>
    public static async Task<LinkNetProbeResult> TestOnPortAsync(int port, CancellationToken ct)
    {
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
                string reason = "";
                if (root.TryGetProperty("playabilityStatus", out var pl))
                {
                    if (pl.TryGetProperty("status", out var st) && st.ValueKind == JsonValueKind.String)
                        status = st.GetString() ?? "";
                    if (pl.TryGetProperty("reason", out var rs) && rs.ValueKind == JsonValueKind.String)
                        reason = rs.GetString() ?? "";
                }
                if (status != "OK")
                {
                    if (string.Equals(status, "LOGIN_REQUIRED", StringComparison.OrdinalIgnoreCase))
                        detail = "YouTube требует вход/подтверждение «не робот» для выходного IP (туннель работает)" +
                                 (reason.Length > 0 ? $": {reason}" : "");
                    else
                        detail = $"API {status}" + (reason.Length > 0 ? $": {reason}" : "");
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

internal sealed record LinkNetNodeTestInfo(
    bool Ok, bool ApiOk, bool VideoOk, long Kbps, string ExitIp, string VideoHost, string Detail, DateTimeOffset TestedUtc);

/// <summary>Кэш результатов проверки узлов (чтобы статус и скорость были видны и после перезапуска).</summary>
internal static class LinkNetTestStore
{
    private static readonly object Sync = new();
    private static Dictionary<string, LinkNetNodeTestInfo>? _cache;

    public static LinkNetNodeTestInfo? Get(string name)
    {
        lock (Sync)
        {
            EnsureLoaded();
            return _cache!.TryGetValue(name, out var info) ? info : null;
        }
    }

    public static void Set(string name, LinkNetNodeTestInfo info)
    {
        lock (Sync)
        {
            EnsureLoaded();
            _cache![name] = info;
            SaveLocked();
        }
    }

    public static bool IsFresh(LinkNetNodeTestInfo? info, TimeSpan? ttl = null) =>
        info != null && DateTimeOffset.UtcNow - info.TestedUtc <= (ttl ?? TimeSpan.FromMinutes(30));

    private static void EnsureLoaded()
    {
        if (_cache != null) return;
        try
        {
            if (File.Exists(AppPaths.LinkNetTestsPath))
            {
                _cache = JsonSerializer.Deserialize<Dictionary<string, LinkNetNodeTestInfo>>(
                    File.ReadAllText(AppPaths.LinkNetTestsPath, Encoding.UTF8)) ??
                    new Dictionary<string, LinkNetNodeTestInfo>(StringComparer.OrdinalIgnoreCase);
            }
            else
            {
                _cache = new Dictionary<string, LinkNetNodeTestInfo>(StringComparer.OrdinalIgnoreCase);
            }
        }
        catch
        {
            _cache = new Dictionary<string, LinkNetNodeTestInfo>(StringComparer.OrdinalIgnoreCase);
        }
    }

    private static void SaveLocked()
    {
        try
        {
            AppPaths.EnsureDirectories();
            var tmp = AppPaths.LinkNetTestsPath + ".tmp";
            File.WriteAllText(tmp, JsonSerializer.Serialize(_cache, new JsonSerializerOptions { WriteIndented = true }),
                new UTF8Encoding(false));
            File.Move(tmp, AppPaths.LinkNetTestsPath, overwrite: true);
        }
        catch { }
    }
}

/// <summary>
/// Пакетная проверка узлов Link NET: параллельно по 4 узла, с приоритетом выбранного узла и
/// типов, которые чаще работают для YouTube (hysteria/hysteria2/vless/anytls/ss/socks5).
/// Возвращает первый рабочий (самый быстрый в текущей пачке) узел или null.
/// </summary>
internal static class LinkNetAutoTester
{
    public const int BatchSize = 4;

    public static async Task<LinkNetNode?> PickWorkingAsync(
        IReadOnlyList<LinkNetNode> nodes,
        string? preferredName,
        Action<LinkNetNode, LinkNetNodeTestInfo?>? progress,
        Action<string>? log,
        CancellationToken ct,
        int maxBatches = int.MaxValue,
        bool ignoreFreshCache = false,
        bool stopAfterFirstOkBatch = false)
    {
        if (nodes.Count == 0) return null;
        var preferred = nodes.FirstOrDefault(n =>
            !string.IsNullOrEmpty(preferredName) &&
            n.Name.Equals(preferredName, StringComparison.OrdinalIgnoreCase));

        // Свежий успешный результат из кэша — только для быстрого автозапуска;
        // ручной «Автоподбор узла» (ignoreFreshCache) всегда перепроверяет все узлы.
        if (!ignoreFreshCache)
        {
            if (preferred != null)
            {
                var pInfo = LinkNetTestStore.Get(preferred.Name);
                if (pInfo != null && pInfo.Ok && LinkNetTestStore.IsFresh(pInfo))
                {
                    progress?.Invoke(preferred, pInfo);
                    return preferred;
                }
            }
            LinkNetNode? bestFresh = null;
            LinkNetNodeTestInfo? bestFreshInfo = null;
            foreach (var n in nodes)
            {
                ct.ThrowIfCancellationRequested();
                var info = LinkNetTestStore.Get(n.Name);
                if (info == null || !info.Ok || !LinkNetTestStore.IsFresh(info)) continue;
                if (bestFreshInfo == null || info.Kbps > bestFreshInfo.Kbps)
                {
                    bestFresh = n;
                    bestFreshInfo = info;
                }
            }
            if (bestFresh != null && bestFreshInfo != null)
            {
                log?.Invoke($"Использую свежий результат проверки: {bestFresh.Name} ({bestFreshInfo.Kbps} КБ/с).");
                progress?.Invoke(bestFresh, bestFreshInfo);
                return bestFresh;
            }
        }

        static int TypeRank(string type) => type switch
        {
            "hysteria" => 0,
            "hysteria2" => 1,
            "vless" => 2,
            "anytls" => 3,
            "ss" => 4,
            "socks5" => 5,
            _ => 6,
        };

        var queue = new List<LinkNetNode>();
        if (preferred != null) queue.Add(preferred);
        foreach (var n in nodes
                     .Where(n => preferred == null || !n.Name.Equals(preferred.Name, StringComparison.OrdinalIgnoreCase))
                     .OrderBy(n => TypeRank(n.Type))
                     .ThenBy(n => n.Name))
            queue.Add(n);

        int checkedCount = 0, okCount = 0, batches = 0;
        LinkNetNode? bestNode = null;
        LinkNetNodeTestInfo? bestInfo = null;
        // Проходим все узлы (в пределах maxBatches), а не останавливаемся на первой удачной пачке:
        // в конце выбираем самый быстрый рабочий узел из всех проверенных.
        for (int i = 0; i < queue.Count; i += BatchSize)
        {
            ct.ThrowIfCancellationRequested();
            if (batches >= maxBatches) break;
            batches++;
            var batch = queue.Skip(i).Take(BatchSize).ToList();
            var tasks = batch.Select(async n =>
            {
                progress?.Invoke(n, null);
                LinkNetNodeTestInfo info;
                try
                {
                    var r = await LinkNetProbe.TestNodeAsync(n, ct).ConfigureAwait(false);
                    info = new LinkNetNodeTestInfo(r.Ok, r.ApiOk, r.VideoOk, r.Kbps, r.ExitIp,
                        r.VideoHost, r.Detail, DateTimeOffset.UtcNow);
                }
                catch (OperationCanceledException) when (ct.IsCancellationRequested)
                {
                    throw;
                }
                catch (Exception ex)
                {
                    info = new LinkNetNodeTestInfo(false, false, false, 0, "", "", ex.Message, DateTimeOffset.UtcNow);
                }
                LinkNetTestStore.Set(n.Name, info);
                progress?.Invoke(n, info);
                return (node: n, info);
            }).ToList();
            var results = await Task.WhenAll(tasks).ConfigureAwait(false);
            checkedCount += results.Length;
            foreach (var r in results)
            {
                if (!r.info.Ok) continue;
                okCount++;
                if (bestInfo == null || r.info.Kbps > bestInfo.Kbps)
                {
                    bestNode = r.node;
                    bestInfo = r.info;
                }
            }
            log?.Invoke($"Проверено {checkedCount}/{queue.Count}, рабочих: {okCount}." +
                        (bestNode != null && bestInfo != null
                            ? $" Лучший: {bestNode.Name} ({bestInfo.Kbps} КБ/с)."
                            : ""));
            if (stopAfterFirstOkBatch && okCount > 0) break;
        }
        if (bestNode != null && bestInfo != null)
            log?.Invoke($"Автоподбор завершён: проверено {checkedCount}/{queue.Count}, " +
                        $"выбран {bestNode.Name} ({bestInfo.Kbps} КБ/с).");
        return bestNode;
    }
}
