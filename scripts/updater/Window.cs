using System;
using System.Diagnostics;
using System.Drawing;
using System.IO;
using System.Linq;
using System.Threading;
using System.Threading.Tasks;
using System.Windows.Forms;

internal sealed class Window : Form
{
    readonly string inbox = Path.Combine(AppDomain.CurrentDomain.BaseDirectory, "待更新 Mod");
    readonly string settings = Path.Combine(AppDomain.CurrentDomain.BaseDirectory, "实例设置.txt");
    readonly NotifyIcon tray;
    readonly Button choose, pause;
    readonly Label target, message;
    readonly System.Windows.Forms.Timer timer = new System.Windows.Forms.Timer { Interval = 1200 };
    Game game;
    bool busy, paused;
    string previous, handled;
    int stable;

    [STAThread]
    static void Main()
    {
        Application.EnableVisualStyles();
        Application.SetCompatibleTextRenderingDefault(false);
        bool single;
        using (var guard = new Mutex(true, @"Local\StowlingDesktopUpdater", out single))
        {
            if (!single) { MessageBox.Show("更新助手已运行，请双击任务栏托盘图标。"); return; }
            try { Application.Run(new Window()); }
            catch (Exception error) { MessageBox.Show(error.Message, "Stowling 更新助手"); }
        }
    }

    public Window()
    {
        Text = "Stowling 更新助手";
        Icon = Icon.ExtractAssociatedIcon(Application.ExecutablePath);
        Font = new Font("Microsoft YaHei UI", 10);
        AutoScaleMode = AutoScaleMode.Dpi;
        AutoScaleDimensions = new SizeF(96, 96);
        FormBorderStyle = FormBorderStyle.FixedSingle;
        MaximizeBox = false;
        StartPosition = FormStartPosition.CenterScreen;
        ClientSize = new Size(552, 331);
        BackColor = Color.FromArgb(244, 247, 246);
        ForeColor = Color.FromArgb(36, 59, 58);
        Label title = Caption("Stowling  自动更新", 24, 18, 500, 38);
        title.Font = new Font(Font.FontFamily, 16, FontStyle.Bold);
        Caption("把新版 Mod 复制到待更新文件夹，助手会自动关闭并重启游戏。", 26, 61, 510, 26);
        target = Caption("尚未选择实例", 26, 100, 500, 48);
        target.AutoEllipsis = true;
        message = Caption("", 24, 152, 504, 82);
        message.Padding = new Padding(12, 0, 12, 0);
        message.TextAlign = ContentAlignment.MiddleLeft;
        message.BackColor = Color.White;
        choose = ActionButton("选择启动脚本", 24, 138, delegate { Choose(); });
        ActionButton("打开待更新文件夹", 172, 174, delegate { Process.Start(inbox); });
        pause = ActionButton("暂停", 356, 82, delegate {
            paused = !paused;
            pause.Text = paused ? "继续" : "暂停";
            Report(paused ? "已暂停，复制文件不会触发重启" : "正在等待新版 Mod");
            previous = null;
        });
        ActionButton("重试", 448, 80, delegate { Retry(); });
        Caption("最小化可留在托盘运行，关闭窗口会退出助手。", 26, 293, 500, 28).ForeColor = Color.SlateGray;
        var menu = new ContextMenuStrip();
        menu.Items.Add("显示助手", null, delegate { Restore(); });
        menu.Items.Add("打开待更新文件夹", null, delegate { Process.Start(inbox); });
        menu.Items.Add("退出", null, delegate { Close(); });
        tray = new NotifyIcon { Icon = Icon, Text = Text, Visible = true, ContextMenuStrip = menu };
        tray.DoubleClick += delegate { Restore(); };
        Resize += delegate { if (WindowState == FormWindowState.Minimized) Hide(); };
        FormClosing += (s, e) => {
            if (busy && e.CloseReason == CloseReason.UserClosing) { e.Cancel = true; Hide(); }
        };
        FormClosed += delegate { timer.Stop(); tray.Dispose(); };
        Directory.CreateDirectory(inbox);
        pause.Enabled = false;
        Report("请在 HMCL 中为目标实例生成启动脚本，推荐选 PowerShell 格式。然后点下方「选择启动脚本」。");
        if (File.Exists(settings))
        {
            try
            {
                var saved = File.ReadAllLines(settings);
                var selected = new Game(saved[0]);
                if (saved.Length != 2 || selected.Fingerprint != saved[1])
                    throw new IOException("脚本有变化，请重新选择。");
                Bind(selected);
            }
            catch (Exception ex) { Report(ex.Message, true); }
        }
        timer.Tick += async delegate { await Poll(); };
        timer.Start();
    }

