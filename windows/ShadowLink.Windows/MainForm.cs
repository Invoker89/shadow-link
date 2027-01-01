using System.Diagnostics;
using System.Runtime.InteropServices;
using System.Text;
using System.Text.Json;

namespace ShadowLink.Windows;

internal sealed record PodborHistoryItem(
    string PackId, string PackTitle, int Index, string Command,
    bool ApiOk, bool YoutubeOk, bool VideoOk, int HostsOk, int HostsTested,
    long VideoKbps, long VideoBytes, long Score, string Detail, int HostsStable = 0);

internal sealed class MainForm : Form
{
    [DllImport("user32.dll")]
    private static extern uint GetDpiForSystem();

    private const float BaseDpi = 96f;
    private readonly AppSettings _settings;
    private readonly CiadpiEngine _engine = new();
    private HttpBridge? _bridge;
    private CancellationTokenSource? _operationCts;
    private CancellationTokenSource? _podborCts;
    private bool _running;
    private bool _loadingUi;
    private float _uiScale = 1f;
    private readonly List<Action> _layoutActions = new();
    private System.Windows.Forms.Timer? _dpiLogTimer;
    private string _lastDpiLogText = "";
    private readonly List<PodborResult> _podborResults = new();
    private StrategyEntry? _selectedEntry;
    private readonly string _networkKey;
    private readonly string _networkLabel;

    // Автопилот стратегии (canary)
    private CheckBox _chkAutopilot = null!;
    private System.Windows.Forms.Timer? _autopilotTimer;
    private DateTime _autopilotNextUtc = DateTime.MinValue;
    private DateTime _autopilotLastSwitchUtc = DateTime.MinValue;
    private DateTime _autopilotLastOkLogUtc = DateTime.MinValue;
    private bool _autopilotBusy;
    private int _autopilotFails;
    private int _autopilotLinkNetFails;
    private readonly HashSet<string> _autopilotFailedCommands = new(StringComparer.OrdinalIgnoreCase);

    private static readonly JsonSerializerOptions PodborHistoryJson = new()
    {
        WriteIndented = true,
        PropertyNameCaseInsensitive = true,
    };

    private string PodborHistoryPath => NetworkIdentity.HistoryPath(_networkKey);

    private TabControl _tabs = null!;

    // DPI tab
    private NumericUpDown _numSocksPort = null!;
    private NumericUpDown _numHttpPort = null!;
    private CheckBox _chkSystemProxy = null!;
    private CheckBox _chkDoh = null!;
    private Button _btnStart = null!;
    private Button _btnStop = null!;
    private Button _btnOpenYoutube = null!;
    private Label _lblEngineStatus = null!;
    private CheckedListBox _clSiteLists = null!;
    private readonly Dictionary<string, CheckBox> _packChecks = new();
    private ListView _lvStrategies = null!;
    private TextBox _txtSni = null!;
    private TextBox _txtCommand = null!;
    private Button _btnUseCommand = null!;
    private Button _btnResetCommand = null!;
    private RichTextBox _txtLog = null!;
    private RichTextBox _txtDpiLog = null!;
    private TabControl _logTabs = null!;

    // Podbor tab
    private readonly Dictionary<string, CheckBox> _podborChecks = new();
    private CheckBox _chkPodborGgc = null!;
    private Button _btnPodborStart = null!;
    private Button _btnPodborStop = null!;
    private Button _btnPodborApplyBest = null!;
    private Button _btnPodborApplySelected = null!;
    private ProgressBar _podborProgress = null!;
    private Label _lblPodborStatus = null!;
    private DataGridView _gridPodbor = null!;
    private string? _podborSortColumn;
    private bool _podborSortAscending = true;

    // Link NET tab
    private readonly LinkNetController _linkNet = new();
    private List<LinkNetNode> _feedNodes = new();
    private List<LinkNetNode> _linkNetNodes = new();
    private DataGridView _gridLinkNet = null!;
    private Panel _pnlLinkNetFilters = null!;
    private TextBox[] _linkNetFilterBoxes = Array.Empty<TextBox>();
    private string _linkNetFilterSummary = "";
    private NumericUpDown _numLinkNetPort = null!;
    private ComboBox _cmbLinkNetMode = null!;
    private CheckBox _chkLinkNetVideo = null!;
    private Button _btnLinkNetRefresh = null!;
    private Button _btnLinkNetTest = null!;
    private Button _btnLinkNetAutoPick = null!;
    private Button _btnLinkNetStart = null!;
    private Button _btnLinkNetStop = null!;
    private Button _btnLinkNetTunSettings = null!;
    private Button _btnLinkNetProfiles = null!;
    private Label _lblLinkNetStatus = null!;
    private CancellationTokenSource? _linkNetTestCts;
    private CancellationTokenSource? _linkNetPickCts;
    private bool _linkNetBusy;
    private string _linkNetProbeSummary = "";

    // WinDivert tab
    private readonly WinDivertManager _winDivert = new();
    private List<WinDivertPreset> _winDivertPresets = new();
    private ComboBox _cmbWinDivertPreset = null!;
    private Label _lblWinDivertPresetDesc = null!;
    private Label _lblWinDivertStatus = null!;
    private Button _btnWinDivertStart = null!;
    private Button _btnWinDivertStop = null!;
    private Button _btnWinDivertOpenLog = null!;
    private TextBox _txtWinDivertLog = null!;
    private System.Windows.Forms.Timer? _winDivertTimer;
    private bool _winDivertBusy;

    // Domain profiles tab
    private CheckBox _chkDomainProfiles = null!;
    private DataGridView _gridDomainProfiles = null!;

    // Update tab
    private CheckBox _chkAutoUpdate = null!;
    private Button _btnCheckUpdates = null!;
    private Label _lblUpdateStatus = null!;
    private ProgressBar _prgUpdate = null!;
    private TextBox _txtUpdateLog = null!;
    private bool _updateCheckBusy;

    public MainForm()
    {
        AppPaths.EnsureDirectories();
        _settings = AppSettings.Load();
        var net = NetworkIdentity.Current();
        _networkKey = net.Key;
        _networkLabel = net.Label;
        AutoScaleMode = AutoScaleMode.None;
        Text = "Shadow Link · DPI для Windows";
        Font = new Font("Segoe UI", 9.5f);
        ClientSize = new Size(1180, 700);
        MinimumSize = new Size(940, 600);
        StartPosition = FormStartPosition.CenterScreen;
        try
        {
            using var iconStream = typeof(MainForm).Assembly.GetManifestResourceStream("ShadowLink.Windows.app.ico");
            Icon = iconStream != null ? new Icon(iconStream) : SystemIcons.Shield;
        }
        catch
        {
            Icon = SystemIcons.Shield;
        }
        BackColor = Color.FromArgb(246, 247, 250);

        _uiScale = DetectUiScale();
        BuildUi();
        if (_uiScale > 1.01f || _uiScale < 0.99f)
            ApplyScale(this, _uiScale);
        foreach (var action in _layoutActions) action();
        PerformLayout();
        LoadSettingsIntoUi();
        LoadPodborHistory();
        LoadLinkNetCache();
        _engine.Output += line => AppendLog("[ciadpi] " + line);

        TryRestoreProxyAfterCrash();

        _dpiLogTimer = new System.Windows.Forms.Timer { Interval = 1200 };
        _dpiLogTimer.Tick += (_, _) => RefreshDpiLog(force: false);
        _dpiLogTimer.Start();

        _autopilotTimer = new System.Windows.Forms.Timer { Interval = 15000 };
        _autopilotTimer.Tick += async (_, _) => await AutopilotTickAsync();
        _autopilotTimer.Start();

        _winDivertTimer = new System.Windows.Forms.Timer { Interval = 1500 };
        _winDivertTimer.Tick += (_, _) => UpdateWinDivertUi();
        _winDivertTimer.Start();

        var updateStartupTimer = new System.Windows.Forms.Timer { Interval = 4000 };
        updateStartupTimer.Tick += async (_, _) =>
        {
            updateStartupTimer.Stop();
            updateStartupTimer.Dispose();
            WindowsUpdater.CleanupOldUpdates();
            if (_settings.AutoUpdateEnabled) await CheckForWindowsUpdateAsync(manual: false);
        };
        updateStartupTimer.Start();

        FormClosing += MainForm_FormClosing;
        Shown += (_, _) =>
        {
            RefreshDpiLog(force: true);
            AppendLog("Shadow Link для Windows запущен. Выберите стратегию и нажмите «Запустить».");
            AppendLog($"Движок: {AppPaths.EnginePath}");
            AppendLog($"Сеть: {_networkLabel}; история «Подбора» хранится отдельно для этой сети.");
            try
            {
                bool stale = !File.Exists(AppPaths.LinkNetNodesPath) ||
                             (DateTime.UtcNow - File.GetLastWriteTimeUtc(AppPaths.LinkNetNodesPath)).TotalHours > 6;
                if (stale) _ = RefreshLinkNetNodesAsync(auto: true);
            }
            catch { }
            _ = RefreshCatalogOnStartupAsync();
        };
    }

    private static float DetectUiScale()
    {
        try
        {
            uint dpi = GetDpiForSystem();
            if (dpi >= 96 && dpi <= 480) return dpi / BaseDpi;
        }
        catch { }
        try
        {
            using var g = Graphics.FromHwnd(IntPtr.Zero);
            if (g.DpiX >= 96) return g.DpiX / BaseDpi;
        }
        catch { }
        return 1f;
    }

    /// <summary>
    /// Ручное масштабирование интерфейса от 96 DPI. WinForms AutoScale + Anchor внутри
    /// вложенных GroupBox в рантайме даёт двойные дельты, поэтому размеры и отступы
    /// всех контролов умножаются один раз до первой раскладки.
    /// </summary>
    private static void ApplyScale(Control control, float scale)
    {
        control.SuspendLayout();
        try
        {
            if (control is Form form)
            {
                form.ClientSize = ScaleSize(form.ClientSize, scale);
                form.MinimumSize = ScaleSize(form.MinimumSize, scale);
            }
            else
            {
                control.Location = ScalePoint(control.Location, scale);
                control.Size = ScaleSize(control.Size, scale);
                control.MinimumSize = ScaleSize(control.MinimumSize, scale);
            }
            control.Padding = ScalePadding(control.Padding, scale);
            control.Margin = ScalePadding(control.Margin, scale);

            switch (control)
            {
                case TableLayoutPanel tlp:
                    foreach (RowStyle row in tlp.RowStyles)
                    {
                        if (row.SizeType == SizeType.Absolute)
                            row.Height = Math.Max(1, row.Height * scale);
                    }
                    foreach (ColumnStyle col in tlp.ColumnStyles)
                    {
                        if (col.SizeType == SizeType.Absolute)
                            col.Width = Math.Max(1, col.Width * scale);
                    }
                    break;
                case ListView lv:
                    foreach (ColumnHeader ch in lv.Columns)
                    {
                        if (ch.Width > 0) ch.Width = (int)Math.Round(ch.Width * scale);
                    }
                    break;
                case DataGridView dgv:
                    dgv.ColumnHeadersHeight = (int)Math.Round(dgv.ColumnHeadersHeight * scale);
                    dgv.RowTemplate.Height = (int)Math.Round(dgv.RowTemplate.Height * scale);
                    foreach (DataGridViewColumn col in dgv.Columns)
                    {
                        if (col.AutoSizeMode == DataGridViewAutoSizeColumnMode.None && col.Width > 0)
                            col.Width = (int)Math.Round(col.Width * scale);
                    }
                    break;
            }

            foreach (Control child in control.Controls)
                ApplyScale(child, scale);
        }
        finally
        {
            control.ResumeLayout(false);
        }
    }

    private static Point ScalePoint(Point p, float s) => new((int)Math.Round(p.X * s), (int)Math.Round(p.Y * s));

    private static Size ScaleSize(Size z, float s) =>
        z.IsEmpty ? z : new Size((int)Math.Round(z.Width * s), (int)Math.Round(z.Height * s));

    private static Padding ScalePadding(Padding p, float s) => new(
        (int)Math.Round(p.Left * s), (int)Math.Round(p.Top * s),
        (int)Math.Round(p.Right * s), (int)Math.Round(p.Bottom * s));

    private void BuildUi()
    {
        _tabs = new TabControl { Dock = DockStyle.Fill, Padding = new Point(14, 6) };
        Controls.Add(_tabs);
        _tabs.TabPages.Add(BuildDpiTab());
        _tabs.TabPages.Add(BuildDomainProfilesTab());
        _tabs.TabPages.Add(BuildPodborTab());
        _tabs.TabPages.Add(BuildLinkNetTab());
        _tabs.TabPages.Add(BuildWinDivertTab());
        _tabs.TabPages.Add(BuildUpdateTab());
    }

    // ============================ DPI TAB ============================

    private TabPage BuildDpiTab()
    {
        var page = new TabPage("DPI · Shadow") { BackColor = Color.FromArgb(246, 247, 250), Padding = new Padding(6) };
        var root = new TableLayoutPanel
        {
            Dock = DockStyle.Fill,
            ColumnCount = 1,
            RowCount = 2,
            BackColor = Color.Transparent,
        };
        root.RowStyles.Add(new RowStyle(SizeType.Absolute, 512));
        root.RowStyles.Add(new RowStyle(SizeType.Percent, 100));
        root.ColumnStyles.Add(new ColumnStyle(SizeType.Percent, 100));

        var top = new Panel { Dock = DockStyle.Fill, BackColor = Color.Transparent };

        // --- Движок и запуск ---
        var grpEngine = new GroupBox
        {
            Text = "Движок DPI · локальный прокси",
            Location = new Point(8, 8),
            Size = new Size(390, 190),
        };
        top.Controls.Add(grpEngine);

        var lblSocks = new Label { Text = "SOCKS:", Location = new Point(12, 29), AutoSize = true };
        _numSocksPort = new NumericUpDown
        {
            Location = new Point(66, 25), Size = new Size(72, 25), Minimum = 1024, Maximum = 65535, Value = 1080,
        };
        var lblHttp = new Label { Text = "HTTP:", Location = new Point(156, 29), AutoSize = true };
        _numHttpPort = new NumericUpDown
        {
            Location = new Point(202, 25), Size = new Size(72, 25), Minimum = 1024, Maximum = 65535, Value = 8081,
        };
        var lblPortsHint = new Label
        {
            Text = "127.0.0.1", Location = new Point(284, 29), AutoSize = true,
            ForeColor = Color.FromArgb(110, 115, 125),
        };
        grpEngine.Controls.AddRange(new Control[] { lblSocks, _numSocksPort, lblHttp, _numHttpPort, lblPortsHint });

        _chkSystemProxy = new CheckBox
        {
            Text = "Системный прокси Windows (HTTP → SOCKS)",
            Location = new Point(12, 57), AutoSize = true, Checked = true,
        };
        _chkDoh = new CheckBox
        {
            Text = "DoH host-map (Cloudflare/Google/Quad9)",
            Location = new Point(12, 82), AutoSize = true, Checked = true,
        };
        grpEngine.Controls.Add(_chkSystemProxy);
        grpEngine.Controls.Add(_chkDoh);

        _chkAutopilot = new CheckBox
        {
            Text = "Автопилот: проверять стратегию и переключать при сбое",
            Location = new Point(12, 100), AutoSize = true, Checked = true,
        };
        _chkAutopilot.CheckedChanged += (_, _) =>
        {
            if (_loadingUi) return;
            CollectSettingsFromUi();
            _autopilotNextUtc = DateTime.UtcNow;
            _autopilotFails = 0;
            _autopilotLinkNetFails = 0;
        };
        new ToolTip().SetToolTip(_chkAutopilot,
            "Canary-проверка работает через 3 минуты после запуска DPI: YouTube API + 256 КБ видео. " +
            "После двух сбоев подряд приложение переключится на следующую лучшую стратегию из истории «Подбора» " +
            "или переподберёт узел Link NET.");
        grpEngine.Controls.Add(_chkAutopilot);

        _btnStart = new Button
        {
            Text = "▶  Запустить",
            Location = new Point(12, 126), Size = new Size(126, 32),
            BackColor = Color.FromArgb(37, 99, 235), ForeColor = Color.White, FlatStyle = FlatStyle.Flat,
            Font = new Font("Segoe UI", 9.5f, FontStyle.Bold),
        };
        _btnStart.FlatAppearance.BorderSize = 0;
        _btnStart.Click += async (_, _) => await StartDpiAsync();
        _btnStop = new Button
        {
            Text = "■  Остановить",
            Location = new Point(144, 126), Size = new Size(106, 32), Enabled = false,
        };
        _btnStop.Click += async (_, _) => await StopDpiAsync(userInitiated: true);
        _btnOpenYoutube = new Button
        {
            Text = "YouTube",
            Location = new Point(256, 126), Size = new Size(122, 32),
            Tag = "youtube",
        };
        new ToolTip().SetToolTip(_btnOpenYoutube, "Открыть YouTube в браузере (через системный прокси)");
        _btnOpenYoutube.Click += (_, _) => OpenExternal("https://www.youtube.com/");
        grpEngine.Controls.AddRange(new Control[] { _btnStart, _btnStop, _btnOpenYoutube });

        _lblEngineStatus = new Label
        {
            Text = "Остановлен",
            Location = new Point(12, 166), Size = new Size(366, 20),
            AutoEllipsis = true, ForeColor = Color.FromArgb(90, 96, 108),
        };
        grpEngine.Controls.Add(_lblEngineStatus);

        // --- Списки доменов ---
        var grpSites = new GroupBox
        {
            Text = "Списки доменов для host-map",
            Location = new Point(8, 202),
            Size = new Size(390, 302),
        };
        var lblSites = new Label
        {
            Text = "Отмеченные списки идут в DoH → --host-map:",
            Location = new Point(12, 24), Size = new Size(366, 20),
        };
        _clSiteLists = new CheckedListBox
        {
            Location = new Point(12, 46), Size = new Size(366, 242),
            CheckOnClick = true, IntegralHeight = false,
        };
        foreach (var info in StrategyPacks.SiteLists)
            _clSiteLists.Items.Add($"{info.Title} — {info.Description}");
        grpSites.Controls.Add(lblSites);
        grpSites.Controls.Add(_clSiteLists);
        top.Controls.Add(grpSites);

        // --- Стратегии ---
        var grpStrategy = new GroupBox
        {
            Text = "Стратегия",
            Location = new Point(406, 8),
            Size = new Size(840, 496),
        };
        top.Controls.Add(grpStrategy);

        var lblFilter = new Label { Text = "Наборы (фильтр списка):", Location = new Point(12, 24), AutoSize = true };
        var flowFilter = new FlowLayoutPanel
        {
            Location = new Point(160, 18), Size = new Size(660, 30),
            WrapContents = false, AutoScroll = false,
        };
        foreach (var pack in StrategyPacks.All)
        {
            var cb = new CheckBox
            {
                Text = StrategyPacks.Titles[pack], Tag = pack, AutoSize = true,
                Margin = new Padding(2, 3, 16, 3),
            };
            cb.CheckedChanged += (_, _) => OnPackFilterChanged();
            _packChecks[pack] = cb;
            flowFilter.Controls.Add(cb);
        }
        grpStrategy.Controls.Add(lblFilter);
        grpStrategy.Controls.Add(flowFilter);

        var lblSni = new Label { Text = "SNI для {sni}:", Location = new Point(12, 76), AutoSize = true };
        _txtSni = new TextBox { Location = new Point(112, 72), Size = new Size(220, 25) };
        var lblSniHint = new Label
        {
            Text = "подставляется в -n {sni}",
            Location = new Point(342, 76), AutoSize = true, ForeColor = Color.FromArgb(110, 115, 125),
        };
        grpStrategy.Controls.AddRange(new Control[] { lblSni, _txtSni, lblSniHint });

        _lvStrategies = new ListView
        {
            Location = new Point(12, 104), Size = new Size(816, 214),
            View = View.Details, FullRowSelect = true, HideSelection = false, MultiSelect = false,
            Font = new Font("Segoe UI", 9f),
        };
        _lvStrategies.Columns.Add("№", 42);
        _lvStrategies.Columns.Add("Набор", 88);
        _lvStrategies.Columns.Add("Команда", 650);
        _lvStrategies.Resize += (_, _) =>
        {
            int w = _lvStrategies.ClientSize.Width - 42 - 88 - 24;
            if (w > 120) _lvStrategies.Columns[2].Width = w;
        };
        _lvStrategies.SelectedIndexChanged += (_, _) =>
        {
            if (_lvStrategies.SelectedItems.Count == 0) return;
            _selectedEntry = _lvStrategies.SelectedItems[0].Tag as StrategyEntry;
            if (_selectedEntry != null) _txtCommand.Text = _selectedEntry.Command;
        };
        grpStrategy.Controls.Add(_lvStrategies);

        var lblCommand = new Label
        {
            Text = "Команда выбранной стратегии (можно редактировать; {blob:...} и {sni} поддерживаются):",
            Location = new Point(12, 324), Size = new Size(600, 20),
        };
        _txtCommand = new TextBox
        {
            Location = new Point(12, 344), Size = new Size(816, 102),
            Multiline = true, ScrollBars = ScrollBars.Both, WordWrap = false,
            Font = new Font("Consolas", 9f), AcceptsReturn = true,
        };
        _btnUseCommand = new Button
        {
            Text = "Применить команду", Location = new Point(12, 454), Size = new Size(150, 32),
        };
        _btnUseCommand.Click += (_, _) =>
        {
            _settings.SelectedCommand = _txtCommand.Text;
            _settings.Save();
            AppendLog("Команда стратегии сохранена.");
        };
        _btnResetCommand = new Button
        {
            Text = "Вернуть исходную", Location = new Point(170, 454), Size = new Size(150, 32),
        };
        _btnResetCommand.Click += (_, _) =>
        {
            if (_selectedEntry != null) _txtCommand.Text = _selectedEntry.Command;
        };
        grpStrategy.Controls.AddRange(new Control[] { lblCommand, _txtCommand, _btnUseCommand, _btnResetCommand });

        // --- Логи ---
        _logTabs = new TabControl { Dock = DockStyle.Fill };
        _logTabs.TabPages.Add(CreateLogPage("Журнал", out _txtLog, includeEngineHelp: true));
        _logTabs.TabPages.Add(CreateLogPage("Логи DPI", out _txtDpiLog, includeEngineHelp: false));

        void LayoutStrategyGroup()
        {
            int Sc(int v) => (int)Math.Round(v * _uiScale);
            int x = Sc(12);
            int w = Math.Max(Sc(100), grpStrategy.ClientSize.Width - 2 * x);
            flowFilter.Bounds = new Rectangle(Sc(160), Sc(18), Math.Max(Sc(120), grpStrategy.ClientSize.Width - Sc(160) - x), Sc(30));
            int btnH = Sc(32);
            int btnY = grpStrategy.ClientSize.Height - Sc(10) - btnH;
            int txtH = Sc(102);
            int txtY = btnY - Sc(8) - txtH;
            int lblH = Sc(20);
            int lblY = txtY - Sc(2) - lblH;
            int listTop = Sc(104);
            int listH = Math.Max(Sc(40), lblY - Sc(8) - listTop);
            _lvStrategies.Bounds = new Rectangle(x, listTop, w, listH);
            lblCommand.Bounds = new Rectangle(x, lblY, w, lblH);
            _txtCommand.Bounds = new Rectangle(x, txtY, w, txtH);
            _btnUseCommand.Bounds = new Rectangle(x, btnY, Sc(150), btnH);
            _btnResetCommand.Bounds = new Rectangle(x + Sc(158), btnY, Sc(150), btnH);
        }

        void LayoutDpiTop()
        {
            int Sc(int v) => (int)Math.Round(v * _uiScale);
            int pad = Sc(8);
            int leftW = Sc(390);
            int topH = top.ClientSize.Height;
            grpSites.Bounds = new Rectangle(pad, Sc(202), leftW,
                Math.Max(Sc(150), topH - Sc(202) - pad));
            _clSiteLists.Bounds = new Rectangle(Sc(12), Sc(46),
                Math.Max(Sc(100), grpSites.ClientSize.Width - Sc(24)),
                Math.Max(Sc(60), grpSites.ClientSize.Height - Sc(46) - Sc(12)));
            int gx = Sc(406);
            grpStrategy.Bounds = new Rectangle(gx, pad,
                Math.Max(Sc(420), top.ClientSize.Width - gx - pad),
                Math.Max(Sc(320), topH - 2 * pad));
            LayoutStrategyGroup();
        }

        top.Layout += (_, _) => LayoutDpiTop();
        _layoutActions.Add(LayoutDpiTop);

        root.Controls.Add(top, 0, 0);
        root.Controls.Add(_logTabs, 0, 1);
        page.Controls.Add(root);
        return page;
    }

