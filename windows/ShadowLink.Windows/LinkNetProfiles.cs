using System.Net;
using System.Text;
using System.Text.Json;
using System.Text.Json.Nodes;
using System.Text.RegularExpressions;

namespace ShadowLink.Windows;

/// <summary>Встроенные провайдеры DoH для TUN-режима Link NET (IP-адреса, без bootstrap-резолва).</summary>
internal static class LinkNetDnsPresets
{
    public static readonly (string Id, string Title)[] All =
    {
        ("cloudflare", "Cloudflare (1.1.1.1)"),
        ("google", "Google (8.8.8.8)"),
        ("quad9", "Quad9 (9.9.9.9)"),
        ("adguard", "AdGuard DNS (94.140.14.14)"),
        ("custom", "Свой DoH URL"),
    };

    public static string TitleOf(string id) =>
        All.FirstOrDefault(p => p.Id.Equals(id, StringComparison.OrdinalIgnoreCase)).Title ?? "Cloudflare (1.1.1.1)";

    public static string[] Resolve(string? providerId, string? customUrl)
    {
        switch ((providerId ?? "cloudflare").Trim().ToLowerInvariant())
        {
            case "google":
                return new[] { "https://8.8.8.8/dns-query", "https://8.8.4.4/dns-query" };
            case "quad9":
                return new[] { "https://9.9.9.9/dns-query", "https://149.112.112.112/dns-query" };
            case "adguard":
                return new[] { "https://94.140.14.14/dns-query", "https://94.140.15.15/dns-query" };
            case "custom":
                string c = (customUrl ?? "").Trim();
                if (Uri.TryCreate(c, UriKind.Absolute, out var u) &&
                    u.Scheme is "https" or "tls" or "quic" && !string.IsNullOrWhiteSpace(u.Host))
                    return new[] { c };
                break;
        }
        return new[] { "https://1.1.1.1/dns-query", "https://1.0.0.1/dns-query" };
    }
}

/// <summary>Нормализация доменов для правил split tunneling в TUN-режиме.</summary>
internal static class LinkNetDomainRules
{
    public static readonly string[] YouTubeDomains =
    {
        "youtube.com", "youtu.be", "youtube-nocookie.com", "googlevideo.com", "c.youtube.com", "ytimg.com",
    };
    public const string YouTubeApiHost = "youtubei.googleapis.com";

    public static List<string> Parse(string? text)
    {
        var list = new List<string>();
        var seen = new HashSet<string>(StringComparer.OrdinalIgnoreCase);
        if (string.IsNullOrWhiteSpace(text)) return list;
        foreach (var raw in text.Split(new[] { '\r', '\n', ',', ';', ' ', '\t' }, StringSplitOptions.RemoveEmptyEntries))
        {
            string d = raw.Trim().ToLowerInvariant();
            if (d.StartsWith("http://", StringComparison.Ordinal)) d = d[7..];
            else if (d.StartsWith("https://", StringComparison.Ordinal)) d = d[8..];
            int slash = d.IndexOf('/');
            if (slash >= 0) d = d[..slash];
            if (d.Contains('@')) continue;
            if (d.StartsWith("*.", StringComparison.Ordinal)) d = d[2..];
            else if (d.StartsWith(".", StringComparison.Ordinal)) d = d[1..];
            int colon = d.IndexOf(':');
            if (colon >= 0) d = d[..colon];
            if (d.Length == 0 || d.Length > 253) continue;
            if (IPAddress.TryParse(d, out _)) continue;
            if (!d.Contains('.') && d != "localhost") continue;
            if (!Regex.IsMatch(d, @"^[a-z0-9]([a-z0-9-]{0,61}[a-z0-9])?(\.[a-z0-9]([a-z0-9-]{0,61}[a-z0-9])?)*$")) continue;
            if (seen.Add(d)) list.Add(d);
        }
        return list;
    }
}

internal sealed class LinkNetSubscription
{
    public string Id { get; set; } = Guid.NewGuid().ToString("N")[..10];
    public string Title { get; set; } = "";
    public string Url { get; set; } = "";
    public DateTimeOffset UpdatedUtc { get; set; }
    public List<LinkNetNode> Nodes { get; set; } = new();
}

