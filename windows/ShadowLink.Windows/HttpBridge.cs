using System.Collections.Concurrent;
using System.Diagnostics;
using System.Net;
using System.Net.Sockets;
using System.Text;

namespace ShadowLink.Windows;

/// <summary>
/// Небольшой локальный HTTP-прокси (CONNECT + обычный HTTP), который пересылает
/// соединения в SOCKS5-движок ciadpi. Нужен, чтобы системный прокси Windows и
/// браузеры могли пользоваться DPI-обходом без ручной настройки SOCKS.
/// </summary>
internal sealed class HttpBridge : IAsyncDisposable
{
    private readonly int _socksPort;
    private readonly string? _hostMapPath;
    private readonly bool _warmGooglevideoDoh;
    private readonly Action<string>? _log;
    private readonly Func<int>? _linkNetPortProvider;
    private readonly ConcurrentDictionary<string, byte> _linkNetLogged = new(StringComparer.OrdinalIgnoreCase);
    private readonly ConcurrentDictionary<string, Lazy<Task<bool>>> _warmTasks = new(StringComparer.OrdinalIgnoreCase);
    // Хосты GGC, которые не отдали данные: до этого времени их CONNECT отклоняется сразу (502).
    private readonly ConcurrentDictionary<string, DateTime> _ggcDeadUntil = new(StringComparer.OrdinalIgnoreCase);
    private readonly object _hostMapLock = new();
    private readonly ConcurrentDictionary<TcpClient, byte> _clients = new();
    private TcpListener? _listener;
    private CancellationTokenSource? _cts;
    private Task? _acceptTask;
    private int _deadHintShown;

    private const int GgcStallTimeoutMs = 4000;
    private const int GgcFastFailBytes = 64 * 1024;
    private static readonly TimeSpan DeadCacheTtl = TimeSpan.FromSeconds(30);

    public int Port { get; }
    public string ListenAddress => $"127.0.0.1:{Port}";

    public HttpBridge(int listenPort, int socksPort, string? hostMapPath = null, bool warmGooglevideoDoh = false,
        Action<string>? log = null, Func<int>? linkNetPortProvider = null)
    {
        Port = listenPort;
        _socksPort = socksPort;
        _hostMapPath = hostMapPath;
        _warmGooglevideoDoh = warmGooglevideoDoh;
        _log = log;
        _linkNetPortProvider = linkNetPortProvider;
    }

    /// <summary>
    /// Перед CONNECT к *.googlevideo.com / *.c.youtube.com резолвит имя через DoH и дописывает IP
    /// в host-map, чтобы ciadpi не брал для динамического GGC-хоста подменённый системный DNS.
    /// Параллельные CONNECT к одному новому хосту ждут один и тот же DoH-резолв (иначе второй
    /// CONNECT уходил в движок до записи IP и попадал на подменённый системный DNS).
    /// </summary>
    private async Task WarmHostAsync(string rawHost, CancellationToken ct)
    {
        if (!_warmGooglevideoDoh || string.IsNullOrWhiteSpace(_hostMapPath)) return;
        var host = rawHost.Trim().TrimEnd('.').ToLowerInvariant();
        if (host.Length == 0 ||
            !(host.EndsWith("googlevideo.com", StringComparison.Ordinal) ||
              host.EndsWith(".c.youtube.com", StringComparison.Ordinal))) return;
        if (IPAddress.TryParse(host, out _)) return;
        var lazy = _warmTasks.GetOrAdd(host, h => new Lazy<Task<bool>>(
            () => ResolveAndAppendHostAsync(h), LazyThreadSafetyMode.ExecutionAndPublication));
        bool ok;
        try
        {
            ok = await lazy.Value.WaitAsync(ct).ConfigureAwait(false);
        }
        catch (OperationCanceledException) when (ct.IsCancellationRequested)
        {
            throw;
        }
        catch
        {
            ok = false;
        }
        if (!ok)
            _warmTasks.TryRemove(host, out _);
    }