    private TabPage CreateLogPage(string title, out RichTextBox box, bool includeEngineHelp)
    {
        var page = new TabPage(title) { BackColor = Color.FromArgb(24, 24, 28), Padding = new Padding(0) };
        var logBox = new RichTextBox
        {
            Dock = DockStyle.Fill, ReadOnly = true, BackColor = Color.FromArgb(24, 24, 28),
            ForeColor = Color.FromArgb(225, 228, 235), Font = new Font("Consolas", 9f),
            BorderStyle = BorderStyle.None, WordWrap = false, ScrollBars = RichTextBoxScrollBars.Both,
            DetectUrls = false,
        };
        box = logBox;
        var bar = new Panel { Dock = DockStyle.Top, Height = 34, BackColor = Color.FromArgb(238, 240, 245) };
        var flow = new FlowLayoutPanel
        {
            Dock = DockStyle.Fill, FlowDirection = FlowDirection.LeftToRight, WrapContents = false,
            Padding = new Padding(4, 3, 4, 3), BackColor = Color.Transparent,
        };
        bar.Controls.Add(flow);

        Button MakeButton(string text, Action onClick)
        {
            var b = new Button { Text = text, AutoSize = true, Height = 26, FlatStyle = FlatStyle.System, Margin = new Padding(2, 2, 4, 2) };
            b.Click += (_, _) => onClick();
            return b;
        }

        if (includeEngineHelp)
        {
            flow.Controls.Add(MakeButton("Очистить", () => logBox.Clear()));
            flow.Controls.Add(MakeButton("Копировать", () => CopyText(logBox)));
            flow.Controls.Add(MakeButton("Открыть папку логов", () =>
            {
                try { Process.Start(new ProcessStartInfo("explorer.exe", AppPaths.LogsDir) { UseShellExecute = true }); } catch { }
            }));
        }
        else
        {
            flow.Controls.Add(MakeButton("Обновить", () => RefreshDpiLog(force: true)));
            flow.Controls.Add(MakeButton("Копировать", () => CopyText(logBox)));
            flow.Controls.Add(MakeButton("Открыть dpi-traffic.log", () => OpenExternal(AppPaths.DpiLogPath)));
        }
        page.Controls.Add(logBox);
        page.Controls.Add(bar);
        return page;
    }

    // ============================ PODBOR TAB ============================

    private TabPage BuildPodborTab()
    {
        var page = new TabPage("Подбор стратегий") { BackColor = Color.FromArgb(246, 247, 250), Padding = new Padding(6) };
        var root = new TableLayoutPanel
        {
            Dock = DockStyle.Fill, ColumnCount = 1, RowCount = 2, BackColor = Color.Transparent,
        };
        root.RowStyles.Add(new RowStyle(SizeType.Absolute, 150));
        root.RowStyles.Add(new RowStyle(SizeType.Percent, 100));
        root.ColumnStyles.Add(new ColumnStyle(SizeType.Percent, 100));

        var top = new GroupBox
        {
            Text = "Подбор рабочей стратегии (YouTube, InnerTube API, видео Range, GGC-узел)",
            Dock = DockStyle.Fill, Padding = new Padding(8),
        };
        var lblPacks = new Label { Text = "Наборы:", Location = new Point(12, 26), AutoSize = true };
        var flowPacks = new FlowLayoutPanel
        {
            Location = new Point(76, 20), Size = new Size(430, 30), WrapContents = false, AutoScroll = false,
        };
        foreach (var pack in StrategyPacks.All)
        {
            var cb = new CheckBox
            {
                Text = StrategyPacks.Titles[pack], Tag = pack, AutoSize = true,
                Margin = new Padding(2, 3, 16, 3),
            };
            cb.CheckedChanged += (_, _) => { if (!_loadingUi) CollectSettingsFromUi(); };
            _podborChecks[pack] = cb;
            flowPacks.Controls.Add(cb);
        }
        top.Controls.Add(lblPacks);
        top.Controls.Add(flowPacks);

        _chkPodborGgc = new CheckBox
        {
            Text = "Динамически находить GGC-узел (redirector.googlevideo.com/report_mapping) и проверять его доступность",
            Location = new Point(12, 56), AutoSize = true, Checked = true,
        };
        top.Controls.Add(_chkPodborGgc);

        _btnPodborStart = new Button
        {
            Text = "▶  Запустить подбор", Location = new Point(12, 92), Size = new Size(156, 34),
            BackColor = Color.FromArgb(22, 163, 74), ForeColor = Color.White, FlatStyle = FlatStyle.Flat,
            Font = new Font("Segoe UI", 9.5f, FontStyle.Bold),
        };
        _btnPodborStart.FlatAppearance.BorderSize = 0;
        _btnPodborStart.Click += async (_, _) => await StartPodborAsync();
        _btnPodborStop = new Button
        {
            Text = "■  Остановить", Location = new Point(176, 92), Size = new Size(110, 34), Enabled = false,
        };
        _btnPodborStop.Click += (_, _) => _podborCts?.Cancel();
        _btnPodborApplyBest = new Button
        {
            Text = "Применить лучшую", Location = new Point(294, 92), Size = new Size(160, 34), Enabled = false,
        };
        _btnPodborApplyBest.Click += (_, _) =>
        {
            if (_podborResults.Count == 0) return;
            var best = _podborResults.OrderByDescending(r => r.Score).ThenByDescending(r => r.VideoKbps).First();
            ApplyPodborResult(best);
        };
        _btnPodborApplySelected = new Button
        {
            Text = "Применить выбранную", Location = new Point(462, 92), Size = new Size(172, 34), Enabled = false,
        };
        _btnPodborApplySelected.Click += (_, _) =>
        {
            if (_gridPodbor.SelectedRows.Count == 0)
            {
                MessageBox.Show(this, "Выберите строку в таблице результатов.", "Shadow Link",
                    MessageBoxButtons.OK, MessageBoxIcon.Information);
                return;
            }
            if (_gridPodbor.SelectedRows[0].Tag is PodborResult r) ApplyPodborResult(r);
        };
        top.Controls.AddRange(new Control[] { _btnPodborStart, _btnPodborStop, _btnPodborApplyBest, _btnPodborApplySelected });

        _lblPodborStatus = new Label
        {
            Text = "Готов к запуску", Location = new Point(652, 70), Size = new Size(420, 22),
            AutoEllipsis = true, TextAlign = ContentAlignment.MiddleRight,
        };
        _podborProgress = new ProgressBar
        {
            Location = new Point(652, 96), Size = new Size(420, 24),
        };
        top.Controls.Add(_lblPodborStatus);
        top.Controls.Add(_podborProgress);

        void LayoutPodborTop()
        {
            int Sc(int v) => (int)Math.Round(v * _uiScale);
            int x = Math.Max(Sc(12), top.ClientSize.Width - Sc(8) - Sc(420));
            _lblPodborStatus.Bounds = new Rectangle(x, Sc(70), Sc(420), Sc(22));
            _podborProgress.Bounds = new Rectangle(x, Sc(96), Sc(420), Sc(24));
        }
        top.Layout += (_, _) => LayoutPodborTop();
        _layoutActions.Add(LayoutPodborTop);

        _gridPodbor = new DataGridView
        {
            Dock = DockStyle.Fill, ReadOnly = true, AllowUserToAddRows = false, AllowUserToDeleteRows = false,
            AllowUserToResizeRows = false, RowHeadersVisible = false, SelectionMode = DataGridViewSelectionMode.FullRowSelect,
            MultiSelect = false, BackgroundColor = Color.White, BorderStyle = BorderStyle.FixedSingle,
            AutoGenerateColumns = false, EnableHeadersVisualStyles = false,
            ColumnHeadersHeight = 42, ColumnHeadersHeightSizeMode = DataGridViewColumnHeadersHeightSizeMode.DisableResizing,
            RowTemplate = { Height = 24 },
            Font = new Font("Segoe UI", 9f),
        };
        _gridPodbor.ColumnHeadersDefaultCellStyle.BackColor = Color.FromArgb(235, 238, 245);
        _gridPodbor.ColumnHeadersDefaultCellStyle.Font = new Font("Segoe UI", 9f, FontStyle.Bold);
        _gridPodbor.Columns.Add(new DataGridViewTextBoxColumn { Name = "colNum", HeaderText = "№", Width = 40 });
        _gridPodbor.Columns.Add(new DataGridViewTextBoxColumn { Name = "colPack", HeaderText = "Набор", Width = 80 });
        _gridPodbor.Columns.Add(new DataGridViewTextBoxColumn
        {
            Name = "colCmd", HeaderText = "Команда", AutoSizeMode = DataGridViewAutoSizeColumnMode.Fill, MinimumWidth = 240,
        });
        _gridPodbor.Columns.Add(new DataGridViewTextBoxColumn { Name = "colApi", HeaderText = "API", Width = 48 });
        _gridPodbor.Columns.Add(new DataGridViewTextBoxColumn { Name = "colYt", HeaderText = "YouTube", Width = 78 });
        _gridPodbor.Columns.Add(new DataGridViewTextBoxColumn { Name = "colHosts", HeaderText = "Хосты", Width = 60 });
        _gridPodbor.Columns.Add(new DataGridViewTextBoxColumn { Name = "colSpeed", HeaderText = "Видео КБ/с", Width = 96 });
        _gridPodbor.Columns.Add(new DataGridViewTextBoxColumn { Name = "colBytes", HeaderText = "Видео", Width = 78 });
        _gridPodbor.Columns.Add(new DataGridViewTextBoxColumn { Name = "colScore", HeaderText = "Оценка", Width = 84 });
        _gridPodbor.Columns.Add(new DataGridViewTextBoxColumn { Name = "colDetail", HeaderText = "Детали", Width = 250 });
        foreach (DataGridViewColumn c in _gridPodbor.Columns)
        {
            c.SortMode = DataGridViewColumnSortMode.Programmatic;
        }
        _gridPodbor.ColumnHeaderMouseClick += OnPodborColumnHeaderClick;
        new ToolTip().SetToolTip(_gridPodbor, "Клик по заголовку столбца — сортировка (повторный клик меняет направление)");
        _gridPodbor.CellFormatting += (_, e) =>
        {
            if (e.RowIndex < 0 || e.ColumnIndex < 0) return;
            if (_gridPodbor.Rows[e.RowIndex].Tag is not PodborResult r) return;
            var name = _gridPodbor.Columns[e.ColumnIndex].Name;
            if (name == "colApi" && r.ApiOk) e.CellStyle!.ForeColor = Color.FromArgb(21, 128, 61);
            if (name == "colYt" && r.YoutubeOk) e.CellStyle!.ForeColor = Color.FromArgb(21, 128, 61);
            if (name == "colHosts" && r.HostsTested > 0)
            {
                e.CellStyle!.ForeColor = r.VideoOk
                    ? Color.FromArgb(21, 128, 61)
                    : (r.HostsOk > 0 ? Color.FromArgb(180, 83, 9) : Color.FromArgb(185, 28, 28));
                if (r.VideoOk) e.CellStyle.Font = new Font(_gridPodbor.Font, FontStyle.Bold);
            }
            if (name == "colSpeed" && r.HostsOk > 0)
            {
                e.CellStyle!.ForeColor = r.VideoOk ? Color.FromArgb(21, 128, 61) : Color.FromArgb(180, 83, 9);
                if (r.VideoOk) e.CellStyle.Font = new Font(_gridPodbor.Font, FontStyle.Bold);
            }
        };
        _gridPodbor.SelectionChanged += (_, _) => UpdatePodborApplyButtons();

        root.Controls.Add(top, 0, 0);
        root.Controls.Add(_gridPodbor, 0, 1);
        page.Controls.Add(root);
        return page;
    }

    // ============================ LINK NET TAB ============================

    private TabPage BuildLinkNetTab()
    {
        var page = new TabPage("Туннель · Link NET") { BackColor = Color.FromArgb(246, 247, 250), Padding = new Padding(6) };
        var root = new TableLayoutPanel
        {
            Dock = DockStyle.Fill, ColumnCount = 1, RowCount = 2, BackColor = Color.Transparent,
        };
        root.RowStyles.Add(new RowStyle(SizeType.Absolute, 252));
        root.RowStyles.Add(new RowStyle(SizeType.Percent, 100));
        root.ColumnStyles.Add(new ColumnStyle(SizeType.Percent, 100));

        var top = new GroupBox
        {
            Text = "Туннель · Link NET (VLESS Reality, Shadowsocks, Hysteria2, AnyTLS, SOCKS5)",
            Dock = DockStyle.Fill, Padding = new Padding(8),
        };
        var lblPort = new Label { Text = "Порт локального прокси:", Location = new Point(12, 30), AutoSize = true };
        _numLinkNetPort = new NumericUpDown
        {
            Location = new Point(186, 26), Size = new Size(84, 26), Minimum = 1024, Maximum = 65535, Value = 10808,
        };
        _numLinkNetPort.ValueChanged += (_, _) => { if (!_loadingUi) CollectSettingsFromUi(); };
        var lblPortHint = new Label
        {
            Text = "127.0.0.1 · SOCKS5/HTTP", Location = new Point(280, 30), AutoSize = true,
            ForeColor = Color.FromArgb(90, 96, 108),
        };
        var lblMode = new Label { Text = "Режим:", Location = new Point(460, 30), AutoSize = true };
        _cmbLinkNetMode = new ComboBox
        {
            Location = new Point(520, 26), Size = new Size(460, 26), DropDownStyle = ComboBoxStyle.DropDownList,
        };
        _cmbLinkNetMode.Items.Add("Прокси + YouTube через DPI-мост (как раньше)");
        _cmbLinkNetMode.Items.Add("TUN (wintun): только YouTube, UAC");
        _cmbLinkNetMode.Items.Add("TUN (wintun): весь трафик, UAC");
        _cmbLinkNetMode.SelectedIndex = 0;
        _cmbLinkNetMode.SelectedIndexChanged += (_, _) =>
        {
            if (_loadingUi) return;
            CollectSettingsFromUi();
            UpdateLinkNetUi();
        };
        _chkLinkNetVideo = new CheckBox
        {
            Text = "YouTube (youtube.com, googlevideo, youtubei) через Link NET",
            Location = new Point(12, 94), AutoSize = true, Checked = true,
        };
        _chkLinkNetVideo.CheckedChanged += (_, _) => { if (!_loadingUi) CollectSettingsFromUi(); };

        _btnLinkNetRefresh = new Button
        {
            Text = "↻ Обновить список", Location = new Point(12, 128), Size = new Size(152, 34),
        };
        _btnLinkNetRefresh.Click += async (_, _) => await RefreshLinkNetNodesAsync(auto: false);
        _btnLinkNetTest = new Button
        {
            Text = "Проверить узел", Location = new Point(172, 128), Size = new Size(126, 34),
        };
        _btnLinkNetTest.Click += async (_, _) => await TestLinkNetAsync();
        _btnLinkNetAutoPick = new Button
        {
            Text = "Автоподбор узла", Location = new Point(306, 128), Size = new Size(150, 34),
        };
        _btnLinkNetAutoPick.Click += async (_, _) =>
        {
            if (_linkNetPickCts != null) { try { _linkNetPickCts.Cancel(); } catch { } return; }
            await RunAutoPickLinkNetNodeAsync(forStart: false, ignoreFreshCache: true);
        };
        _btnLinkNetStart = new Button
        {
            Text = "▶  Запустить Link NET", Location = new Point(464, 128), Size = new Size(170, 34),
            BackColor = Color.FromArgb(22, 163, 74), ForeColor = Color.White, FlatStyle = FlatStyle.Flat,
            Font = new Font("Segoe UI", 9.5f, FontStyle.Bold),
        };
        _btnLinkNetStart.FlatAppearance.BorderSize = 0;
        _btnLinkNetStart.Click += async (_, _) => await StartLinkNetAsync();
        _btnLinkNetStop = new Button
        {
            Text = "■  Остановить", Location = new Point(642, 128), Size = new Size(112, 34), Enabled = false,
        };
        _btnLinkNetStop.Click += (_, _) => StopLinkNetFromUi();
        _btnLinkNetTunSettings = new Button
        {
            Text = "Настройки TUN…", Location = new Point(12, 170), Size = new Size(160, 30),
        };
        _btnLinkNetTunSettings.Click += (_, _) => OpenTunSettingsDialog();
        _btnLinkNetProfiles = new Button
        {
            Text = "Профили и подписки…", Location = new Point(180, 170), Size = new Size(180, 30),
        };
        _btnLinkNetProfiles.Click += (_, _) => OpenProfilesDialog();
        _lblLinkNetStatus = new Label
        {
            Text = "Готов", Location = new Point(606, 62), Size = new Size(420, 24),
            AutoEllipsis = true, TextAlign = ContentAlignment.MiddleRight,
        };
        var hint = new Label
        {
            Text = "Прокси-режим поднимает локальный SOCKS/HTTP и маршрутизирует YouTube через DPI-мост. TUN-режим (wintun) перехватывает трафик " +
                   "всей системы или только YouTube и требует прав администратора (UAC); в TUN-режиме DPI-мост не нужен. WinDivert и TUN одновременно не запускаются.",
            Location = new Point(12, 208), Size = new Size(1040, 20), ForeColor = Color.FromArgb(90, 96, 108),
            AutoEllipsis = true,
        };
        top.Controls.AddRange(new Control[]
        {
            lblPort, _numLinkNetPort, lblPortHint, lblMode, _cmbLinkNetMode, _chkLinkNetVideo,
            _btnLinkNetRefresh, _btnLinkNetTest, _btnLinkNetAutoPick, _btnLinkNetStart, _btnLinkNetStop,
            _btnLinkNetTunSettings, _btnLinkNetProfiles, _lblLinkNetStatus, hint,
        });

        void LayoutLinkNetTop()
        {
            int Sc(int v) => (int)Math.Round(v * _uiScale);
            int x = Math.Max(Sc(12), top.ClientSize.Width - Sc(8) - Sc(420));
            _lblLinkNetStatus.Bounds = new Rectangle(x, Sc(62), Sc(420), Sc(24));
        }
        top.Layout += (_, _) => LayoutLinkNetTop();
        _layoutActions.Add(LayoutLinkNetTop);

        _gridLinkNet = new DataGridView
        {
            Dock = DockStyle.Fill, ReadOnly = true, AllowUserToAddRows = false, AllowUserToDeleteRows = false,
            AllowUserToResizeRows = false, AllowUserToResizeColumns = true, AllowUserToOrderColumns = true,
            RowHeadersVisible = false,
            SelectionMode = DataGridViewSelectionMode.FullRowSelect, MultiSelect = false,
            BackgroundColor = Color.White, BorderStyle = BorderStyle.FixedSingle, AutoGenerateColumns = false,
            AutoSizeColumnsMode = DataGridViewAutoSizeColumnsMode.None, Margin = new Padding(0),
            EnableHeadersVisualStyles = false, ColumnHeadersHeight = 42,
            ColumnHeadersHeightSizeMode = DataGridViewColumnHeadersHeightSizeMode.DisableResizing,
            RowTemplate = { Height = 24 }, Font = new Font("Segoe UI", 9f),
        };
        _gridLinkNet.ColumnHeadersDefaultCellStyle.BackColor = Color.FromArgb(235, 238, 245);
        _gridLinkNet.ColumnHeadersDefaultCellStyle.Font = new Font("Segoe UI", 9f, FontStyle.Bold);
        _gridLinkNet.Columns.Add(new DataGridViewTextBoxColumn
        {
            Name = "colLnName", HeaderText = "Узел", Width = 320, MinimumWidth = 120,
            AutoSizeMode = DataGridViewAutoSizeColumnMode.None,
        });
        _gridLinkNet.Columns.Add(new DataGridViewTextBoxColumn
        {
            Name = "colLnType", HeaderText = "Тип", Width = 80, MinimumWidth = 50,
            AutoSizeMode = DataGridViewAutoSizeColumnMode.None,
        });
        _gridLinkNet.Columns.Add(new DataGridViewTextBoxColumn
        {
            Name = "colLnServer", HeaderText = "Сервер", Width = 230, MinimumWidth = 100,
            AutoSizeMode = DataGridViewAutoSizeColumnMode.None,
        });
        _gridLinkNet.Columns.Add(new DataGridViewTextBoxColumn
        {
            Name = "colLnPort", HeaderText = "Порт", Width = 64, MinimumWidth = 44,
            AutoSizeMode = DataGridViewAutoSizeColumnMode.None,
        });
        _gridLinkNet.Columns.Add(new DataGridViewTextBoxColumn
        {
            Name = "colLnStatus", HeaderText = "Статус", Width = 180, MinimumWidth = 80,
            AutoSizeMode = DataGridViewAutoSizeColumnMode.None,
        });
        _gridLinkNet.Columns.Add(new DataGridViewTextBoxColumn
        {
            Name = "colLnSpeed", HeaderText = "КБ/с", Width = 76, MinimumWidth = 48,
            AutoSizeMode = DataGridViewAutoSizeColumnMode.None,
        });
        foreach (DataGridViewColumn c in _gridLinkNet.Columns)
        {
            c.SortMode = DataGridViewColumnSortMode.NotSortable;
            c.Resizable = DataGridViewTriState.True;
        }

        // Строка фильтров над таблицей: поля выравниваются по столбцам и следуют за их шириной/порядком.
        _pnlLinkNetFilters = new Panel
        {
            Dock = DockStyle.Fill, BackColor = Color.FromArgb(235, 238, 245), Margin = new Padding(0, 0, 0, 2),
        };
        string[] filterHints = { "узел…", "тип…", "сервер…", "порт…", "статус…", "КБ/с…" };
        _linkNetFilterBoxes = new TextBox[_gridLinkNet.Columns.Count];
        for (int i = 0; i < _gridLinkNet.Columns.Count; i++)
        {
            var box = new TextBox
            {
                BorderStyle = BorderStyle.FixedSingle, Font = new Font("Segoe UI", 8.25f),
                PlaceholderText = i < filterHints.Length ? filterHints[i] : "", AutoSize = false,
            };
            int colIndex = i;
            box.TextChanged += (_, _) => ApplyLinkNetFilter();
            _pnlLinkNetFilters.Controls.Add(box);
            _linkNetFilterBoxes[i] = box;
        }
        _pnlLinkNetFilters.Resize += (_, _) => LayoutLinkNetFilters();
        _gridLinkNet.Resize += (_, _) => LayoutLinkNetFilters();
        _gridLinkNet.Layout += (_, _) => LayoutLinkNetFilters();
        _gridLinkNet.ColumnWidthChanged += (_, _) => LayoutLinkNetFilters();
        _gridLinkNet.ColumnDisplayIndexChanged += (_, _) => LayoutLinkNetFilters();
        _gridLinkNet.Scroll += (_, _) => LayoutLinkNetFilters();
        _gridLinkNet.HandleCreated += (_, _) => BeginInvokeSafe(LayoutLinkNetFilters);
        _gridLinkNet.SelectionChanged += (_, _) => OnLinkNetSelectionChanged();
        _gridLinkNet.CellDoubleClick += async (_, e) =>
        {
            if (e.RowIndex >= 0 && !_linkNet.IsRunning && !_linkNetBusy) await StartLinkNetAsync();
        };

        var gridArea = new TableLayoutPanel
        {
            Dock = DockStyle.Fill, ColumnCount = 1, RowCount = 2, BackColor = Color.Transparent, Margin = new Padding(0),
        };
        gridArea.ColumnStyles.Add(new ColumnStyle(SizeType.Percent, 100));
        gridArea.RowStyles.Add(new RowStyle(SizeType.Absolute, 30));
        gridArea.RowStyles.Add(new RowStyle(SizeType.Percent, 100));
        gridArea.Controls.Add(_pnlLinkNetFilters, 0, 0);
        gridArea.Controls.Add(_gridLinkNet, 0, 1);

        root.Controls.Add(top, 0, 0);
        root.Controls.Add(gridArea, 0, 1);
        page.Controls.Add(root);
        return page;
    }

