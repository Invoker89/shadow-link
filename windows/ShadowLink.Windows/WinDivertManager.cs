using System.ComponentModel;
using System.Diagnostics;
using System.Text;
using System.Text.Json;

namespace ShadowLink.Windows;

internal sealed record WinDivertPreset(string Id, string Title, string File, string Description);

internal sealed record WinDivertState(string State, int Pid, int ExitCode, string Message)
{
    public bool Running => State.Equals("running", StringComparison.OrdinalIgnoreCase);
}

/// <summary>
/// Полносистемный обход DPI через WinDivert/winws2 (Flowseal zapret-win bundle).
/// Запуск идёт через UAC (runas) PowerShell-хелпером runner.ps1: он стартует winws2.exe
/// и следит за stop.flag, чтобы неу elevated приложение могло корректно остановить процесс.
/// </summary>
internal sealed class WinDivertManager
{
    private const string BundleMarker = "windivert-bundle.ver";

    public string BundleDir => Path.Combine(AppPaths.BaseDir, "windivert");
    public string WorkDir => Path.Combine(AppPaths.DataDir, "windivert");
    private string StatusPath => Path.Combine(WorkDir, "status.json");
    private string StopPath => Path.Combine(WorkDir, "stop.flag");
    private string LaunchPath => Path.Combine(WorkDir, "launch.json");
    public string LogPath => Path.Combine(AppPaths.LogsDir, "windivert.log");
    private string ErrPath => LogPath + ".err";

    public List<WinDivertPreset> LoadPresets()
    {
        try
        {
            var path = Path.Combine(BundleDir, "presets.json");
            if (File.Exists(path))
            {
                var list = JsonSerializer.Deserialize<List<WinDivertPreset>>(
                    File.ReadAllText(path, Encoding.UTF8),
                    new JsonSerializerOptions { PropertyNameCaseInsensitive = true });
                if (list is { Count: > 0 }) return list;
            }
        }
        catch { }
        return new List<WinDivertPreset>
        {
            new("general", "Универсальный (Flowseal general)", "preset-general.args",
                "YouTube, Discord, общий TLS/HTTP/QUIC"),
        };
    }

    private void EnsureBundle()
    {
        string bundle = BundleDir;
        string work = WorkDir;
        if (!Directory.Exists(Path.Combine(bundle, "bin")) || !File.Exists(Path.Combine(bundle, "runner.ps1")))
            throw new InvalidOperationException("Компоненты WinDivert не найдены рядом с приложением (папка windivert).");
        Directory.CreateDirectory(AppPaths.DataDir);
        string version = typeof(WinDivertManager).Assembly.GetName().Version?.ToString() ?? "0";
        string marker = Path.Combine(work, BundleMarker);
        try
        {
            if (Directory.Exists(work) && File.Exists(marker) &&
                string.Equals(File.ReadAllText(marker).Trim(), version, StringComparison.Ordinal) &&
                File.Exists(Path.Combine(work, "bin", "winws2.exe")))
                return;
        }
        catch { }
        Directory.CreateDirectory(work);
        foreach (var file in Directory.EnumerateFiles(bundle, "*", SearchOption.AllDirectories))
        {
            string rel = Path.GetRelativePath(bundle, file);
            string dest = Path.Combine(work, rel);
            string? dir = Path.GetDirectoryName(dest);
            if (!string.IsNullOrEmpty(dir)) Directory.CreateDirectory(dir);
            File.Copy(file, dest, overwrite: true);
        }
        File.WriteAllText(marker, version, new UTF8Encoding(false));
    }

    public WinDivertState GetState()
    {
        try
        {
            if (!File.Exists(StatusPath)) return new WinDivertState("stopped", 0, 0, "");
            using var doc = JsonDocument.Parse(File.ReadAllText(StatusPath, Encoding.UTF8));
            var r = doc.RootElement;
            string state = r.TryGetProperty("state", out var st) ? st.GetString() ?? "" : "";
            int pid = r.TryGetProperty("pid", out var pe) && pe.TryGetInt32(out int pv) ? pv : 0;
            int code = r.TryGetProperty("exit_code", out var ce) && ce.TryGetInt32(out int cv) ? cv : 0;
            string msg = r.TryGetProperty("message", out var me) ? me.GetString() ?? "" : "";
            if (state.Equals("running", StringComparison.OrdinalIgnoreCase) && pid > 0)
            {
                try
                {
                    using var proc = Process.GetProcessById(pid);
                    if (proc.HasExited) return new WinDivertState("stopped", pid, code, msg);
                }
                catch
                {
                    return new WinDivertState("stopped", pid, code, msg);
                }
            }
            return new WinDivertState(state, pid, code, msg);
        }
        catch
        {
            return new WinDivertState("stopped", 0, 0, "");
        }
    }

