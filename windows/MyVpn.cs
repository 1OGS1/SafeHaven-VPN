using System;
using System.Collections.Generic;
using System.Diagnostics;
using System.Drawing;
using System.IO;
using System.IO.Compression;
using System.Linq;
using System.Net;
using System.Net.Http;
using System.Net.Http.Headers;
using System.Net.NetworkInformation;
using System.Runtime.InteropServices;
using System.Security.Cryptography;
using System.Security.Principal;
using System.Text;
using System.Threading.Tasks;
using System.Web.Script.Serialization;
using System.Windows.Forms;

using JsonMap = System.Collections.Generic.Dictionary<string, object>;

[assembly: System.Reflection.AssemblyTitle("SafeHaven VPN")]
[assembly: System.Reflection.AssemblyProduct("SafeHaven VPN")]
[assembly: System.Reflection.AssemblyDescription("SafeHaven VPN for Windows")]
[assembly: System.Reflection.AssemblyFileVersion("0.16.0.0")]

static class Program
{
    [STAThread]
    static void Main()
    {
        ServicePointManager.SecurityProtocol = SecurityProtocolType.Tls12;
        Application.EnableVisualStyles();
        Application.SetCompatibleTextRenderingDefault(false);
        Application.Run(new VpnWindow());
    }
}

sealed class VpnWindow : Form
{
    static readonly Color Ocean = Color.FromArgb(17, 54, 57);
    static readonly Color Turquoise = Color.FromArgb(45, 212, 191);
    static readonly Color Pale = Color.FromArgb(230, 247, 245);
    static readonly Color Border = Color.FromArgb(164, 211, 205);