    private void LoadLinkNetCache()
    {
        _feedNodes = LinkNetFeed.LoadCache();
        RebuildLinkNetNodes(_settings.LinkNetNodeName);
    }

    /// <summary>Публичный список + локальные профили (подписки и свои ссылки) без дублей имён.</summary>
    private void RebuildLinkNetNodes(string? selectName, bool refreshGrid = true)
    {
        var merged = new List<LinkNetNode>();
        merged.AddRange(_feedNodes);
        merged.AddRange(LinkNetProfiles.LoadUserNodes());
        _linkNetNodes = LinkNetProfiles.DedupeNames(merged);
        if (refreshGrid) PopulateLinkNetGrid(selectName);
    }

    private LinkNetNode? GetSelectedLinkNetNode()
    {
        if (_gridLinkNet == null || _gridLinkNet.IsDisposed) return null;
        if (_gridLinkNet.SelectedRows.Count > 0 && _gridLinkNet.SelectedRows[0].Visible &&
            _gridLinkNet.SelectedRows[0].Tag is LinkNetNode n) return n;
        if (_gridLinkNet.CurrentRow?.Visible == true && _gridLinkNet.CurrentRow.Tag is LinkNetNode cur) return cur;
        return null;
    }

    private void PopulateLinkNetGrid(string? selectName)
    {
        _loadingUi = true;
        try
        {
            _gridLinkNet.Rows.Clear();
            foreach (var node in _linkNetNodes)
            {
                int idx = _gridLinkNet.Rows.Add(node.Name, node.Type, node.Server, node.Port, "—", "");
                var row = _gridLinkNet.Rows[idx];
                row.Tag = node;
                ApplyLinkNetTestInfo(row, LinkNetTestStore.Get(node.Name));
            }
            DataGridViewRow? target = null;
            if (!string.IsNullOrWhiteSpace(selectName))
            {
                foreach (DataGridViewRow row in _gridLinkNet.Rows)
                {
                    if (row.Tag is LinkNetNode nn &&
                        nn.Name.Equals(selectName, StringComparison.OrdinalIgnoreCase))
                    {
                        target = row;
                        break;
                    }
                }
            }
            if (target == null && _gridLinkNet.Rows.Count > 0) target = _gridLinkNet.Rows[0];
            if (target != null)
            {
                target.Selected = true;
                _gridLinkNet.CurrentCell = target.Cells[0];
            }
        }
        finally
        {
            _loadingUi = false;
        }
        _linkNetProbeSummary = "";
        ApplyLinkNetFilter();
    }

    /// <summary>Фильтры над столбцами Link NET: скрывает строки, не совпавшие по всем заполненным полям.</summary>
    private void ApplyLinkNetFilter()
    {
        if (_gridLinkNet == null || _gridLinkNet.IsDisposed || _linkNetFilterBoxes.Length == 0) return;
        var filters = new string[_linkNetFilterBoxes.Length];
        bool any = false;
        for (int i = 0; i < filters.Length; i++)
        {
            filters[i] = _linkNetFilterBoxes[i].Text.Trim();
            if (filters[i].Length > 0) any = true;
        }
        int visible = 0;
        var rows = new List<DataGridViewRow>(_gridLinkNet.Rows.Count);
        var showList = new List<bool>(_gridLinkNet.Rows.Count);
        DataGridViewRow? firstVisible = null;
        foreach (DataGridViewRow row in _gridLinkNet.Rows)
        {
            bool show = true;
            for (int c = 0; c < filters.Length && c < row.Cells.Count; c++)
            {
                if (filters[c].Length == 0) continue;
                string val = Convert.ToString(row.Cells[c].Value) ?? "";
                if (!val.Contains(filters[c], StringComparison.OrdinalIgnoreCase))
                {
                    show = false;
                    break;
                }
            }
            rows.Add(row);
            showList.Add(show);
            if (show)
            {
                visible++;
                firstVisible ??= row;
            }
        }
        // Текущую (выделенную) строку нельзя скрывать, пока в ней стоит курсор ячейки.
        var cur = _gridLinkNet.CurrentRow;
        if (cur != null && cur.Index >= 0 && cur.Index < showList.Count && !showList[cur.Index])
        {
            bool prev0 = _loadingUi;
            _loadingUi = true;
            try { _gridLinkNet.CurrentCell = null; }
            finally { _loadingUi = prev0; }
        }
        for (int i = 0; i < rows.Count; i++) rows[i].Visible = showList[i];
        if (GetSelectedLinkNetNode() == null && firstVisible != null)
        {
            bool prev = _loadingUi;
            _loadingUi = true;
            try
            {
                firstVisible.Selected = true;
                _gridLinkNet.CurrentCell = firstVisible.Cells[0];
            }
            finally { _loadingUi = prev; }
        }
        _linkNetFilterSummary = any
            ? (visible == 0 ? "Фильтр: ничего не найдено" : $"Фильтр: показано {visible} из {_gridLinkNet.Rows.Count}")
            : "";
        UpdateLinkNetUi();
    }

    private void ClearLinkNetFilters()
    {
        if (_linkNetFilterBoxes.Length == 0) return;
        bool any = _linkNetFilterBoxes.Any(b => b.Text.Length > 0);
        if (!any) return;
        bool prev = _loadingUi;
        _loadingUi = true;
        try
        {
            foreach (var box in _linkNetFilterBoxes) box.Text = "";
        }
        finally { _loadingUi = prev; }
        ApplyLinkNetFilter();
    }

    /// <summary>Выравнивает поля фильтров по текущим границам столбцов (ширина, порядок, прокрутка).</summary>
    private void LayoutLinkNetFilters()
    {
        if (_pnlLinkNetFilters == null || _pnlLinkNetFilters.IsDisposed ||
            _gridLinkNet == null || _gridLinkNet.IsDisposed || _linkNetFilterBoxes.Length == 0) return;
        int width = _pnlLinkNetFilters.ClientSize.Width;
        int height = _pnlLinkNetFilters.ClientSize.Height;
        if (width <= 0 || height <= 0) return;
        int contentRight = width;
        try
        {
            if (_gridLinkNet.Controls.OfType<VScrollBar>().Any(sb => sb.Visible))
                contentRight = Math.Min(width, _gridLinkNet.ClientSize.Width - SystemInformation.VerticalScrollBarWidth);
        }
        catch { }
        for (int i = 0; i < _linkNetFilterBoxes.Length && i < _gridLinkNet.Columns.Count; i++)
        {
            var box = _linkNetFilterBoxes[i];
            var col = _gridLinkNet.Columns[i];
            if (!col.Visible) { box.Visible = false; continue; }
            var rect = _gridLinkNet.GetColumnDisplayRectangle(col.Index, true);
            if (rect.Width <= 16 || rect.Right <= 0 || rect.Left >= contentRight)
            {
                box.Visible = false;
                continue;
            }
            int x = rect.X + 1;
            int w = Math.Min(rect.Width - 2, contentRight - x);
            if (w < 12)
            {
                box.Visible = false;
                continue;
            }
            box.Visible = true;
            box.Bounds = new Rectangle(x, 3, w, Math.Max(18, height - 6));
        }
    }

    private void OnLinkNetSelectionChanged()
    {
        if (_loadingUi) return;
        _linkNetProbeSummary = "";
        var node = GetSelectedLinkNetNode();
        if (node != null) _settings.LinkNetNodeName = node.Name;
        UpdateLinkNetUi();
    }

    private DataGridViewRow? FindLinkNetRow(string name)
    {
        if (_gridLinkNet == null || _gridLinkNet.IsDisposed) return null;
        foreach (DataGridViewRow row in _gridLinkNet.Rows)
            if (row.Tag is LinkNetNode n && n.Name.Equals(name, StringComparison.OrdinalIgnoreCase)) return row;
        return null;
    }

    private void ApplyLinkNetTestInfo(DataGridViewRow row, LinkNetNodeTestInfo? info)
    {
        var status = row.Cells["colLnStatus"];
        var speed = row.Cells["colLnSpeed"];
        if (info == null)
        {
            status.Value = "—";
            speed.Value = "";
            status.ToolTipText = "";
            status.Style.ForeColor = Color.FromArgb(107, 114, 128);
            speed.Style.ForeColor = Color.FromArgb(107, 114, 128);
            return;
        }
        if (info.Ok)
        {
            status.Value = info.ExitIp.Length > 0 ? $"OK · {info.ExitIp}" : "OK";
            speed.Value = info.Kbps > 0 ? info.Kbps.ToString() : "";
            status.Style.ForeColor = Color.FromArgb(21, 128, 61);
            speed.Style.ForeColor = Color.FromArgb(21, 128, 61);
        }
        else
        {
            status.Value = "FAIL · " + ShortLinkNetStatus(info);
            speed.Value = "";
            status.Style.ForeColor = Color.FromArgb(185, 28, 28);
            speed.Style.ForeColor = Color.FromArgb(185, 28, 28);
        }
        status.ToolTipText = info.Detail + $"\nПроверено: {info.TestedUtc.ToLocalTime():dd.MM HH:mm}";
    }

    private void SetLinkNetRowPending(LinkNetNode node)
    {
        var row = FindLinkNetRow(node.Name);
        if (row == null) return;
        row.Cells["colLnStatus"].Value = "проверка…";
        row.Cells["colLnSpeed"].Value = "";
        row.Cells["colLnStatus"].Style.ForeColor = Color.FromArgb(180, 83, 9);
        row.Cells["colLnStatus"].ToolTipText = "";
    }

    private static string ShortLinkNetStatus(LinkNetNodeTestInfo info)
    {
        if (info.Detail.Contains("LOGIN_REQUIRED", StringComparison.OrdinalIgnoreCase) ||
            info.Detail.Contains("требует вход", StringComparison.OrdinalIgnoreCase)) return "вход YouTube";
        if (info.Detail.Contains("таймаут", StringComparison.OrdinalIgnoreCase)) return "таймаут";
        if (info.Detail.Contains("HTTP 403", StringComparison.OrdinalIgnoreCase)) return "HTTP 403";
        if (info.Detail.Contains("HTTP 400", StringComparison.OrdinalIgnoreCase)) return "HTTP 400";
        var s = info.Detail;
        int cut = s.IndexOf(';');
        if (cut > 0) s = s[..cut];
        return s.Length > 22 ? s[..22] + "…" : s;
    }

    private void SelectLinkNetNode(string name)
    {
        _loadingUi = true;
        try
        {
            foreach (DataGridViewRow row in _gridLinkNet.Rows)
            {
                if (row.Tag is LinkNetNode n && n.Name.Equals(name, StringComparison.OrdinalIgnoreCase))
                {
                    row.Selected = true;
                    _gridLinkNet.CurrentCell = row.Cells[0];
                    break;
                }
            }
        }
        finally
        {
            _loadingUi = false;
        }
    }

    private string GetLinkNetMode()
    {
        if (_cmbLinkNetMode == null || _cmbLinkNetMode.SelectedIndex < 0) return "proxy";
        return _cmbLinkNetMode.SelectedIndex switch
        {
            1 => "tun-youtube",
            2 => "tun-all",
            _ => "proxy",
        };
    }

    private void SetLinkNetMode(string? mode)
    {
        if (_cmbLinkNetMode == null) return;
        _cmbLinkNetMode.SelectedIndex = mode switch
        {
            "tun-youtube" => 1,
            "tun-all" => 2,
            _ => 0,
        };
    }

    private bool IsYouTubeViaLinkNetActive()
    {
        if (!_linkNet.IsRunning) return false;
        if (_linkNet.TunMode) return !_linkNet.TunAllTraffic;
        return _settings.LinkNetVideoRouting || GetLinkNetMode() == "tun-youtube";
    }

    private void UpdateLinkNetUi()
    {
        if (_gridLinkNet == null || _gridLinkNet.IsDisposed) return;
        bool running = _linkNet.IsRunning;
        bool picking = _linkNetPickCts != null;
        var node = GetSelectedLinkNetNode();
        _btnLinkNetRefresh!.Enabled = !_linkNetBusy && !running;
        _btnLinkNetTest!.Enabled = !_linkNetBusy && !running && node != null;
        _btnLinkNetAutoPick!.Text = picking ? "■ Остановить подбор" : "Автоподбор узла";
        _btnLinkNetAutoPick.Enabled = picking || (!_linkNetBusy && !running && node != null);
        _btnLinkNetStart!.Enabled = !_linkNetBusy && !running && node != null;
        _btnLinkNetStop!.Enabled = !_linkNetBusy && running;
        _gridLinkNet.Enabled = !_linkNetBusy && !running;
        _numLinkNetPort!.Enabled = !_linkNetBusy && !running;
        _cmbLinkNetMode!.Enabled = !_linkNetBusy && !running;
        _chkLinkNetVideo!.Enabled = !_linkNetBusy && !running && GetLinkNetMode() == "proxy";
        _btnLinkNetTunSettings!.Enabled = !_linkNetBusy;
        _btnLinkNetProfiles!.Enabled = !_linkNetBusy && !running;
        if (_linkNetBusy) return;
        if (running)
        {
            string modeLabel = _linkNet.TunMode
                ? (_linkNet.TunAllTraffic ? "Link NET TUN · весь трафик" : "Link NET TUN · YouTube")
                : "Link NET запущен";
            _lblLinkNetStatus!.Text = $"{modeLabel} · 127.0.0.1:{_linkNet.Port}";
        }
        else if (_linkNetProbeSummary.Length > 0)
            _lblLinkNetStatus!.Text = _linkNetProbeSummary;
        else if (_linkNetFilterSummary.Length > 0)
            _lblLinkNetStatus!.Text = _linkNetFilterSummary;
        else if (node != null)
            _lblLinkNetStatus!.Text = $"Выбран: {node.Name}";
        else
            _lblLinkNetStatus!.Text = _linkNetNodes.Count > 0 ? "Готов" : "Список узлов не загружен";
    }

    private async Task RefreshLinkNetNodesAsync(bool auto)
    {
        if (_linkNetBusy || _linkNet.IsRunning) return;
        if (!auto)
        {
            _linkNetBusy = true;
            _lblLinkNetStatus!.Text = "Загрузка списка узлов…";
            UpdateLinkNetUi();
        }
        try
        {
            var nodes = await LinkNetFeed.FetchAsync(auto ? null : AppendLog, CancellationToken.None);
            string? selected = GetSelectedLinkNetNode()?.Name ?? _settings.LinkNetNodeName;
            _feedNodes = nodes;
            RebuildLinkNetNodes(selected);
            if (!auto)
                AppendLog($"Список Link NET обновлён: публичных {nodes.Count}, всего {_linkNetNodes.Count} узлов.");
        }
        catch (Exception ex)
        {
            if (!auto)
            {
                AppendLog("Link NET: " + ex.Message);
                MessageBox.Show(this, ex.Message, "Link NET", MessageBoxButtons.OK, MessageBoxIcon.Warning);
            }
            else if (_linkNetNodes.Count == 0)
                AppendLog("Link NET: список узлов пока не загружен — нажмите «Обновить список» во вкладке Link NET.");
        }
        finally
        {
            if (!auto)
            {
                _linkNetBusy = false;
                UpdateLinkNetUi();
            }
        }
    }

    private async Task StartLinkNetAsync()
    {
        if (_linkNetBusy || _linkNet.IsRunning) return;
        var node = GetSelectedLinkNetNode();
        if (node == null)
        {
            MessageBox.Show(this, "Выберите узел Link NET в таблице.", "Link NET",
                MessageBoxButtons.OK, MessageBoxIcon.Information);
            return;
        }
        int port = (int)_numLinkNetPort.Value;
        if (port == (int)_numSocksPort.Value || port == (int)_numHttpPort.Value)
        {
            MessageBox.Show(this, "Порт Link NET должен отличаться от SOCKS/HTTP портов DPI.", "Link NET",
                MessageBoxButtons.OK, MessageBoxIcon.Warning);
            return;
        }
        CollectSettingsFromUi();
        string mode = GetLinkNetMode();
        bool useTun = mode != "proxy";
        if (useTun && _winDivert.GetState().Running)
        {
            MessageBox.Show(this, "Сначала остановите WinDivert на вкладке «WinDivert · весь ПК» — TUN и WinDivert одновременно не запускаются.",
                "Link NET", MessageBoxButtons.OK, MessageBoxIcon.Warning);
            return;
        }
        if (mode == "tun-all" && _running)
        {
            MessageBox.Show(this, "Режим «TUN · весь трафик» заменяет DPI-мост: сначала остановите DPI или выберите режим «только YouTube».",
                "Link NET", MessageBoxButtons.OK, MessageBoxIcon.Warning);
            return;
        }
        _settings.Save();
        var cached = LinkNetTestStore.Get(node.Name);
        if (cached == null || !cached.Ok || !LinkNetTestStore.IsFresh(cached))
        {
            AppendLog($"Link NET: узел {node.Name} не проверен или результат устарел — запускаю автоподбор…");
            node = await RunAutoPickLinkNetNodeAsync(forStart: true);
            if (node == null) return;
        }
        await StartLinkNetCoreAsync(node, port);
    }