internal sealed class LinkNetProfileData
{
    public List<LinkNetSubscription> Subscriptions { get; set; } = new();
    public List<string> ManualLinks { get; set; } = new();
}

/// <summary>
/// Локальные профили Link NET: подписки (JSON Mihomo/Clash, base64-список или список ссылок)
/// и ссылки vless://, vmess://, ss://, hysteria2://, hy2://, anytls://, trojan://, socks5://.
/// </summary>
internal static class LinkNetProfiles
{
    private static readonly object Sync = new();
    private static readonly HttpClient Http = CreateHttp();
    private static readonly JsonSerializerOptions JsonOpts = new() { WriteIndented = true };

    private static HttpClient CreateHttp()
    {
        var handler = new SocketsHttpHandler
        {
            UseProxy = false,
            ConnectTimeout = TimeSpan.FromSeconds(10),
            AutomaticDecompression = DecompressionMethods.All,
            AllowAutoRedirect = true,
        };
        return new HttpClient(handler) { Timeout = TimeSpan.FromSeconds(25) };
    }

    public static LinkNetProfileData Load()
    {
        lock (Sync)
        {
            try
            {
                if (!File.Exists(AppPaths.LinkNetProfilesPath)) return new LinkNetProfileData();
                var data = JsonSerializer.Deserialize<LinkNetProfileData>(
                    File.ReadAllText(AppPaths.LinkNetProfilesPath, Encoding.UTF8), JsonOpts);
                if (data == null) return new LinkNetProfileData();
                data.Subscriptions ??= new List<LinkNetSubscription>();
                data.ManualLinks ??= new List<string>();
                foreach (var s in data.Subscriptions) s.Nodes ??= new List<LinkNetNode>();
                return data;
            }
            catch
            {
                return new LinkNetProfileData();
            }
        }
    }

    public static void Save(LinkNetProfileData data)
    {
        lock (Sync)
        {
            try
            {
                AppPaths.EnsureDirectories();
                var tmp = AppPaths.LinkNetProfilesPath + ".tmp";
                File.WriteAllText(tmp, JsonSerializer.Serialize(data, JsonOpts), new UTF8Encoding(false));
                File.Move(tmp, AppPaths.LinkNetProfilesPath, overwrite: true);
            }
            catch { }
        }
    }

    public static List<LinkNetNode> LoadUserNodes()
    {
        var data = Load();
        var nodes = new List<LinkNetNode>();
        foreach (var raw in data.ManualLinks)
        {
            if (TryParseLink(raw, out var node, out _) && node != null) nodes.Add(node);
        }
        foreach (var sub in data.Subscriptions)
            nodes.AddRange(sub.Nodes);
        return DedupeNames(nodes);
    }

    public static List<LinkNetNode> DedupeNames(List<LinkNetNode> nodes)
    {
        var used = new HashSet<string>(StringComparer.OrdinalIgnoreCase);
        var result = new List<LinkNetNode>(nodes.Count);
        foreach (var node in nodes)
        {
            string baseName = node.Name.Trim().Length > 0 ? node.Name.Trim() : $"{node.Type} {node.Server}:{node.Port}";
            string unique = baseName;
            int suffix = 2;
            while (!used.Add(unique)) unique = $"{baseName} #{suffix++}";
            result.Add(string.Equals(unique, node.Name, StringComparison.Ordinal) ? node : RenameNode(node, unique));
        }
        return result;
    }

    private static LinkNetNode RenameNode(LinkNetNode node, string newName)
    {
        try
        {
            var obj = JsonNode.Parse(node.RawJson)!.AsObject();
            obj["name"] = newName;
            return node with { Name = newName, RawJson = obj.ToJsonString() };
        }
        catch
        {
            return node with { Name = newName };
        }
    }

    /// <summary>Импорт вставленных пользователем ссылок (по одной в строке; допускается base64-блок).</summary>
    public static (int added, int parsed, int errors) AddManualLinks(string text)
    {
        var data = Load();
        int added = 0, parsed = 0, errors = 0;
        foreach (var line in ExtractLinkLines(text))
        {
            if (!TryParseLink(line, out var node, out _) || node == null)
            {
                errors++;
                continue;
            }
            parsed++;
            bool exists = data.ManualLinks.Any(x => x.Equals(line, StringComparison.OrdinalIgnoreCase));
            if (exists) continue;
            data.ManualLinks.Add(line);
            added++;
        }
        if (added > 0) Save(data);
        return (added, parsed, errors);
    }

