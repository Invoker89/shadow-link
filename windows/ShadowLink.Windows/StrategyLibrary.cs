using System.Text;
using System.Text.RegularExpressions;

namespace ShadowLink.Windows;

internal sealed record StrategyEntry(string PackId, string PackTitle, int Index, string Command)
{
    public string DisplayNumber => $"{Index + 1}";
}

internal sealed record SiteListInfo(string Id, string Title, string AssetFile, string Description);

internal static class StrategyPacks
{
    public const string Zapret2 = "zapret2";
    public const string Base = "base";
    public const string Reserve = "reserve";
    public const string Dreddtv = "dreddtv";
    public const string Catalog = "catalog";

    public static readonly string[] All = { Zapret2, Base, Reserve, Dreddtv, Catalog };

    public static readonly Dictionary<string, string> Titles = new()
    {
        [Zapret2] = "Zapret2",
        [Base] = "Основной",
        [Reserve] = "Резерв",
        [Dreddtv] = "DreddTV",
        [Catalog] = "Каталог",
    };

    public static readonly Dictionary<string, string[]> Assets = new()
    {
        [Zapret2] = new[] { "zapret2_strategies.list" },
        [Base] = new[] { "proxytest_strategies.list" },
        [Reserve] = new[] { "proxytest_strategies_extra.list", "proxytest_strategies_legacy.list" },
        [Dreddtv] = new[] { "dreddtv_strategies.list" },
        [Catalog] = new[] { "catalog_strategies.list" },
    };

    public static readonly SiteListInfo[] SiteLists =
    {
        new("chatgpt", "ChatGPT", "proxytest_chatgpt.sites", "chatgpt.com, openai.com, API и CDN"),
        new("claude", "Claude", "proxytest_claude.sites", "claude.ai, anthropic.com и API"),
        new("cloudflare", "Cloudflare", "proxytest_cloudflare.sites", "Cloudflare и связанные сервисы"),
        new("discord", "Discord", "proxytest_discord.sites", "Discord, CDN и голосовые серверы"),
        new("general", "Общие", "proxytest_general.sites", "Базовые проверенные домены"),
        new("googlevideo", "Googlevideo", "proxytest_googlevideo.sites", "CDN видеопотоков YouTube"),
        new("instagram", "Instagram", "proxytest_instagram.sites", "Instagram и CDN"),
        new("mistral", "Mistral (Vibe)", "proxytest_mistral.sites", "chat.mistral.ai, api.mistral.ai и Vibe"),
        new("opencode", "OpenCode", "proxytest_opencode.sites", "opencode.ai, opentunnel.xyz, rune.ai"),
        new("social", "Соцсети", "proxytest_social.sites", "Социальные сети и сервисы"),
        new("telegram", "Telegram", "proxytest_telegram.sites", "Telegram и web.telegram.org"),
        new("whatsapp", "WhatsApp", "proxytest_whatsapp.sites", "WhatsApp и CDN"),
        new("youtube", "YouTube", "proxytest_youtube.sites", "YouTube, API, картинки и video-хосты"),
    };

    public static SiteListInfo? FindSiteList(string idOrTitle) =>
        SiteLists.FirstOrDefault(x => x.Id.Equals(idOrTitle, StringComparison.OrdinalIgnoreCase)
            || x.Title.Equals(idOrTitle, StringComparison.OrdinalIgnoreCase));
}

internal static class StrategyLibrary
{
    // Соответствие {blob:name} -> файл в assets/blobs (как в BlobUtils Android-версии).
    public static readonly Dictionary<string, string> BlobAliases = new(StringComparer.OrdinalIgnoreCase)
    {
        ["active_discord"] = "ACTIVE_DISCORD_UDP.bin",
        ["active_game"] = "ACTIVE_GAME_UDP.bin",
        ["quic_4pda"] = "quic_initial_4pda_to.bin",
        ["quic_5ka"] = "quic_initial_5ka_ru.bin",
        ["quic_lemana"] = "quic_initial_lemana_pro.bin",
        ["quic_rutube"] = "quic_initial_rutube_ru.bin",
        ["quic_steam_chat"] = "quic_initial_steam_chat_com.bin",
        ["quic_steamcomm"] = "quic_initial_steamcommunity_com.bin",
        ["quic_steamstatic"] = "quic_initial_steamstatic_com.bin",
        ["quic_tencent"] = "quic_initial_tencent_com.bin",
        ["quic_google"] = "quic_initial_www_google_com.bin",
        ["quic_google2"] = "quic_initial_www_google_com_2.bin",
        ["quic_google3"] = "quic_initial_www_google_com_3.bin",
        ["quic_yt_kyber"] = "quic_initial_yt_kyber_1.bin",
        ["quic_yt_kyber2"] = "quic_initial_yt_kyber_2.bin",
        ["stun"] = "stun.bin",
        ["stun2"] = "stun2.bin",
        ["tls_4pda"] = "tls_clienthello_4pda_to.bin",
        ["tls_5ka"] = "tls_clienthello_5ka_ru.bin",
        ["tls_awswaf"] = "tls_clienthello_awswaf_com.bin",
        ["tls_max"] = "tls_clienthello_max_ru.bin",
        ["tls_onetrust"] = "tls_clienthello_max_ru.bin",
        ["tls_sochi_park"] = "tls_clienthello_sochi_park.bin",
        ["tls_steam_chat"] = "tls_clienthello_steam_chat_com.bin",
        ["tls_steamstatic"] = "tls_clienthello_steamstatic_com.bin",
        ["tls_teamspeak"] = "tls_clienthello_teamspeak_com.bin",
        ["tls_google"] = "tls_clienthello_www_google_com.bin",
        ["tls_google2"] = "tls_clienthello_www_google_com_2.bin",
        ["tls_google3"] = "tls_clienthello_www_google_com_3.bin",
        ["tls_sferum"] = "tls_clienthello_www_sferum_ru.bin",
    };

