using System.Diagnostics;
using System.Net.NetworkInformation;

namespace ShadowLink.Windows;

internal sealed class CiadpiEngine : IDisposable
{
    private static readonly object ActiveLock = new();
    private static readonly HashSet<Process> ActiveProcesses = new();

    static CiadpiEngine()
    {
        AppDomain.CurrentDomain.ProcessExit += (_, _) =>
        {
            lock (ActiveLock)
            {
                foreach (var p in ActiveProcesses.ToList())
                {
                    try { if (!p.HasExited) p.Kill(entireProcessTree: true); } catch { }
                }
                ActiveProcesses.Clear();
            }
        };
    }

    private readonly object _outLock = new();
    private readonly List<string> _recent = new();
    private Process? _process;

    public event Action<string>? Output;
    public int ListenPort { get; private set; }
    public bool IsRunning => _process is { HasExited: false };

    public async Task StartAsync(
        string exePath,
        IReadOnlyList<string> args,
        string workingDir,
        string? dpiLogPath,
        int readyPort,
        int timeoutMs = 7000,
        CancellationToken ct = default)
    {
        if (!File.Exists(exePath))
            throw new FileNotFoundException("Не найден движок ciadpi.exe. Проверьте сборку/распаковку архива.", exePath);

        Stop();
        lock (_outLock) _recent.Clear();
        ListenPort = readyPort;

        var psi = new ProcessStartInfo
        {
            FileName = exePath,
            WorkingDirectory = workingDir,
            UseShellExecute = false,
            CreateNoWindow = true,
            WindowStyle = ProcessWindowStyle.Hidden,
            RedirectStandardOutput = true,
            RedirectStandardError = true,
            StandardOutputEncoding = System.Text.Encoding.UTF8,
            StandardErrorEncoding = System.Text.Encoding.UTF8,
        };
        foreach (var a in args) psi.ArgumentList.Add(a);
        if (!string.IsNullOrWhiteSpace(dpiLogPath))
        {
            AppPaths.EnsureDirectories();
            psi.Environment["SHADOW_LINK_DPI_LOG"] = dpiLogPath;
        }
        else
        {
            psi.Environment.Remove("SHADOW_LINK_DPI_LOG");
        }

        var p = new Process { StartInfo = psi, EnableRaisingEvents = true };
        p.OutputDataReceived += (_, e) => OnLine(e.Data);
        p.ErrorDataReceived += (_, e) => OnLine(e.Data);

        if (!p.Start())
            throw new InvalidOperationException("Не удалось запустить ciadpi.exe");

        _process = p;
        lock (ActiveLock) ActiveProcesses.Add(p);
        p.BeginOutputReadLine();
        p.BeginErrorReadLine();

        var deadline = Environment.TickCount64 + timeoutMs;
        while (Environment.TickCount64 < deadline)
        {
            ct.ThrowIfCancellationRequested();
            if (p.HasExited)
            {
                string tail = RecentText();
                throw new InvalidOperationException(
                    $"Движок завершился при запуске (код {p.ExitCode})." +
                    (tail.Length > 0 ? "\r\n" + tail : ""));
            }
            if (IsListening(readyPort))
            {
                return;
            }
            await Task.Delay(100, ct).ConfigureAwait(false);
        }

        string reason = RecentText();
        Stop();
        throw new TimeoutException(
            $"Движок не начал слушать порт {readyPort} за {timeoutMs} мс." +
            (reason.Length > 0 ? "\r\n" + reason : ""));
    }

    private void OnLine(string? line)
    {
        if (line == null) return;
        lock (_outLock)
        {
            _recent.Add(line);
            if (_recent.Count > 60) _recent.RemoveAt(0);
        }
        try { Output?.Invoke(line); } catch { }
    }

    private string RecentText()
    {
        lock (_outLock) return string.Join("\r\n", _recent.TakeLast(12));
    }

    private static bool IsListening(int port)
    {
        try
        {
            var props = IPGlobalProperties.GetIPGlobalProperties();
            foreach (var ep in props.GetActiveTcpListeners())
            {
                if (ep.Port == port &&
                    (ep.Address.Equals(System.Net.IPAddress.Loopback) || ep.Address.Equals(System.Net.IPAddress.Any)))
                    return true;
            }
        }
        catch { }
        return false;
    }

    public void Stop()
    {
        var p = _process;
        _process = null;
        if (p == null) return;
        lock (ActiveLock) ActiveProcesses.Remove(p);
        try
        {
            if (!p.HasExited)
            {
                p.Kill(entireProcessTree: true);
                p.WaitForExit(3000);
            }
        }
        catch { }
        try { p.CancelOutputRead(); } catch { }
        try { p.CancelErrorRead(); } catch { }
        try { p.Dispose(); } catch { }
    }

    public void Dispose() => Stop();
}