    private async Task<bool> StartLinkNetCoreAsync(LinkNetNode node, int port, bool showError = true,
        bool fromDpiStart = false, string? modeOverride = null)
    {
        string mode = modeOverride ?? GetLinkNetMode();
        bool useTun = mode != "proxy";
        bool tunAll = mode == "tun-all";
        _linkNetBusy = true;
        _linkNetProbeSummary = "";
        _lblLinkNetStatus!.Text = useTun ? "Запуск Link NET TUN (подтвердите UAC)…" : "Запуск Link NET…";
        UpdateLinkNetUi();
        AppendLog(useTun
            ? $"Link NET: запускаю TUN-режим ({(tunAll ? "весь трафик" : "только YouTube")}), узел {node.Name} ({node.Type}) на 127.0.0.1:{port}…"
            : $"Link NET: запускаю узел {node.Name} ({node.Type}) на 127.0.0.1:{port}…");
        if (useTun)
        {
            var inc = LinkNetDomainRules.Parse(_settings.LinkNetTunIncludeDomains);
            var byp = LinkNetDomainRules.Parse(_settings.LinkNetTunBypassDomains);
            var bypProc = LinkNetProcessRules.Parse(_settings.LinkNetBypassProcesses);
            var tunProc = LinkNetProcessRules.Parse(_settings.LinkNetTunnelProcesses);
            AppendLog($"Link NET TUN: DoH {LinkNetDnsPresets.TitleOf(_settings.LinkNetDohProvider)}, " +
                      $"домены через туннель: {inc.Count}, в обход: {byp.Count}; " +
                      $"приложения в обход: {bypProc.Count}, только через туннель: {tunProc.Count}.");
        }
        try
        {
            await _linkNet.StartAsync(node, port, m => BeginInvokeSafe(() => AppendLog(m)), CancellationToken.None,
                useTun, tunAll, _settings.LinkNetDohProvider, _settings.LinkNetDohCustom,
                LinkNetDomainRules.Parse(_settings.LinkNetTunIncludeDomains),
                LinkNetDomainRules.Parse(_settings.LinkNetTunBypassDomains),
                LinkNetProcessRules.Parse(_settings.LinkNetBypassProcesses),
                LinkNetProcessRules.Parse(_settings.LinkNetTunnelProcesses));
            var info = LinkNetTestStore.Get(node.Name);
            _linkNetProbeSummary = info != null && info.Ok ? $"Узел OK · {info.Kbps} КБ/с" : "";
            if (useTun)
            {
                AppendLog($"Link NET TUN запущен: {(tunAll ? "весь трафик системы" : "трафик YouTube")} идёт через узел {node.Name}; " +
                          $"адаптер ShadowLink, локальный порт 127.0.0.1:{port}.");
            }
            else
            {
                AppendLog($"Link NET запущен: 127.0.0.1:{port}, узел {node.Name}. " +
                          (_settings.LinkNetVideoRouting
                              ? "Трафик YouTube/видео пойдёт через туннель."
                              : "Маршрутизация YouTube через Link NET выключена."));
                if (_settings.LinkNetVideoRouting && !_running && !fromDpiStart)
                    AppendLog("Link NET: DPI-мост сейчас не запущен — запустите DPI (вкладка «DPI · Shadow»), чтобы браузер пошёл через Link NET.");
            }
            return true;
        }
        catch (Exception ex)
        {
            AppendLog("Link NET: ошибка запуска: " + ex.Message);
            if (showError)
                MessageBox.Show(this, ex.Message, "Link NET", MessageBoxButtons.OK, MessageBoxIcon.Error);
            return false;
        }
        finally
        {
            _linkNetBusy = false;
            UpdateLinkNetUi();
        }
    }

    private async Task EnsureLinkNetForDpiAsync(CancellationToken ct)
    {
        if (_linkNet.IsRunning || !_settings.LinkNetVideoRouting || GetLinkNetMode() != "proxy") return;
        if (_linkNetNodes.Count == 0)
        {
            _feedNodes = LinkNetFeed.LoadCache();
            RebuildLinkNetNodes(_settings.LinkNetNodeName, refreshGrid: false);
            if (_linkNetNodes.Count == 0)
            {
                try
                {
                    _lblEngineStatus.Text = "Загрузка списка узлов Link NET…";
                    _feedNodes = await LinkNetFeed.FetchAsync(null, ct);
                }
                catch (OperationCanceledException) when (ct.IsCancellationRequested)
                {
                    throw;
                }
                catch (Exception ex)
                {
                    AppendLog("Link NET: не удалось загрузить список узлов: " + ex.Message +
                              " — YouTube пойдёт через DPI.");
                    return;
                }
                RebuildLinkNetNodes(_settings.LinkNetNodeName, refreshGrid: false);
            }
            PopulateLinkNetGrid(_settings.LinkNetNodeName);
        }
        int lnPort = Math.Clamp(_settings.LinkNetPort, 1024, 65535);
        int socksPort = (int)_numSocksPort.Value;
        int httpPort = (int)_numHttpPort.Value;
        if (lnPort == socksPort || lnPort == httpPort)
        {
            AppendLog($"Link NET: порт {lnPort} совпадает с портом DPI — автозапуск пропущен, YouTube пойдёт через DPI.");
            return;
        }
        var selected = GetSelectedLinkNetNode();
        var cached = selected != null ? LinkNetTestStore.Get(selected.Name) : null;
        if (selected == null || cached == null || !cached.Ok || !LinkNetTestStore.IsFresh(cached))
        {
            _lblEngineStatus.Text = "Автоподбор узла Link NET…";
            AppendLog("Link NET: автозапуск — проверяю/подбираю рабочий узел…");
            selected = await RunAutoPickLinkNetNodeAsync(forStart: true, maxBatches: 6, stopAfterFirstOkBatch: true);
            if (selected == null)
            {
                AppendLog("Link NET: рабочий узел не найден — YouTube пойдёт через DPI " +
                          "(заблокированные GGC-узлы работать не будут).");
                return;
            }
        }
        _lblEngineStatus.Text = "Запуск Link NET…";
        if (!await StartLinkNetCoreAsync(selected, lnPort, showError: false, fromDpiStart: true))
            AppendLog("Link NET не запущен — YouTube пойдёт через DPI.");
    }

    private async Task<LinkNetNode?> RunAutoPickLinkNetNodeAsync(bool forStart, int maxBatches = int.MaxValue,
        bool ignoreFreshCache = false, bool stopAfterFirstOkBatch = false)
    {
        if (_linkNetBusy || _linkNetPickCts != null) return null;
        if (_linkNetNodes.Count == 0)
        {
            AppendLog("Link NET: список узлов пуст — нажмите «Обновить список».");
            return null;
        }
        var preferred = GetSelectedLinkNetNode();
        var cts = new CancellationTokenSource();
        _linkNetPickCts = cts;
        _linkNetBusy = true;
        _linkNetProbeSummary = "";
        _lblLinkNetStatus!.Text = "Автоподбор узла…";
        UpdateLinkNetUi();
        AppendLog(ignoreFreshCache
            ? "Link NET: автоподбор — проверяю ВСЕ узлы (пачками по 4) и выберу самый быстрый рабочий…"
            : "Link NET: автоподбор рабочего узла (проверка пачками по 4)…");
        try
        {
            var picked = await LinkNetAutoTester.PickWorkingAsync(
                _linkNetNodes.ToList(),
                preferred?.Name,
                (node, info) => BeginInvokeSafe(() =>
                {
                    if (IsDisposed || _gridLinkNet.IsDisposed) return;
                    if (info == null)
                    {
                        SetLinkNetRowPending(node);
                        _lblLinkNetStatus!.Text = $"Автоподбор: проверяю {node.Name}…";
                        return;
                    }
                    var row = FindLinkNetRow(node.Name);
                    if (row != null) ApplyLinkNetTestInfo(row, info);
                    AppendLog($"Link NET: {node.Name} → " +
                              (info.Ok
                                  ? $"OK, {info.Kbps} КБ/с, выход {info.ExitIp}"
                                  : $"не подходит ({info.Detail})"));
                    if (info.Ok)
                        _lblLinkNetStatus!.Text = $"Автоподбор: {node.Name} OK · {info.Kbps} КБ/с (продолжаю…)";
                }),
                m => BeginInvokeSafe(() =>
                {
                    AppendLog("Link NET: " + m);
                    if (!IsDisposed && m.StartsWith("Проверено", StringComparison.Ordinal))
                        _lblLinkNetStatus!.Text = "Автоподбор: " + m;
                }),
                cts.Token,
                maxBatches,
                ignoreFreshCache,
                stopAfterFirstOkBatch);
            if (picked == null)
            {
                AppendLog("Link NET: рабочий узел не найден. Попробуйте «Обновить список» и повторить автоподбор.");
                if (!forStart && !IsDisposed)
                    MessageBox.Show(this, "Рабочий узел Link NET не найден. Обновите список узлов и попробуйте ещё раз.",
                        "Автоподбор узла", MessageBoxButtons.OK, MessageBoxIcon.Warning);
                return null;
            }
            var pickedRow = FindLinkNetRow(picked.Name);
            if (pickedRow != null && !pickedRow.Visible) ClearLinkNetFilters();
            SelectLinkNetNode(picked.Name);
            _settings.LinkNetNodeName = picked.Name;
            var infoPicked = LinkNetTestStore.Get(picked.Name);
            _linkNetProbeSummary = infoPicked != null && infoPicked.Ok
                ? $"Узел OK · {infoPicked.Kbps} КБ/с"
                : $"Выбран: {picked.Name}";
            AppendLog($"Link NET: автоподбор выбрал узел {picked.Name}" +
                      (infoPicked != null && infoPicked.Ok
                          ? $" ({infoPicked.Kbps} КБ/с, выход {infoPicked.ExitIp})."
                          : "."));
            try { CollectSettingsFromUi(); _settings.Save(); } catch { }
            return picked;
        }
        catch (OperationCanceledException)
        {
            AppendLog("Link NET: автоподбор остановлен.");
            return null;
        }
        catch (Exception ex)
        {
            AppendLog("Link NET: ошибка автоподбора: " + ex.Message);
            if (!forStart && !IsDisposed)
                MessageBox.Show(this, ex.Message, "Автоподбор узла", MessageBoxButtons.OK, MessageBoxIcon.Error);
            return null;
        }
        finally
        {
            if (ReferenceEquals(_linkNetPickCts, cts)) _linkNetPickCts = null;
            cts.Dispose();
            _linkNetBusy = false;
            UpdateLinkNetUi();
        }
    }

    private void StopLinkNetFromUi()
    {
        if (_linkNetBusy) return;
        bool was = _linkNet.IsRunning;
        _linkNet.Stop();
        _linkNetProbeSummary = "";
        if (was) AppendLog("Link NET остановлен.");
        UpdateLinkNetUi();
    }

    private async Task TestLinkNetAsync()
    {
        if (_linkNetBusy || _linkNetTestCts != null) return;
        var node = GetSelectedLinkNetNode();
        if (node == null)
        {
            MessageBox.Show(this, "Выберите узел Link NET в таблице.", "Link NET",
                MessageBoxButtons.OK, MessageBoxIcon.Information);
            return;
        }
        CollectSettingsFromUi();
        _settings.Save();
        var cts = new CancellationTokenSource();
        _linkNetTestCts = cts;
        _linkNetBusy = true;
        _lblLinkNetStatus!.Text = "Проверка узла Link NET…";
        UpdateLinkNetUi();
        AppendLog($"Link NET: проверяю узел {node.Name}…");
        SetLinkNetRowPending(node);
        try
        {
            var r = await LinkNetProbe.TestNodeAsync(node, cts.Token);
            var info = new LinkNetNodeTestInfo(r.Ok, r.ApiOk, r.VideoOk, r.Kbps, r.ExitIp, r.VideoHost,
                r.Detail, DateTimeOffset.UtcNow);
            LinkNetTestStore.Set(node.Name, info);
            var row = FindLinkNetRow(node.Name);
            if (row != null) ApplyLinkNetTestInfo(row, info);
            string full = (r.Ok ? "Узел Link NET работает: " : "Узел Link NET не прошёл проверку: ") + r.Detail;
            AppendLog("Link NET: " + full);
            _linkNetProbeSummary = r.Ok ? $"Узел OK · {r.Kbps} КБ/с" : (r.ApiOk ? "Видео не пошло" : "Узел не подходит");
            if (!IsDisposed)
                MessageBox.Show(this, full, "Проверка узла Link NET", MessageBoxButtons.OK,
                    r.Ok ? MessageBoxIcon.Information : MessageBoxIcon.Warning);
        }
        catch (OperationCanceledException)
        {
            AppendLog("Link NET: проверка отменена.");
            var row = FindLinkNetRow(node.Name);
            if (row != null) ApplyLinkNetTestInfo(row, LinkNetTestStore.Get(node.Name));
        }
        catch (Exception ex)
        {
            AppendLog("Link NET: ошибка проверки: " + ex.Message);
            var row = FindLinkNetRow(node.Name);
            if (row != null) ApplyLinkNetTestInfo(row, LinkNetTestStore.Get(node.Name));
        }
        finally
        {
            if (ReferenceEquals(_linkNetTestCts, cts)) _linkNetTestCts = null;
            cts.Dispose();
            _linkNetBusy = false;
            UpdateLinkNetUi();
        }
    }

    // ============================ LINK NET: TUN SETTINGS / PROFILES ============================

    private void OpenTunSettingsDialog()
    {
        if (_linkNetBusy) return;
        using var dlg = new Form
        {
            Text = "Link NET · настройки TUN",
            FormBorderStyle = FormBorderStyle.FixedDialog,
            StartPosition = FormStartPosition.CenterParent,
            MaximizeBox = false, MinimizeBox = false, ShowInTaskbar = false,
            ClientSize = new Size(660, 620), Icon = this.Icon,
            Font = Font, AutoScaleMode = AutoScaleMode.Font,
            BackColor = Color.FromArgb(246, 247, 250),
        };
        var tabs = new TabControl
        {
            Location = new Point(12, 12), Size = new Size(636, 540),
        };
        var pageDns = new TabPage("DNS и домены") { BackColor = Color.FromArgb(246, 247, 250) };
        var pageApps = new TabPage("Приложения (TUN)") { BackColor = Color.FromArgb(246, 247, 250) };

        var lblDoh = new Label { Text = "DoH для TUN (DNS ядра Link NET):", Location = new Point(16, 14), AutoSize = true };
        var cmbDoh = new ComboBox
        {
            Location = new Point(16, 38), Size = new Size(320, 26), DropDownStyle = ComboBoxStyle.DropDownList,
        };
        int sel = 0;
        for (int i = 0; i < LinkNetDnsPresets.All.Length; i++)
        {
            cmbDoh.Items.Add(LinkNetDnsPresets.All[i].Title);
            if (LinkNetDnsPresets.All[i].Id.Equals(_settings.LinkNetDohProvider, StringComparison.OrdinalIgnoreCase)) sel = i;
        }
        cmbDoh.SelectedIndex = sel;
        var lblCustom = new Label
        {
            Text = "Свой DoH URL (используется для «Свой DoH URL»; https://, tls:// или quic://):",
            Location = new Point(16, 78), AutoSize = true, ForeColor = Color.FromArgb(90, 96, 108),
        };
        var txtCustom = new TextBox
        {
            Location = new Point(16, 102), Size = new Size(596, 24), Text = _settings.LinkNetDohCustom,
        };
        void SyncCustom()
        {
            int i = cmbDoh.SelectedIndex;
            string id = i >= 0 && i < LinkNetDnsPresets.All.Length ? LinkNetDnsPresets.All[i].Id : "cloudflare";
            txtCustom.Enabled = id == "custom";
        }
        cmbDoh.SelectedIndexChanged += (_, _) => SyncCustom();
        SyncCustom();
        var lblInc = new Label
        {
            Text = "Домены через Link NET (режим «только YouTube»; по одному в строке или через запятую):",
            Location = new Point(16, 140), AutoSize = true,
        };
        var txtInc = new TextBox
        {
            Location = new Point(16, 164), Size = new Size(596, 105), Multiline = true,
            ScrollBars = ScrollBars.Vertical, AcceptsReturn = true,
            Text = _settings.LinkNetTunIncludeDomains, Font = new Font("Consolas", 9f),
        };
        var lblBy = new Label
        {
            Text = "Домены в обход туннеля (DIRECT; работают в обоих TUN-режимах):",
            Location = new Point(16, 280), AutoSize = true,
        };
        var txtBy = new TextBox
        {
            Location = new Point(16, 304), Size = new Size(596, 105), Multiline = true,
            ScrollBars = ScrollBars.Vertical, AcceptsReturn = true,
            Text = _settings.LinkNetTunBypassDomains, Font = new Font("Consolas", 9f),
        };
        var noteDns = new Label
        {
            Text = "В режиме «весь трафик» всё, кроме списков обхода, идёт через узел. Локальные сети " +
                   "(10.x, 172.16–31.x, 192.168.x) всегда в обход; YouTube-домены в режиме «только YouTube» " +
                   "добавляются автоматически. Изменения применятся при следующем запуске Link NET.",
            Location = new Point(16, 416), Size = new Size(596, 64), ForeColor = Color.FromArgb(90, 96, 108),
        };
        pageDns.Controls.AddRange(new Control[]
        {
            lblDoh, cmbDoh, lblCustom, txtCustom, lblInc, txtInc, lblBy, txtBy, noteDns,
        });

        // ---- вкладка приложений: split tunneling по процессам (Mihomo PROCESS-NAME) ----
        var lblBypassProcs = new Label
        {
            Text = "Приложения в обход туннеля (DIRECT; по одному в строке или через запятую):",
            Location = new Point(16, 14), AutoSize = true,
        };
        var txtBypassProcs = new TextBox
        {
            Location = new Point(16, 38), Size = new Size(596, 140), Multiline = true,
            ScrollBars = ScrollBars.Vertical, AcceptsReturn = true,
            Text = _settings.LinkNetBypassProcesses, Font = new Font("Consolas", 9f),
        };
        var hintBypassProcs = new Label
        {
            Text = "Например: Telegram.exe, chrome.exe, steam.exe. Эти процессы всегда идут напрямую — " +
                   "даже если их домен попадает в туннель. Полный путь можно вставить целиком — берётся имя файла.",
            Location = new Point(16, 184), Size = new Size(596, 46), ForeColor = Color.FromArgb(90, 96, 108),
        };
        var lblTunnelProcs = new Label
        {
            Text = "Только эти приложения через туннель (если список не пуст):",
            Location = new Point(16, 242), AutoSize = true,
        };
        var txtTunnelProcs = new TextBox
        {
            Location = new Point(16, 266), Size = new Size(596, 140), Multiline = true,
            ScrollBars = ScrollBars.Vertical, AcceptsReturn = true,
            Text = _settings.LinkNetTunnelProcesses, Font = new Font("Consolas", 9f),
        };
        var hintTunnelProcs = new Label
        {
            Text = "В режиме «весь трафик» через узел идут только перечисленные процессы, остальные — напрямую. " +
                   "В режиме «только YouTube» эти процессы дополнительно идут через туннель целиком, а YouTube-домены " +
                   "по-прежнему идут через туннель у всех. Список «в обход» имеет приоритет. Работает в TUN-режиме " +
                   "(Mihomo PROCESS-NAME); изменения применятся при следующем запуске Link NET.",
            Location = new Point(16, 412), Size = new Size(596, 74), ForeColor = Color.FromArgb(90, 96, 108),
        };
        pageApps.Controls.AddRange(new Control[]
        {
            lblBypassProcs, txtBypassProcs, hintBypassProcs, lblTunnelProcs, txtTunnelProcs, hintTunnelProcs,
        });

        tabs.TabPages.Add(pageDns);
        tabs.TabPages.Add(pageApps);

        var btnOk = new Button
        {
            Text = "OK", Location = new Point(452, 566), Size = new Size(94, 32), DialogResult = DialogResult.OK,
        };
        var btnCancel = new Button
        {
            Text = "Отмена", Location = new Point(554, 566), Size = new Size(94, 32), DialogResult = DialogResult.Cancel,
        };
        dlg.AcceptButton = btnOk;
        dlg.CancelButton = btnCancel;
        dlg.Controls.AddRange(new Control[] { tabs, btnOk, btnCancel });
        if (dlg.ShowDialog(this) != DialogResult.OK) return;
        int idx = Math.Max(0, cmbDoh.SelectedIndex);
        string provider = LinkNetDnsPresets.All[idx].Id;
        string custom = txtCustom.Text.Trim();
        if (provider == "custom")
        {
            bool valid = Uri.TryCreate(custom, UriKind.Absolute, out var cu) &&
                         cu.Scheme is "https" or "tls" or "quic" && !string.IsNullOrWhiteSpace(cu.Host);
            if (!valid)
            {
                MessageBox.Show(this, "Укажите корректный URL DoH: https://…, tls://… или quic://…",
                    "Link NET · настройки TUN", MessageBoxButtons.OK, MessageBoxIcon.Warning);
                return;
            }
        }
        _settings.LinkNetDohProvider = provider;
        _settings.LinkNetDohCustom = custom;
        _settings.LinkNetTunIncludeDomains = txtInc.Text.Trim();
        _settings.LinkNetTunBypassDomains = txtBy.Text.Trim();
        _settings.LinkNetBypassProcesses = txtBypassProcs.Text.Trim();
        _settings.LinkNetTunnelProcesses = txtTunnelProcs.Text.Trim();
        _settings.Save();
        int incCount = LinkNetDomainRules.Parse(_settings.LinkNetTunIncludeDomains).Count;
        int bypCount = LinkNetDomainRules.Parse(_settings.LinkNetTunBypassDomains).Count;
        int bypProcCount = LinkNetProcessRules.Parse(_settings.LinkNetBypassProcesses).Count;
        int tunProcCount = LinkNetProcessRules.Parse(_settings.LinkNetTunnelProcesses).Count;
        AppendLog($"Link NET TUN: настройки сохранены — DoH {LinkNetDnsPresets.TitleOf(provider)}, " +
                  $"домены через туннель: {incCount}, в обход: {bypCount}; " +
                  $"приложения в обход: {bypProcCount}, только через туннель: {tunProcCount}.");
        if (_linkNet.IsRunning)
            MessageBox.Show(this, "Настройки TUN сохранены. Они применятся после перезапуска Link NET.",
                "Link NET · настройки TUN", MessageBoxButtons.OK, MessageBoxIcon.Information);
    }