    readonly TextBox api = new TextBox { Width = 410 };
    readonly TextBox email = new TextBox { Width = 275 };
    readonly TextBox code = new TextBox { Width = 110, MaxLength = 6 };
    readonly Button send = MakeButton("Отправить код");
    readonly Button signIn = MakeButton("Войти");
    readonly Button signOut = MakeButton("Выйти");
    readonly Button add = MakeButton("Добавить .exe");
    readonly Button remove = MakeButton("Удалить");
    readonly Button connect = MakeButton("Подключить");
    readonly ComboBox mode = new ComboBox { Width = 410, DropDownStyle = ComboBoxStyle.DropDownList };
    readonly ListBox apps = new ListBox { Width = 410, Height = 104 };
    readonly Label status = new Label { AutoSize = true, MaximumSize = new Size(410, 0) };
    readonly Label remaining = new Label { AutoSize = true, MaximumSize = new Size(410, 0) };
    readonly Timer poll = new Timer { Interval = 15000 };
    readonly string folder = Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.LocalApplicationData), "MyVpn");
    readonly HttpClient http = new HttpClient(new HttpClientHandler { AllowAutoRedirect = false }) { Timeout = TimeSpan.FromSeconds(18) };
    readonly JavaScriptSerializer json = new JavaScriptSerializer();
    string token, accountApi, runningPeriod;
    Process core;
    KillOnCloseJob job;
    bool busy, closing;

    public VpnWindow()
    {
        Text = "SafeHaven VPN";
        Icon = System.Drawing.Icon.ExtractAssociatedIcon(Application.ExecutablePath);
        StartPosition = FormStartPosition.CenterScreen;
        ClientSize = new Size(490, 635);
        MinimumSize = new Size(506, 620);
        Font = new Font("Segoe UI", 10);
        AutoScaleMode = AutoScaleMode.Dpi;
        BackColor = Color.FromArgb(248, 253, 252);
        ForeColor = Ocean;
        var body = new FlowLayoutPanel {
            Dock = DockStyle.Fill, FlowDirection = FlowDirection.TopDown,
            WrapContents = false, Padding = new Padding(18, 12, 12, 12), AutoScroll = true
        };
        Controls.Add(body);
        api.AccessibleName = "Адрес API";
        email.AccessibleName = "Почта";
        code.AccessibleName = "Одноразовый код";
        mode.AccessibleName = "Правило приложений";
        apps.AccessibleName = "Выбранные приложения";
        mode.Items.AddRange(new object[] { "Только выбранные через VPN", "Все через VPN, кроме выбранных" });
        mode.SelectedIndex = 1;
        connect.AutoSize = false;
        connect.Width = 410;
        connect.Height = 52;
        connect.Font = new Font(Font, FontStyle.Bold);
        connect.BackColor = Turquoise;
        body.Controls.AddRange(new Control[] {
            BrandHeader(), Heading("Вход по почте"), Caption("Адрес сервера"), api, Caption("Почта"), Row(email, send),
            Caption("Код из письма"), Row(code, signIn, signOut), Heading("Приложения"), mode, apps,
            Row(add, remove), connect, remaining, status
        });
        send.Click += async (s, e) => await Work(async () => {
            await Request("POST", "/v1/auth/code", Map("email", email.Text), false);
            status.Text = "Код отправлен.";
            code.Focus();
        });
        signIn.Click += async (s, e) => await Work(async () => {
            var result = await Request("POST", "/v1/auth/verify", Map("email", email.Text, "code", code.Text.Trim()), false);
            token = (string)result["token"];
            email.Text = (string)result["email"];
            accountApi = ApiAddress();
            code.Clear();
            SaveSession();
            await GetAccess(false);
        });
        signOut.Click += async (s, e) => await Work(async () => {
            StopTunnel();
            try { await Request("POST", "/v1/auth/logout", Map(), true); }
            finally { ClearSession(); }
            status.Text = "Вы вышли из аккаунта.";
        });
        connect.Click += async (s, e) => {
            if (core != null) {
                StopTunnel();
                status.Text = "Туннель отключён.";
                SetButtons();
                return;
            }
            await Work(() => GetAccess(true));
        };
        add.Click += (s, e) => {
            using (var dialog = new OpenFileDialog { Filter = "Программы Windows|*.exe", Multiselect = true }) {
                if (dialog.ShowDialog(this) != DialogResult.OK) return;
                foreach (string path in dialog.FileNames)
                    if (!AppPaths().Contains(path, StringComparer.OrdinalIgnoreCase)) apps.Items.Add(path);
                SaveRules();
            }
        };
        remove.Click += (s, e) => {
            if (apps.SelectedIndex >= 0) apps.Items.RemoveAt(apps.SelectedIndex);
            SaveRules();
        };
        mode.SelectedIndexChanged += (s, e) => SaveRules();
        poll.Tick += async (s, e) => {
            if (busy || token == null) return;
            await Work(() => GetAccess(false), false);
        };
        FormClosing += (s, e) => {
            closing = true;
            poll.Stop();
            StopTunnel();
            http.Dispose();
        };
        ReadSettings();
        SetButtons();
        poll.Start();
        Shown += async (s, e) => {
            if (token != null) await Work(() => GetAccess(false));
        };
    }

    static Button MakeButton(string title)
    {
        var button = new Button {
            AutoSize = true, AutoSizeMode = AutoSizeMode.GrowAndShrink, Text = title,
            BackColor = Pale, ForeColor = Ocean, FlatStyle = FlatStyle.Flat,
            UseVisualStyleBackColor = false, Padding = new Padding(6, 3, 6, 3)
        };
        button.FlatAppearance.BorderColor = Border;
        return button;
    }

    Control BrandHeader()
    {
        var header = new FlowLayoutPanel {
            Width = 410, Height = 82, WrapContents = false, BackColor = Color.White,
            Padding = new Padding(9, 5, 8, 5), Margin = new Padding(3, 3, 3, 12)
        };
        var picture = new PictureBox {
            Size = new Size(66, 66), SizeMode = PictureBoxSizeMode.Zoom, Margin = new Padding(0, 2, 10, 0)
        };
        using (var stream = typeof(VpnWindow).Assembly.GetManifestResourceStream("SafeHaven.Logo.png"))
        using (var original = Image.FromStream(stream)) picture.Image = new Bitmap(original);
        picture.Disposed += (s, e) => picture.Image.Dispose();
        var title = new Label {
            Text = "SafeHaven VPN", AutoSize = true, Font = new Font("Segoe UI Semibold", 22),
            Margin = new Padding(0, 17, 0, 0), ForeColor = Ocean
        };
        header.Controls.AddRange(new Control[] { picture, title });
        return header;
    }

    static Label Caption(string title) { return new Label { AutoSize = true, Text = title }; }
    Label Heading(string title) { return new Label { AutoSize = true, Text = title, Font = new Font(Font, FontStyle.Bold) }; }
    static Control Row(params Control[] controls)
    {
        var row = new FlowLayoutPanel { AutoSize = true, AutoSizeMode = AutoSizeMode.GrowAndShrink, WrapContents = false };
        row.Controls.AddRange(controls);
        return row;
    }

    static JsonMap Map(params object[] pairs)
    {
        var value = new JsonMap();
        for (int i = 0; i < pairs.Length; i += 2) value.Add((string)pairs[i], pairs[i + 1]);
        return value;
    }

    IEnumerable<string> AppPaths() { return apps.Items.Cast<string>(); }
    string SessionPath { get { return Path.Combine(folder, "session.bin"); } }
    string RulesPath { get { return Path.Combine(folder, "apps.json"); } }

    void ReadSettings()
    {
        api.Text = "https://safe-haven-vpn.online:2053";
        try {
            if (File.Exists(SessionPath)) {
                var saved = json.Deserialize<JsonMap>(Encoding.UTF8.GetString(ProtectedData.Unprotect(
                    File.ReadAllBytes(SessionPath), null, DataProtectionScope.CurrentUser)));
                token = (string)saved["token"];
                accountApi = (string)saved["api"];
                api.Text = accountApi;
                email.Text = (string)saved["email"];
            }
        } catch (Exception) {
            token = null;
        }
        if (!File.Exists(RulesPath)) return;
        try {
            var saved = json.Deserialize<JsonMap>(File.ReadAllText(RulesPath));
            apps.Items.AddRange((object[])saved["apps"]);
            mode.SelectedIndex = (bool)saved["only"] ? 0 : 1;
        } catch (Exception) {
            status.Text = "Не удалось прочитать список приложений.";
        }
    }

    void SaveSession()
    {
        Directory.CreateDirectory(folder);
        File.WriteAllBytes(SessionPath, ProtectedData.Protect(Encoding.UTF8.GetBytes(json.Serialize(
            Map("token", token, "api", accountApi, "email", email.Text))), null, DataProtectionScope.CurrentUser));
    }

    void ClearSession()
    {
        token = null;
        accountApi = null;
        remaining.Text = "";
        if (File.Exists(SessionPath)) File.Delete(SessionPath);
    }

    void SaveRules()
    {
        try {
            Directory.CreateDirectory(folder);
            File.WriteAllText(RulesPath, json.Serialize(Map("apps", AppPaths().ToArray(), "only", mode.SelectedIndex == 0)));
        } catch (Exception) {
            status.Text = "Не удалось сохранить список приложений.";
        }
    }

    string ApiAddress()
    {
        Uri uri;
        if (!Uri.TryCreate(api.Text.Trim(), UriKind.Absolute, out uri) ||
            (uri.Scheme != "https" && !(uri.IsLoopback && uri.Scheme == "http")) ||
            uri.UserInfo.Length != 0 || uri.Query.Length != 0 || uri.Fragment.Length != 0)
            throw new InvalidOperationException("Укажи HTTPS-адрес API.");
        return uri.AbsoluteUri.TrimEnd('/');
    }

    async Task<JsonMap> Request(string method, string endpoint, JsonMap body, bool authenticated)
    {
        using (var request = new HttpRequestMessage(new HttpMethod(method), (authenticated ? accountApi : ApiAddress()) + endpoint)) {
            if (authenticated) request.Headers.Authorization = new AuthenticationHeaderValue("Bearer", token);
            if (body != null) request.Content = new StringContent(json.Serialize(body), Encoding.UTF8, "application/json");
            using (var response = await http.SendAsync(request)) {
                if (response.StatusCode == HttpStatusCode.Unauthorized) {
                    StopTunnel();
                    ClearSession();
                    throw new InvalidOperationException("Войди по почте ещё раз.");
                }
                var data = json.Deserialize<JsonMap>(await response.Content.ReadAsStringAsync());
                if (response.IsSuccessStatusCode) return data;
                object error;
                data.TryGetValue("error", out error);
                switch (error as string) {
                    case "invalid_email": throw new InvalidOperationException("Проверь адрес почты.");
                    case "invalid_code": throw new InvalidOperationException("Код неверный или истёк.");
                    case "try_later": throw new InvalidOperationException("Слишком много запросов. Попробуй позже.");
                    case "mail_unavailable": throw new InvalidOperationException("Сервер не смог отправить письмо.");
                    case "panel_unavailable": throw new InvalidOperationException("Сервер VPN временно недоступен.");
                    default: throw new InvalidOperationException("API вернул ошибку.");
                }
            }
        }
    }

    async Task Work(Func<Task> action, bool showBusy = true)
    {
        if (busy || closing) return;
        busy = true;
        SetButtons();
        if (showBusy) status.Text = "Проверяю…";
        try { await action(); }
        catch (InvalidOperationException error) { if (!closing) status.Text = error.Message; }
        catch (HttpRequestException) { if (!closing) status.Text = "Не удалось подключиться к API."; }
        catch (TaskCanceledException) { if (!closing) status.Text = "API не ответил вовремя."; }
        catch (Exception) { if (!closing) status.Text = "Не удалось завершить операцию."; }
        finally { busy = false; if (!closing) SetButtons(); }
    }

    void SetButtons()
    {
        bool signedIn = token != null;
        api.Enabled = email.Enabled = code.Enabled = send.Enabled = signIn.Enabled = !busy && !signedIn;
        signOut.Enabled = !busy && signedIn;
        connect.Enabled = core != null || !busy && signedIn;
        mode.Enabled = apps.Enabled = add.Enabled = remove.Enabled = !busy && core == null;
        connect.Text = core == null ? "Подключить" : "Отключить";
    }

    async Task GetAccess(bool start)
    {
        if (core != null && core.HasExited) {
            StopTunnel();
            status.Text = "Туннель завершился.";
        }
        var access = await Request("GET", "/v1/access", null, true);
        if (closing) return;
        var state = (string)access["state"];
        var period = (string)access["renewsAt"];
        var renewal = DateTimeOffset.Parse(period).ToOffset(TimeSpan.FromHours(3));
        object unlimited;
        remaining.Text = access.TryGetValue("unlimited", out unlimited) && true.Equals(unlimited)
            ? "Безлимитный трафик"
            : string.Format("Осталось {0:0.##} из {1:0.##} ГБ. Обновление {2:dd.MM}.",
            Convert.ToDouble(access["remainingBytes"]) / 1e9, Convert.ToDouble(access["quotaBytes"]) / 1e9, renewal);
        if (core != null && (state != "active" || runningPeriod != period)) StopTunnel();
        if (state != "active") {
            status.Text = state == "exhausted" ? "Лимит исчерпан." : "Доступ к VPN временно недоступен.";
            return;
        }
        if (start) await StartTunnel((JsonMap)access["profile"], period);
        else if (core == null && status.Text != "Туннель завершился." && status.Text != "Туннель отключён.")
            status.Text = "Готов к подключению.";
    }

    async Task StartTunnel(JsonMap profile, string period)
    {
        using (var identity = WindowsIdentity.GetCurrent()) {
            if (!new WindowsPrincipal(identity).IsInRole(WindowsBuiltInRole.Administrator))
                throw new InvalidOperationException("Запусти приложение от имени администратора, чтобы создать TUN.");
        }
        if (mode.SelectedIndex == 0 && apps.Items.Count == 0)
            throw new InvalidOperationException("Добавь хотя бы одно приложение.");
        status.Text = "Готовлю VPN…";
        string engineFolder = Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.ProgramFiles), "SafeHaven VPN", "engine");
        string executable;
        try { executable = await Task.Run(() => EngineBundle.Install(engineFolder)); }
        catch (IOException error) { throw new InvalidOperationException("Не удалось подготовить встроенное ядро VPN.", error); }
        catch (UnauthorizedAccessException error) { throw new InvalidOperationException("Нет доступа к папке ядра VPN.", error); }
        if (closing) return;
        var settings = TunnelConfig(profile, AppPaths().ToArray(), mode.SelectedIndex == 0, new Uri(accountApi).Host);
        try {
            job = new KillOnCloseJob();
            core = new Process {
                StartInfo = new ProcessStartInfo(executable, "run -c stdin") {
                    WorkingDirectory = Path.GetDirectoryName(executable), UseShellExecute = false,
                    CreateNoWindow = true, RedirectStandardInput = true
                }
            };
            core.Start();
            job.Add(core);
            byte[] config = Encoding.UTF8.GetBytes(json.Serialize(settings));
            core.StandardInput.BaseStream.Write(config, 0, config.Length);
            core.StandardInput.Close();
            runningPeriod = period;
            for (int attempt = 0; attempt < 50 && !closing; attempt++) {
                await Task.Delay(100);
                if (closing || core == null || core.HasExited) break;
                if (NetworkInterface.GetAllNetworkInterfaces().Any(adapter =>
                        adapter.Name == "MyVpnTunnel" && adapter.OperationalStatus == OperationalStatus.Up)) {
                    status.Text = "Туннель включён.";
                    return;
                }
            }
        } catch {
            StopTunnel();
            throw;
        }
        StopTunnel();
        throw new InvalidOperationException("Не удалось запустить TUN.");
    }

    internal static JsonMap TunnelConfig(JsonMap profile, string[] paths, bool only, string controlHost = null)
    {
        var rules = new List<JsonMap> {
            Map("protocol", "dns", "action", "hijack-dns"),
            Map("port", 53, "action", "hijack-dns"),
            Map("process_path", new[] { Application.ExecutablePath }, "outbound", "direct")
        };
        if (paths.Length > 0) rules.Add(Map("process_path", paths, "outbound", only ? "vpn" : "direct"));
        var dnsRules = new List<JsonMap>();
        if (controlHost != null) dnsRules.Add(Map("domain", controlHost, "server", "direct-dns"));
        if (paths.Length > 0) dnsRules.Add(Map("process_path", paths, "server", only ? "vpn-dns" : "direct-dns"));
        return Map(
            "log", Map("level", "error"),
            "dns", Map("servers", new[] {
                Map("tag", "direct-dns", "type", "https", "server", "1.1.1.1", "tls", Map("server_name", "cloudflare-dns.com")),
                Map("tag", "vpn-dns", "type", "https", "server", "1.1.1.1", "tls", Map("server_name", "cloudflare-dns.com"), "detour", "vpn")
            }, "rules", dnsRules, "final", only ? "direct-dns" : "vpn-dns"),
            "inbounds", new[] { Map("type", "tun", "tag", "tun", "interface_name", "MyVpnTunnel",
                "address", new[] { "172.19.4.1/30", "fd84:2026:120::1/126" }, "mtu", 1400,
                "auto_route", true, "strict_route", true) },
            "outbounds", new[] {
                Map("type", "direct", "tag", "direct"),
                Map("type", "vless", "tag", "vpn", "server", profile["server"], "server_port", profile["port"],
                    "uuid", profile["uuid"], "domain_resolver", "direct-dns",
                    "tls", Map("enabled", true, "server_name", profile["tlsName"]),
                    "transport", Map("type", "ws", "path", profile["wsPath"],
                        "headers", Map("Host", profile["wsHost"])))
            },
            "route", Map("auto_detect_interface", true, "default_domain_resolver", "direct-dns",
                "rules", rules, "final", only ? "direct" : "vpn"));
    }

    void StopTunnel()
    {
        if (core != null) {
            try { if (!core.HasExited) core.Kill(); } catch (InvalidOperationException) { }
            catch (System.ComponentModel.Win32Exception) { }
            core.Dispose();
            core = null;
        }
        if (job != null) { job.Dispose(); job = null; }
        runningPeriod = null;
    }
}