    public static async Task<(List<LinkNetNode> Nodes, string Message)> FetchSubscriptionAsync(string url, CancellationToken ct)
    {
        string trimmed = (url ?? "").Trim();
        if (!Uri.TryCreate(trimmed, UriKind.Absolute, out var uri) ||
            (uri.Scheme != "http" && uri.Scheme != "https"))
            throw new InvalidOperationException("URL подписки должен начинаться с http:// или https://");
        using var req = new HttpRequestMessage(HttpMethod.Get, uri);
        req.Headers.TryAddWithoutValidation("User-Agent", "ShadowLink/0.3");
        using var resp = await Http.SendAsync(req, HttpCompletionOption.ResponseHeadersRead, ct).ConfigureAwait(false);
        if (!resp.IsSuccessStatusCode)
            throw new InvalidOperationException($"HTTP {(int)resp.StatusCode} при загрузке подписки");
        await using var stream = await resp.Content.ReadAsStreamAsync(ct).ConfigureAwait(false);
        using var ms = new MemoryStream();
        var buf = new byte[16384];
        int n;
        while ((n = await stream.ReadAsync(buf, ct).ConfigureAwait(false)) > 0)
        {
            ms.Write(buf, 0, n);
            if (ms.Length > 8 * 1024 * 1024)
                throw new InvalidOperationException("Подписка слишком большая (> 8 МБ)");
        }
        string text = Encoding.UTF8.GetString(ms.ToArray());
        var nodes = ParseContent(text, out int errors);
        if (nodes.Count == 0)
            throw new InvalidOperationException("Подписка не содержит поддерживаемых узлов" +
                                                (errors > 0 ? $" (не распознано строк: {errors})" : "") + ".");
        return (nodes, $"Узлов: {nodes.Count}" + (errors > 0 ? $", пропущено: {errors}" : ""));
    }

    private static IEnumerable<string> ExtractLinkLines(string text)
    {
        string t = (text ?? "").Trim().Trim('\uFEFF');
        if (t.Length == 0) yield break;
        if (!t.Contains("://", StringComparison.Ordinal))
        {
            string? decoded = TryDecodeBase64ToString(t);
            if (!string.IsNullOrWhiteSpace(decoded) && decoded.Contains("://", StringComparison.Ordinal))
                t = decoded;
        }
        foreach (var raw in t.Split(new[] { '\r', '\n' }, StringSplitOptions.RemoveEmptyEntries))
        {
            string line = raw.Trim();
            if (line.Length == 0 || line.StartsWith('#')) continue;
            if (line.Contains("://", StringComparison.Ordinal)) yield return line;
        }
    }

    public static List<LinkNetNode> ParseContent(string content, out int errors)
    {
        errors = 0;
        var result = new List<LinkNetNode>();
        string text = (content ?? "").Trim().Trim('\uFEFF');
        if (text.Length == 0) return result;
        if (text.StartsWith('{'))
        {
            var fromJson = LinkNetFeed.ParseProxiesJson(text);
            if (fromJson.Count > 0) return fromJson;
        }
        var seen = new HashSet<string>(StringComparer.OrdinalIgnoreCase);
        foreach (var line in ExtractLinkLines(text))
        {
            if (TryParseLink(line, out var node, out _) && node != null)
            {
                if (seen.Add(line)) result.Add(node);
            }
            else
            {
                errors++;
            }
        }
        return result;
    }

    private static string? TryDecodeBase64ToString(string text)
    {
        try
        {
            string s = Regex.Replace(text, @"\s+", "");
            s = s.Replace('-', '+').Replace('_', '/');
            int mod = s.Length % 4;
            if (mod == 2) s += "==";
            else if (mod == 3) s += "=";
            else if (mod == 1) return null;
            byte[] bytes = Convert.FromBase64String(s);
            return Encoding.UTF8.GetString(bytes);
        }
        catch
        {
            return null;
        }
    }