    private async Task<bool> ResolveAndAppendHostAsync(string host)
    {
        try
        {
            var ips = await DohResolver.ResolveAsync(host, null, CancellationToken.None).ConfigureAwait(false);
            if (ips.Count == 0) return false;
            lock (_hostMapLock)
            {
                var dir = Path.GetDirectoryName(_hostMapPath);
                if (!string.IsNullOrEmpty(dir)) Directory.CreateDirectory(dir);
                using var fs = new FileStream(_hostMapPath!, FileMode.Append, FileAccess.Write,
                    FileShare.ReadWrite | FileShare.Delete);
                using var sw = new StreamWriter(fs, new UTF8Encoding(false));
                foreach (var ip in ips) sw.WriteLine($"{host} {ip}");
                sw.Flush();
            }
            return true;
        }
        catch
        {
            return false;
        }
    }

    private static bool IsGgcMediaHost(string host)
    {
        if (!host.StartsWith("rr", StringComparison.OrdinalIgnoreCase)) return false;
        int sep = host.IndexOf("---sn-", StringComparison.OrdinalIgnoreCase);
        if (sep < 3) return false;
        for (int i = 2; i < sep; i++)
            if (!char.IsDigit(host[i])) return false;
        return host.EndsWith(".googlevideo.com", StringComparison.OrdinalIgnoreCase) ||
               host.EndsWith(".c.youtube.com", StringComparison.OrdinalIgnoreCase);
    }

    /// <summary>
    /// Хосты YouTube, которые при включённой маршрутизации идут через Link NET целиком
    /// (страница, API и видео с одного выходного IP, чтобы подпись googlevideo совпадала).
    /// </summary>
    private static bool IsYouTubeTunnelHost(string host)
    {
        host = host.TrimEnd('.').ToLowerInvariant();
        return host == "youtube.com" || host.EndsWith(".youtube.com", StringComparison.Ordinal) ||
               host == "youtu.be" || host.EndsWith(".youtu.be", StringComparison.Ordinal) ||
               host == "youtube-nocookie.com" || host.EndsWith(".youtube-nocookie.com", StringComparison.Ordinal) ||
               host == "googlevideo.com" || host.EndsWith(".googlevideo.com", StringComparison.Ordinal) ||
               host.Equals("youtubei.googleapis.com", StringComparison.Ordinal) ||
               host == "ytimg.com" || host.EndsWith(".ytimg.com", StringComparison.Ordinal) ||
               host.EndsWith(".c.youtube.com", StringComparison.Ordinal);
    }

    private bool IsGgcDead(string host) =>
        _ggcDeadUntil.TryGetValue(host, out var until) && until > DateTime.UtcNow;

    private void MarkGgcDead(string host, string reason)
    {
        var now = DateTime.UtcNow;
        bool already = _ggcDeadUntil.TryGetValue(host, out var old) && old > now;
        _ggcDeadUntil[host] = now + DeadCacheTtl;
        if (already) return;
        _log?.Invoke($"Мост: GGC-узел {host} не отдаёт данные ({reason}) — соединение прервано, CONNECT к узлу " +
                     $"на {DeadCacheTtl.TotalSeconds:0} с будет отклоняться сразу (502).");
        if (Interlocked.Exchange(ref _deadHintShown, 1) == 0)
            _log?.Invoke("Мост: недоступные GGC-узлы YouTube теперь отклоняются сразу, чтобы плеер успел переключиться " +
                         "на рабочий узел; если видео не играет — узел заблокирован провайдером (нужен другой ролик/VPN).");
    }

    public void Start()
    {
        if (_listener != null) return;
        _cts = new CancellationTokenSource();
        _listener = new TcpListener(IPAddress.Loopback, Port);
        _listener.Start();
        _acceptTask = Task.Run(() => AcceptLoopAsync(_cts.Token));
    }

