using System.ComponentModel;
using System.Diagnostics;
using System.IO.Compression;
using System.Net.Http;
using System.Security.Cryptography;
using System.Text;
using System.Text.Json;
using System.Text.RegularExpressions;

namespace ShadowLink.Windows;

internal sealed record WindowsUpdateInfo(string Version, string AssetName, string AssetUrl, string ChecksumUrl);

internal sealed record WindowsUpdateStage(string Version, string RootDir, string PayloadDir, string ScriptPath, string TargetDir, string ExePath);

/// <summary>
/// Автообновление Windows-версии из GitHub Releases (Invoker89/shadow-link).
/// Скачивает Windows-x64 zip, сверяет SHA-256 по SHA256SUMS.txt из релиза,
/// распаковывает, проверяет версию ShadowLink.exe и запускает PowerShell-помощник,
/// который после выхода приложения заменяет файлы через robocopy и перезапускает его.
/// </summary>
internal static class WindowsUpdater
{
    private const string Repo = "Invoker89/shadow-link";
    private const string ApiUrl = "https://api.github.com/repos/Invoker89/shadow-link/releases/latest";
    private const string ChecksumAssetName = "SHA256SUMS.txt";
    private const string WindowsAssetPattern = @"^shadow-link-(\d+(?:\.\d+)+)-windows-x64\.zip$";

    private static readonly HttpClient Http = CreateHttp();
    private static readonly Regex AssetRegex = new(WindowsAssetPattern, RegexOptions.IgnoreCase | RegexOptions.Compiled);

    public static string CurrentVersion { get; } = FormatVersion(typeof(WindowsUpdater).Assembly.GetName().Version);

    public static string ExePath =>
        Environment.ProcessPath ?? Process.GetCurrentProcess().MainModule?.FileName ?? Path.Combine(AppPaths.BaseDir, "ShadowLink.exe");

    private static HttpClient CreateHttp()
    {
        var handler = new SocketsHttpHandler
        {
            ConnectTimeout = TimeSpan.FromSeconds(20),
            AutomaticDecompression = System.Net.DecompressionMethods.All,
            AllowAutoRedirect = true,
        };
        return new HttpClient(handler) { Timeout = Timeout.InfiniteTimeSpan };
    }

    // ------------------------------------------------------------------ version helpers

    public static string FormatVersion(Version? v)
    {
        if (v == null) return "0.0.0";
        if (v.Revision > 0) return $"{v.Major}.{v.Minor}.{v.Build}.{v.Revision}";
        if (v.Build >= 0) return $"{v.Major}.{v.Minor}.{v.Build}";
        return $"{v.Major}.{v.Minor}";
    }

    private static List<int> VersionParts(string? value) =>
        Regex.Matches(value ?? "", @"\d+")
            .Select(m => int.TryParse(m.Value, out int n) ? n : 0)
            .ToList();

    public static int CompareVersions(string? left, string? right)
    {
        var a = VersionParts(left);
        var b = VersionParts(right);
        int len = Math.Max(a.Count, b.Count);
        for (int i = 0; i < len; i++)
        {
            int x = i < a.Count ? a[i] : 0;
            int y = i < b.Count ? b[i] : 0;
            if (x != y) return x > y ? 1 : -1;
        }
        return 0;
    }

    public static bool IsNewer(string? candidate, string? current) => CompareVersions(candidate, current) > 0;

    // ------------------------------------------------------------------ check

