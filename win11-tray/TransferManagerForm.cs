using System.Diagnostics;
using System.Drawing;
using ClipBridge.Win.Core;

namespace ClipBridge.Win;

public sealed class TransferManagerForm : Form
{
    private readonly SyncCoordinator _coordinator;
    private readonly FlowLayoutPanel _listPanel;
    private readonly Label _emptyLabel;
    private readonly Label _summaryLabel;

    public TransferManagerForm(SyncCoordinator coordinator)
    {
        _coordinator = coordinator;
        Text = "ClipBridge 传输管理";
        StartPosition = FormStartPosition.CenterScreen;
        MinimumSize = new Size(580, 380);
        Size = new Size(640, 480);
        Font = SystemFonts.MessageBoxFont;
        BackColor = Color.FromArgb(248, 249, 251);

        var headerPanel = new Panel
        {
            Dock = DockStyle.Top,
            Height = 48,
            Padding = new Padding(16, 10, 16, 8),
            BackColor = Color.White
        };

        _summaryLabel = new Label
        {
            Dock = DockStyle.Left,
            AutoSize = true,
            TextAlign = ContentAlignment.MiddleLeft,
            ForeColor = Color.FromArgb(40, 44, 52),
            Font = new Font(SystemFonts.MessageBoxFont.FontFamily, 10f, FontStyle.Bold),
            Text = "传输任务"
        };

        var btnClear = new Button
        {
            Dock = DockStyle.Right,
            Width = 104,
            Text = "清理已完成",
            FlatStyle = FlatStyle.System
        };
        btnClear.Click += (_, _) => _coordinator.Transfers.ClearCompleted();

        headerPanel.Controls.Add(_summaryLabel);
        headerPanel.Controls.Add(btnClear);

        var divider = new Panel
        {
            Dock = DockStyle.Top,
            Height = 1,
            BackColor = Color.FromArgb(228, 231, 236)
        };

        _listPanel = new FlowLayoutPanel
        {
            Dock = DockStyle.Fill,
            FlowDirection = FlowDirection.TopDown,
            WrapContents = false,
            AutoScroll = true,
            Padding = new Padding(12, 12, 12, 12),
            BackColor = Color.FromArgb(248, 249, 251)
        };
        _listPanel.Resize += (_, _) => ResizeCards();

        _emptyLabel = new Label
        {
            Text = "暂无传输记录\n发送或接收文件时会在这里实时显示进度与断点续传控制",
            AutoSize = false,
            TextAlign = ContentAlignment.MiddleCenter,
            ForeColor = Color.FromArgb(120, 126, 138),
            Dock = DockStyle.Fill,
            Visible = false
        };

        Controls.Add(_listPanel);
        Controls.Add(_emptyLabel);
        Controls.Add(divider);
        Controls.Add(headerPanel);

        _coordinator.Transfers.TasksChanged += OnTasksChanged;
        FormClosed += (_, _) => _coordinator.Transfers.TasksChanged -= OnTasksChanged;

        RenderTasks(_coordinator.Transfers.GetSnapshot());
    }

    private void OnTasksChanged(IReadOnlyList<TransferTaskItem> items)
    {
        if (IsDisposed) return;
        if (InvokeRequired)
        {
            try { BeginInvoke(() => RenderTasks(items)); } catch { }
            return;
        }
        RenderTasks(items);
    }