    public static bool TryParseLink(string line, out LinkNetNode? node, out string error)
    {
        node = null;
        error = "";
        string raw = (line ?? "").Trim();
        if (raw.Length == 0) return false;
        try
        {
            int schemeEnd = raw.IndexOf("://", StringComparison.Ordinal);
            if (schemeEnd <= 0) { error = "не найдена схема"; return false; }
            string scheme = raw[..schemeEnd].ToLowerInvariant();
            switch (scheme)
            {
                case "vless": return TryParseVless(raw, out node, out error);
                case "vmess": return TryParseVmess(raw, out node, out error);
                case "ss": return TryParseShadowsocks(raw, out node, out error);
                case "hysteria2":
                case "hy2": return TryParseHysteria2(raw, out node, out error);
                case "anytls": return TryParseAnytls(raw, out node, out error);
                case "trojan": return TryParseTrojan(raw, out node, out error);
                case "socks5":
                case "socks": return TryParseSocks5(raw, out node, out error);
                default:
                    error = $"схема {scheme}:// не поддерживается";
                    return false;
            }
        }
        catch (Exception ex)
        {
            error = ex.Message;
            return false;
        }
    }

    private static string CleanHost(string host)
    {
        string h = (host ?? "").Trim();
        if (h.StartsWith('[') && h.EndsWith(']')) h = h[1..^1];
        return h;
    }

    private static string FragmentName(Uri uri) =>
        Uri.UnescapeDataString((uri.Fragment ?? "").TrimStart('#'));

    private static string DefaultName(string prefix, string server, int port) =>
        string.IsNullOrWhiteSpace(prefix) ? $"{server}:{port}" : prefix.Trim();

    private static Dictionary<string, string> ParseQuery(string? query)
    {
        var dict = new Dictionary<string, string>(StringComparer.OrdinalIgnoreCase);
        string q = (query ?? "").TrimStart('?');
        if (q.Length == 0) return dict;
        foreach (var part in q.Split('&', StringSplitOptions.RemoveEmptyEntries))
        {
            int eq = part.IndexOf('=');
            string k = eq >= 0 ? part[..eq] : part;
            string v = eq >= 0 ? part[(eq + 1)..] : "";
            try { k = Uri.UnescapeDataString(k); v = Uri.UnescapeDataString(v); } catch { }
            if (k.Length > 0) dict[k] = v;
        }
        return dict;
    }

    private static string Q(Dictionary<string, string> q, params string[] keys)
    {
        foreach (var k in keys)
            if (q.TryGetValue(k, out var v) && !string.IsNullOrWhiteSpace(v)) return v.Trim();
        return "";
    }

    private static bool IsTrue(string? v) =>
        v is "1" || string.Equals(v, "true", StringComparison.OrdinalIgnoreCase);