    private static readonly Regex BlobRegex = new(
        @"(?:(?:^|\s)(?:-l|--fake-data2?)\s+)?\{blob:([^}]+)\}",
        RegexOptions.Compiled);

    private static readonly Regex ListRegex = new(@"\{list:([^}]+)\}", RegexOptions.Compiled);

    public static List<StrategyEntry> LoadPack(string packId, string? customPackTitle = null)
    {
        var result = new List<StrategyEntry>();
        if (!StrategyPacks.Assets.TryGetValue(packId, out var files)) return result;
        var title = customPackTitle ?? StrategyPacks.Titles[packId];
        int index = 0;
        foreach (var file in files)
        {
            var path = packId == StrategyPacks.Catalog && File.Exists(AppPaths.CatalogListPath)
                ? AppPaths.CatalogListPath
                : Path.Combine(AppPaths.AssetsDir, file);
            if (!File.Exists(path)) continue;
            foreach (var rawLine in File.ReadLines(path))
            {
                var line = rawLine.Trim();
                if (line.Length == 0 || line.StartsWith('#')) continue;
                result.Add(new StrategyEntry(packId, title, index++, line));
            }
        }
        return result;
    }

    public static List<StrategyEntry> LoadPacks(IEnumerable<string> packIds)
    {
        var result = new List<StrategyEntry>();
        foreach (var id in StrategyPacks.All)
        {
            if (packIds.Contains(id, StringComparer.OrdinalIgnoreCase))
            {
                result.AddRange(LoadPack(id));
            }
        }
        return result;
    }

    public static List<string> LoadSiteList(string siteListId)
    {
        var info = StrategyPacks.FindSiteList(siteListId);
        if (info == null) return new List<string>();
        var path = Path.Combine(AppPaths.AssetsDir, info.AssetFile);
        if (!File.Exists(path)) return new List<string>();
        return File.ReadLines(path)
            .Select(x => x.Trim())
            .Where(x => x.Length > 0 && !x.StartsWith('#'))
            .Distinct(StringComparer.OrdinalIgnoreCase)
            .ToList();
    }

    public static string ExtractSiteHost(string value)
    {
        var s = value.Trim();
        if (s.Length == 0) return "";
        if (s.StartsWith("http://", StringComparison.OrdinalIgnoreCase) ||
            s.StartsWith("https://", StringComparison.OrdinalIgnoreCase))
        {
            if (Uri.TryCreate(s, UriKind.Absolute, out var uri)) return uri.Host.ToLowerInvariant();
        }
        int cut = s.IndexOfAny(new[] { '/', '?', ':' });
        if (cut >= 0) s = s[..cut];
        return s.Trim().TrimEnd('.').ToLowerInvariant();
    }

    public static string ResolveBlobPath(string rawName)
    {
        var trimmed = rawName.Trim();
        if (trimmed.Length == 0 || trimmed.Contains('/') || trimmed.Contains('\\') || trimmed.Contains(".."))
            return "";
        var key = trimmed.ToLowerInvariant();
        string fileName;
        if (!BlobAliases.TryGetValue(key, out var alias))
        {
            if (BlobAliases.TryGetValue(key.EndsWith(".bin", StringComparison.Ordinal) ? key[..^4] : key, out var alias2))
                fileName = alias2;
            else
                fileName = trimmed.EndsWith(".bin", StringComparison.OrdinalIgnoreCase) ? trimmed : trimmed + ".bin";
        }
        else
        {
            fileName = alias;
        }
        var exact = Path.Combine(AppPaths.BlobsDir, fileName);
        if (File.Exists(exact)) return QuotePath(exact);
        if (Directory.Exists(AppPaths.BlobsDir))
        {
            var match = Directory.EnumerateFiles(AppPaths.BlobsDir)
                .FirstOrDefault(f => Path.GetFileName(f).Equals(fileName, StringComparison.OrdinalIgnoreCase));
            if (match != null) return QuotePath(match);
        }
        return "";
    }