static class EngineBundle
{
    static readonly string[] Files = { "sing-box.exe", "libcronet.dll", "LICENSE" };

    internal static string Install(string folder)
    {
        string parent = Path.GetDirectoryName(folder);
        Directory.CreateDirectory(parent);
        EnsureOrdinaryDirectory(parent);
        Directory.CreateDirectory(folder);
        EnsureOrdinaryDirectory(folder);

        using (var payload = typeof(EngineBundle).Assembly.GetManifestResourceStream("SafeHaven.Engine.zip"))
        using (var hash = SHA256.Create()) {
            if (payload == null) throw new InvalidDataException("Missing embedded VPN engine");
            string version = BitConverter.ToString(hash.ComputeHash(payload)).Replace("-", "").ToLowerInvariant();
            payload.Position = 0;
            using (var archive = new ZipArchive(payload, ZipArchiveMode.Read)) {
                var entries = Files.Select(name => archive.GetEntry(name)).ToArray();
                if (entries.Any(entry => entry == null || entry.Length == 0))
                    throw new InvalidDataException("Incomplete embedded VPN engine");

                string target = Path.Combine(folder, version);
                string executable = Path.Combine(target, "sing-box.exe");
                if (IsReady(target, entries)) return executable;
                string staging = Path.Combine(folder, ".staging-" + Guid.NewGuid().ToString("N"));
                Directory.CreateDirectory(staging);
                try {
                    foreach (var entry in entries) {
                        using (var input = entry.Open())
                        using (var output = File.Create(Path.Combine(staging, entry.Name))) input.CopyTo(output);
                    }
                    try {
                        if (Directory.Exists(target) && !IsReady(target, entries)) {
                            EnsureOrdinaryDirectory(target);
                            Directory.Move(target, Path.Combine(folder, ".previous-" + Guid.NewGuid().ToString("N")));
                        }
                        Directory.Move(staging, target);
                    } catch (IOException) { if (!IsReady(target, entries)) throw; }
                    return executable;
                } finally {
                    if (Directory.Exists(staging)) {
                        foreach (string name in Files) File.Delete(Path.Combine(staging, name));
                        Directory.Delete(staging);
                    }
                }
            }
        }
    }