    private static bool TryParseVless(string raw, out LinkNetNode? node, out string error)
    {
        node = null; error = "";
        if (!Uri.TryCreate(raw, UriKind.Absolute, out var uri)) { error = "некорректный URI"; return false; }
        string uuid = Uri.UnescapeDataString(uri.UserInfo);
        string server = CleanHost(uri.Host);
        int port = uri.Port;
        if (string.IsNullOrWhiteSpace(uuid) || server.Length == 0 || port is < 1 or > 65535)
        {
            error = "vless: нет uuid/сервера/порта"; return false;
        }
        var q = ParseQuery(uri.Query);
        string name = FragmentName(uri);
        if (name.Length == 0) name = DefaultName("", server, port);
        string security = Q(q, "security").ToLowerInvariant();
        string netType = Q(q, "type").ToLowerInvariant();
        if (netType.Length == 0) netType = "tcp";
        string sni = Q(q, "sni", "peer", "serverName");
        string fp = Q(q, "fp", "fingerprint");
        string flow = Q(q, "flow");
        string pbk = Q(q, "pbk", "public-key");
        string sid = Q(q, "sid", "short-id");
        string path = Q(q, "path");
        string host = Q(q, "host");
        string serviceName = Q(q, "serviceName", "service-name");
        string alpn = Q(q, "alpn");

        var obj = new JsonObject
        {
            ["name"] = name,
            ["type"] = "vless",
            ["server"] = server,
            ["port"] = port,
            ["uuid"] = uuid,
            ["udp"] = true,
        };
        if (security is "tls" or "reality")
        {
            obj["tls"] = true;
            if (sni.Length > 0) obj["servername"] = sni;
            if (fp.Length > 0) obj["client-fingerprint"] = fp;
            if (security == "reality")
            {
                if (pbk.Length == 0) { error = "vless reality: нет pbk"; return false; }
                obj["reality-opts"] = new JsonObject
                {
                    ["public-key"] = pbk,
                    ["short-id"] = sid,
                };
                if (!obj.ContainsKey("client-fingerprint")) obj["client-fingerprint"] = "chrome";
            }
            else
            {
                bool insecure = IsTrue(Q(q, "allowInsecure")) || IsTrue(Q(q, "insecure"));
                if (insecure) obj["skip-cert-verify"] = true;
            }
        }
        if (alpn.Length > 0)
            obj["alpn"] = new JsonArray(alpn.Split(',', StringSplitOptions.RemoveEmptyEntries).Select(x => (JsonNode?)JsonValue.Create(x.Trim())).ToArray());
        if (flow.Length > 0 && netType == "tcp") obj["flow"] = flow;
        if (netType == "ws" || netType == "websocket")
        {
            obj["network"] = "ws";
            var ws = new JsonObject { ["path"] = path.Length > 0 ? path : "/" };
            if (host.Length > 0) ws["headers"] = new JsonObject { ["Host"] = host };
            obj["ws-opts"] = ws;
        }
        else if (netType == "grpc")
        {
            obj["network"] = "grpc";
            obj["grpc-opts"] = new JsonObject { ["grpc-service-name"] = serviceName.Length > 0 ? serviceName : path };
        }
        else if (netType is "http" or "h2")
        {
            obj["network"] = "h2";
            var h2 = new JsonObject { ["path"] = path.Length > 0 ? path : "/" };
            if (host.Length > 0)
                h2["host"] = new JsonArray(host.Split(',', StringSplitOptions.RemoveEmptyEntries).Select(x => (JsonNode?)JsonValue.Create(x.Trim())).ToArray());
            obj["h2-opts"] = h2;
        }
        else if (netType != "tcp")
        {
            obj["network"] = netType;
        }
        node = new LinkNetNode(name, "vless", server, port, obj.ToJsonString());
        return true;
    }

    private static bool TryParseVmess(string raw, out LinkNetNode? node, out string error)
    {
        node = null; error = "";
        string payload = raw["vmess://".Length..];
        int hash = payload.IndexOf('#');
        if (hash >= 0) payload = payload[..hash];
        string? json = TryDecodeBase64ToString(payload);
        if (json == null) { error = "vmess: base64 не декодируется"; return false; }
        JsonDocument doc;
        try { doc = JsonDocument.Parse(json); }
        catch { error = "vmess: внутри не JSON"; return false; }
        using (doc)
        {
            var r = doc.RootElement;
            string name = GetStr(r, "ps");
            string server = GetStr(r, "add");
            string uuid = GetStr(r, "id");
            int port = GetInt(r, "port");
            if (string.IsNullOrWhiteSpace(server) || string.IsNullOrWhiteSpace(uuid) || port is < 1 or > 65535)
            {
                error = "vmess: нет server/id/port"; return false;
            }
            if (name.Length == 0) name = $"{server}:{port}";
            int aid = GetInt(r, "aid");
            string cipher = GetStr(r, "scy");
            if (cipher.Length == 0) cipher = "auto";
            string netType = GetStr(r, "net").ToLowerInvariant();
            if (netType.Length == 0) netType = "tcp";
            string host = GetStr(r, "host");
            string path = GetStr(r, "path");
            string sni = GetStr(r, "sni");
            string fp = GetStr(r, "fp");
            string alpn = GetStr(r, "alpn");
            bool tls = string.Equals(GetStr(r, "tls"), "tls", StringComparison.OrdinalIgnoreCase) ||
                       IsTrue(GetStr(r, "tls"));
            var obj = new JsonObject
            {
                ["name"] = name,
                ["type"] = "vmess",
                ["server"] = server,
                ["port"] = port,
                ["uuid"] = uuid,
                ["alterId"] = aid,
                ["cipher"] = cipher,
                ["udp"] = true,
            };
            if (tls)
            {
                obj["tls"] = true;
                if (sni.Length > 0) obj["servername"] = sni;
                else if (host.Length > 0) obj["servername"] = host.Split(',')[0].Trim();
                if (fp.Length > 0) obj["client-fingerprint"] = fp;
                if (IsTrue(GetStr(r, "allowInsecure")) || IsTrue(GetStr(r, "skip-cert-verify"))) obj["skip-cert-verify"] = true;
            }
            if (alpn.Length > 0)
                obj["alpn"] = new JsonArray(alpn.Split(',', StringSplitOptions.RemoveEmptyEntries).Select(x => (JsonNode?)JsonValue.Create(x.Trim())).ToArray());
            if (netType == "ws")
            {
                obj["network"] = "ws";
                var ws = new JsonObject { ["path"] = path.Length > 0 ? path : "/" };
                if (host.Length > 0) ws["headers"] = new JsonObject { ["Host"] = host };
                obj["ws-opts"] = ws;
            }
            else if (netType == "grpc")
            {
                obj["network"] = "grpc";
                obj["grpc-opts"] = new JsonObject { ["grpc-service-name"] = path };
            }
            else if (netType is "h2" or "http")
            {
                obj["network"] = "h2";
                var h2 = new JsonObject { ["path"] = path.Length > 0 ? path : "/" };
                if (host.Length > 0)
                    h2["host"] = new JsonArray(host.Split(',', StringSplitOptions.RemoveEmptyEntries).Select(x => (JsonNode?)JsonValue.Create(x.Trim())).ToArray());
                obj["h2-opts"] = h2;
            }
            else if (netType != "tcp")
            {
                obj["network"] = netType;
            }
            node = new LinkNetNode(name, "vmess", server, port, obj.ToJsonString());
            return true;
        }
    }