    public static async Task<WindowsUpdateInfo?> CheckAsync(CancellationToken ct)
    {
        using var req = new HttpRequestMessage(HttpMethod.Get, ApiUrl);
        req.Headers.TryAddWithoutValidation("Accept", "application/vnd.github+json");
        req.Headers.TryAddWithoutValidation("User-Agent", $"ShadowLink-Windows/{CurrentVersion}");
        using var resp = await Http.SendAsync(req, HttpCompletionOption.ResponseContentRead, ct).ConfigureAwait(false);
        if ((int)resp.StatusCode == 403)
            throw new InvalidOperationException("GitHub API ограничил запросы (HTTP 403). Попробуйте позже.");
        if (!resp.IsSuccessStatusCode)
            throw new InvalidOperationException($"GitHub API вернул HTTP {(int)resp.StatusCode}.");
        string body = await resp.Content.ReadAsStringAsync(ct).ConfigureAwait(false);
        using var doc = JsonDocument.Parse(body);
        if (!doc.RootElement.TryGetProperty("assets", out var assets) || assets.ValueKind != JsonValueKind.Array)
            throw new InvalidOperationException("В ответе GitHub нет списка файлов релиза.");

        string? version = null, assetName = null, assetUrl = null, checksumUrl = null;
        foreach (var asset in assets.EnumerateArray())
        {
            if (asset.ValueKind != JsonValueKind.Object) continue;
            string name = asset.TryGetProperty("name", out var ne) && ne.ValueKind == JsonValueKind.String ? ne.GetString() ?? "" : "";
            string url = asset.TryGetProperty("browser_download_url", out var ue) && ue.ValueKind == JsonValueKind.String ? ue.GetString() ?? "" : "";
            if (name.Length == 0 || url.Length == 0) continue;
            if (name.Equals(ChecksumAssetName, StringComparison.OrdinalIgnoreCase)) checksumUrl = url;
            var m = AssetRegex.Match(name);
            if (m.Success && assetName == null)
            {
                version = m.Groups[1].Value;
                assetName = name;
                assetUrl = url;
            }
        }
        if (version == null || assetName == null || assetUrl == null)
            throw new InvalidOperationException("В последнем релизе не найден архив shadow-link-*-windows-x64.zip.");
        if (!IsNewer(version, CurrentVersion)) return null;
        if (string.IsNullOrEmpty(checksumUrl))
            throw new InvalidOperationException($"В релизе нет {ChecksumAssetName} — автообновление недоступно, скачайте архив с GitHub вручную.");
        return new WindowsUpdateInfo(version, assetName, assetUrl, checksumUrl);
    }

    // ------------------------------------------------------------------ download & stage

    public static string StageRoot(string version) => Path.Combine(AppPaths.DataDir, "updates", "v" + version);

    public static bool IsStagedValid(string version)
    {
        try
        {
            var payload = Path.Combine(StageRoot(version), "payload");
            var exe = Path.Combine(payload, "ShadowLink.exe");
            if (!File.Exists(exe)) return false;
            var fvi = FileVersionInfo.GetVersionInfo(exe);
            return CompareVersions(fvi.FileVersion, version) == 0;
        }
        catch
        {
            return false;
        }
    }

    public static WindowsUpdateStage GetStage(string version)
    {
        string root = StageRoot(version);
        string payload = Path.Combine(root, "payload");
        string script = Path.Combine(root, "apply-update.ps1");
        return new WindowsUpdateStage(version, root, payload, script, AppPaths.BaseDir, ExePath);
    }