    Label Caption(string text, int left, int top, int width, int height)
    {
        var label = new Label { Text = text, UseMnemonic = false, Bounds = new Rectangle(left, top, width, height) };
        Controls.Add(label);
        return label;
    }

    Button ActionButton(string text, int x, int width, EventHandler action)
    {
        var b = new Button { Text = text, Bounds = new Rectangle(x, 248, width, 36),
            FlatStyle = FlatStyle.Flat, BackColor = x == 24 ? Color.FromArgb(37, 105, 93) : Color.FromArgb(223, 235, 232),
            ForeColor = x == 24 ? Color.White : ForeColor, Cursor = Cursors.Hand };
        b.FlatAppearance.BorderSize = 0;
        b.Click += action;
        Controls.Add(b);
        return b;
    }

    void Restore() { Show(); WindowState = FormWindowState.Normal; Activate(); }

    void Report(string text, bool error = false)
    {
        message.ForeColor = error ? Color.Maroon : ForeColor;
        message.Text = text;
        if (error || !Visible)
            tray.ShowBalloonTip(4000, Text, text, error ? ToolTipIcon.Warning : ToolTipIcon.Info);
    }

    void Retry()
    {
        if (game == null || busy) return;
        previous = handled = null;
        paused = false;
        pause.Text = "暂停";
        Report("正在等待新版 Mod");
    }

    void Bind(Game selected)
    {
        game = selected;
        target.Text = "当前实例    " + game.Version + Environment.NewLine + game.DirectoryPath;
        pause.Enabled = true;
        Retry();
    }

    void Choose()
    {
        timer.Stop();
        try
        {
            using (var dialog = new OpenFileDialog { Title = "选择由 HMCL 生成的本机启动脚本",
                Filter = "HMCL 启动脚本|*.ps1;*.bat" })
            {
                if (dialog.ShowDialog(this) != DialogResult.OK) return;
                var selected = new Game(dialog.FileName);
                if (selected.Script.StartsWith(inbox + "\\", StringComparison.OrdinalIgnoreCase))
                    throw new IOException("请把启动脚本放在待更新文件夹以外的私人目录。");
                if (MessageBox.Show(this, "确认只自动更新这个实例？\n\n" + selected.Version + "\n" +
                    selected.DirectoryPath + "\n\n只选择自己生成的脚本，只放入可信的 Mod。检测到新版会立即退出并重新启动游戏。",
                    Text, MessageBoxButtons.OKCancel, MessageBoxIcon.Information) != DialogResult.OK) return;
                File.WriteAllLines(settings, new[] { selected.Script, selected.Fingerprint });
                Bind(selected);
            }
        }
        catch (Exception ex) { MessageBox.Show(this, ex.Message, Text); }
        finally { timer.Start(); }
    }

    async Task Poll()
    {
        if (game == null || paused || busy) return;
        try
        {
            Directory.CreateDirectory(inbox);
            var files = global::Update.Pending(inbox);
            string key = string.Join("|", files.Select(f => {
                var info = new FileInfo(f);
                return info.Name + ":" + info.Length + ":" + info.LastWriteTimeUtc.Ticks;
            }));
            if (files.Length == 0) { previous = handled = null; return; }
            if (key == handled) return;
            if (key != previous) { previous = key; stable = 0; Report("正在等待复制完成"); return; }
            if (++stable < 3) return;
            foreach (var file in files)
                using (File.Open(file, FileMode.Open, FileAccess.Read, FileShare.None)) { }
            handled = key;
            busy = true;
            choose.Enabled = pause.Enabled = false;
            var update = new Update(game, text => Invoke(new Action(() => Report(text))));
            try { Report(await Task.Run(() => update.Apply(files))); }
            catch (Exception ex) { Report(ex.Message, true); }
            finally { busy = false; choose.Enabled = pause.Enabled = true; }
        }
        catch (IOException ex)
        {
            int code = ex.HResult & 0xffff;
            if (code == 32 || code == 33 || code == 2) return;
            PauseError(ex);
        }
        catch (Exception ex) { PauseError(ex); }
    }

    void PauseError(Exception error)
    {
        paused = true;
        pause.Text = "继续";
        Report(error.Message, true);
    }
}