    private async Task AcceptLoopAsync(CancellationToken ct)
    {
        var listener = _listener;
        if (listener == null) return;
        while (!ct.IsCancellationRequested)
        {
            TcpClient client;
            try
            {
                client = await listener.AcceptTcpClientAsync(ct).ConfigureAwait(false);
            }
            catch (OperationCanceledException) { break; }
            catch (ObjectDisposedException) { break; }
            catch (SocketException) when (ct.IsCancellationRequested) { break; }
            catch (SocketException) { continue; }
            _clients.TryAdd(client, 0);
            _ = Task.Run(async () =>
            {
                try
                {
                    await HandleClientAsync(client, ct).ConfigureAwait(false);
                }
                catch { }
                finally
                {
                    _clients.TryRemove(client, out _);
                    try { client.Dispose(); } catch { }
                }
            });
        }
    }

    private async Task HandleClientAsync(TcpClient client, CancellationToken ct)
    {
        client.NoDelay = true;
        using var clientStream = client.GetStream();
        var parsed = await ReadHeadersAsync(clientStream, ct).ConfigureAwait(false);
        if (parsed == null) return;
        var (headers, rest) = parsed.Value;
        string headerText = Encoding.Latin1.GetString(headers);
        var lines = headerText.Split("\r\n", StringSplitOptions.RemoveEmptyEntries);
        if (lines.Length == 0) return;
        var first = lines[0].Split(' ', StringSplitOptions.RemoveEmptyEntries);
        if (first.Length < 3) return;
        string method = first[0];
        string target = first[1];
        string version = first[2];

        if (method.Equals("CONNECT", StringComparison.OrdinalIgnoreCase))
        {
            var (host, port) = SplitHostPort(target, 443);
            if (host.Length == 0) return;
            host = host.Trim().TrimEnd('.').ToLowerInvariant();
            int linkNetPort = _linkNetPortProvider?.Invoke() ?? 0;
            if (linkNetPort > 0 && IsYouTubeTunnelHost(host))
            {
                if (_linkNetLogged.TryAdd(host, 0))
                    _log?.Invoke($"Мост: {host} → Link NET (127.0.0.1:{linkNetPort}).");
                using var tunneled = await ConnectViaSocksAsync(host, port, ct, linkNetPort).ConfigureAwait(false);
                await clientStream.WriteAsync(Encoding.ASCII.GetBytes("HTTP/1.1 200 Connection Established\r\nProxy-Agent: ShadowLink\r\n\r\n"), ct)
                    .ConfigureAwait(false);
                if (rest.Length > 0)
                    await tunneled.GetStream().WriteAsync(rest, ct).ConfigureAwait(false);
                await RelayAsync(client, tunneled, ct).ConfigureAwait(false);
                return;
            }
            await WarmHostAsync(host, ct).ConfigureAwait(false);
            bool ggcHost = IsGgcMediaHost(host);
            if (ggcHost && IsGgcDead(host))
            {
                await WriteSimpleResponseAsync(clientStream, "502 Bad Gateway", "", ct).ConfigureAwait(false);
                return;
            }
            using var remote = await ConnectViaSocksAsync(host, port, ct).ConfigureAwait(false);
            await clientStream.WriteAsync(Encoding.ASCII.GetBytes("HTTP/1.1 200 Connection Established\r\nProxy-Agent: ShadowLink\r\n\r\n"), ct)
                .ConfigureAwait(false);
            if (rest.Length > 0)
                await remote.GetStream().WriteAsync(rest, ct).ConfigureAwait(false);
            if (ggcHost)
                await RelayGgcAsync(client, remote, host, ct).ConfigureAwait(false);
            else
                await RelayAsync(client, remote, ct).ConfigureAwait(false);
            return;
        }

        // Обычный HTTP-запрос через прокси: GET http://host/path HTTP/1.1
        string? connectHost = null;
        int connectPort = 80;
        string newRequestLine;
        if (Uri.TryCreate(target, UriKind.Absolute, out var absUri) &&
            (absUri.Scheme == Uri.UriSchemeHttp))
        {
            connectHost = absUri.Host;
            connectPort = absUri.IsDefaultPort ? 80 : absUri.Port;
            newRequestLine = $"{method} {absUri.PathAndQuery} {version}";
        }
        else if (target.StartsWith('/'))
        {
            var hostHeader = lines.Skip(1).FirstOrDefault(l => l.StartsWith("Host:", StringComparison.OrdinalIgnoreCase));
            if (hostHeader == null) return;
            var (h, p) = SplitHostPort(hostHeader[5..].Trim(), 80);
            connectHost = h;
            connectPort = p;
            newRequestLine = $"{method} {target} {version}";
        }
        else
        {
            await WriteSimpleResponseAsync(clientStream, "400 Bad Request", "Bad proxy request", ct).ConfigureAwait(false);
            return;
        }
        if (string.IsNullOrWhiteSpace(connectHost)) return;
        await WarmHostAsync(connectHost, ct).ConfigureAwait(false);

        using var origin = await ConnectViaSocksAsync(connectHost, connectPort, ct).ConfigureAwait(false);
        var sb = new StringBuilder();
        sb.Append(newRequestLine).Append("\r\n");
        bool hasHost = false;
        foreach (var line in lines.Skip(1))
        {
            if (line.StartsWith("Proxy-Connection:", StringComparison.OrdinalIgnoreCase) ||
                line.StartsWith("Proxy-Authorization:", StringComparison.OrdinalIgnoreCase) ||
                line.StartsWith("Connection:", StringComparison.OrdinalIgnoreCase))
                continue;
            if (line.StartsWith("Host:", StringComparison.OrdinalIgnoreCase)) hasHost = true;
            sb.Append(line).Append("\r\n");
        }
        if (!hasHost) sb.Append("Host: ").Append(connectHost).Append("\r\n");
        sb.Append("Connection: close\r\n\r\n");
        await origin.GetStream().WriteAsync(Encoding.Latin1.GetBytes(sb.ToString()), ct).ConfigureAwait(false);
        if (rest.Length > 0)
            await origin.GetStream().WriteAsync(rest, ct).ConfigureAwait(false);
        await RelayAsync(client, origin, ct).ConfigureAwait(false);
    }