    public static async Task<WindowsUpdateStage> StageAsync(WindowsUpdateInfo info, IProgress<int>? progress, CancellationToken ct)
    {
        if (IsStagedValid(info.Version))
        {
            var existing = GetStage(info.Version);
            EnsureScript(existing);
            progress?.Report(100);
            return existing;
        }
        string root = StageRoot(info.Version);
        try
        {
            if (Directory.Exists(root)) Directory.Delete(root, recursive: true);
        }
        catch
        {
            root = root + "-" + Guid.NewGuid().ToString("N")[..6];
        }
        Directory.CreateDirectory(root);
        string payloadDir = Path.Combine(root, "payload");
        Directory.CreateDirectory(payloadDir);

        // Ожидаемый SHA-256 из SHA256SUMS.txt релиза.
        string checksumText;
        using (var creq = new HttpRequestMessage(HttpMethod.Get, info.ChecksumUrl))
        {
            creq.Headers.TryAddWithoutValidation("User-Agent", $"ShadowLink-Windows/{CurrentVersion}");
            using var cresp = await Http.SendAsync(creq, HttpCompletionOption.ResponseContentRead, ct).ConfigureAwait(false);
            if (!cresp.IsSuccessStatusCode)
                throw new InvalidOperationException($"{ChecksumAssetName}: HTTP {(int)cresp.StatusCode}");
            checksumText = await cresp.Content.ReadAsStringAsync(ct).ConfigureAwait(false);
        }
        string? expectedHash = ParseChecksum(checksumText, info.AssetName);
        if (string.IsNullOrEmpty(expectedHash))
            throw new InvalidDataException($"В {ChecksumAssetName} нет хэша для {info.AssetName}.");

        string zipPath = Path.Combine(root, info.AssetName);
        long total = -1, downloaded = 0;
        int lastPct = -1;
        string actualHash;
        using (var req = new HttpRequestMessage(HttpMethod.Get, info.AssetUrl))
        {
            req.Headers.TryAddWithoutValidation("User-Agent", $"ShadowLink-Windows/{CurrentVersion}");
            using var resp = await Http.SendAsync(req, HttpCompletionOption.ResponseHeadersRead, ct).ConfigureAwait(false);
            if (!resp.IsSuccessStatusCode)
                throw new InvalidOperationException($"Скачивание архива: HTTP {(int)resp.StatusCode}");
            total = resp.Content.Headers.ContentLength ?? -1;
            await using var input = await resp.Content.ReadAsStreamAsync(ct).ConfigureAwait(false);
            await using var output = new FileStream(zipPath, FileMode.Create, FileAccess.Write, FileShare.None, 81920, useAsync: true);
            using var sha = IncrementalHash.CreateHash(HashAlgorithmName.SHA256);
            var buffer = new byte[81920];
            int n;
            while ((n = await input.ReadAsync(buffer, ct).ConfigureAwait(false)) > 0)
            {
                await output.WriteAsync(buffer.AsMemory(0, n), ct).ConfigureAwait(false);
                sha.AppendData(buffer, 0, n);
                downloaded += n;
                if (total > 0)
                {
                    int pct = (int)Math.Min(100, downloaded * 100 / total);
                    if (pct != lastPct)
                    {
                        lastPct = pct;
                        progress?.Report(pct);
                    }
                }
            }
            await output.FlushAsync(ct).ConfigureAwait(false);
            actualHash = Convert.ToHexString(sha.GetHashAndReset());
        }
        if (downloaded <= 0)
            throw new InvalidDataException("Скачанный архив пуст.");
        if (!actualHash.Equals(expectedHash, StringComparison.OrdinalIgnoreCase))
        {
            try { File.Delete(zipPath); } catch { }
            throw new InvalidDataException("SHA-256 скачанного архива не совпадает с SHA256SUMS.txt — обновление отменено.");
        }
        progress?.Report(100);
        try
        {
            ZipFile.ExtractToDirectory(zipPath, payloadDir, overwriteFiles: true);
        }
        catch (Exception ex)
        {
            throw new InvalidDataException("Не удалось распаковать архив обновления: " + ex.Message, ex);
        }
        try { File.Delete(zipPath); } catch { }
        string payloadExe = Path.Combine(payloadDir, "ShadowLink.exe");
        if (!File.Exists(payloadExe))
            throw new InvalidDataException("В архиве обновления нет ShadowLink.exe.");
        var fvi = FileVersionInfo.GetVersionInfo(payloadExe);
        if (CompareVersions(fvi.FileVersion, info.Version) != 0)
            throw new InvalidDataException($"Версия ShadowLink.exe в архиве ({fvi.FileVersion}) не совпадает с ожидаемой {info.Version}.");
        var stage = new WindowsUpdateStage(info.Version, root, payloadDir, Path.Combine(root, "apply-update.ps1"), AppPaths.BaseDir, ExePath);
        EnsureScript(stage);
        return stage;
    }

    private static string? ParseChecksum(string checksumText, string assetName)
    {
        foreach (var raw in checksumText.Split(new[] { '\r', '\n' }, StringSplitOptions.RemoveEmptyEntries))
        {
            string line = raw.Trim();
            if (line.Length < 66) continue;
            int sp = line.IndexOfAny(new[] { ' ', '\t' });
            if (sp <= 0) continue;
            string hash = line[..sp].Trim();
            string file = line[(sp + 1)..].Trim();
            if (file.StartsWith('*')) file = file[1..];
            file = Path.GetFileName(file);
            if (hash.Length == 64 && hash.All(Uri.IsHexDigit) &&
                file.Equals(assetName, StringComparison.OrdinalIgnoreCase))
                return hash;
        }
        return null;
    }

    // ------------------------------------------------------------------ apply helper

    private static void EnsureScript(WindowsUpdateStage stage)
    {
        try
        {
            Directory.CreateDirectory(stage.RootDir);
            if (!File.Exists(stage.ScriptPath))
                File.WriteAllText(stage.ScriptPath, ApplyScript, new UTF8Encoding(true));
        }
        catch
        {
        }
    }