    private static bool TryParseShadowsocks(string raw, out LinkNetNode? node, out string error)
    {
        node = null; error = "";
        string s = raw["ss://".Length..];
        string name = "";
        int hash = s.IndexOf('#');
        if (hash >= 0)
        {
            name = Uri.UnescapeDataString(s[(hash + 1)..]);
            s = s[..hash];
        }
        string query = "";
        int qm = s.IndexOf('?');
        if (qm >= 0)
        {
            query = s[(qm + 1)..];
            s = s[..qm];
        }
        var q = ParseQuery(query);
        if (Q(q, "plugin").Length > 0) { error = "ss с plugin не поддерживается"; return false; }
        string method = "", password = "", hostport = "";
        int at = s.LastIndexOf('@');
        if (at > 0)
        {
            string userinfo = s[..at];
            hostport = s[(at + 1)..];
            string decodedUser;
            if (userinfo.Contains(':'))
                decodedUser = Uri.UnescapeDataString(userinfo);
            else
                decodedUser = TryDecodeBase64ToString(userinfo) ?? Uri.UnescapeDataString(userinfo);
            int c = decodedUser.IndexOf(':');
            if (c <= 0) { error = "ss: нет method:password"; return false; }
            method = decodedUser[..c];
            password = decodedUser[(c + 1)..];
        }
        else
        {
            string? decoded = TryDecodeBase64ToString(s);
            if (decoded == null) { error = "ss: base64 не декодируется"; return false; }
            int at2 = decoded.LastIndexOf('@');
            if (at2 <= 0) { error = "ss: нет @ в декодированной строке"; return false; }
            string creds = decoded[..at2];
            hostport = decoded[(at2 + 1)..];
            int c = creds.IndexOf(':');
            if (c <= 0) { error = "ss: нет method:password"; return false; }
            method = creds[..c];
            password = creds[(c + 1)..];
        }
        if (!TrySplitHostPort(hostport, out string server, out int port))
        {
            error = "ss: нет сервера/порта"; return false;
        }
        if (method.Length == 0 || password.Length == 0)
        {
            error = "ss: пустой method/password"; return false;
        }
        if (method.Equals("chacha20-poly1305", StringComparison.OrdinalIgnoreCase))
            method = "chacha20-ietf-poly1305";
        if (name.Length == 0) name = $"{server}:{port}";
        var obj = new JsonObject
        {
            ["name"] = name,
            ["type"] = "ss",
            ["server"] = server,
            ["port"] = port,
            ["cipher"] = method,
            ["password"] = password,
            ["udp"] = true,
        };
        node = new LinkNetNode(name, "ss", server, port, obj.ToJsonString());
        return true;
    }