    private static async Task WriteSimpleResponseAsync(NetworkStream stream, string status, string body, CancellationToken ct)
    {
        var payload = Encoding.ASCII.GetBytes($"HTTP/1.1 {status}\r\nContent-Type: text/plain\r\nContent-Length: {body.Length}\r\nConnection: close\r\n\r\n{body}");
        try { await stream.WriteAsync(payload, ct).ConfigureAwait(false); } catch { }
    }

    private static (string host, int port) SplitHostPort(string value, int defaultPort)
    {
        value = value.Trim();
        if (value.StartsWith('['))
        {
            int close = value.IndexOf(']');
            if (close < 0) return ("", defaultPort);
            string h6 = value[1..close];
            if (close + 1 < value.Length && value[close + 1] == ':' &&
                int.TryParse(value[(close + 2)..], out int p6)) return (h6, p6);
            return (h6, defaultPort);
        }
        int idx = value.LastIndexOf(':');
        if (idx > 0 && value.IndexOf(':') == idx && int.TryParse(value[(idx + 1)..], out int p))
            return (value[..idx], p);
        return (value, defaultPort);
    }

    private static async Task<(byte[] headers, byte[] rest)?> ReadHeadersAsync(NetworkStream stream, CancellationToken ct)
    {
        var ms = new MemoryStream();
        var buf = new byte[8192];
        while (ms.Length < 65536)
        {
            int n;
            try { n = await stream.ReadAsync(buf, ct).ConfigureAwait(false); }
            catch { return null; }
            if (n == 0) return null;
            ms.Write(buf, 0, n);
            var data = ms.GetBuffer();
            int len = (int)ms.Length;
            int end = IndexOfHeaderEnd(data, len);
            if (end >= 0)
            {
                var all = new byte[len];
                Buffer.BlockCopy(data, 0, all, 0, len);
                int headerLen = end + 4;
                var headers = new byte[headerLen];
                Buffer.BlockCopy(all, 0, headers, 0, headerLen);
                var rest = new byte[len - headerLen];
                Buffer.BlockCopy(all, headerLen, rest, 0, rest.Length);
                return (headers, rest);
            }
        }
        return null;
    }