    static bool IsReady(string folder, IEnumerable<ZipArchiveEntry> entries)
    {
        if (!Directory.Exists(folder)) return false;
        EnsureOrdinaryDirectory(folder);
        return entries.All(entry => {
            var file = new FileInfo(Path.Combine(folder, entry.Name));
            return file.Exists && file.Length == entry.Length && (file.Attributes & FileAttributes.ReparsePoint) == 0;
        });
    }

    static void EnsureOrdinaryDirectory(string folder)
    {
        if ((File.GetAttributes(folder) & FileAttributes.ReparsePoint) != 0)
            throw new IOException("The VPN engine folder is a reparse point");
    }
}

sealed class KillOnCloseJob : IDisposable
{
    [StructLayout(LayoutKind.Sequential)]
    struct BasicLimits {
        public long ProcessTime, JobTime;
        public uint Flags;
        public UIntPtr MinWorkingSet, MaxWorkingSet;
        public uint ActiveProcesses;
        public UIntPtr Affinity;
        public uint Priority, Scheduling;
    }

    [StructLayout(LayoutKind.Sequential)]
    struct IoCounters { public ulong A, B, C, D, E, F; }

    [StructLayout(LayoutKind.Sequential)]
    struct ExtendedLimits {
        public BasicLimits Limits;
        public IoCounters Counters;
        public UIntPtr ProcessMemory, JobMemory, ProcessPeak, JobPeak;
    }

