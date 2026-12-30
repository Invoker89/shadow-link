using System.Diagnostics;
using System.Net;
using System.Net.NetworkInformation;
using System.Net.Sockets;
using System.Security.Cryptography;
using System.Text;
using System.Text.RegularExpressions;

namespace ShadowLink.Windows;

/// <summary>
/// Определяет текущую сеть (Wi-Fi SSID или адаптер + подсеть /24), чтобы хранить
/// историю «Подбора стратегий» отдельно для каждой сети/провайдера.
/// </summary>
internal static class NetworkIdentity
{
    public static (string Key, string Label) Current()
    {
        // Wi-Fi SSID через netsh (работает без сторонних библиотек; при отсутствии Wi-Fi — пропускаем).
        try
        {
            var psi = new ProcessStartInfo
            {
                FileName = "netsh",
                Arguments = "wlan show interfaces",
                UseShellExecute = false,
                RedirectStandardOutput = true,
                RedirectStandardError = true,
                CreateNoWindow = true,
            };
            using var p = Process.Start(psi);
            if (p != null)
            {
                string output = p.StandardOutput.ReadToEnd();
                try { p.WaitForExit(1500); } catch { }
                foreach (var raw in output.Split('\n'))
                {
                    var line = raw.Trim();
                    if (line.StartsWith("BSSID", StringComparison.OrdinalIgnoreCase)) continue;
                    var m = Regex.Match(line, @"^SSID\s*:\s*(.+)$", RegexOptions.IgnoreCase);
                    if (m.Success && m.Groups[1].Value.Trim().Length > 0)
                    {
                        string ssid = m.Groups[1].Value.Trim();
                        return ("wifi:" + ssid, "Wi-Fi: " + ssid);
                    }
                }
            }
        }
        catch { }

        // Проводная/мобильная сеть: имя активного интерфейса + подсеть IPv4 /24.
        try
        {
            foreach (var nic in NetworkInterface.GetAllNetworkInterfaces())
            {
                if (nic.OperationalStatus != OperationalStatus.Up) continue;
                if (nic.NetworkInterfaceType is NetworkInterfaceType.Loopback or NetworkInterfaceType.Tunnel) continue;
                var props = nic.GetIPProperties();
                if (!props.GatewayAddresses.Any(g =>
                        g.Address.AddressFamily == AddressFamily.InterNetwork &&
                        !g.Address.Equals(IPAddress.Any))) continue;
                var addr = props.UnicastAddresses.FirstOrDefault(a =>
                    a.Address.AddressFamily == AddressFamily.InterNetwork &&
                    !IPAddress.IsLoopback(a.Address));
                if (addr == null) continue;
                byte[] bytes = addr.Address.GetAddressBytes();
                if (bytes.Length != 4) continue;
                string subnet = $"{bytes[0]}.{bytes[1]}.{bytes[2]}.0/24";
                string key = "net:" + nic.Name + ":" + subnet;
                return (key, $"{nic.Name} ({subnet})");
            }
        }
        catch { }
        return ("default", "сеть по умолчанию");
    }

    public static string HistoryPath(string key)
    {
        string hash;
        try
        {
            hash = Convert.ToHexString(SHA256.HashData(Encoding.UTF8.GetBytes(key))).ToLowerInvariant()[..12];
        }
        catch
        {
            hash = "default";
        }
        return Path.Combine(AppPaths.DataDir, $"podbor-history-{hash}.json");
    }
}