    private static int IndexOfHeaderEnd(byte[] data, int len)
    {
        for (int i = 0; i + 3 < len; i++)
        {
            if (data[i] == 13 && data[i + 1] == 10 && data[i + 2] == 13 && data[i + 3] == 10) return i;
        }
        return -1;
    }

    private async Task<TcpClient> ConnectViaSocksAsync(string host, int port, CancellationToken ct, int? socksPort = null)
    {
        var tcp = new TcpClient { NoDelay = true };
        try
        {
            await tcp.ConnectAsync(IPAddress.Loopback, socksPort ?? _socksPort, ct).ConfigureAwait(false);
            var s = tcp.GetStream();
            await s.WriteAsync(new byte[] { 5, 1, 0 }, ct).ConfigureAwait(false);
            var greeting = new byte[2];
            await s.ReadExactlyAsync(greeting, ct).ConfigureAwait(false);
            if (greeting[0] != 5 || greeting[1] != 0)
                throw new IOException("SOCKS5: метод аутентификации не поддержан");

            using var req = new MemoryStream();
            req.WriteByte(5);
            req.WriteByte(1); // CONNECT
            req.WriteByte(0);
            if (IPAddress.TryParse(host, out var ip))
            {
                if (ip.AddressFamily == AddressFamily.InterNetwork)
                {
                    req.WriteByte(1);
                    req.Write(ip.GetAddressBytes());
                }
                else
                {
                    req.WriteByte(4);
                    req.Write(ip.GetAddressBytes());
                }
            }
            else
            {
                var name = Encoding.ASCII.GetBytes(host);
                if (name.Length == 0 || name.Length > 255) throw new IOException("SOCKS5: недопустимый хост");
                req.WriteByte(3);
                req.WriteByte((byte)name.Length);
                req.Write(name);
            }
            req.WriteByte((byte)(port >> 8));
            req.WriteByte((byte)(port & 0xff));
            await s.WriteAsync(req.ToArray(), ct).ConfigureAwait(false);

            var head = new byte[4];
            await s.ReadExactlyAsync(head, ct).ConfigureAwait(false);
            if (head[0] != 5 || head[1] != 0)
                throw new IOException($"SOCKS5: соединение отклонено (код {head[1]})");
            int addrLen = head[3] switch
            {
                1 => 4,
                4 => 16,
                3 => await ReadOneAsync(s, ct).ConfigureAwait(false),
                _ => throw new IOException("SOCKS5: неизвестный тип адреса")
            };
            var tail = new byte[addrLen + 2];
            await s.ReadExactlyAsync(tail, ct).ConfigureAwait(false);
            return tcp;
        }
        catch
        {
            tcp.Dispose();
            throw;
        }
    }

    private static async Task<int> ReadOneAsync(NetworkStream s, CancellationToken ct)
    {
        var b = new byte[1];
        await s.ReadExactlyAsync(b, ct).ConfigureAwait(false);
        return b[0];
    }

    private static async Task RelayAsync(TcpClient a, TcpClient b, CancellationToken ct)
    {
        using var aStream = a.GetStream();
        using var bStream = b.GetStream();
        var t1 = CopyDirectionAsync(aStream, bStream, ct);
        var t2 = CopyDirectionAsync(bStream, aStream, ct);
        await Task.WhenAll(t1, t2).ConfigureAwait(false);
    }

    private static async Task CopyDirectionAsync(NetworkStream source, NetworkStream dest, CancellationToken ct)
    {
        try
        {
            await source.CopyToAsync(dest, ct).ConfigureAwait(false);
        }
        catch { }
        finally
        {
            try { dest.Socket.Shutdown(SocketShutdown.Send); } catch { }
        }
    }

    private sealed class RelayCounters
    {
        public long Up;
        public long Down;
        // Момент первого байта клиента после последнего ответа сервера; 0 — ожидания нет.
        public long StallSinceTicks;
    }