    public static bool LaunchApplyScript(WindowsUpdateStage stage, out string error)
    {
        error = "";
        try
        {
            EnsureScript(stage);
            Directory.CreateDirectory(AppPaths.LogsDir);
            string logPath = Path.Combine(AppPaths.LogsDir, "update.log");
            string args = $"-NoProfile -ExecutionPolicy Bypass -WindowStyle Hidden -File \"{stage.ScriptPath}\" " +
                          $"-WaitPid {Environment.ProcessId} -PayloadDir \"{stage.PayloadDir}\" " +
                          $"-TargetDir \"{stage.TargetDir}\" -ExePath \"{stage.ExePath}\" -LogPath \"{logPath}\"";
            var psi = new ProcessStartInfo
            {
                FileName = "powershell.exe",
                Arguments = args,
                WorkingDirectory = stage.RootDir,
                UseShellExecute = false,
                CreateNoWindow = true,
                WindowStyle = ProcessWindowStyle.Hidden,
            };
            if (!CanWriteDirectory(stage.TargetDir))
            {
                // Папка установки только для администратора — просим UAC для помощника.
                psi.UseShellExecute = true;
                psi.Verb = "runas";
                psi.WindowStyle = ProcessWindowStyle.Hidden;
            }
            try
            {
                using var helper = Process.Start(psi);
                if (helper == null)
                {
                    error = "Не удалось запустить помощник обновления.";
                    return false;
                }
            }
            catch (Win32Exception ex) when (ex.NativeErrorCode == 1223)
            {
                error = "Запуск обновления отменён в окне UAC.";
                return false;
            }
            return true;
        }
        catch (Exception ex)
        {
            error = "Не удалось запустить обновление: " + ex.Message;
            return false;
        }
    }

    private static bool CanWriteDirectory(string dir)
    {
        try
        {
            Directory.CreateDirectory(dir);
            string probe = Path.Combine(dir, ".shadowlink_write_test_" + Guid.NewGuid().ToString("N"));
            File.WriteAllText(probe, "test");
            File.Delete(probe);
            return true;
        }
        catch
        {
            return false;
        }
    }

    public static void CleanupOldUpdates()
    {
        try
        {
            string root = Path.Combine(AppPaths.DataDir, "updates");
            if (!Directory.Exists(root)) return;
            foreach (var dir in Directory.GetDirectories(root))
            {
                bool keep = false;
                try
                {
                    string exe = Path.Combine(dir, "payload", "ShadowLink.exe");
                    if (File.Exists(exe))
                    {
                        var fvi = FileVersionInfo.GetVersionInfo(exe);
                        keep = CompareVersions(fvi.FileVersion, CurrentVersion) > 0;
                    }
                }
                catch
                {
                    keep = false;
                }
                if (!keep)
                {
                    try { Directory.Delete(dir, recursive: true); } catch { }
                }
                else
                {
                    foreach (var zip in Directory.GetFiles(dir, "*.zip"))
                    {
                        try { File.Delete(zip); } catch { }
                    }
                }
            }
        }
        catch
        {
        }
    }

    private const string ApplyScript = """
param(
    [Parameter(Mandatory = $true)][int]$WaitPid,
    [Parameter(Mandatory = $true)][string]$PayloadDir,
    [Parameter(Mandatory = $true)][string]$TargetDir,
    [Parameter(Mandatory = $true)][string]$ExePath,
    [Parameter(Mandatory = $true)][string]$LogPath
)
$ErrorActionPreference = 'Stop'

function Write-UpdateLog([string]$message) {
    try {
        $dir = Split-Path -Parent $LogPath
        if ($dir -and -not (Test-Path -LiteralPath $dir)) {
            New-Item -ItemType Directory -Force -Path $dir | Out-Null
        }
        Add-Content -LiteralPath $LogPath -Value ("[{0}] {1}" -f (Get-Date -Format 'yyyy-MM-dd HH:mm:ss'), $message) -Encoding UTF8
    } catch { }
}

try {
    Write-UpdateLog "waiting for pid $WaitPid"
    $deadline = (Get-Date).AddSeconds(40)
    while ((Get-Date) -lt $deadline) {
        $proc = Get-Process -Id $WaitPid -ErrorAction SilentlyContinue
        if ($null -eq $proc) { break }
        Start-Sleep -Milliseconds 250
    }
    Start-Sleep -Milliseconds 800

    Write-UpdateLog "copying $PayloadDir -> $TargetDir"
    $code = 1
    for ($attempt = 1; $attempt -le 15; $attempt++) {
        & robocopy.exe $PayloadDir $TargetDir /E /IS /IT /R:4 /W:400 /NFL /NDL /NJH /NJS /NP | Out-Null
        $code = $LASTEXITCODE
        if ($code -lt 8) { break }
        Write-UpdateLog "robocopy attempt $attempt exit $code"
        Start-Sleep -Milliseconds 600
    }
    if ($code -ge 8) { throw "robocopy failed with exit code $code" }

    Write-UpdateLog "copy ok, starting $ExePath"
    Start-Process -FilePath $ExePath -WorkingDirectory $TargetDir
    Write-UpdateLog "done"
} catch {
    Write-UpdateLog ("ERROR: " + $_.Exception.Message)
    try {
        if (Test-Path -LiteralPath $ExePath) {
            Start-Process -FilePath $ExePath -WorkingDirectory $TargetDir
        }
    } catch { }
}
""";
}