    private void OpenProfilesDialog()
    {
        if (_linkNetBusy || _linkNet.IsRunning) return;
        using var dlg = new Form
        {
            Text = "Link NET · профили и подписки",
            FormBorderStyle = FormBorderStyle.FixedDialog,
            StartPosition = FormStartPosition.CenterParent,
            MaximizeBox = false, MinimizeBox = false, ShowInTaskbar = false,
            ClientSize = new Size(720, 600), Icon = this.Icon,
            Font = Font, AutoScaleMode = AutoScaleMode.Font,
            BackColor = Color.FromArgb(246, 247, 250),
        };
        var lblSubs = new Label
        {
            Text = "Подписки (JSON Mihomo/Clash, base64-список или список ссылок):",
            Location = new Point(16, 14), AutoSize = true,
        };
        var lstSubs = new ListBox
        {
            Location = new Point(16, 38), Size = new Size(688, 110), IntegralHeight = false,
        };
        var subs = new List<LinkNetSubscription>();

        void ReloadSubs(LinkNetProfileData data)
        {
            subs = data.Subscriptions.ToList();
            lstSubs.Items.Clear();
            foreach (var s in subs)
                lstSubs.Items.Add($"{s.Title} — {s.Nodes.Count} узл. · {s.UpdatedUtc.ToLocalTime():dd.MM HH:mm} · {s.Url}");
        }
        var lblCount = new Label
        {
            Location = new Point(370, 452), Size = new Size(334, 32), TextAlign = ContentAlignment.MiddleRight,
            AutoEllipsis = true, ForeColor = Color.FromArgb(90, 96, 108),
        };
        void UpdateSummary()
        {
            var d = LinkNetProfiles.Load();
            int total = LinkNetProfiles.LoadUserNodes().Count;
            lblCount.Text = $"Своих ссылок: {d.ManualLinks.Count} · подписок: {d.Subscriptions.Count} · узлов: {total}";
        }
        var btnAddSub = new Button
        {
            Text = "＋ Добавить подписку", Location = new Point(16, 156), Size = new Size(160, 32),
        };
        var btnUpdateAll = new Button
        {
            Text = "Обновить все", Location = new Point(184, 156), Size = new Size(116, 32),
        };
        var btnUpdateOne = new Button
        {
            Text = "Обновить выбранную", Location = new Point(308, 156), Size = new Size(152, 32),
        };
        var btnRemoveSub = new Button
        {
            Text = "Удалить выбранную", Location = new Point(468, 156), Size = new Size(152, 32),
        };
        var lblTitle = new Label { Text = "Название:", Location = new Point(16, 204), AutoSize = true };
        var txtSubTitle = new TextBox { Location = new Point(90, 200), Size = new Size(176, 24) };
        var lblUrl = new Label { Text = "URL подписки:", Location = new Point(278, 204), AutoSize = true };
        var txtSubUrl = new TextBox { Location = new Point(378, 200), Size = new Size(326, 24) };
        var lblManual = new Label
        {
            Text = "Свои ссылки (vless://, vmess://, ss://, hysteria2://, hy2://, anytls://, trojan://, socks5:// — " +
                   "по одной в строке; можно вставить base64-блок):",
            Location = new Point(16, 244), Size = new Size(688, 30),
        };
        var txtManual = new TextBox
        {
            Location = new Point(16, 278), Size = new Size(688, 164), Multiline = true,
            ScrollBars = ScrollBars.Both, WordWrap = false, AcceptsReturn = true,
            Font = new Font("Consolas", 9f),
        };
        var btnImport = new Button
        {
            Text = "Импортировать ссылки", Location = new Point(16, 452), Size = new Size(168, 32),
        };
        var btnClear = new Button
        {
            Text = "Очистить свои ссылки", Location = new Point(192, 452), Size = new Size(168, 32),
        };
        var lblNote = new Label
        {
            Text = "Профили хранятся локально в %LOCALAPPDATA%\\ShadowLink\\linknet-profiles.json и появляются в таблице " +
                   "Link NET вместе с публичным списком; их можно проверять и выбирать как обычные узлы. " +
                   "Подписки в формате Clash YAML не поддерживаются.",
            Location = new Point(16, 494), Size = new Size(688, 40), ForeColor = Color.FromArgb(90, 96, 108),
        };
        var btnClose = new Button
        {
            Text = "Закрыть", Location = new Point(604, 552), Size = new Size(100, 32), DialogResult = DialogResult.Cancel,
        };
        dlg.CancelButton = btnClose;
        dlg.Controls.AddRange(new Control[]
        {
            lblSubs, lstSubs, btnAddSub, btnUpdateAll, btnUpdateOne, btnRemoveSub,
            lblTitle, txtSubTitle, lblUrl, txtSubUrl, lblManual, txtManual,
            btnImport, btnClear, lblCount, lblNote, btnClose,
        });

        using var fetchCts = new CancellationTokenSource();
        bool busy = false;
        void SetBusy(bool b)
        {
            busy = b;
            dlg.UseWaitCursor = b;
            foreach (var c in new Control[]
                     {
                         btnAddSub, btnUpdateAll, btnUpdateOne, btnRemoveSub, btnImport, btnClear, btnClose,
                         lstSubs, txtSubTitle, txtSubUrl, txtManual,
                     })
                c.Enabled = !b;
        }
        void ShowError(string msg)
        {
            if (!dlg.IsDisposed)
                MessageBox.Show(dlg, msg, "Профили Link NET", MessageBoxButtons.OK, MessageBoxIcon.Warning);
        }
        dlg.FormClosing += (_, _) =>
        {
            try { if (busy) fetchCts.Cancel(); } catch { }
        };

        btnAddSub.Click += async (_, _) =>
        {
            if (busy) return;
            string url = txtSubUrl.Text.Trim();
            if (!Uri.TryCreate(url, UriKind.Absolute, out var u) || (u.Scheme != "http" && u.Scheme != "https"))
            {
                ShowError("Укажите URL подписки (http:// или https://).");
                return;
            }
            string title = txtSubTitle.Text.Trim();
            if (title.Length == 0) title = u.Host;
            SetBusy(true);
            lblCount.Text = "Загрузка подписки…";
            try
            {
                var (nodes, msg) = await LinkNetProfiles.FetchSubscriptionAsync(url, fetchCts.Token);
                if (dlg.IsDisposed) return;
                var data = LinkNetProfiles.Load();
                data.Subscriptions.Add(new LinkNetSubscription
                {
                    Title = title, Url = url, UpdatedUtc = DateTimeOffset.UtcNow, Nodes = nodes,
                });
                LinkNetProfiles.Save(data);
                ReloadSubs(data);
                txtSubTitle.Text = "";
                txtSubUrl.Text = "";
                lblCount.Text = $"«{title}» добавлена: {msg}";
            }
            catch (OperationCanceledException) { }
            catch (Exception ex) { if (!dlg.IsDisposed) ShowError(ex.Message); }
            finally { if (!dlg.IsDisposed) SetBusy(false); }
        };

        btnUpdateOne.Click += async (_, _) =>
        {
            if (busy) return;
            int idx = lstSubs.SelectedIndex;
            if (idx < 0 || idx >= subs.Count) { ShowError("Выберите подписку в списке."); return; }
            string id = subs[idx].Id;
            string url = subs[idx].Url;
            SetBusy(true);
            lblCount.Text = "Обновление подписки…";
            try
            {
                var (nodes, msg) = await LinkNetProfiles.FetchSubscriptionAsync(url, fetchCts.Token);
                if (dlg.IsDisposed) return;
                var data = LinkNetProfiles.Load();
                var sub = data.Subscriptions.FirstOrDefault(s => s.Id == id);
                if (sub == null) { ShowError("Подписка не найдена — возможно, она уже удалена."); return; }
                sub.Nodes = nodes;
                sub.UpdatedUtc = DateTimeOffset.UtcNow;
                LinkNetProfiles.Save(data);
                ReloadSubs(data);
                lblCount.Text = $"«{sub.Title}»: {msg}";
            }
            catch (OperationCanceledException) { }
            catch (Exception ex) { if (!dlg.IsDisposed) ShowError(ex.Message); }
            finally { if (!dlg.IsDisposed) SetBusy(false); }
        };

        btnUpdateAll.Click += async (_, _) =>
        {
            if (busy) return;
            var data = LinkNetProfiles.Load();
            if (data.Subscriptions.Count == 0) { ShowError("Подписок пока нет."); return; }
            SetBusy(true);
            int ok = 0, fail = 0;
            var errs = new List<string>();
            for (int i = 0; i < data.Subscriptions.Count; i++)
            {
                if (fetchCts.IsCancellationRequested) break;
                var sub = data.Subscriptions[i];
                lblCount.Text = $"Обновление подписок: {i + 1}/{data.Subscriptions.Count} — {sub.Title}…";
                try
                {
                    var (nodes, _) = await LinkNetProfiles.FetchSubscriptionAsync(sub.Url, fetchCts.Token);
                    sub.Nodes = nodes;
                    sub.UpdatedUtc = DateTimeOffset.UtcNow;
                    ok++;
                }
                catch (OperationCanceledException) { break; }
                catch (Exception ex)
                {
                    fail++;
                    errs.Add($"{sub.Title}: {ex.Message}");
                }
            }
            LinkNetProfiles.Save(data);
            if (dlg.IsDisposed) return;
            ReloadSubs(data);
            lblCount.Text = $"Подписки обновлены: успешно {ok}, ошибок {fail}.";
            if (fail > 0) ShowError("Не удалось обновить:\n" + string.Join("\n", errs.Take(5)));
        };

        btnRemoveSub.Click += (_, _) =>
        {
            if (busy) return;
            int idx = lstSubs.SelectedIndex;
            if (idx < 0 || idx >= subs.Count) { ShowError("Выберите подписку в списке."); return; }
            var target = subs[idx];
            if (MessageBox.Show(dlg, $"Удалить подписку «{target.Title}»?", "Профили Link NET",
                    MessageBoxButtons.YesNo, MessageBoxIcon.Question) != DialogResult.Yes) return;
            var data = LinkNetProfiles.Load();
            data.Subscriptions.RemoveAll(s => s.Id == target.Id);
            LinkNetProfiles.Save(data);
            ReloadSubs(data);
            UpdateSummary();
            lblCount.Text = "Подписка удалена.";
        };

        btnImport.Click += (_, _) =>
        {
            if (busy) return;
            var (added, parsed, errors) = LinkNetProfiles.AddManualLinks(txtManual.Text);
            if (parsed == 0)
            {
                ShowError("Не найдено поддерживаемых ссылок. Поддерживаются vless://, vmess://, ss://, " +
                          "hysteria2://, hy2://, anytls://, trojan://, socks5://." +
                          (errors > 0 ? $" Ошибок разбора: {errors}." : ""));
                return;
            }
            txtManual.Text = "";
            UpdateSummary();
            lblCount.Text = $"Импортировано: добавлено {added}, распознано {parsed}, ошибок {errors}.";
        };

        btnClear.Click += (_, _) =>
        {
            if (busy) return;
            var data = LinkNetProfiles.Load();
            if (data.ManualLinks.Count == 0) { ShowError("Своих ссылок нет."); return; }
            if (MessageBox.Show(dlg, $"Очистить свои ссылки ({data.ManualLinks.Count})? Подписки останутся.",
                    "Профили Link NET", MessageBoxButtons.YesNo, MessageBoxIcon.Question) != DialogResult.Yes) return;
            data.ManualLinks.Clear();
            LinkNetProfiles.Save(data);
            UpdateSummary();
            lblCount.Text = "Свои ссылки очищены.";
        };

        var initial = LinkNetProfiles.Load();
        ReloadSubs(initial);
        UpdateSummary();
        dlg.ShowDialog(this);

        string? keep = GetSelectedLinkNetNode()?.Name ?? _settings.LinkNetNodeName;
        RebuildLinkNetNodes(keep);
        var sel = GetSelectedLinkNetNode();
        if (sel != null)
        {
            _settings.LinkNetNodeName = sel.Name;
            _settings.Save();
        }
        int userCount = LinkNetProfiles.LoadUserNodes().Count;
        AppendLog($"Link NET: профили обновлены — публичных {_feedNodes.Count}, своих {userCount}, всего {_linkNetNodes.Count}.");
        UpdateLinkNetUi();
    }

    // ============================ WINDIVERT TAB ============================

    private TabPage BuildWinDivertTab()
    {
        var page = new TabPage("WinDivert · весь ПК") { BackColor = Color.FromArgb(246, 247, 250), Padding = new Padding(6) };
        var root = new TableLayoutPanel
        {
            Dock = DockStyle.Fill, ColumnCount = 1, RowCount = 2, BackColor = Color.Transparent,
        };
        root.RowStyles.Add(new RowStyle(SizeType.Absolute, 226));
        root.RowStyles.Add(new RowStyle(SizeType.Percent, 100));
        root.ColumnStyles.Add(new ColumnStyle(SizeType.Percent, 100));

        var top = new GroupBox
        {
            Text = "WinDivert / winws2 — обход DPI для всех приложений Windows",
            Dock = DockStyle.Fill, Padding = new Padding(8),
        };
        var info = new Label
        {
            Text = "Полносистемный режим: WinDivert перехватывает TCP/UDP-трафик всех программ (не только браузеров) " +
                   "и применяет десинк winws2. Требуются права администратора (UAC). Перед запуском остановите DPI и Link NET. " +
                   "Пресеты основаны на Flowseal/zapret-discord-youtube (MIT), bol-van/zapret (MIT) и WinDivert (LGPLv3/GPLv2).",
            Location = new Point(12, 26), Size = new Size(1060, 54),
            ForeColor = Color.FromArgb(70, 76, 88),
        };
        var lblPreset = new Label { Text = "Пресет:", Location = new Point(12, 94), AutoSize = true };
        _cmbWinDivertPreset = new ComboBox
        {
            Location = new Point(76, 90), Size = new Size(360, 26), DropDownStyle = ComboBoxStyle.DropDownList,
        };
        _winDivertPresets = _winDivert.LoadPresets();
        foreach (var p in _winDivertPresets) _cmbWinDivertPreset.Items.Add(p.Title);
        _cmbWinDivertPreset.SelectedIndexChanged += (_, _) =>
        {
            UpdateWinDivertPresetDescription();
            if (!_loadingUi) CollectSettingsFromUi();
        };
        _lblWinDivertPresetDesc = new Label
        {
            Location = new Point(450, 94), Size = new Size(620, 22), AutoEllipsis = true,
            ForeColor = Color.FromArgb(90, 96, 108),
        };
        _btnWinDivertStart = new Button
        {
            Text = "▶  Запустить WinDivert (UAC)", Location = new Point(12, 132), Size = new Size(220, 34),
            BackColor = Color.FromArgb(22, 163, 74), ForeColor = Color.White, FlatStyle = FlatStyle.Flat,
            Font = new Font("Segoe UI", 9.5f, FontStyle.Bold),
        };
        _btnWinDivertStart.FlatAppearance.BorderSize = 0;
        _btnWinDivertStart.Click += async (_, _) => await StartWinDivertAsync();
        _btnWinDivertStop = new Button
        {
            Text = "■  Остановить", Location = new Point(242, 132), Size = new Size(120, 34), Enabled = false,
        };
        _btnWinDivertStop.Click += async (_, _) => await StopWinDivertAsync();
        _btnWinDivertOpenLog = new Button
        {
            Text = "Открыть windivert.log", Location = new Point(372, 132), Size = new Size(170, 34),
        };
        _btnWinDivertOpenLog.Click += (_, _) => OpenExternal(_winDivert.LogPath);
        _lblWinDivertStatus = new Label
        {
            Text = "Остановлен", Location = new Point(610, 132), Size = new Size(460, 24),
            TextAlign = ContentAlignment.MiddleRight, AutoEllipsis = true,
            ForeColor = Color.FromArgb(90, 96, 108),
        };
        var hint = new Label
        {
            Text = "WinDivert работает для всех приложений, включая те, что не используют системный прокси. " +
                   "Не запускайте одновременно с DPI-мостом и Link NET.",
            Location = new Point(12, 180), Size = new Size(1050, 20), ForeColor = Color.FromArgb(90, 96, 108),
            AutoEllipsis = true,
        };
        top.Controls.AddRange(new Control[]
        {
            info, lblPreset, _cmbWinDivertPreset, _lblWinDivertPresetDesc,
            _btnWinDivertStart, _btnWinDivertStop, _btnWinDivertOpenLog, _lblWinDivertStatus, hint,
        });

        void LayoutWinDivertTop()
        {
            int Sc(int v) => (int)Math.Round(v * _uiScale);
            int x = Math.Max(Sc(12), top.ClientSize.Width - Sc(8) - Sc(460));
            _lblWinDivertStatus.Bounds = new Rectangle(x, Sc(132), Sc(460), Sc(24));
        }
        top.Layout += (_, _) => LayoutWinDivertTop();
        _layoutActions.Add(LayoutWinDivertTop);

        _txtWinDivertLog = new TextBox
        {
            Dock = DockStyle.Fill, Multiline = true, ReadOnly = true, ScrollBars = ScrollBars.Both,
            WordWrap = false, Font = new Font("Consolas", 9f), BackColor = Color.White,
            BorderStyle = BorderStyle.FixedSingle,
        };
        root.Controls.Add(top, 0, 0);
        root.Controls.Add(_txtWinDivertLog, 0, 1);
        page.Controls.Add(root);
        UpdateWinDivertPresetDescription();
        UpdateWinDivertUi();
        return page;
    }

    private WinDivertPreset? GetSelectedWinDivertPreset()
    {
        if (_cmbWinDivertPreset == null || _cmbWinDivertPreset.SelectedIndex < 0 ||
            _cmbWinDivertPreset.SelectedIndex >= _winDivertPresets.Count) return null;
        return _winDivertPresets[_cmbWinDivertPreset.SelectedIndex];
    }

    private void UpdateWinDivertPresetDescription()
    {
        if (_lblWinDivertPresetDesc == null) return;
        _lblWinDivertPresetDesc.Text = GetSelectedWinDivertPreset()?.Description ?? "";
    }

    private void UpdateWinDivertUi()
    {
        if (_txtWinDivertLog == null || IsDisposed || _txtWinDivertLog.IsDisposed) return;
        var st = _winDivert.GetState();
        bool running = st.Running;
        _btnWinDivertStart!.Enabled = !_winDivertBusy && !running;
        _btnWinDivertStop!.Enabled = !_winDivertBusy && running;
        _cmbWinDivertPreset!.Enabled = !_winDivertBusy && !running;
        if (!_winDivertBusy)
        {
            if (running)
            {
                _lblWinDivertStatus!.Text = $"Работает · PID {st.Pid}";
                _lblWinDivertStatus.ForeColor = Color.FromArgb(21, 128, 61);
            }
            else
            {
                _lblWinDivertStatus!.Text = st.State == "error" && st.Message.Length > 0
                    ? "Ошибка: " + st.Message
                    : "Остановлен";
                _lblWinDivertStatus.ForeColor = Color.FromArgb(90, 96, 108);
            }
        }
        try
        {
            string text = "";
            if (File.Exists(_winDivert.LogPath)) text = ReadTail(_winDivert.LogPath, 60 * 1024);
            string errPath = _winDivert.LogPath + ".err";
            if (File.Exists(errPath))
            {
                string err = ReadTail(errPath, 20 * 1024);
                if (!string.IsNullOrWhiteSpace(err))
                    text += (text.Length > 0 ? "\r\n" : "") + "--- stderr ---\r\n" + err;
            }
            if (!string.Equals(_txtWinDivertLog.Text, text, StringComparison.Ordinal))
            {
                bool atEnd = _txtWinDivertLog.SelectionStart >= Math.Max(0, _txtWinDivertLog.TextLength - 8);
                _txtWinDivertLog.Text = text;
                if (atEnd) { _txtWinDivertLog.SelectionStart = _txtWinDivertLog.TextLength; _txtWinDivertLog.ScrollToCaret(); }
            }
        }
        catch { }
    }