    /// <summary>
    /// Туннель к GGC-хосту с контролем ответа. Заблокированный провайдером узел принимает
    /// CONNECT, но не отвечает на ClientHello/запрос: если после байтов клиента сервер не прислал
    /// ничего дольше 4 с, а суммарно получено меньше 64 КБ — рвём соединение и помечаем хост
    /// мёртвым, чтобы следующие CONNECT отклонялись сразу (502) и плеер быстрее переключился.
    /// После получения >= 64 КБ поток не трогаем (не убиваем воспроизведение).
    /// </summary>
    private async Task RelayGgcAsync(TcpClient a, TcpClient b, string host, CancellationToken ct)
    {
        using var aStream = a.GetStream();
        using var bStream = b.GetStream();
        using var relayCts = CancellationTokenSource.CreateLinkedTokenSource(ct);
        var counters = new RelayCounters();
        var t1 = CopyCountAsync(aStream, bStream, counters, fromClient: true, relayCts.Token);
        var t2 = CopyCountAsync(bStream, aStream, counters, fromClient: false, relayCts.Token);
        var both = Task.WhenAll(t1, t2);
        bool killed = false;
        while (!both.IsCompleted)
        {
            var delay = Task.Delay(200, ct);
            var done = await Task.WhenAny(both, delay).ConfigureAwait(false);
            if (done == both) break;
            if (ct.IsCancellationRequested) break;
            long down = Interlocked.Read(ref counters.Down);
            if (down >= GgcFastFailBytes) continue;
            long stallSince = Interlocked.Read(ref counters.StallSinceTicks);
            if (stallSince == 0) continue;
            long idleMs = (Stopwatch.GetTimestamp() - stallSince) * 1000L / Stopwatch.Frequency;
            if (idleMs < GgcStallTimeoutMs) continue;
            killed = true;
            try { relayCts.Cancel(); } catch { }
            try { a.Close(); } catch { }
            try { b.Close(); } catch { }
            break;
        }
        try { await both.ConfigureAwait(false); } catch { }
        if (killed)
            MarkGgcDead(host,
                $"после запроса клиента нет ответа {GgcStallTimeoutMs} мс; отправлено {Interlocked.Read(ref counters.Up)} Б, " +
                $"получено {Interlocked.Read(ref counters.Down)} Б");
    }

    private static async Task CopyCountAsync(NetworkStream source, NetworkStream dest, RelayCounters counters,
        bool fromClient, CancellationToken ct)
    {
        var buf = new byte[16384];
        try
        {
            while (true)
            {
                int n = await source.ReadAsync(buf.AsMemory(0, buf.Length), ct).ConfigureAwait(false);
                if (n <= 0) break;
                if (fromClient)
                {
                    Interlocked.Add(ref counters.Up, n);
                    // Первый байт запроса клиента после ответа сервера запускает ожидание ответа.
                    Interlocked.CompareExchange(ref counters.StallSinceTicks, Stopwatch.GetTimestamp(), 0);
                }
                else
                {
                    Interlocked.Add(ref counters.Down, n);
                    // Сервер ответил — ожидание сброшено (поток идёт, не рвём).
                    Interlocked.Exchange(ref counters.StallSinceTicks, 0);
                }
                await dest.WriteAsync(buf.AsMemory(0, n), ct).ConfigureAwait(false);
            }
        }
        catch { }
        finally
        {
            try { dest.Socket.Shutdown(SocketShutdown.Send); } catch { }
        }
    }

    public async ValueTask DisposeAsync()
    {
        try { _cts?.Cancel(); } catch { }
        try { _listener?.Stop(); } catch { }
        foreach (var c in _clients.Keys)
        {
            try { c.Dispose(); } catch { }
        }
        if (_acceptTask != null)
        {
            try { await Task.WhenAny(_acceptTask, Task.Delay(1500)).ConfigureAwait(false); } catch { }
        }
        _cts?.Dispose();
        _listener = null;
        _acceptTask = null;
        _cts = null;
    }
}
