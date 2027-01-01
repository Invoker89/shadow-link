using System.Text.Json;

namespace ShadowLink.Windows;

internal static class Program
{
    [STAThread]
    private static void Main()
    {
        Application.SetUnhandledExceptionMode(UnhandledExceptionMode.CatchException);
        Application.ThreadException += (_, e) =>
        {
            try { File.AppendAllText(AppPaths.ErrorLogPath, $"[{DateTime.Now:O}] UI: {e.Exception}\r\n"); } catch { }
            MessageBox.Show(e.Exception.Message, "Shadow Link", MessageBoxButtons.OK, MessageBoxIcon.Error);
        };
        AppDomain.CurrentDomain.UnhandledException += (_, e) =>
        {
            try { File.AppendAllText(AppPaths.ErrorLogPath, $"[{DateTime.Now:O}] Unhandled: {e.ExceptionObject}\r\n"); } catch { }
        };
        ApplicationConfiguration.Initialize();
        Application.Run(new MainForm());
    }
}

internal static class AppPaths
{
    public static string BaseDir { get; } = AppContext.BaseDirectory;
    public static string AssetsDir { get; } = Path.Combine(BaseDir, "assets");
    public static string BlobsDir { get; } = Path.Combine(AssetsDir, "blobs");

    public static string DataDir { get; } = Path.Combine(
        Environment.GetFolderPath(Environment.SpecialFolder.LocalApplicationData), "ShadowLink");
    public static string LogsDir { get; } = Path.Combine(DataDir, "logs");
    public static string DpiLogPath { get; } = Path.Combine(LogsDir, "dpi-traffic.log");
    public static string SettingsPath { get; } = Path.Combine(DataDir, "settings.json");
    public static string HostMapPath { get; } = Path.Combine(DataDir, "hostmap.txt");
    public static string ErrorLogPath { get; } = Path.Combine(LogsDir, "error.log");
    public static string LinkNetDir { get; } = Path.Combine(DataDir, "linknet");
    public static string LinkNetNodesPath { get; } = Path.Combine(DataDir, "linknet-nodes.json");
    public static string LinkNetTestsPath { get; } = Path.Combine(DataDir, "linknet-tests.json");
    public static string LinkNetProfilesPath { get; } = Path.Combine(DataDir, "linknet-profiles.json");
    public static string PodborHistoryBasePath { get; } = Path.Combine(DataDir, "podbor-history.json");
    public static string CatalogDir { get; } = Path.Combine(DataDir, "catalog");
    public static string CatalogListPath { get; } = Path.Combine(CatalogDir, "catalog_strategies.list");

    public static string LinkNetCorePath
    {
        get
        {
            var inEngine = Path.Combine(BaseDir, "engine", "mihomo.exe");
            if (File.Exists(inEngine)) return inEngine;
            return Path.Combine(BaseDir, "mihomo.exe");
        }
    }

    public static string WinTunPath
    {
        get
        {
            var inEngine = Path.Combine(BaseDir, "engine", "wintun.dll");
            if (File.Exists(inEngine)) return inEngine;
            return Path.Combine(BaseDir, "wintun.dll");
        }
    }

    public static string EnginePath
    {
        get
        {
            var inEngine = Path.Combine(BaseDir, "engine", "ciadpi.exe");
            if (File.Exists(inEngine)) return inEngine;
            return Path.Combine(BaseDir, "ciadpi.exe");
        }
    }

    public static void EnsureDirectories()
    {
        Directory.CreateDirectory(DataDir);
        Directory.CreateDirectory(LogsDir);
    }
}