    private async Task StartWinDivertAsync()
    {
        if (_winDivertBusy) return;
        if (_winDivert.GetState().Running) return;
        if (_running)
        {
            MessageBox.Show(this, "Сначала остановите DPI на вкладке «DPI · Shadow» — иначе возможен конфликт перехвата трафика.",
                "WinDivert", MessageBoxButtons.OK, MessageBoxIcon.Warning);
            return;
        }
        if (_linkNet.IsRunning)
        {
            MessageBox.Show(this, "Сначала остановите Link NET на вкладке «Туннель · Link NET».",
                "WinDivert", MessageBoxButtons.OK, MessageBoxIcon.Warning);
            return;
        }
        var preset = GetSelectedWinDivertPreset();
        if (preset == null) return;
        CollectSettingsFromUi();
        _settings.Save();
        _winDivertBusy = true;
        _lblWinDivertStatus!.Text = "Запуск (подтвердите UAC)…";
        UpdateWinDivertUi();
        AppendLog($"WinDivert: запускаю пресет «{preset.Title}» — подтвердите запрос администратора Windows.");
        try
        {
            await _winDivert.StartAsync(preset.Id, m => BeginInvokeSafe(() => AppendLog(m)), CancellationToken.None);
            AppendLog("WinDivert: полносистемный обход DPI запущен для всех приложений.");
        }
        catch (Exception ex)
        {
            AppendLog("WinDivert: ошибка запуска: " + ex.Message);
            if (!IsDisposed)
                MessageBox.Show(this, ex.Message, "WinDivert", MessageBoxButtons.OK, MessageBoxIcon.Error);
        }
        finally
        {
            _winDivertBusy = false;
            UpdateWinDivertUi();
        }
    }

    private async Task StopWinDivertAsync()
    {
        if (_winDivertBusy) return;
        _winDivertBusy = true;
        _lblWinDivertStatus!.Text = "Остановка…";
        UpdateWinDivertUi();
        try
        {
            bool ok = await _winDivert.StopAsync();
            AppendLog(ok ? "WinDivert остановлен." : "WinDivert: не удалось подтвердить остановку — проверьте windivert.log.");
        }
        catch (Exception ex)
        {
            AppendLog("WinDivert: ошибка остановки: " + ex.Message);
        }
        finally
        {
            _winDivertBusy = false;
            UpdateWinDivertUi();
        }
    }

    // ============================ DOMAIN PROFILES TAB ============================

    private TabPage BuildDomainProfilesTab()
    {
        var page = new TabPage("Профили доменов") { BackColor = Color.FromArgb(246, 247, 250), Padding = new Padding(6) };
        var root = new TableLayoutPanel
        {
            Dock = DockStyle.Fill, ColumnCount = 1, RowCount = 2, BackColor = Color.Transparent,
        };
        root.ColumnStyles.Add(new ColumnStyle(SizeType.Percent, 100));
        root.RowStyles.Add(new RowStyle(SizeType.Absolute, 178));
        root.RowStyles.Add(new RowStyle(SizeType.Percent, 100));

        var top = new GroupBox
        {
            Text = "Профили по доменам (DPI · ciadpi) — своя стратегия для выбранных доменов",
            Dock = DockStyle.Fill, Padding = new Padding(8),
        };
        _chkDomainProfiles = new CheckBox
        {
            Text = "Включить профили по доменам", Location = new Point(12, 26), AutoSize = true, Checked = true,
        };
        _chkDomainProfiles.CheckedChanged += (_, _) =>
        {
            if (_loadingUi) return;
            CollectSettingsFromUi();
            _settings.Save();
        };
        var hint = new Label
        {
            Text = "Для доменов из профиля применяется своя команда ciadpi, для остальных — основная стратегия. " +
                   "Домены указывайте через запятую или пробел, без https:// и путей: opencode.ai покрывает поддомены. " +
                   "Команда профиля — одна группа параметров ciadpi без -A / --auto. Профили применяются при запуске DPI " +
                   "(в «Подборе» тестируется основная стратегия), изменения вступят в силу со следующего запуска DPI.",
            Location = new Point(12, 54), Size = new Size(1080, 42), ForeColor = Color.FromArgb(90, 96, 108),
            Anchor = AnchorStyles.Top | AnchorStyles.Left | AnchorStyles.Right,
        };
        var btnAdd = new Button { Text = "Добавить профиль", Location = new Point(12, 104), Size = new Size(150, 32) };
        btnAdd.Click += (_, _) => AddDomainProfile();
        var btnEdit = new Button { Text = "Изменить", Location = new Point(170, 104), Size = new Size(100, 32) };
        btnEdit.Click += (_, _) => EditSelectedDomainProfile();
        var btnDelete = new Button { Text = "Удалить", Location = new Point(278, 104), Size = new Size(100, 32) };
        btnDelete.Click += (_, _) => DeleteSelectedDomainProfile();
        var btnPreset = new Button { Text = "Пресет: OpenCode Android", Location = new Point(386, 104), Size = new Size(190, 32) };
        btnPreset.Click += (_, _) => AddOpenCodeDomainPreset();
        top.Controls.AddRange(new Control[] { _chkDomainProfiles, hint, btnAdd, btnEdit, btnDelete, btnPreset });

        _gridDomainProfiles = new DataGridView
        {
            Dock = DockStyle.Fill, ReadOnly = true, AllowUserToAddRows = false, AllowUserToDeleteRows = false,
            AllowUserToResizeRows = false, AllowUserToResizeColumns = true, RowHeadersVisible = false,
            SelectionMode = DataGridViewSelectionMode.FullRowSelect, MultiSelect = false,
            BackgroundColor = Color.White, BorderStyle = BorderStyle.FixedSingle, AutoGenerateColumns = false,
            EnableHeadersVisualStyles = false, ColumnHeadersHeight = 34, Margin = new Padding(0),
            ColumnHeadersHeightSizeMode = DataGridViewColumnHeadersHeightSizeMode.DisableResizing,
            AutoSizeColumnsMode = DataGridViewAutoSizeColumnsMode.None,
            RowTemplate = { Height = 26 }, Font = new Font("Segoe UI", 9f),
        };
        _gridDomainProfiles.ColumnHeadersDefaultCellStyle.BackColor = Color.FromArgb(235, 238, 245);
        _gridDomainProfiles.ColumnHeadersDefaultCellStyle.Font = new Font("Segoe UI", 9f, FontStyle.Bold);
        _gridDomainProfiles.Columns.Add(new DataGridViewTextBoxColumn
        {
            Name = "colDpHosts", HeaderText = "Домены", Width = 420, MinimumWidth = 120,
            AutoSizeMode = DataGridViewAutoSizeColumnMode.None,
        });
        _gridDomainProfiles.Columns.Add(new DataGridViewTextBoxColumn
        {
            Name = "colDpCommand", HeaderText = "Команда ciadpi", Width = 650, MinimumWidth = 160,
            AutoSizeMode = DataGridViewAutoSizeColumnMode.None,
        });
        foreach (DataGridViewColumn c in _gridDomainProfiles.Columns)
        {
            c.SortMode = DataGridViewColumnSortMode.NotSortable;
            c.Resizable = DataGridViewTriState.True;
        }
        _gridDomainProfiles.CellDoubleClick += (_, e) =>
        {
            if (e.RowIndex >= 0) EditSelectedDomainProfile();
        };

        root.Controls.Add(top, 0, 0);
        root.Controls.Add(_gridDomainProfiles, 0, 1);
        page.Controls.Add(root);
        PopulateDomainProfilesGrid();
        return page;
    }

    private void PopulateDomainProfilesGrid()
    {
        if (_gridDomainProfiles == null || _gridDomainProfiles.IsDisposed) return;
        _gridDomainProfiles.Rows.Clear();
        foreach (var p in _settings.DomainProfiles)
        {
            string hosts = string.Join(" ", DomainProfiles.SplitHosts(p.Hosts));
            int idx = _gridDomainProfiles.Rows.Add(hosts, p.Command);
            _gridDomainProfiles.Rows[idx].Tag = p;
        }
    }

    private DomainProfile? ShowDomainProfileEditor(DomainProfile? existing)
    {
        using var dlg = new Form
        {
            Text = existing == null ? "Новый профиль доменов" : "Изменение профиля доменов",
            FormBorderStyle = FormBorderStyle.FixedDialog,
            StartPosition = FormStartPosition.CenterParent,
            MaximizeBox = false, MinimizeBox = false, ShowInTaskbar = false,
            ClientSize = new Size(660, 340), Icon = this.Icon,
            Font = Font, AutoScaleMode = AutoScaleMode.Font,
            BackColor = Color.FromArgb(246, 247, 250),
        };
        var lblHosts = new Label
        {
            Text = "Домены (через запятую или пробел; opencode.ai покрывает поддомены):",
            Location = new Point(16, 16), AutoSize = true,
        };
        var txtHosts = new TextBox
        {
            Location = new Point(16, 40), Size = new Size(628, 70), Multiline = true,
            ScrollBars = ScrollBars.Vertical, AcceptsReturn = true,
            Text = existing?.Hosts ?? "", Font = new Font("Consolas", 9f),
        };
        var lblCmd = new Label
        {
            Text = "Команда ciadpi (одна группа, без -A / --auto):",
            Location = new Point(16, 122), AutoSize = true,
        };
        var txtCmd = new TextBox
        {
            Location = new Point(16, 146), Size = new Size(628, 90), Multiline = true,
            ScrollBars = ScrollBars.Vertical, AcceptsReturn = true,
            Text = existing?.Command ?? "", Font = new Font("Consolas", 9f),
        };
        var hint = new Label
        {
            Text = "Пример: -Kt -r1+sl -d1 -d0+sl --disorder-ttl 2",
            Location = new Point(16, 244), Size = new Size(628, 20), ForeColor = Color.FromArgb(90, 96, 108),
        };
        var btnSave = new Button { Text = "Сохранить", Location = new Point(446, 292), Size = new Size(94, 32) };
        var btnCancel = new Button
        {
            Text = "Отмена", Location = new Point(548, 292), Size = new Size(96, 32), DialogResult = DialogResult.Cancel,
        };
        btnSave.Click += (_, _) =>
        {
            var hosts = DomainProfiles.SplitHosts(txtHosts.Text);
            if (hosts.Count == 0)
            {
                MessageBox.Show(dlg, "Укажите хотя бы один корректный домен (например, opencode.ai).",
                    "Профиль доменов", MessageBoxButtons.OK, MessageBoxIcon.Warning);
                txtHosts.Focus();
                return;
            }
            string? err = DomainProfiles.ValidateCommand(txtCmd.Text);
            if (err != null)
            {
                MessageBox.Show(dlg, err, "Профиль доменов", MessageBoxButtons.OK, MessageBoxIcon.Warning);
                txtCmd.Focus();
                return;
            }
            dlg.DialogResult = DialogResult.OK;
        };
        dlg.AcceptButton = btnSave;
        dlg.CancelButton = btnCancel;
        dlg.Controls.AddRange(new Control[] { lblHosts, txtHosts, lblCmd, txtCmd, hint, btnSave, btnCancel });
        if (dlg.ShowDialog(this) != DialogResult.OK) return null;
        return new DomainProfile
        {
            Hosts = string.Join(" ", DomainProfiles.SplitHosts(txtHosts.Text)),
            Command = txtCmd.Text.Trim(),
        };
    }

    private void AddDomainProfile()
    {
        var p = ShowDomainProfileEditor(null);
        if (p == null) return;
        _settings.DomainProfiles.Add(p);
        _settings.Save();
        PopulateDomainProfilesGrid();
        AppendLog($"Профиль доменов добавлен: {p.Hosts} → {p.Command}");
    }

    private void EditSelectedDomainProfile()
    {
        if (_gridDomainProfiles.CurrentRow?.Tag is not DomainProfile current)
        {
            MessageBox.Show(this, "Выберите профиль в таблице.", "Профили доменов",
                MessageBoxButtons.OK, MessageBoxIcon.Information);
            return;
        }
        var edited = ShowDomainProfileEditor(current);
        if (edited == null) return;
        current.Hosts = edited.Hosts;
        current.Command = edited.Command;
        _settings.Save();
        PopulateDomainProfilesGrid();
        AppendLog($"Профиль доменов изменён: {edited.Hosts} → {edited.Command}");
    }

    private void DeleteSelectedDomainProfile()
    {
        if (_gridDomainProfiles.CurrentRow?.Tag is not DomainProfile current)
        {
            MessageBox.Show(this, "Выберите профиль в таблице.", "Профили доменов",
                MessageBoxButtons.OK, MessageBoxIcon.Information);
            return;
        }
        string hosts = string.Join(", ", DomainProfiles.SplitHosts(current.Hosts));
        if (MessageBox.Show(this, $"Удалить профиль для доменов {hosts}?", "Профили доменов",
                MessageBoxButtons.YesNo, MessageBoxIcon.Question) != DialogResult.Yes) return;
        _settings.DomainProfiles.Remove(current);
        _settings.Save();
        PopulateDomainProfilesGrid();
        AppendLog("Профиль доменов удалён: " + hosts);
    }

    private void AddOpenCodeDomainPreset()
    {
        var presetHosts = DomainProfiles.SplitHosts(DomainProfiles.OpenCodePresetHosts);
        bool exists = _settings.DomainProfiles.Any(p =>
            DomainProfiles.SplitHosts(p.Hosts).Any(h => presetHosts.Contains(h, StringComparer.OrdinalIgnoreCase)));
        if (exists)
        {
            MessageBox.Show(this, "Профиль для доменов OpenCode уже есть в списке.", "Профили доменов",
                MessageBoxButtons.OK, MessageBoxIcon.Information);
            return;
        }
        var p = new DomainProfile
        {
            Hosts = string.Join(" ", presetHosts),
            Command = DomainProfiles.OpenCodePresetCommand,
        };
        _settings.DomainProfiles.Add(p);
        _settings.DomainProfilesEnabled = true;
        _loadingUi = true;
        try { _chkDomainProfiles.Checked = true; }
        finally { _loadingUi = false; }
        _settings.Save();
        PopulateDomainProfilesGrid();
        AppendLog($"Добавлен пресет профиля OpenCode Android: {p.Hosts} → {p.Command}");
    }

    // ============================ UPDATE TAB ============================

    private TabPage BuildUpdateTab()
    {
        var page = new TabPage("Обновление") { BackColor = Color.FromArgb(246, 247, 250), Padding = new Padding(6) };
        var root = new TableLayoutPanel
        {
            Dock = DockStyle.Fill, ColumnCount = 1, RowCount = 2, BackColor = Color.Transparent,
        };
        root.ColumnStyles.Add(new ColumnStyle(SizeType.Percent, 100));
        root.RowStyles.Add(new RowStyle(SizeType.Absolute, 206));
        root.RowStyles.Add(new RowStyle(SizeType.Percent, 100));

        var top = new GroupBox
        {
            Text = "Обновление Shadow Link для Windows (GitHub Releases)",
            Dock = DockStyle.Fill, Padding = new Padding(8),
        };
        var lblVersion = new Label
        {
            Text = $"Текущая версия: {WindowsUpdater.CurrentVersion} (Windows)",
            Location = new Point(12, 28), AutoSize = true,
            Font = new Font("Segoe UI", 10.5f, FontStyle.Bold),
        };
        _chkAutoUpdate = new CheckBox
        {
            Text = "Автообновление: проверять GitHub при запуске и предлагать установку",
            Location = new Point(12, 60), AutoSize = true, Checked = true,
        };
        _chkAutoUpdate.CheckedChanged += (_, _) =>
        {
            if (_loadingUi) return;
            CollectSettingsFromUi();
            _settings.Save();
        };
        _btnCheckUpdates = new Button
        {
            Text = "⟳  Проверить обновления",
            Location = new Point(12, 92), Size = new Size(200, 34),
        };
        _btnCheckUpdates.Click += async (_, _) => await CheckForWindowsUpdateAsync(manual: true);
        _lblUpdateStatus = new Label
        {
            Text = "Проверка не выполнялась", Location = new Point(224, 92), Size = new Size(860, 34),
            AutoEllipsis = true, TextAlign = ContentAlignment.MiddleLeft,
            ForeColor = Color.FromArgb(90, 96, 108),
            Anchor = AnchorStyles.Top | AnchorStyles.Left | AnchorStyles.Right,
        };
        _prgUpdate = new ProgressBar
        {
            Location = new Point(12, 136), Size = new Size(1072, 18), Visible = false,
            Anchor = AnchorStyles.Top | AnchorStyles.Left | AnchorStyles.Right,
        };
        var hint = new Label
        {
            Text = "Архив скачивается с GitHub, проверяется по SHA-256 из SHA256SUMS.txt и устанавливается после перезапуска приложения. " +
                   "Настройки, профили и история «Подбора» в %LOCALAPPDATA%\\ShadowLink сохраняются.",
            Location = new Point(12, 162), Size = new Size(1072, 32),
            ForeColor = Color.FromArgb(90, 96, 108),
            Anchor = AnchorStyles.Top | AnchorStyles.Left | AnchorStyles.Right,
        };
        top.Controls.AddRange(new Control[]
        {
            lblVersion, _chkAutoUpdate, _btnCheckUpdates, _lblUpdateStatus, _prgUpdate, hint,
        });

        _txtUpdateLog = new TextBox
        {
            Dock = DockStyle.Fill, Multiline = true, ReadOnly = true, ScrollBars = ScrollBars.Both,
            WordWrap = false, Font = new Font("Consolas", 9f), BackColor = Color.White,
            BorderStyle = BorderStyle.FixedSingle,
        };
        root.Controls.Add(top, 0, 0);
        root.Controls.Add(_txtUpdateLog, 0, 1);
        page.Controls.Add(root);
        return page;
    }

    private void SetUpdateStatus(string text, Color color)
    {
        if (_lblUpdateStatus == null || _lblUpdateStatus.IsDisposed) return;
        _lblUpdateStatus.Text = text;
        _lblUpdateStatus.ForeColor = color;
    }

    private void AppendUpdateLog(string message)
    {
        if (_txtUpdateLog == null || _txtUpdateLog.IsDisposed) return;
        string line = $"[{DateTime.Now:HH:mm:ss}] {message}{Environment.NewLine}";
        if (_txtUpdateLog.TextLength > 200_000)
        {
            _txtUpdateLog.Select(0, 40_000);
            _txtUpdateLog.SelectedText = "";
        }
        _txtUpdateLog.AppendText(line);
        _txtUpdateLog.SelectionStart = _txtUpdateLog.TextLength;
        _txtUpdateLog.ScrollToCaret();
    }

    private async Task CheckForWindowsUpdateAsync(bool manual)
    {
        if (_updateCheckBusy) return;
        _updateCheckBusy = true;
        if (_btnCheckUpdates != null && !_btnCheckUpdates.IsDisposed) _btnCheckUpdates.Enabled = false;
        if (_prgUpdate != null && !_prgUpdate.IsDisposed) _prgUpdate.Visible = false;
        SetUpdateStatus("Проверка обновлений…", Color.FromArgb(180, 83, 9));
        AppendUpdateLog("Проверка обновлений на GitHub…");
        try
        {
            WindowsUpdateInfo? info;
            try
            {
                info = await WindowsUpdater.CheckAsync(CancellationToken.None);
            }
            catch (Exception ex)
            {
                SetUpdateStatus("Ошибка проверки: " + ex.Message, Color.FromArgb(185, 28, 28));
                AppendUpdateLog("Ошибка проверки: " + ex.Message);
                if (manual && !IsDisposed)
                    MessageBox.Show(this, ex.Message, "Обновление", MessageBoxButtons.OK, MessageBoxIcon.Warning);
                return;
            }
            if (info == null)
            {
                SetUpdateStatus($"Установлена последняя версия ({WindowsUpdater.CurrentVersion}).", Color.FromArgb(21, 128, 61));
                AppendUpdateLog($"Обновлений нет: установлена последняя версия {WindowsUpdater.CurrentVersion}.");
                if (manual && !IsDisposed)
                    MessageBox.Show(this,
                        $"Установлена последняя версия Shadow Link для Windows ({WindowsUpdater.CurrentVersion}).",
                        "Обновление", MessageBoxButtons.OK, MessageBoxIcon.Information);
                return;
            }

            AppendUpdateLog($"Найдено обновление v{info.Version} (установлена {WindowsUpdater.CurrentVersion}), файл {info.AssetName}.");
            WindowsUpdateStage stage;
            if (WindowsUpdater.IsStagedValid(info.Version))
            {
                stage = WindowsUpdater.GetStage(info.Version);
                SetUpdateStatus($"Обновление v{info.Version} уже скачано и проверено.", Color.FromArgb(21, 128, 61));
                AppendUpdateLog($"Использую ранее скачанное и проверенное обновление v{info.Version}.");
            }
            else
            {
                var downloadAnswer = MessageBox.Show(this,
                    $"Доступно обновление Shadow Link для Windows: v{info.Version} (установлена {WindowsUpdater.CurrentVersion}).\n\n" +
                    $"Скачать {info.AssetName} с GitHub и установить?",
                    "Обновление", MessageBoxButtons.YesNo, MessageBoxIcon.Question);
                if (downloadAnswer != DialogResult.Yes)
                {
                    SetUpdateStatus("Обновление отложено.", Color.FromArgb(90, 96, 108));
                    AppendUpdateLog($"Скачивание v{info.Version} отложено пользователем.");
                    return;
                }
                if (_prgUpdate != null && !_prgUpdate.IsDisposed)
                {
                    _prgUpdate.Value = 0;
                    _prgUpdate.Visible = true;
                }
                SetUpdateStatus($"Скачивание v{info.Version}… 0%", Color.FromArgb(180, 83, 9));
                var progress = new Progress<int>(p => BeginInvokeSafe(() =>
                {
                    if (_prgUpdate == null || _prgUpdate.IsDisposed) return;
                    int v = Math.Clamp(p, 0, 100);
                    _prgUpdate.Value = v;
                    _lblUpdateStatus!.Text = $"Скачивание v{info.Version}… {v}%";
                }));
                try
                {
                    stage = await WindowsUpdater.StageAsync(info, progress, CancellationToken.None);
                }
                catch (Exception ex)
                {
                    if (_prgUpdate != null && !_prgUpdate.IsDisposed) _prgUpdate.Visible = false;
                    SetUpdateStatus("Ошибка загрузки: " + ex.Message, Color.FromArgb(185, 28, 28));
                    AppendUpdateLog("Ошибка загрузки: " + ex.Message);
                    if (manual && !IsDisposed)
                        MessageBox.Show(this, ex.Message, "Обновление", MessageBoxButtons.OK, MessageBoxIcon.Warning);
                    return;
                }
                AppendUpdateLog($"Обновление v{stage.Version} скачано, SHA-256 и версия ShadowLink.exe проверены.");
            }
            if (_prgUpdate != null && !_prgUpdate.IsDisposed) _prgUpdate.Visible = false;
            SetUpdateStatus($"Обновление v{stage.Version} готово к установке.", Color.FromArgb(21, 128, 61));

            var installAnswer = MessageBox.Show(this,
                $"Обновление v{stage.Version} скачано и проверено (SHA-256).\n\n" +
                "Установить сейчас? Приложение закроется, заменит файлы и перезапустится.",
                "Обновление", MessageBoxButtons.YesNo, MessageBoxIcon.Question);
            if (installAnswer != DialogResult.Yes)
            {
                SetUpdateStatus($"Обновление v{stage.Version} скачано; можно установить позже.", Color.FromArgb(90, 96, 108));
                AppendUpdateLog("Установка отложена пользователем — обновление останется на диске.");
                return;
            }
            if (!WindowsUpdater.LaunchApplyScript(stage, out string error))
            {
                SetUpdateStatus("Не удалось запустить установку: " + error, Color.FromArgb(185, 28, 28));
                AppendUpdateLog("Ошибка запуска установки: " + error);
                if (!IsDisposed)
                    MessageBox.Show(this, error, "Обновление", MessageBoxButtons.OK, MessageBoxIcon.Error);
                return;
            }
            AppendUpdateLog($"Запущен помощник обновления; приложение закрывается для установки v{stage.Version}.");
            try { _settings.Save(); } catch { }
            Close();
        }
        finally
        {
            _updateCheckBusy = false;
            if (_btnCheckUpdates != null && !_btnCheckUpdates.IsDisposed) _btnCheckUpdates.Enabled = true;
            if (_prgUpdate != null && !_prgUpdate.IsDisposed) _prgUpdate.Visible = false;
        }
    }