    private static bool TryParseHysteria2(string raw, out LinkNetNode? node, out string error)
    {
        node = null; error = "";
        if (!Uri.TryCreate(raw, UriKind.Absolute, out var uri)) { error = "некорректный URI"; return false; }
        string password = Uri.UnescapeDataString(uri.UserInfo);
        string server = CleanHost(uri.Host);
        int port = uri.Port > 0 ? uri.Port : 443;
        if (string.IsNullOrWhiteSpace(password) || server.Length == 0)
        {
            error = "hysteria2: нет пароля/сервера"; return false;
        }
        var q = ParseQuery(uri.Query);
        string name = FragmentName(uri);
        if (name.Length == 0) name = $"{server}:{port}";
        string sni = Q(q, "sni", "peer", "serverName");
        bool insecure = IsTrue(Q(q, "insecure", "allowInsecure"));
        string obfs = Q(q, "obfs");
        string obfsPwd = Q(q, "obfs-password", "obfs_password");
        var obj = new JsonObject
        {
            ["name"] = name,
            ["type"] = "hysteria2",
            ["server"] = server,
            ["port"] = port,
            ["password"] = password,
            ["udp"] = true,
        };
        if (sni.Length > 0) obj["sni"] = sni;
        if (insecure) obj["skip-cert-verify"] = true;
        if (obfs.Length > 0)
        {
            obj["obfs"] = obfs;
            if (obfsPwd.Length > 0) obj["obfs-password"] = obfsPwd;
        }
        string alpn = Q(q, "alpn");
        if (alpn.Length > 0)
            obj["alpn"] = new JsonArray(alpn.Split(',', StringSplitOptions.RemoveEmptyEntries).Select(x => (JsonNode?)JsonValue.Create(x.Trim())).ToArray());
        node = new LinkNetNode(name, "hysteria2", server, port, obj.ToJsonString());
        return true;
    }

    private static bool TryParseAnytls(string raw, out LinkNetNode? node, out string error)
    {
        node = null; error = "";
        if (!Uri.TryCreate(raw, UriKind.Absolute, out var uri)) { error = "некорректный URI"; return false; }
        string password = Uri.UnescapeDataString(uri.UserInfo);
        string server = CleanHost(uri.Host);
        int port = uri.Port > 0 ? uri.Port : 443;
        if (string.IsNullOrWhiteSpace(password) || server.Length == 0)
        {
            error = "anytls: нет пароля/сервера"; return false;
        }
        var q = ParseQuery(uri.Query);
        string name = FragmentName(uri);
        if (name.Length == 0) name = $"{server}:{port}";
        string sni = Q(q, "sni", "peer", "serverName");
        string fp = Q(q, "fp", "fingerprint");
        bool insecure = IsTrue(Q(q, "insecure", "allowInsecure"));
        var obj = new JsonObject
        {
            ["name"] = name,
            ["type"] = "anytls",
            ["server"] = server,
            ["port"] = port,
            ["password"] = password,
            ["client-fingerprint"] = fp.Length > 0 ? fp : "chrome",
            ["udp"] = true,
        };
        if (sni.Length > 0) obj["sni"] = sni;
        if (insecure) obj["skip-cert-verify"] = true;
        node = new LinkNetNode(name, "anytls", server, port, obj.ToJsonString());
        return true;
    }