    [DllImport("kernel32.dll", SetLastError = true)]
    static extern IntPtr CreateJobObject(IntPtr attributes, string name);
    [DllImport("kernel32.dll", SetLastError = true)]
    static extern bool SetInformationJobObject(IntPtr job, int infoClass, ref ExtendedLimits limits, uint size);
    [DllImport("kernel32.dll", SetLastError = true)]
    static extern bool AssignProcessToJobObject(IntPtr job, IntPtr process);
    [DllImport("kernel32.dll")]
    static extern bool CloseHandle(IntPtr handle);

    IntPtr handle;

    public KillOnCloseJob()
    {
        handle = CreateJobObject(IntPtr.Zero, null);
        if (handle == IntPtr.Zero) throw new InvalidOperationException("Не удалось создать процесс туннеля.");
        var limits = new ExtendedLimits { Limits = new BasicLimits { Flags = 0x2000 } };
        if (SetInformationJobObject(handle, 9, ref limits, (uint)Marshal.SizeOf(typeof(ExtendedLimits)))) return;
        Dispose();
        throw new InvalidOperationException("Не удалось настроить процесс туннеля.");
    }

    public void Add(Process process)
    {
        if (!AssignProcessToJobObject(handle, process.Handle))
            throw new InvalidOperationException("Не удалось привязать процесс туннеля.");
    }

    public void Dispose()
    {
        if (handle == IntPtr.Zero) return;
        CloseHandle(handle);
        handle = IntPtr.Zero;
    }
}

