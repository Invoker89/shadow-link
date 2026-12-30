using System.Security.Cryptography;
using System.Text;
using System.Text.Json;
using System.Xml.Linq;

namespace ShadowLink.Windows;

internal sealed record StrategyCatalogResult(bool Updated, int Count, string Detail);

/// <summary>
/// Онлайн-каталог дополнительных стратегий: JSON + RSA-SHA256 подпись из репозитория.
/// Проверенный список кэшируется в %LOCALAPPDATA%\ShadowLink\catalog\catalog_strategies.list
/// и подхватывается набором «Каталог» без выпуска нового приложения.
/// </summary>
internal static class StrategyCatalog
{
    // Публичный ключ RSA-2048 для проверки strategy-catalog.json.sig (закрытый ключ не в репозитории).
    private const string PublicKeyXml =
        "<RSAKeyValue><Modulus>qYqufdvam9J6Pet//3Xe1hFFdTXDNP6253ilNQF30JWvBYHPwFIRicvSnYmOkywuL6ddXBMZohglmmFVqWZvoaGiFL32h2n1i1nU/TRlklDFq3nbHT/w3CHAMkZNeIGFZSn1rTg99zqkbwM/m3AcEBRFGHSdte9n6VencFS20ZDk+rkyvy6aiUFSrwtW59ah1r+nbxKY1LNraD3Ru+gh6V7iMTlMwR+lzCc/XGqa/txj4xF6p2CUC5/O41lVit5scjnVGaS+z2QhXTImLs+QBeqkvuAEdUJrExl8TZ+ILN0YxU/Fv6yuyUY4b2D9qbK214FW9WjwCTqryeONQ3JTRQ==</Modulus><Exponent>AQAB</Exponent></RSAKeyValue>";

    private static readonly string[] JsonUrls =
    {
        "https://raw.githubusercontent.com/Invoker89/shadow-link/main/catalog/strategy-catalog.json",
        "https://cdn.jsdelivr.net/gh/Invoker89/shadow-link@main/catalog/strategy-catalog.json",
    };

    private static readonly string[] SigUrls =
    {
        "https://raw.githubusercontent.com/Invoker89/shadow-link/main/catalog/strategy-catalog.json.sig",
        "https://cdn.jsdelivr.net/gh/Invoker89/shadow-link@main/catalog/strategy-catalog.json.sig",
    };

    public static async Task<StrategyCatalogResult> RefreshIfStaleAsync(Action<string>? log, CancellationToken ct)
    {
        try
        {
            if (File.Exists(AppPaths.CatalogListPath) &&
                DateTime.UtcNow - File.GetLastWriteTimeUtc(AppPaths.CatalogListPath) < TimeSpan.FromHours(6))
                return new StrategyCatalogResult(false, 0, "кэш свежий");
        }
        catch { }
        return await RefreshAsync(log, ct).ConfigureAwait(false);
    }

    public static async Task<StrategyCatalogResult> RefreshAsync(Action<string>? log, CancellationToken ct)
    {
        try
        {
            using var http = new HttpClient(new SocketsHttpHandler
            {
                UseProxy = false,
                ConnectTimeout = TimeSpan.FromSeconds(6),
                AutomaticDecompression = System.Net.DecompressionMethods.All,
            }) { Timeout = TimeSpan.FromSeconds(12) };

            byte[]? json = null;
            string? sigText = null;
            Exception? last = null;
            for (int i = 0; i < JsonUrls.Length && json == null; i++)
            {
                try
                {
                    var j = await http.GetByteArrayAsync(JsonUrls[i], ct).ConfigureAwait(false);
                    var s = await http.GetStringAsync(SigUrls[i], ct).ConfigureAwait(false);
                    if (j.Length == 0 || string.IsNullOrWhiteSpace(s))
                    {
                        last = new InvalidDataException("пустой ответ");
                        continue;
                    }
                    json = j;
                    sigText = s;
                }
                catch (OperationCanceledException) when (ct.IsCancellationRequested) { throw; }
                catch (Exception ex) { last = ex; }
            }
            if (json == null || sigText == null)
                throw new InvalidOperationException(last?.Message ?? "нет ответа");

            byte[] signature;
            try { signature = Convert.FromBase64String(sigText.Trim()); }
            catch { return Fail(log, "некорректная подпись (base64)"); }

            using var rsa = RSA.Create();
            var doc = XDocument.Parse(PublicKeyXml);
            var root = doc.Root!;
            rsa.ImportParameters(new RSAParameters
            {
                Modulus = Convert.FromBase64String(root.Element("Modulus")!.Value),
                Exponent = Convert.FromBase64String(root.Element("Exponent")!.Value),
            });
            if (!rsa.VerifyData(json, signature, HashAlgorithmName.SHA256, RSASignaturePadding.Pkcs1))
                return Fail(log, "подпись не совпадает");

            var strategies = new List<string>();
            string version = "1", updated = "";
            using (var jdoc = JsonDocument.Parse(json))
            {
                var r = jdoc.RootElement;
                if (r.TryGetProperty("version", out var v) && v.ValueKind == JsonValueKind.Number)
                    version = v.GetRawText();
                if (r.TryGetProperty("updated", out var u) && u.ValueKind == JsonValueKind.String)
                    updated = u.GetString() ?? "";
                if (!r.TryGetProperty("strategies", out var arr) || arr.ValueKind != JsonValueKind.Array)
                    return Fail(log, "нет массива strategies");
                foreach (var el in arr.EnumerateArray())
                {
                    if (el.ValueKind != JsonValueKind.String) continue;
                    string cmd = (el.GetString() ?? "").Replace("\r", "").Replace("\n", " ").Trim();
                    if (cmd.Length > 0 && !cmd.StartsWith('#')) strategies.Add(cmd);
                }
            }
            if (strategies.Count == 0) return Fail(log, "список стратегий пуст");

            Directory.CreateDirectory(AppPaths.CatalogDir);
            var tmp = AppPaths.CatalogListPath + ".tmp";
            File.WriteAllLines(tmp, strategies, new UTF8Encoding(false));
            File.Move(tmp, AppPaths.CatalogListPath, overwrite: true);
            string detail = $"версия {version}" + (updated.Length > 0 ? $" от {updated}" : "");
            log?.Invoke($"Каталог стратегий обновлён: {strategies.Count} стратегий ({detail}).");
            return new StrategyCatalogResult(true, strategies.Count, detail);
        }
        catch (OperationCanceledException) when (ct.IsCancellationRequested) { throw; }
        catch (Exception ex)
        {
            return Fail(log, ex.Message);
        }
    }

    private static StrategyCatalogResult Fail(Action<string>? log, string reason)
    {
        log?.Invoke("Каталог стратегий: не обновлён — " + reason);
        return new StrategyCatalogResult(false, 0, reason);
    }
}
