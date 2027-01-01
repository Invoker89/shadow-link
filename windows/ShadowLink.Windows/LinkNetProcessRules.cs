using System.Text.RegularExpressions;

namespace ShadowLink.Windows;

/// <summary>
/// Нормализация имён процессов для split tunneling Link NET TUN (правила Mihomo PROCESS-NAME).
/// Принимает «chrome.exe», полный путь (берётся имя файла), список через запятую/переносы строк.
/// </summary>
internal static class LinkNetProcessRules
{
    private static readonly Regex NameRegex = new(@"^[A-Za-z0-9._\- ]+$", RegexOptions.Compiled);

    public static List<string> Parse(string? text)
    {
        var result = new List<string>();
        if (string.IsNullOrWhiteSpace(text)) return result;
        foreach (var raw in text.Split(new[] { '\r', '\n', ',', ';' }, StringSplitOptions.RemoveEmptyEntries))
        {
            string s = raw.Trim().Trim('"');
            if (s.Length == 0) continue;
            try
            {
                string? fileName = Path.GetFileName(s);
                if (!string.IsNullOrWhiteSpace(fileName)) s = fileName.Trim();
            }
            catch { }
            if (s.Length is 0 or > 120) continue;
            if (!NameRegex.IsMatch(s)) continue;
            if (!result.Contains(s, StringComparer.OrdinalIgnoreCase)) result.Add(s);
        }
        return result;
    }

    public static List<string> NormalizeList(IEnumerable<string>? items)
    {
        var result = new List<string>();
        if (items == null) return result;
        foreach (var item in items)
        {
            foreach (var p in Parse(item))
                if (!result.Contains(p, StringComparer.OrdinalIgnoreCase)) result.Add(p);
        }
        return result;
    }
}