    private void RenderTasks(IReadOnlyList<TransferTaskItem> items)
    {
        var activeCount = items.Count(x => x.Status == TransferTaskStatus.Active);
        var pausedCount = items.Count(x => x.Status == TransferTaskStatus.Paused);
        _summaryLabel.Text = activeCount > 0 || pausedCount > 0
            ? $"传输任务（进行中 {activeCount} · 已暂停 {pausedCount}）"
            : $"传输任务（共 {items.Count} 条）";

        _listPanel.SuspendLayout();
        try
        {
            while (_listPanel.Controls.Count > 0)
            {
                var c = _listPanel.Controls[0];
                _listPanel.Controls.RemoveAt(0);
                c.Dispose();
            }

            if (items.Count == 0)
            {
                _listPanel.Visible = false;
                _emptyLabel.Visible = true;
                return;
            }

            _emptyLabel.Visible = false;
            _listPanel.Visible = true;
            var cardWidth = Math.Max(480, _listPanel.ClientSize.Width - 36);

            foreach (var item in items)
            {
                _listPanel.Controls.Add(CreateTaskCard(item, cardWidth));
            }
        }
        finally
        {
            _listPanel.ResumeLayout();
        }
    }

    private void ResizeCards()
    {
        var cardWidth = Math.Max(480, _listPanel.ClientSize.Width - 36);
        foreach (Control c in _listPanel.Controls)
        {
            c.Width = cardWidth;
        }
    }