    public async Task StartAsync(string presetId, Action<string>? log, CancellationToken ct)
    {
        EnsureBundle();
        if (GetState().Running)
            throw new InvalidOperationException("WinDivert уже запущен.");
        var presets = LoadPresets();
        var preset = presets.FirstOrDefault(p => p.Id.Equals(presetId, StringComparison.OrdinalIgnoreCase))
                     ?? presets[0];
        string argsFile = Path.Combine(WorkDir, preset.File);
        if (!File.Exists(argsFile))
            throw new FileNotFoundException("Не найден файл параметров пресета WinDivert: " + preset.File);
        string exe = Path.Combine(WorkDir, "bin", "winws2.exe");
        if (!File.Exists(exe))
            throw new FileNotFoundException("Не найден winws2.exe в windivert\\bin.");
        if (!File.Exists(Path.Combine(WorkDir, "bin", "WinDivert64.sys")))
            throw new FileNotFoundException("Не найден WinDivert64.sys в windivert\\bin.");
        string runner = Path.Combine(WorkDir, "runner.ps1");
        if (!File.Exists(runner))
            throw new FileNotFoundException("Не найден runner.ps1 в windivert.");
        Directory.CreateDirectory(AppPaths.LogsDir);
        AppPaths.EnsureDirectories();

        var args = new List<string>();
        foreach (var raw in File.ReadLines(argsFile, Encoding.UTF8))
        {
            string line = raw.Trim();
            if (line.Length == 0 || line.StartsWith('#')) continue;
            args.Add(line.Replace("{ROOT}", WorkDir));
        }
        if (args.Count == 0) throw new InvalidOperationException("Пустой список аргументов пресета WinDivert.");

        try { if (File.Exists(StatusPath)) File.Delete(StatusPath); } catch { }
        try { if (File.Exists(StopPath)) File.Delete(StopPath); } catch { }
        try { if (File.Exists(LogPath)) File.Delete(LogPath); } catch { }
        try { if (File.Exists(ErrPath)) File.Delete(ErrPath); } catch { }

        var cfg = new Dictionary<string, object?>
        {
            ["exe"] = exe,
            ["cwd"] = Path.Combine(WorkDir, "bin"),
            ["args"] = args,
            ["stopFile"] = StopPath,
            ["statusFile"] = StatusPath,
            ["logFile"] = LogPath,
            ["errFile"] = ErrPath,
            ["parentPid"] = Environment.ProcessId,
        };
        File.WriteAllText(LaunchPath, JsonSerializer.Serialize(cfg), new UTF8Encoding(false));

        string psArgs = $"-NoProfile -ExecutionPolicy Bypass -WindowStyle Hidden -File \"{runner}\" -ConfigPath \"{LaunchPath}\"";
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
            throw new InvalidOperationException("Запуск WinDivert отменён в окне UAC.", ex);
        }
        catch (Exception ex)
        {
            throw new InvalidOperationException("Не удалось запросить права администратора для WinDivert: " + ex.Message, ex);
        }

        var sw = Stopwatch.StartNew();
        while (sw.ElapsedMilliseconds < 15000)
        {
            ct.ThrowIfCancellationRequested();
            if (File.Exists(StatusPath))
            {
                var state = GetState();
                if (state.Running)
                {
                    log?.Invoke($"WinDivert/winws2 запущен (пресет «{preset.Title}», PID {state.Pid}).");
                    return;
                }
                if (state.State is "exited" or "error")
                {
                    string tail = ReadLogTail();
                    string reason = state.Message.Length > 0 ? state.Message : $"код {state.ExitCode}";
                    throw new InvalidOperationException("WinDivert не запустился: " + reason +
                                                        (tail.Length > 0 ? ". " + tail : ""));
                }
            }
            await Task.Delay(250, ct).ConfigureAwait(false);
        }
        RequestStop();
        throw new InvalidOperationException("WinDivert не запустился: таймаут ожидания (проверьте UAC и журнал windivert.log).");
    }

    public async Task<bool> StopAsync(CancellationToken ct = default)
    {
        var state = GetState();
        if (!state.Running)
        {
            RequestStop();
            return true;
        }
        RequestStop();
        var sw = Stopwatch.StartNew();
        while (sw.ElapsedMilliseconds < 8000)
        {
            ct.ThrowIfCancellationRequested();
            await Task.Delay(200, ct).ConfigureAwait(false);
            state = GetState();
            if (!state.Running) return true;
        }
        return false;
    }

    public void RequestStop()
    {
        try
        {
            Directory.CreateDirectory(WorkDir);
            File.WriteAllText(StopPath, "stop", Encoding.ASCII);
        }
        catch { }
    }

    public string ReadLogTail(int maxChars = 1200)
    {
        try
        {
            string text = "";
            if (File.Exists(ErrPath)) text = File.ReadAllText(ErrPath, Encoding.UTF8);
            if (text.Trim().Length == 0 && File.Exists(LogPath)) text = File.ReadAllText(LogPath, Encoding.UTF8);
            else if (File.Exists(LogPath))
            {
                string o = File.ReadAllText(LogPath, Encoding.UTF8);
                if (o.Trim().Length > 0) text = (text.Trim() + " " + o.Trim()).Trim();
            }
            text = text.Trim();
            return text.Length > maxChars ? text[^maxChars..] : text;
        }
        catch
        {
            return "";
        }
    }
}