    public static string QuotePath(string path) => "\"" + path.Replace("\"", "\\\"") + "\"";

    public static string QuoteIfNeeded(string value) =>
        value.Any(char.IsWhiteSpace) ? "\"" + value.Replace("\"", "\\\"") + "\"" : value;

    private static string EscapeReplacement(string value) => value.Replace("$", "$$");

    /// <summary>Подставляет пути к blob-файлам, SNI и списки доменов (как ByeByeDPI).</summary>
    public static string ExpandCommand(string rawCommand, string sni)
    {
        var effectiveSni = string.IsNullOrWhiteSpace(sni) ? "www.google.com" : sni.Trim();
        var expanded = BlobRegex.Replace(rawCommand, m =>
        {
            var prefix = m.Value[..m.Value.IndexOf("{blob:", StringComparison.Ordinal)];
            var resolved = ResolveBlobPath(m.Groups[1].Value);
            if (resolved.Length == 0) return "";
            return prefix + resolved;
        });
        expanded = expanded.Replace("{sni}", QuoteIfNeeded(effectiveSni));
        expanded = ListRegex.Replace(expanded, m =>
        {
            var name = m.Groups[1].Value.Trim();
            var info = StrategyPacks.FindSiteList(name);
            var domains = info != null ? LoadSiteList(info.Id) : new List<string>();
            return EscapeReplacement(string.Join(" ", domains));
        });
        return expanded.Trim();
    }

    /// <summary>Разбивает команду на аргументы, понимая кавычки и экранирование.</summary>
    public static List<string> Tokenize(string command)
    {
        var tokens = new List<string>();
        var sb = new StringBuilder();
        bool inToken = false;
        char quote = '\0';
        for (int i = 0; i < command.Length; i++)
        {
            char c = command[i];
            if (quote != '\0')
            {
                if (c == quote)
                {
                    quote = '\0';
                    continue;
                }
                // Внутри кавычек экранируем только закрывающую кавычку,
                // чтобы Windows-пути с обратными слэшами не теряли их.
                if (c == '\\' && quote == '"' && i + 1 < command.Length && command[i + 1] == '"')
                {
                    sb.Append('"');
                    i++;
                    continue;
                }
                sb.Append(c);
                continue;
            }
            if (c == '"' || c == '\'')
            {
                quote = c;
                inToken = true;
                continue;
            }
            if (char.IsWhiteSpace(c))
            {
                if (inToken)
                {
                    tokens.Add(sb.ToString());
                    sb.Clear();
                    inToken = false;
                }
                continue;
            }
            // Вне кавычек обратный слэш экранирует только пробел/кавычку/обратный слэш;
            // иначе это обычный символ Windows-пути.
            if (c == '\\' && i + 1 < command.Length &&
                (char.IsWhiteSpace(command[i + 1]) || command[i + 1] == '"' ||
                 command[i + 1] == '\'' || command[i + 1] == '\\'))
            {
                sb.Append(command[++i]);
                inToken = true;
                continue;
            }
            sb.Append(c);
            inToken = true;
        }
        if (inToken) tokens.Add(sb.ToString());
        return tokens;
    }

    /// <summary>
    /// Строит итоговые аргументы движка: адрес/порт прослушивания задаёт приложение,
    /// остальные параметры берутся из стратегии.
    /// </summary>
    public static List<string> BuildEngineArgs(
        string expandedCommand,
        string listenHost,
        int listenPort,
        string? hostMapPath,
        bool addDebug = false)
    {
        var raw = Tokenize(expandedCommand);
        var filtered = new List<string>();
        bool hasHostMap = false;
        for (int i = 0; i < raw.Count; i++)
        {
            var t = raw[i];
            if (t is "-i" or "--ip" or "-p" or "--port")
            {
                if (i + 1 < raw.Count) i++;
                continue;
            }
            if (t.StartsWith("--ip=", StringComparison.Ordinal) || t.StartsWith("--port=", StringComparison.Ordinal))
                continue;
            if (t is "--host-map")
            {
                hasHostMap = true;
                filtered.Add(t);
                if (i + 1 < raw.Count) filtered.Add(raw[++i]);
                continue;
            }
            if (t.StartsWith("--host-map=", StringComparison.Ordinal))
            {
                hasHostMap = true;
                filtered.Add(t);
                continue;
            }
            filtered.Add(t);
        }

        var args = new List<string> { "-i", listenHost, "-p", listenPort.ToString() };
        if (!string.IsNullOrWhiteSpace(hostMapPath) && File.Exists(hostMapPath) && !hasHostMap)
        {
            args.Add("--host-map");
            args.Add(hostMapPath);
        }
        if (addDebug && !filtered.Contains("-x") && !filtered.Contains("--debug"))
        {
            args.Add("-x");
            args.Add("1");
        }
        args.AddRange(filtered);
        return args;
    }
}