    private static bool TryParseTrojan(string raw, out LinkNetNode? node, out string error)
    {
        node = null; error = "";
        if (!Uri.TryCreate(raw, UriKind.Absolute, out var uri)) { error = "некорректный URI"; return false; }
        string password = Uri.UnescapeDataString(uri.UserInfo);
        string server = CleanHost(uri.Host);
        int port = uri.Port > 0 ? uri.Port : 443;
        if (string.IsNullOrWhiteSpace(password) || server.Length == 0)
        {
            error = "trojan: нет пароля/сервера"; return false;
        }
        var q = ParseQuery(uri.Query);
        string name = FragmentName(uri);
        if (name.Length == 0) name = $"{server}:{port}";
        string sni = Q(q, "sni", "peer", "serverName");
        string fp = Q(q, "fp", "fingerprint");
        bool insecure = IsTrue(Q(q, "insecure", "allowInsecure"));
        string netType = Q(q, "type").ToLowerInvariant();
        string path = Q(q, "path");
        string host = Q(q, "host");
        string serviceName = Q(q, "serviceName", "service-name");
        var obj = new JsonObject
        {
            ["name"] = name,
            ["type"] = "trojan",
            ["server"] = server,
            ["port"] = port,
            ["password"] = password,
            ["udp"] = true,
        };
        if (sni.Length > 0) obj["sni"] = sni;
        if (fp.Length > 0) obj["client-fingerprint"] = fp;
        if (insecure) obj["skip-cert-verify"] = true;
        if (netType == "ws")
        {
            obj["network"] = "ws";
            var ws = new JsonObject { ["path"] = path.Length > 0 ? path : "/" };
            if (host.Length > 0) ws["headers"] = new JsonObject { ["Host"] = host };
            obj["ws-opts"] = ws;
        }
        else if (netType == "grpc")
        {
            obj["network"] = "grpc";
            obj["grpc-opts"] = new JsonObject { ["grpc-service-name"] = serviceName.Length > 0 ? serviceName : path };
        }
        else if (netType.Length > 0 && netType != "tcp")
        {
            obj["network"] = netType;
        }
        node = new LinkNetNode(name, "trojan", server, port, obj.ToJsonString());
        return true;
    }

    private static bool TryParseSocks5(string raw, out LinkNetNode? node, out string error)
    {
        node = null; error = "";
        if (!Uri.TryCreate(raw, UriKind.Absolute, out var uri)) { error = "некорректный URI"; return false; }
        string server = CleanHost(uri.Host);
        int port = uri.Port > 0 ? uri.Port : 1080;
        if (server.Length == 0) { error = "socks5: нет сервера"; return false; }
        string name = FragmentName(uri);
        if (name.Length == 0) name = $"{server}:{port}";
        var obj = new JsonObject
        {
            ["name"] = name,
            ["type"] = "socks5",
            ["server"] = server,
            ["port"] = port,
            ["udp"] = true,
        };
        string userinfo = Uri.UnescapeDataString(uri.UserInfo);
        if (userinfo.Length > 0)
        {
            int c = userinfo.IndexOf(':');
            if (c >= 0)
            {
                obj["username"] = userinfo[..c];
                obj["password"] = userinfo[(c + 1)..];
            }
            else
            {
                obj["username"] = userinfo;
            }
        }
        node = new LinkNetNode(name, "socks5", server, port, obj.ToJsonString());
        return true;
    }

    private static bool TrySplitHostPort(string s, out string host, out int port)
    {
        host = ""; port = 0;
        s = s.Trim().TrimEnd('/');
        if (s.StartsWith('['))
        {
            int close = s.IndexOf(']');
            if (close <= 1) return false;
            host = s[1..close];
            if (close + 1 >= s.Length || s[close + 1] != ':') return false;
            return int.TryParse(s[(close + 2)..], out port) && port is > 0 and <= 65535;
        }
        int colon = s.LastIndexOf(':');
        if (colon <= 0) return false;
        host = s[..colon];
        return host.Length > 0 && int.TryParse(s[(colon + 1)..], out port) && port is > 0 and <= 65535;
    }

    private static string GetStr(JsonElement el, string name)
    {
        if (!el.TryGetProperty(name, out var v)) return "";
        return v.ValueKind switch
        {
            JsonValueKind.String => v.GetString() ?? "",
            JsonValueKind.Number => v.GetRawText(),
            JsonValueKind.True => "true",
            JsonValueKind.False => "false",
            _ => "",
        };
    }

    private static int GetInt(JsonElement el, string name)
    {
        if (!el.TryGetProperty(name, out var v)) return 0;
        if (v.ValueKind == JsonValueKind.Number && v.TryGetInt32(out int n)) return n;
        if (v.ValueKind == JsonValueKind.String && int.TryParse(v.GetString(), out n)) return n;
        return 0;
    }
}
