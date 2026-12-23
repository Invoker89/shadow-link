using System.Runtime.InteropServices;
using Microsoft.Win32;

namespace ShadowLink.Windows;

internal sealed record SystemProxyState(bool Enabled, string Server, string Override, bool AutoDetect);

internal static class SystemProxy
{
    private const string SettingsKey = @"Software\Microsoft\Windows\CurrentVersion\Internet Settings";
    private const int InternetOptionRefresh = 37;
    private const int InternetOptionSettingsChanged = 39;

    [DllImport("wininet.dll", SetLastError = true)]
    private static extern bool InternetSetOption(IntPtr hInternet, int dwOption, IntPtr lpBuffer, int dwBufferLength);

    public static SystemProxyState Capture()
    {
        try
        {
            using var key = Registry.CurrentUser.OpenSubKey(SettingsKey, false);
            bool enabled = Convert.ToInt32(key?.GetValue("ProxyEnable") ?? 0) != 0;
            string server = key?.GetValue("ProxyServer") as string ?? "";
            string bypass = key?.GetValue("ProxyOverride") as string ?? "";
            bool autoDetect = (Convert.ToInt32(key?.GetValue("AutoDetect") ?? 0) & 1) != 0;
            return new SystemProxyState(enabled, server, bypass, autoDetect);
        }
        catch
        {
            return new SystemProxyState(false, "", "", false);
        }
    }

    public static void Enable(string host, int port)
    {
        string server = $"{host}:{port}";
        using var key = Registry.CurrentUser.OpenSubKey(SettingsKey, true)
            ?? throw new InvalidOperationException("Не удалось открыть настройки прокси Windows (HKCU Internet Settings).");
        key.SetValue("ProxyEnable", 1, RegistryValueKind.DWord);
        key.SetValue("ProxyServer", server, RegistryValueKind.String);
        key.SetValue("ProxyOverride", "localhost;127.0.0.1;10.*;192.168.*;<local>", RegistryValueKind.String);
        Notify();
    }

    public static void Restore(SystemProxyState state)
    {
        using var key = Registry.CurrentUser.OpenSubKey(SettingsKey, true);
        if (key == null) return;
        key.SetValue("ProxyEnable", state.Enabled ? 1 : 0, RegistryValueKind.DWord);
        key.SetValue("ProxyServer", state.Server ?? "", RegistryValueKind.String);
        key.SetValue("ProxyOverride", state.Override ?? "", RegistryValueKind.String);
        if (state.Enabled)
        {
            // AutoDetect не трогаем: возвращаем прежний флаг прокси, остальное оставляем как было.
        }
        Notify();
    }

    public static void Disable()
    {
        using var key = Registry.CurrentUser.OpenSubKey(SettingsKey, true);
        if (key == null) return;
        key.SetValue("ProxyEnable", 0, RegistryValueKind.DWord);
        Notify();
    }

    private static void Notify()
    {
        try
        {
            InternetSetOption(IntPtr.Zero, InternetOptionSettingsChanged, IntPtr.Zero, 0);
            InternetSetOption(IntPtr.Zero, InternetOptionRefresh, IntPtr.Zero, 0);
        }
        catch { }
    }
}