internal sealed class AppSettings
{
    public int SocksPort { get; set; } = 1080;
    public int HttpPort { get; set; } = 8081;
    public bool SystemProxy { get; set; } = true;
    public bool UseDoh { get; set; } = true;
    public string Sni { get; set; } = "www.google.com";
    public List<string> SelectedPacks { get; set; } = new() { StrategyPacks.Base };
    public string SelectedCommand { get; set; } = "";
    public List<string> SelectedSiteLists { get; set; } = new() { "youtube", "googlevideo", "general" };
    public List<string> PodborPacks { get; set; } = new() { StrategyPacks.Base };
    public bool PodborDynamicGgc { get; set; } = true;
    public int LinkNetPort { get; set; } = 10808;
    public string LinkNetNodeName { get; set; } = "";
    public bool LinkNetVideoRouting { get; set; } = true;
    public string LinkNetMode { get; set; } = "proxy";
    public string LinkNetDohProvider { get; set; } = "cloudflare";
    public string LinkNetDohCustom { get; set; } = "";
    public string LinkNetTunIncludeDomains { get; set; } = "";
    public string LinkNetTunBypassDomains { get; set; } = "";
    public string LinkNetBypassProcesses { get; set; } = "";
    public string LinkNetTunnelProcesses { get; set; } = "";
    public bool AutopilotEnabled { get; set; } = true;
    public bool DomainProfilesEnabled { get; set; } = true;
    public List<DomainProfile> DomainProfiles { get; set; } = new();
    public string WinDivertPresetId { get; set; } = "general";
    public bool AutoUpdateEnabled { get; set; } = true;
    public bool CrashRestorePending { get; set; }
    public bool SavedProxyEnabled { get; set; }
    public string SavedProxyServer { get; set; } = "";
    public string SavedProxyOverride { get; set; } = "";
    public string AppliedProxyServer { get; set; } = "";

    private static readonly JsonSerializerOptions JsonOpts = new() { WriteIndented = true };

    public static AppSettings Load()
    {
        try
        {
            if (File.Exists(AppPaths.SettingsPath))
            {
                var loaded = JsonSerializer.Deserialize<AppSettings>(
                    File.ReadAllText(AppPaths.SettingsPath), JsonOpts);
                if (loaded != null)
                {
                    loaded.Sanitize();
                    return loaded;
                }
            }
        }
        catch { }
        return new AppSettings();
    }

    public void Sanitize()
    {
        if (SocksPort is < 1024 or > 65535) SocksPort = 1080;
        if (HttpPort is < 1024 or > 65535) HttpPort = 8081;
        if (string.IsNullOrWhiteSpace(Sni)) Sni = "www.google.com";
        if (LinkNetPort is < 1024 or > 65535 || LinkNetPort == SocksPort || LinkNetPort == HttpPort)
            LinkNetPort = 10808 == SocksPort || 10808 == HttpPort ? 20808 : 10808;
        LinkNetNodeName ??= "";
        LinkNetMode = LinkNetMode is "proxy" or "tun-youtube" or "tun-all" ? LinkNetMode : "proxy";
        LinkNetDohProvider ??= "cloudflare";
        LinkNetDohProvider = LinkNetDohProvider is "cloudflare" or "google" or "quad9" or "adguard" or "custom"
            ? LinkNetDohProvider
            : "cloudflare";
        LinkNetDohCustom ??= "";
        LinkNetTunIncludeDomains ??= "";
        LinkNetTunBypassDomains ??= "";
        LinkNetBypassProcesses ??= "";
        LinkNetTunnelProcesses ??= "";
        DomainProfiles ??= new List<DomainProfile>();
        DomainProfiles = DomainProfiles.Where(p => p != null).ToList();
        WinDivertPresetId ??= "general";
        SelectedPacks = SelectedPacks.Where(p => StrategyPacks.All.Contains(p)).Distinct().ToList();
        if (SelectedPacks.Count == 0) SelectedPacks.Add(StrategyPacks.Base);
        PodborPacks = PodborPacks.Where(p => StrategyPacks.All.Contains(p)).Distinct().ToList();
        if (PodborPacks.Count == 0) PodborPacks.Add(StrategyPacks.Base);
    }

    public void Save()
    {
        try
        {
            AppPaths.EnsureDirectories();
            File.WriteAllText(AppPaths.SettingsPath, JsonSerializer.Serialize(this, JsonOpts));
        }
        catch { }
    }
}