    // ============================ SETTINGS / UI ============================

    private void LoadSettingsIntoUi()
    {
        _loadingUi = true;
        try
        {
            _numSocksPort.Value = Math.Clamp(_settings.SocksPort, 1024, 65535);
            _numHttpPort.Value = Math.Clamp(_settings.HttpPort, 1024, 65535);
            _chkSystemProxy.Checked = _settings.SystemProxy;
            _chkDoh.Checked = _settings.UseDoh;
            _txtSni.Text = _settings.Sni;
            foreach (var kv in _packChecks) kv.Value.Checked = _settings.SelectedPacks.Contains(kv.Key);
            foreach (var kv in _podborChecks) kv.Value.Checked = _settings.PodborPacks.Contains(kv.Key);
            _chkPodborGgc.Checked = _settings.PodborDynamicGgc;
            _chkAutopilot.Checked = _settings.AutopilotEnabled;
            _numLinkNetPort.Value = Math.Clamp(_settings.LinkNetPort, 1024, 65535);
            _chkDomainProfiles.Checked = _settings.DomainProfilesEnabled;
            PopulateDomainProfilesGrid();
            _chkAutoUpdate.Checked = _settings.AutoUpdateEnabled;
            SetLinkNetMode(_settings.LinkNetMode);
            _chkLinkNetVideo.Checked = _settings.LinkNetVideoRouting;
            if (_cmbWinDivertPreset.Items.Count > 0)
            {
                int wdIdx = _winDivertPresets.FindIndex(p =>
                    p.Id.Equals(_settings.WinDivertPresetId, StringComparison.OrdinalIgnoreCase));
                _cmbWinDivertPreset.SelectedIndex = wdIdx >= 0 ? wdIdx : 0;
            }

            for (int i = 0; i < _clSiteLists.Items.Count && i < StrategyPacks.SiteLists.Length; i++)
            {
                _clSiteLists.SetItemChecked(i, _settings.SelectedSiteLists.Contains(StrategyPacks.SiteLists[i].Id));
            }
        }
        finally
        {
            _loadingUi = false;
        }
        RefreshStrategyList(_settings.SelectedCommand);
    }

    private void CollectSettingsFromUi()
    {
        _settings.SocksPort = (int)_numSocksPort.Value;
        _settings.HttpPort = (int)_numHttpPort.Value;
        _settings.SystemProxy = _chkSystemProxy.Checked;
        _settings.UseDoh = _chkDoh.Checked;
        _settings.Sni = string.IsNullOrWhiteSpace(_txtSni.Text) ? "www.google.com" : _txtSni.Text.Trim();
        _settings.SelectedPacks = _packChecks.Where(kv => kv.Value.Checked).Select(kv => kv.Key).ToList();
        _settings.PodborPacks = _podborChecks.Where(kv => kv.Value.Checked).Select(kv => kv.Key).ToList();
        _settings.PodborDynamicGgc = _chkPodborGgc.Checked;
        _settings.AutopilotEnabled = _chkAutopilot.Checked;
        _settings.LinkNetPort = (int)_numLinkNetPort.Value;
        _settings.LinkNetMode = GetLinkNetMode();
        _settings.LinkNetVideoRouting = _chkLinkNetVideo.Checked;
        var linkNetNode = GetSelectedLinkNetNode();
        if (linkNetNode != null) _settings.LinkNetNodeName = linkNetNode.Name;
        var wdPreset = GetSelectedWinDivertPreset();
        if (wdPreset != null) _settings.WinDivertPresetId = wdPreset.Id;
        _settings.AutoUpdateEnabled = _chkAutoUpdate.Checked;
        _settings.DomainProfilesEnabled = _chkDomainProfiles.Checked;
        _settings.SelectedSiteLists = new List<string>();
        for (int i = 0; i < _clSiteLists.Items.Count && i < StrategyPacks.SiteLists.Length; i++)
        {
            if (_clSiteLists.GetItemChecked(i))
                _settings.SelectedSiteLists.Add(StrategyPacks.SiteLists[i].Id);
        }
        if (_txtCommand != null && !string.IsNullOrWhiteSpace(_txtCommand.Text))
            _settings.SelectedCommand = _txtCommand.Text;
    }

    private void OnPackFilterChanged()
    {
        if (_loadingUi) return;
        RefreshStrategyList();
    }

    private void RefreshStrategyList(string? preferredCommand = null)
    {
        if (_lvStrategies == null || _txtCommand == null) return;
        var txtCommand = _txtCommand;
        var packs = _packChecks.Where(kv => kv.Value.Checked).Select(kv => kv.Key).ToList();
        var entries = StrategyLibrary.LoadPacks(packs);
        string keepText = preferredCommand ?? txtCommand.Text;
        _lvStrategies.BeginUpdate();
        _lvStrategies.Items.Clear();
        _selectedEntry = null;
        foreach (var e in entries)
        {
            var item = new ListViewItem(e.DisplayNumber) { Tag = e };
            item.SubItems.Add(e.PackTitle);
            item.SubItems.Add(e.Command);
            _lvStrategies.Items.Add(item);
        }
        _lvStrategies.EndUpdate();

        if (entries.Count == 0)
        {
            txtCommand.Text = preferredCommand ?? _settings.SelectedCommand;
            AppendLog("Фильтр наборов пуст — отметьте хотя бы один набор стратегий.");
            return;
        }

        ListViewItem? match = null;
        if (!string.IsNullOrEmpty(keepText))
        {
            foreach (ListViewItem item in _lvStrategies.Items)
            {
                if (item.Tag is StrategyEntry e && e.Command == keepText)
                {
                    match = item;
                    break;
                }
            }
        }
        if (match == null && !string.IsNullOrWhiteSpace(preferredCommand))
        {
            // например, после подбора выбрана конкретная стратегия
            match = _lvStrategies.Items.Cast<ListViewItem>()
                .FirstOrDefault(i => i.Tag is StrategyEntry e && e.Command == preferredCommand);
        }
        if (match == null && preferredCommand == null && !string.IsNullOrWhiteSpace(keepText))
        {
            txtCommand.Text = keepText;
            return;
        }
        if (match == null) match = _lvStrategies.Items[0];
        match.Selected = true;
        match.EnsureVisible();
        _lvStrategies.Select();
        _selectedEntry = match.Tag as StrategyEntry;
        txtCommand.Text = _selectedEntry?.Command ?? keepText;
    }

    // ============================ START / STOP DPI ============================

    private bool ValidatePorts(out int socksPort, out int httpPort)
    {
        socksPort = (int)_numSocksPort.Value;
        httpPort = (int)_numHttpPort.Value;
        if (socksPort == httpPort)
        {
            MessageBox.Show(this, "SOCKS-порт и HTTP-порт должны различаться.", "Shadow Link",
                MessageBoxButtons.OK, MessageBoxIcon.Warning);
            return false;
        }
        if (_linkNet.IsRunning && (socksPort == _linkNet.Port || httpPort == _linkNet.Port))
        {
            MessageBox.Show(this, $"Порты DPI не должны совпадать с портом запущенного Link NET ({_linkNet.Port}).",
                "Shadow Link", MessageBoxButtons.OK, MessageBoxIcon.Warning);
            return false;
        }
        return true;
    }

    private List<string> GetSelectedHosts()
    {
        var hosts = new List<string>();
        for (int i = 0; i < _clSiteLists.Items.Count && i < StrategyPacks.SiteLists.Length; i++)
        {
            if (!_clSiteLists.GetItemChecked(i)) continue;
            hosts.AddRange(StrategyLibrary.LoadSiteList(StrategyPacks.SiteLists[i].Id));
        }
        hosts.Add("redirector.googlevideo.com");
        return hosts.Select(StrategyLibrary.ExtractSiteHost)
            .Where(h => h.Length > 0 && !DohResolver.IsIpLiteral(h))
            .Distinct(StringComparer.OrdinalIgnoreCase)
            .ToList();
    }

    private async Task StartDpiAsync()
    {
        if (_running) return;
        if (!ValidatePorts(out int socksPort, out int httpPort)) return;
        if (_winDivert.GetState().Running)
        {
            MessageBox.Show(this, "Сначала остановите WinDivert на вкладке «WinDivert · весь ПК».",
                "Shadow Link", MessageBoxButtons.OK, MessageBoxIcon.Warning);
            return;
        }
        if (_linkNet.IsRunning && _linkNet.TunMode && _linkNet.TunAllTraffic)
        {
            MessageBox.Show(this, "Link NET работает в режиме TUN «весь трафик» — сначала остановите его или выберите режим «только YouTube».",
                "Shadow Link", MessageBoxButtons.OK, MessageBoxIcon.Warning);
            return;
        }
        if (string.IsNullOrWhiteSpace(_txtCommand.Text))
        {
            MessageBox.Show(this, "Выберите стратегию или введите команду.", "Shadow Link",
                MessageBoxButtons.OK, MessageBoxIcon.Information);
            return;
        }
        CollectSettingsFromUi();
        _settings.Save();

        _btnStart.Enabled = false;
        _operationCts?.Dispose();
        _operationCts = new CancellationTokenSource();
        var ct = _operationCts.Token;
        try
        {
            SetEngineControlsEnabled(false);
            _lblEngineStatus.Text = "Подготовка…";

            string? hostMapPath = null;
            if (_chkDoh.Checked)
            {
                // host-map используем всегда при включённом DoH: даже если списки не
                // дали ответов, мост сможет дописывать сюда DoH-IP динамических GGC-хостов.
                hostMapPath = AppPaths.HostMapPath;
                try
                {
                    var dir = Path.GetDirectoryName(hostMapPath);
                    if (!string.IsNullOrEmpty(dir)) Directory.CreateDirectory(dir);
                    if (!File.Exists(hostMapPath)) File.WriteAllText(hostMapPath, "");
                }
                catch { }

                var hosts = GetSelectedHosts();
                if (hosts.Count > 0)
                {
                    AppendLog($"DoH: резолвлю {hosts.Count} доменов…");
                    _lblEngineStatus.Text = $"DoH-резолв доменов (0/{hosts.Count})…";
                    var progress = new Progress<(int done, int total)>(p =>
                    {
                        if (!IsDisposed) _lblEngineStatus.Text = $"DoH-резолв доменов ({p.done}/{p.total})…";
                    });
                    var (resolved, total) = await DohResolver.BuildHostMapAsync(
                        hosts, AppPaths.HostMapPath, progress, null, true, ct);
                    AppendLog($"DoH: resolved {resolved}/{total} хостов; динамические *.googlevideo.com через мост — DoH.");
                }
            }

            int activeProfiles = _settings.DomainProfilesEnabled
                ? DomainProfiles.CountValid(_settings.DomainProfiles) : 0;
            string rawCommand = DomainProfiles.ComposeCommand(
                _txtCommand.Text, _settings.DomainProfilesEnabled, _settings.DomainProfiles);
            if (activeProfiles > 0)
                AppendLog($"Профили по доменам: активно {activeProfiles} (применяются при запуске DPI).");
            var expanded = StrategyLibrary.ExpandCommand(rawCommand, _settings.Sni);
            var args = StrategyLibrary.BuildEngineArgs(expanded, "127.0.0.1", socksPort, hostMapPath, addDebug: false);
            AppendLog("Запуск: ciadpi.exe " + string.Join(" ", args.Select(a => a.Any(char.IsWhiteSpace) ? "\"" + a + "\"" : a)));
            _lblEngineStatus.Text = "Запуск движка…";
            await _engine.StartAsync(AppPaths.EnginePath, args, AppPaths.BaseDir, AppPaths.DpiLogPath, socksPort, 8000, ct);

            _bridge = new HttpBridge(httpPort, socksPort, hostMapPath, _chkDoh.Checked, AppendLog,
                () => IsYouTubeViaLinkNetActive() ? _linkNet.Port : 0);
            try
            {
                _bridge.Start();
            }
            catch (Exception ex)
            {
                throw new InvalidOperationException(
                    $"Не удалось открыть HTTP-порт 127.0.0.1:{httpPort}: {ex.Message}", ex);
            }

            if (_settings.LinkNetVideoRouting && !_linkNet.IsRunning && GetLinkNetMode() == "proxy")
                await EnsureLinkNetForDpiAsync(ct);

            if (_chkSystemProxy.Checked)
            {
                var cur = SystemProxy.Capture();
                _settings.SavedProxyEnabled = cur.Enabled;
                _settings.SavedProxyServer = cur.Server;
                _settings.SavedProxyOverride = cur.Override;
                _settings.AppliedProxyServer = $"127.0.0.1:{httpPort}";
                _settings.CrashRestorePending = true;
                _settings.Save();
                try
                {
                    SystemProxy.Enable("127.0.0.1", httpPort);
                }
                catch (Exception ex)
                {
                    AppendLog("Системный прокси не включён: " + ex.Message);
                }
            }

            _running = true;
            _autopilotFails = 0;
            _autopilotLinkNetFails = 0;
            if (!_autopilotBusy) _autopilotFailedCommands.Clear();
            _autopilotNextUtc = DateTime.UtcNow.AddSeconds(25);
            _lblEngineStatus.Text = $"Работает · SOCKS 127.0.0.1:{socksPort} · HTTP 127.0.0.1:{httpPort}" +
                                    (_chkSystemProxy.Checked ? " · системный прокси вкл." : "");
            _lblEngineStatus.ForeColor = Color.FromArgb(21, 128, 61);
            AppendLog($"DPI запущен: SOCKS 127.0.0.1:{socksPort}, HTTP 127.0.0.1:{httpPort}" +
                      (_chkSystemProxy.Checked ? ", системный прокси Windows включён." : "."));
            RefreshDpiLog(force: true);
        }
        catch (OperationCanceledException)
        {
            AppendLog("Запуск отменён.");
            await StopDpiAsync(userInitiated: false);
        }
        catch (Exception ex)
        {
            AppendLog("Ошибка запуска: " + ex.Message);
            await StopDpiAsync(userInitiated: false);
            _lblEngineStatus.Text = "Ошибка запуска";
            _lblEngineStatus.ForeColor = Color.FromArgb(185, 28, 28);
            MessageBox.Show(this, ex.Message, "Не удалось запустить DPI", MessageBoxButtons.OK, MessageBoxIcon.Error);
        }
        finally
        {
            if (!_running)
            {
                _btnStart.Enabled = true;
                SetEngineControlsEnabled(true);
            }
            else
            {
                _btnStart.Enabled = false;
                _btnStop.Enabled = true;
            }
        }
    }

    private async Task StopDpiAsync(bool userInitiated)
    {
        if (!_running && _bridge == null && !_engine.IsRunning && !_settings.CrashRestorePending)
        {
            SetEngineControlsEnabled(true);
            _btnStart.Enabled = true;
            _btnStop.Enabled = false;
            return;
        }
        try { _operationCts?.Cancel(); } catch { }
        _btnStop.Enabled = false;
        if (_bridge != null)
        {
            var b = _bridge;
            _bridge = null;
            try { await b.DisposeAsync(); } catch { }
        }
        _engine.Stop();
        RestoreProxyIfNeeded();
        bool wasRunning = _running;
        _running = false;
        _lblEngineStatus.Text = "Остановлен";
        _lblEngineStatus.ForeColor = Color.FromArgb(90, 96, 108);
        SetEngineControlsEnabled(true);
        _btnStart.Enabled = true;
        _btnStop.Enabled = false;
        if (wasRunning || userInitiated)
        {
            AppendLog("DPI остановлен.");
        }
        RefreshDpiLog(force: true);
    }

    private void RestoreProxyIfNeeded()
    {
        if (!_settings.CrashRestorePending) return;
        try
        {
            SystemProxy.Restore(new SystemProxyState(
                _settings.SavedProxyEnabled, _settings.SavedProxyServer, _settings.SavedProxyOverride, false));
            AppendLog("Системный прокси Windows восстановлен.");
        }
        catch (Exception ex)
        {
            AppendLog("Не удалось восстановить системный прокси: " + ex.Message);
        }
        _settings.CrashRestorePending = false;
        _settings.AppliedProxyServer = "";
        _settings.Save();
    }

    private void TryRestoreProxyAfterCrash()
    {
        if (!_settings.CrashRestorePending) return;
        var cur = SystemProxy.Capture();
        if (string.Equals(cur.Server, _settings.AppliedProxyServer, StringComparison.OrdinalIgnoreCase))
        {
            RestoreProxyIfNeeded();
            AppendLog("Обнаружен незакрытый системный прокси от прошлого запуска — восстановлены прежние настройки.");
        }
        else
        {
            _settings.CrashRestorePending = false;
            _settings.Save();
        }
    }

    private void SetEngineControlsEnabled(bool enabled)
    {
        _numSocksPort.Enabled = enabled;
        _numHttpPort.Enabled = enabled;
        _chkSystemProxy.Enabled = enabled;
        _chkDoh.Enabled = enabled;
        _clSiteLists.Enabled = enabled;
        _txtSni.Enabled = enabled;
    }

    // ============================ PODBOR ============================

    private async Task StartPodborAsync()
    {
        if (_podborCts != null) return;
        var packs = _podborChecks.Where(kv => kv.Value.Checked).Select(kv => kv.Key).ToList();
        var entries = StrategyLibrary.LoadPacks(packs);
        if (entries.Count == 0)
        {
            MessageBox.Show(this, "Отметьте хотя бы один набор стратегий для подбора.", "Shadow Link",
                MessageBoxButtons.OK, MessageBoxIcon.Information);
            return;
        }
        CollectSettingsFromUi();
        _settings.Save();

        _gridPodbor.Rows.Clear();
        ClearPodborSort();
        _podborResults.Clear();
        ClearPodborHistory();
        UpdatePodborApplyButtons();
        _podborCts = new CancellationTokenSource();
        var ct = _podborCts.Token;
        SetPodborRunning(true);
        _podborProgress.Maximum = entries.Count;
        _podborProgress.Value = 0;
        _lblPodborStatus.Text = "Подготовка…";
        string sni = _settings.Sni;
        bool dynamicGgc = _chkPodborGgc.Checked;
        AppendLog($"Подбор: старт, стратегий {entries.Count} ({string.Join(", ", packs.Select(p => StrategyPacks.Titles[p]))}), SNI={sni}.");

        var progress = new Progress<(int done, int total)>(p =>
        {
            if (IsDisposed) return;
            _podborProgress.Maximum = Math.Max(1, p.total);
            _podborProgress.Value = Math.Min(p.done, _podborProgress.Maximum);
        });

        try
        {
            await Task.Run(() => PodborService.RunAsync(
                entries, sni, dynamicGgc, progress,
                (entry, text) => BeginInvokeSafe(() =>
                {
                    _lblPodborStatus.Text = text;
                }),
                result => BeginInvokeSafe(() => AddPodborResult(result)),
                msg => AppendLog(msg),
                ct), ct);
            if (!ct.IsCancellationRequested)
            {
                int fullPass = _podborResults.Count(r => r.VideoOk);
                int partialPass = _podborResults.Count(r => !r.VideoOk && r.HostsOk > 0);
                if (fullPass == 0 && partialPass > 0)
                {
                    _lblPodborStatus.Text = "Завершён: часть GGC-узлов недоступна";
                    AppendLog("Подбор: ни одна стратегия не проходит ВСЕ проверенные GGC-хосты. Значит, часть узлов YouTube " +
                              "(обычно rr*-sn-2oi5h5/aj5goc/u1i5h5) недоступна у провайдера — локальный DPI не может открыть " +
                              "заблокированный узел. Нажмите «Применить лучшую»: она охватывает максимум доступных узлов. " +
                              "Видео, назначенные на недоступные узлы, откроются только через VPN/прокси (смену IP-выхода).");
                }
                else
                {
                    _lblPodborStatus.Text = "Подбор завершён";
                }
                AppendLog("Подбор завершён: " + _podborResults.Count + " стратегий проверено" +
                          (partialPass > 0 ? $", частично проходят видео {partialPass}" : "") + ".");
            }
        }
        catch (OperationCanceledException)
        {
            _lblPodborStatus.Text = "Подбор остановлен";
            AppendLog("Подбор остановлен.");
        }
        catch (Exception ex)
        {
            _lblPodborStatus.Text = "Ошибка подбора";
            AppendLog("Ошибка подбора: " + ex.Message);
            if (!IsDisposed)
                MessageBox.Show(this, ex.Message, "Ошибка подбора", MessageBoxButtons.OK, MessageBoxIcon.Error);
        }
        finally
        {
            _podborCts?.Dispose();
            _podborCts = null;
            if (!IsDisposed) SetPodborRunning(false);
        }
    }

