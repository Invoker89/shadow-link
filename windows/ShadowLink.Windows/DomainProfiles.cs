using System.Text;
using System.Text.RegularExpressions;

namespace ShadowLink.Windows;

internal sealed class DomainProfile
{
    public string Hosts { get; set; } = "";
    public string Command { get; set; } = "";
}

/// <summary>
/// Профили по доменам (hostlist-профили) для DPI-режима Windows — аналог Android HostProfiles.
/// Каждый профиль — отдельная группа ciadpi с условием `-H ":host1 host2"`: для совпавшего
/// SNI/Host применяется команда профиля, для остальных — основная стратегия. Группы идут
/// в порядке списка (первое совпадение выигрывает), поэтому команда профиля обязана быть
/// одной группой без `-A`/`--auto`.
/// </summary>
internal static class DomainProfiles
{
    private static readonly Regex HostRegex = new(@"^[a-z0-9.-]+$", RegexOptions.Compiled);

    public const string OpenCodePresetHosts = "opentunnel.xyz opencode.ai rune.ai iroh.link";
    public const string OpenCodePresetCommand = "-Kt -r1+sl -d1 -d0+sl --disorder-ttl 2";

    public static List<string> SplitHosts(string? raw)
    {
        if (string.IsNullOrWhiteSpace(raw)) return new List<string>();
        return raw.Split(new[] { ',', ' ', ';', '\t', '\r', '\n' }, StringSplitOptions.RemoveEmptyEntries)
            .Select(x =>
            {
                string d = x.Trim().ToLowerInvariant();
                if (d.StartsWith("*.", StringComparison.Ordinal)) d = d[2..];
                return d.TrimStart('.');
            })
            .Where(x => x.Length is > 0 and <= 253 && HostRegex.IsMatch(x))
            .Distinct(StringComparer.OrdinalIgnoreCase)
            .ToList();
    }

    public static string? ValidateCommand(string? command)
    {
        string cmd = (command ?? "").Trim();
        if (cmd.Length == 0) return "Введите команду стратегии.";
        var tokens = StrategyLibrary.Tokenize(cmd);
        if (tokens.Count == 0) return "Введите команду стратегии.";
        if (tokens.Any(t => t == "-A" || t.StartsWith("-A", StringComparison.Ordinal) ||
                             t == "--auto" || t.StartsWith("--auto=", StringComparison.OrdinalIgnoreCase)))
            return "Команда профиля должна быть одной группой без -A / --auto.";
        return null;
    }

    /// <summary>
    /// Собирает команду: включённые профили идут первыми группами с `-H`, затем `-A n`
    /// и исходная основная стратегия. Невалидные правила игнорируются.
    /// </summary>
    public static string ComposeCommand(string baseCommand, bool enabled, IEnumerable<DomainProfile>? profiles)
    {
        if (!enabled || profiles == null) return baseCommand;
        var sb = new StringBuilder();
        int used = 0;
        foreach (var prof in profiles)
        {
            if (prof == null) continue;
            var hosts = SplitHosts(prof.Hosts);
            if (hosts.Count == 0 || ValidateCommand(prof.Command) != null) continue;
            sb.Append("-H \":").Append(string.Join(" ", hosts)).Append("\" ")
              .Append(prof.Command.Trim())
              .Append(" -A n ");
            used++;
        }
        if (used == 0) return baseCommand;
        sb.Append(baseCommand.Trim());
        return sb.ToString();
    }

    public static int CountValid(IEnumerable<DomainProfile>? profiles)
    {
        if (profiles == null) return 0;
        int n = 0;
        foreach (var p in profiles)
        {
            if (p != null && SplitHosts(p.Hosts).Count > 0 && ValidateCommand(p.Command) == null) n++;
        }
        return n;
    }

    public static string Summary(bool enabled, IEnumerable<DomainProfile>? profiles)
    {
        int count = CountValid(profiles);
        if (count == 0) return "Профили не настроены";
        if (!enabled) return $"Выключены ({count})";
        var hosts = (profiles ?? Enumerable.Empty<DomainProfile>())
            .Where(p => p != null)
            .SelectMany(p => SplitHosts(p.Hosts))
            .Distinct(StringComparer.OrdinalIgnoreCase)
            .ToList();
        string list = string.Join(", ", hosts);
        if (list.Length > 70) list = list[..67] + "…";
        return $"Включены: {count} · {list}";
    }
}