    private Panel CreateTaskCard(TransferTaskItem item, int width)
    {
        var card = new Panel
        {
            Width = width,
            Height = 98,
            Margin = new Padding(0, 0, 0, 10),
            Padding = new Padding(12),
            BackColor = Color.White,
            BorderStyle = BorderStyle.FixedSingle
        };

        var dirText = item.Direction == TransferDirection.Send ? "发送" : "接收";
        var chText = string.IsNullOrWhiteSpace(item.ChannelLabel) ? (item.ViaBluetooth ? "蓝牙" : "直连") : item.ChannelLabel;
        var statusText = item.Status switch
        {
            TransferTaskStatus.Active => "传输中",
            TransferTaskStatus.Paused => "已暂停",
            TransferTaskStatus.Completed => "已完成",
            TransferTaskStatus.Cancelled => "已取消",
            _ => "失败"
        };
        var statusColor = item.Status switch
        {
            TransferTaskStatus.Active => Color.FromArgb(0, 103, 192),
            TransferTaskStatus.Paused => Color.FromArgb(190, 110, 0),
            TransferTaskStatus.Completed => Color.FromArgb(16, 124, 16),
            TransferTaskStatus.Cancelled => Color.FromArgb(110, 110, 110),
            _ => Color.FromArgb(196, 43, 28)
        };

        var lblTitle = new Label
        {
            Text = $"[{dirText} · {chText}]  {item.FileName}",
            AutoEllipsis = true,
            AutoSize = false,
            Location = new Point(12, 10),
            Size = new Size(width - 110, 22),
            Font = new Font(SystemFonts.MessageBoxFont.FontFamily, 9.5f, FontStyle.Bold),
            ForeColor = Color.FromArgb(30, 34, 40)
        };

        var lblStatus = new Label
        {
            Text = statusText,
            AutoSize = false,
            TextAlign = ContentAlignment.TopRight,
            Location = new Point(width - 96, 10),
            Size = new Size(80, 22),
            ForeColor = statusColor,
            Font = new Font(SystemFonts.MessageBoxFont.FontFamily, 9f, FontStyle.Bold),
            Anchor = AnchorStyles.Top | AnchorStyles.Right
        };

        var progress = new ProgressBar
        {
            Location = new Point(12, 36),
            Size = new Size(width - 24, 12),
            Minimum = 0,
            Maximum = 100,
            Value = Math.Clamp(item.Percent, 0, 100),
            Anchor = AnchorStyles.Top | AnchorStyles.Left | AnchorStyles.Right
        };

        var detailParts = new List<string>();
        if (item.TotalBytes > 0)
        {
            detailParts.Add($"{FormatBytes(item.TransferredBytes)} / {FormatBytes(item.TotalBytes)} ({item.Percent}%)");
        }
        else
        {
            detailParts.Add(FormatBytes(item.TransferredBytes));
        }
        if (item.Status == TransferTaskStatus.Active && item.BytesPerSecond > 0)
        {
            detailParts.Add(FormatSpeed(item.BytesPerSecond));
        }
        if (!string.IsNullOrWhiteSpace(item.Message))
        {
            detailParts.Add(item.Message);
        }

        var lblDetail = new Label
        {
            Text = string.Join(" · ", detailParts),
            AutoEllipsis = true,
            AutoSize = false,
            Location = new Point(12, 54),
            Size = new Size(width - 24, 18),
            ForeColor = Color.FromArgb(95, 102, 114),
            Anchor = AnchorStyles.Top | AnchorStyles.Left | AnchorStyles.Right
        };

        var btnPanel = new FlowLayoutPanel
        {
            FlowDirection = FlowDirection.RightToLeft,
            Location = new Point(12, 70),
            Size = new Size(width - 24, 24),
            Anchor = AnchorStyles.Bottom | AnchorStyles.Left | AnchorStyles.Right
        };

        var id = item.TransferId;
        if (item.Status == TransferTaskStatus.Active)
        {
            var btnCancel = CreateActionButton("取消", (_, _) => _coordinator.CancelTransfer(id));
            var btnPause = CreateActionButton("暂停", (_, _) => _coordinator.PauseTransfer(id));
            btnPanel.Controls.Add(btnCancel);
            btnPanel.Controls.Add(btnPause);
        }
        else if (item.Status is TransferTaskStatus.Paused or TransferTaskStatus.Failed)
        {
            var btnCancel = CreateActionButton("取消并删除", (_, _) => _coordinator.CancelTransfer(id));
            var btnResume = CreateActionButton("继续", async (_, _) =>
            {
                var res = await _coordinator.ResumeTransferAsync(id);
                if (!res.Success && !string.IsNullOrWhiteSpace(res.ErrorReason) && !IsDisposed)
                {
                    MessageBox.Show(this, res.ErrorReason, "继续传输", MessageBoxButtons.OK, MessageBoxIcon.Information);
                }
            });
            btnPanel.Controls.Add(btnCancel);
            btnPanel.Controls.Add(btnResume);
        }
        else
        {
            var btnRemove = CreateActionButton("移除", (_, _) => _coordinator.Transfers.Remove(id));
            btnPanel.Controls.Add(btnRemove);
            if (!string.IsNullOrWhiteSpace(item.LocalPath) && File.Exists(item.LocalPath))
            {
                var localPath = item.LocalPath;
                var btnLocate = CreateActionButton("定位文件", (_, _) =>
                {
                    try
                    {
                        Process.Start(new ProcessStartInfo("explorer.exe", $"/select,\"{localPath}\"") { UseShellExecute = true });
                    }
                    catch { }
                });
                btnPanel.Controls.Add(btnLocate);
            }
        }

        card.Controls.AddRange(new Control[] { lblTitle, lblStatus, progress, lblDetail, btnPanel });
        return card;
    }

    private static Button CreateActionButton(string text, EventHandler onClick)
    {
        var btn = new Button
        {
            Text = text,
            AutoSize = true,
            Height = 23,
            Padding = new Padding(6, 0, 6, 0),
            Margin = new Padding(6, 0, 0, 0),
            FlatStyle = FlatStyle.System
        };
        btn.Click += onClick;
        return btn;
    }

    private static string FormatSpeed(double bps)
    {
        if (bps >= 1024 * 1024) return $"{bps / (1024 * 1024):0.1} MB/s";
        if (bps >= 1024) return $"{bps / 1024:0.0} KB/s";
        return $"{bps:0} B/s";
    }

    private static string FormatBytes(long bytes)
    {
        if (bytes >= 1024L * 1024 * 1024) return $"{bytes / (1024.0 * 1024 * 1024):0.2} GB";
        if (bytes >= 1024L * 1024) return $"{bytes / (1024.0 * 1024):0.1} MB";
        if (bytes >= 1024L) return $"{bytes / 1024.0:0.0} KB";
        return $"{bytes} B";
    }
}