    private void SetPodborRunning(bool running)
    {
        _btnPodborStart.Enabled = !running;
        _btnPodborStop.Enabled = running;
        foreach (var cb in _podborChecks.Values) cb.Enabled = !running;
        _chkPodborGgc.Enabled = !running;
        UpdatePodborApplyButtons();
    }

    private void AddPodborResult(PodborResult r, bool persist = true)
    {
        if (IsDisposed) return;
        _podborResults.Add(r);
        string cmd = r.Entry.Command.Length > 220 ? r.Entry.Command[..220] + "…" : r.Entry.Command;
        int idx = _gridPodbor.Rows.Add(
            r.Entry.Index + 1,
            r.Entry.PackTitle,
            cmd,
            r.ApiOk ? "OK" : "—",
            r.YoutubeOk ? "OK" : "FAIL",
            r.HostsTested > 0 ? $"{r.HostsOk}/{r.HostsTested}" : "—",
            r.VideoKbps > 0 ? r.VideoKbps.ToString() : "",
            r.VideoBytes > 0 ? $"{r.VideoBytes / 1024} КБ" : "",
            r.Score > 0 ? r.Score.ToString() : "0",
            r.Detail);
        var row = _gridPodbor.Rows[idx];
        row.Tag = r;
        row.Cells["colDetail"].ToolTipText = r.Detail;
        row.Cells["colHosts"].ToolTipText = r.HostsTested > 0
            ? $"Прошло GGC-хостов: {r.HostsOk} из {r.HostsTested}" +
              (r.VideoOk ? " (все)" : "") +
              (r.HostsOk > 0 ? $"\nСтабильно (повтор + curl/другой ClientHello): {r.HostsStable} из {r.HostsOk}" : "")
            : "Видео не проверялось";
        if (_podborSortColumn != null) ApplyPodborSort();
        UpdatePodborApplyButtons();
        if (persist) SavePodborHistory();
    }

    private void SavePodborHistory()
    {
        try
        {
            AppPaths.EnsureDirectories();
            var items = _podborResults.Select(r => new PodborHistoryItem(
                r.Entry.PackId, r.Entry.PackTitle, r.Entry.Index, r.Entry.Command,
                r.ApiOk, r.YoutubeOk, r.VideoOk, r.HostsOk, r.HostsTested,
                r.VideoKbps, r.VideoBytes, r.Score, r.Detail, r.HostsStable)).ToList();
            var tmp = PodborHistoryPath + ".tmp";
            File.WriteAllText(tmp, JsonSerializer.Serialize(items, PodborHistoryJson), new UTF8Encoding(false));
            File.Move(tmp, PodborHistoryPath, overwrite: true);
        }
        catch { }
    }

    private void ClearPodborHistory()
    {
        try
        {
            if (File.Exists(PodborHistoryPath)) File.Delete(PodborHistoryPath);
        }
        catch { }
    }

    private void LoadPodborHistory()
    {
        try
        {
            string loadPath = PodborHistoryPath;
            if (!File.Exists(loadPath) && File.Exists(AppPaths.PodborHistoryBasePath))
                loadPath = AppPaths.PodborHistoryBasePath; // миграция старой общей истории
            if (!File.Exists(loadPath)) return;
            var items = JsonSerializer.Deserialize<List<PodborHistoryItem>>(
                File.ReadAllText(loadPath, Encoding.UTF8), PodborHistoryJson);
            if (items == null || items.Count == 0) return;
            foreach (var it in items)
            {
                if (string.IsNullOrWhiteSpace(it.Command)) continue;
                var entry = new StrategyEntry(it.PackId ?? "", it.PackTitle ?? "", it.Index, it.Command);
                long score = PodborService.ComputeScore(it.ApiOk, it.YoutubeOk, it.HostsOk, it.HostsTested,
                    it.VideoKbps, it.HostsStable);
                var result = new PodborResult(entry, it.ApiOk, it.YoutubeOk, it.VideoOk, it.HostsOk, it.HostsTested,
                    it.HostsStable, it.VideoKbps, it.VideoBytes, score, it.Detail ?? "");
                AddPodborResult(result, persist: false);
            }
            if (_podborResults.Count > 0)
            {
                // Пересохраняем историю (уже для текущей сети) с пересчитанными оценками.
                SavePodborHistory();
                _lblPodborStatus.Text = $"История подбора ({_networkLabel}): {_podborResults.Count} стратегий";
                UpdatePodborApplyButtons();
            }
        }
        catch { }
    }

    private void ClearPodborSort()
    {
        _podborSortColumn = null;
        _podborSortAscending = true;
        foreach (DataGridViewColumn c in _gridPodbor.Columns)
            c.HeaderCell.SortGlyphDirection = SortOrder.None;
    }

    private void OnPodborColumnHeaderClick(object? sender, DataGridViewCellMouseEventArgs e)
    {
        if (e.ColumnIndex < 0 || e.ColumnIndex >= _gridPodbor.Columns.Count) return;
        var col = _gridPodbor.Columns[e.ColumnIndex];
        if (col.Name == _podborSortColumn)
        {
            _podborSortAscending = !_podborSortAscending;
        }
        else
        {
            _podborSortColumn = col.Name;
            // Числа, оценка и OK/FAIL по умолчанию — по убыванию (лучшие сверху).
            _podborSortAscending = col.Name is not ("colScore" or "colSpeed" or "colBytes" or "colNum" or "colApi" or "colYt" or "colHosts");
        }
        ApplyPodborSort();
    }

    private void ApplyPodborSort()
    {
        if (_podborSortColumn == null) return;
        foreach (DataGridViewColumn c in _gridPodbor.Columns)
        {
            c.HeaderCell.SortGlyphDirection = c.Name == _podborSortColumn
                ? (_podborSortAscending ? SortOrder.Ascending : SortOrder.Descending)
                : SortOrder.None;
        }
        _gridPodbor.Sort(new PodborRowComparer(_podborSortColumn, _podborSortAscending));
    }

    private sealed class PodborRowComparer : System.Collections.IComparer
    {
        private readonly string _column;
        private readonly bool _ascending;

        public PodborRowComparer(string column, bool ascending)
        {
            _column = column;
            _ascending = ascending;
        }

        public int Compare(object? x, object? y)
        {
            var a = (x as DataGridViewRow)?.Tag as PodborResult;
            var b = (y as DataGridViewRow)?.Tag as PodborResult;
            int cmp;
            if (a == null && b == null) cmp = 0;
            else if (a == null) cmp = -1;
            else if (b == null) cmp = 1;
            else
            {
                cmp = _column switch
                {
                    "colNum" => a.Entry.Index.CompareTo(b.Entry.Index),
                    "colPack" => string.Compare(a.Entry.PackTitle, b.Entry.PackTitle, StringComparison.CurrentCulture),
                    "colCmd" => string.Compare(a.Entry.Command, b.Entry.Command, StringComparison.CurrentCulture),
                    "colApi" => a.ApiOk.CompareTo(b.ApiOk),
                    "colYt" => a.YoutubeOk.CompareTo(b.YoutubeOk),
                    "colHosts" => (a.HostsTested == 0 ? -1.0 : (double)a.HostsOk / a.HostsTested)
                        .CompareTo(b.HostsTested == 0 ? -1.0 : (double)b.HostsOk / b.HostsTested),
                    "colSpeed" => a.VideoKbps.CompareTo(b.VideoKbps),
                    "colBytes" => a.VideoBytes.CompareTo(b.VideoBytes),
                    "colScore" => a.Score.CompareTo(b.Score),
                    "colDetail" => string.Compare(a.Detail, b.Detail, StringComparison.CurrentCulture),
                    _ => 0,
                };
            }
            return _ascending ? cmp : -cmp;
        }
    }

    private void UpdatePodborApplyButtons()
    {
        if (_btnPodborApplyBest == null) return;
        _btnPodborApplyBest.Enabled = _podborCts == null && _podborResults.Count > 0;
        _btnPodborApplySelected.Enabled = _podborCts == null && _gridPodbor.SelectedRows.Count > 0;
    }

    private void ApplyPodborResult(PodborResult r)
    {
        if (_running)
        {
            MessageBox.Show(this, "Сначала остановите DPI, затем применяйте выбранную стратегию.", "Shadow Link",
                MessageBoxButtons.OK, MessageBoxIcon.Information);
            return;
        }
        _loadingUi = true;
        try
        {
            if (_packChecks.TryGetValue(r.Entry.PackId, out var cb) && !cb.Checked) cb.Checked = true;
        }
        finally { _loadingUi = false; }
        RefreshStrategyList(r.Entry.Command);
        _txtCommand.Text = r.Entry.Command;
        _settings.SelectedCommand = r.Entry.Command;
        CollectSettingsFromUi();
        _settings.Save();
        _tabs.SelectedIndex = 0;
        AppendLog($"Применена стратегия из подбора: {r.Entry.PackTitle} #{r.Entry.Index + 1} " +
                  $"(API {(r.ApiOk ? "OK" : "fail")}, хосты {r.HostsOk}/{r.HostsTested}, видео {r.VideoKbps} КБ/с).");
        if (r.HostsTested > 0 && !r.VideoOk)
            AppendLog($"Внимание: стратегия {r.Entry.PackTitle} #{r.Entry.Index + 1} проходит {r.HostsOk}/{r.HostsTested} GGC-хостов. " +
                      "Видео на недоступных узлах не откроются — нужен VPN/прокси (смена IP-выхода) или другой ролик.");
    }

    // ============================ АВТОПИЛОТ / КАТАЛОГ ============================

    private async Task RefreshCatalogOnStartupAsync()
    {
        try
        {
            var res = await StrategyCatalog.RefreshIfStaleAsync(
                m => BeginInvokeSafe(() => AppendLog(m)), CancellationToken.None);
            if (res.Updated && !IsDisposed && _packChecks.TryGetValue(StrategyPacks.Catalog, out var cb) && cb.Checked)
            {
                try { RefreshStrategyList(_selectedEntry?.Command ?? _txtCommand.Text); } catch { }
            }
        }
        catch (Exception ex)
        {
            AppendLog("Каталог стратегий: " + ex.Message);
        }
    }

    private async Task AutopilotTickAsync()
    {
        if (!_running || !_settings.AutopilotEnabled || _autopilotBusy) return;
        if (DateTime.UtcNow < _autopilotNextUtc) return;
        if (_operationCts == null || _operationCts.IsCancellationRequested) return;
        var ct = _operationCts.Token;
        _autopilotBusy = true;
        try
        {
            int socksPort = (int)_numSocksPort.Value;
            CanaryProbeResult dpi;
            try
            {
                dpi = await Task.Run(() => PodborService.CanaryProbeAsync(socksPort, ct), ct);
            }
            catch (OperationCanceledException) { return; }
            catch (Exception ex)
            {
                dpi = new CanaryProbeResult(false, false, false, 0, ex.Message);
            }
            if (!_running) return;

            if (dpi.Ok)
            {
                _autopilotFails = 0;
                _autopilotFailedCommands.Clear();
                if (DateTime.UtcNow - _autopilotLastOkLogUtc > TimeSpan.FromMinutes(9))
                {
                    _autopilotLastOkLogUtc = DateTime.UtcNow;
                    AppendLog($"Автопилот: стратегия работает ({dpi.Detail}).");
                }
            }
            else
            {
                _autopilotFails++;
                AppendLog($"Автопилот: сбой проверки DPI ({_autopilotFails}/2): {dpi.Detail}");
            }

            bool linkNetActive = IsYouTubeViaLinkNetActive();
            if (linkNetActive)
            {
                LinkNetProbeResult ln;
                try
                {
                    int lnPort = _linkNet.Port;
                    ln = await Task.Run(() => LinkNetProbe.TestOnPortAsync(lnPort, ct), ct);
                }
                catch (OperationCanceledException) { return; }
                catch (Exception ex)
                {
                    ln = new LinkNetProbeResult(false, false, false, 0, "", "", ex.Message);
                }
                if (!_running) return;
                if (ln.Ok)
                {
                    _autopilotLinkNetFails = 0;
                }
                else
                {
                    _autopilotLinkNetFails++;
                    AppendLog($"Автопилот: Link NET не прошёл проверку ({_autopilotLinkNetFails}/2): {ln.Detail}");
                    if (_autopilotLinkNetFails >= 2 && _linkNet.IsRunning)
                    {
                        _autopilotLinkNetFails = 0;
                        await RestartLinkNetByAutopilotAsync();
                        if (!_running) return;
                    }
                }
            }
            else
            {
                _autopilotLinkNetFails = 0;
            }

            bool switched = false;
            if (_autopilotFails >= 2 && _running)
            {
                switched = await AutopilotSwitchStrategyAsync();
                if (switched) _autopilotFails = 0;
                else _autopilotNextUtc = DateTime.UtcNow.AddSeconds(120);
            }
            if (!switched)
                _autopilotNextUtc = DateTime.UtcNow.AddSeconds(_autopilotFails > 0 ? 35 : 180);
        }
        finally
        {
            _autopilotBusy = false;
        }
    }

    private async Task<bool> AutopilotSwitchStrategyAsync()
    {
        if (_podborResults.Count == 0)
        {
            AppendLog("Автопилот: история «Подбора» пуста — нечего переключать. Запустите «Подбор стратегий».");
            return false;
        }
        string current = (_selectedEntry?.Command ?? _txtCommand.Text).Trim();
        var candidates = _podborResults
            .Where(r => r.HostsOk > 0 &&
                        !_autopilotFailedCommands.Contains(r.Entry.Command) &&
                        !r.Entry.Command.Trim().Equals(current, StringComparison.OrdinalIgnoreCase))
            .OrderByDescending(r => r.Score)
            .ThenByDescending(r => r.VideoKbps)
            .ToList();
        if (candidates.Count == 0)
        {
            AppendLog("Автопилот: подходящих альтернатив в истории «Подбора» нет. Запустите «Подбор» заново.");
            return false;
        }
        var next = candidates[0];
        if (current.Length > 0) _autopilotFailedCommands.Add(current);
        string cmd = next.Entry.Command.Length > 90 ? next.Entry.Command[..90] + "…" : next.Entry.Command;
        AppendLog($"Автопилот: переключаю стратегию на {next.Entry.PackTitle} #{next.Entry.Index + 1} " +
                  $"(хосты {next.HostsOk}/{next.HostsTested}, оценка {next.Score}): {cmd}");
        try
        {
            await StopDpiAsync(userInitiated: false);
            ApplyStrategyToUi(next.Entry);
            await StartDpiAsync();
            _autopilotNextUtc = DateTime.UtcNow.AddSeconds(35);
            return _running;
        }
        catch (Exception ex)
        {
            AppendLog("Автопилот: ошибка переключения: " + ex.Message);
            return false;
        }
    }

    private void ApplyStrategyToUi(StrategyEntry entry)
    {
        _loadingUi = true;
        try
        {
            if (_packChecks.TryGetValue(entry.PackId, out var cb) && !cb.Checked) cb.Checked = true;
        }
        finally { _loadingUi = false; }
        RefreshStrategyList(entry.Command);
        _txtCommand.Text = entry.Command;
        _settings.SelectedCommand = entry.Command;
        CollectSettingsFromUi();
        _settings.Save();
    }

    private async Task RestartLinkNetByAutopilotAsync()
    {
        try
        {
            AppendLog("Автопилот: переподбираю узел Link NET…");
            string mode = _linkNet.TunMode ? (_linkNet.TunAllTraffic ? "tun-all" : "tun-youtube") : "proxy";
            _linkNet.Stop();
            _linkNetProbeSummary = "";
            var node = await RunAutoPickLinkNetNodeAsync(forStart: true, maxBatches: 6, stopAfterFirstOkBatch: true);
            if (node == null)
            {
                AppendLog("Автопилот: рабочий узел Link NET не найден.");
                return;
            }
            int port = Math.Clamp(_settings.LinkNetPort, 1024, 65535);
            bool ok = await StartLinkNetCoreAsync(node, port, showError: false, fromDpiStart: true,
                modeOverride: mode);
            if (ok) AppendLog($"Автопилот: Link NET перезапущен на узле {node.Name}.");
            else AppendLog("Автопилот: не удалось перезапустить Link NET.");
        }
        catch (Exception ex)
        {
            AppendLog("Автопилот: ошибка переподбора узла Link NET: " + ex.Message);
        }
    }

    // ============================ LOGS / HELPERS ============================

    private void AppendLog(string message)
    {
        if (IsDisposed) return;
        if (InvokeRequired)
        {
            try { BeginInvoke(new Action<string>(AppendLog), message); } catch { }
            return;
        }
        if (_txtLog.IsDisposed) return;
        string line = $"[{DateTime.Now:HH:mm:ss}] {message}{Environment.NewLine}";
        if (_txtLog.TextLength > 500_000)
        {
            _txtLog.Select(0, 120_000);
            _txtLog.SelectedText = "";
        }
        _txtLog.AppendText(line);
        _txtLog.SelectionStart = _txtLog.TextLength;
        _txtLog.ScrollToCaret();
    }

    private void RefreshDpiLog(bool force)
    {
        if (_txtDpiLog == null || _txtDpiLog.IsDisposed) return;
        try
        {
            if (!File.Exists(AppPaths.DpiLogPath))
            {
                if (force || _lastDpiLogText.Length > 0)
                {
                    _lastDpiLogText = "";
                    _txtDpiLog.Clear();
                    _txtDpiLog.AppendText("Файл логов DPI ещё не создан. Он появится после запуска DPI.\r\n");
                }
                return;
            }
            string text = ReadTail(AppPaths.DpiLogPath, 256 * 1024);
            if (!force && text == _lastDpiLogText) return;
            _lastDpiLogText = text;
            bool atEnd = _txtDpiLog.SelectionStart >= Math.Max(0, _txtDpiLog.TextLength - 8);
            _txtDpiLog.SuspendLayout();
            _txtDpiLog.Text = text;
            if (atEnd)
            {
                _txtDpiLog.SelectionStart = _txtDpiLog.TextLength;
                _txtDpiLog.ScrollToCaret();
            }
            _txtDpiLog.ResumeLayout();
        }
        catch { }
    }

    private static string ReadTail(string path, int maxBytes)
    {
        using var fs = new FileStream(path, FileMode.Open, FileAccess.Read, FileShare.ReadWrite | FileShare.Delete);
        if (fs.Length > maxBytes)
        {
            fs.Seek(-maxBytes, SeekOrigin.End);
        }
        using var reader = new StreamReader(fs, Encoding.UTF8, detectEncodingFromByteOrderMarks: true);
        return reader.ReadToEnd();
    }

    private void CopyText(RichTextBox box)
    {
        try
        {
            string text = box.SelectionLength > 0 ? box.SelectedText : box.Text;
            if (!string.IsNullOrEmpty(text)) Clipboard.SetText(text);
        }
        catch { }
    }

    private void OpenExternal(string target)
    {
        try
        {
            Process.Start(new ProcessStartInfo(target) { UseShellExecute = true });
        }
        catch (Exception ex)
        {
            AppendLog("Не удалось открыть: " + ex.Message);
        }
    }

    private void BeginInvokeSafe(Action action)
    {
        if (IsDisposed) return;
        try { BeginInvoke(action); } catch { }
    }

    private void MainForm_FormClosing(object? sender, FormClosingEventArgs e)
    {
        try { _podborCts?.Cancel(); } catch { }
        try { _operationCts?.Cancel(); } catch { }
        try { _linkNetTestCts?.Cancel(); } catch { }
        try { _linkNetPickCts?.Cancel(); } catch { }
        try { _engine.Stop(); } catch { }
        try { _bridge?.DisposeAsync().AsTask().Wait(1500); } catch { }
        try { _linkNet.Stop(); } catch { }
        try { RestoreProxyIfNeeded(); } catch { }
        try
        {
            CollectSettingsFromUi();
            _settings.Save();
        }
        catch { }
        _dpiLogTimer?.Stop();
        _autopilotTimer?.Stop();
        _winDivertTimer?.Stop();
        try { _winDivert.RequestStop(); } catch { }
    }
}
