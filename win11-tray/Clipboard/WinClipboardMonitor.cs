using System.Drawing;
using System.Drawing.Imaging;
using System.Runtime.InteropServices;
using ClipBridge.Win.Protocol;

namespace ClipBridge.Win.Clipboard;

public sealed class WinClipboardMonitor : NativeWindow, IDisposable
{
    private const int WM_CLIPBOARDUPDATE = 0x031D;

    [DllImport("user32.dll", SetLastError = true)]
    private static extern bool AddClipboardFormatListener(IntPtr hwnd);

    [DllImport("user32.dll", SetLastError = true)]
    private static extern bool RemoveClipboardFormatListener(IntPtr hwnd);

    private readonly object _lock = new();
    private string? _lastRemoteHash;
    private DateTime _lastRemoteTime = DateTime.MinValue;
    private string? _lastLocalHash;

    public event Action<ClipFrame>? LocalClipboardChanged;

    public WinClipboardMonitor()
    {
        CreateHandle(new CreateParams());
        AddClipboardFormatListener(Handle);
    }

    protected override void WndProc(ref Message m)
    {
        if (m.Msg == WM_CLIPBOARDUPDATE)
        {
            HandleClipboardUpdate();
        }
        base.WndProc(ref m);
    }

    private void HandleClipboardUpdate()
    {
        try
        {
            // 忽略文件列表（FileDrop），防止刚写入的文件触发回传死循环
            if (System.Windows.Forms.Clipboard.ContainsFileDropList())
            {
                return;
            }

            ClipFrame? frame = null;

            if (System.Windows.Forms.Clipboard.ContainsText())
            {
                var text = System.Windows.Forms.Clipboard.GetText();
                if (!string.IsNullOrEmpty(text))
                {
                    frame = ClipFrame.CreateText(text);
                }
            }
            else if (System.Windows.Forms.Clipboard.ContainsData("PNG"))
            {
                if (System.Windows.Forms.Clipboard.GetData("PNG") is MemoryStream ms)
                {
                    var bytes = ms.ToArray();
                    if (bytes.Length > 0 && bytes.Length <= ClipFrame.MaxPayloadBytes)
                    {
                        frame = ClipFrame.CreateImage(bytes);
                    }
                }
            }
            else if (System.Windows.Forms.Clipboard.ContainsImage())
            {
                using var img = System.Windows.Forms.Clipboard.GetImage();
                if (img != null)
                {
                    using var ms = new MemoryStream();
                    img.Save(ms, ImageFormat.Png);
                    var bytes = ms.ToArray();
                    if (bytes.Length > 0 && bytes.Length <= ClipFrame.MaxPayloadBytes)
                    {
                        frame = ClipFrame.CreateImage(bytes);
                    }
                }
            }

            if (frame == null) return;

            lock (_lock)
            {
                // 防回声死循环：刚从手机写入的内容不再反弹回去
                if (frame.HashHex == _lastRemoteHash && (DateTime.UtcNow - _lastRemoteTime).TotalSeconds < 5)
                {
                    return;
                }
                if (frame.HashHex == _lastLocalHash)
                {
                    return;
                }
                _lastLocalHash = frame.HashHex;
            }

            LocalClipboardChanged?.Invoke(frame);
        }
        catch
        {
            // 剪切板偶尔被其他进程短暂锁定，忽略本次重试即可
        }
    }

    public void ApplyRemoteFrame(ClipFrame frame)
    {
        lock (_lock)
        {
            _lastRemoteHash = frame.HashHex;
            _lastRemoteTime = DateTime.UtcNow;
            _lastLocalHash = frame.HashHex;
        }

        if (frame.Type == FrameType.Text)
        {
            var text = System.Text.Encoding.UTF8.GetString(frame.Payload).Replace("\0", string.Empty);
            if (!string.IsNullOrEmpty(text))
            {
                RetryClipboard(() => System.Windows.Forms.Clipboard.SetText(text));
            }
        }
        else if (frame.Type == FrameType.Image)
        {
            RetryClipboard(() =>
            {
                using var ms = new MemoryStream(frame.Payload);
                using var bmp = new Bitmap(ms);
                var dataObj = new DataObject();
                dataObj.SetData(DataFormats.Bitmap, true, new Bitmap(bmp));
                MemoryStream pngStream;
                if (IsPngHeader(frame.Payload))
                {
                    pngStream = new MemoryStream(frame.Payload);
                }
                else
                {
                    pngStream = new MemoryStream();
                    bmp.Save(pngStream, ImageFormat.Png);
                    pngStream.Position = 0;
                }
                dataObj.SetData("PNG", false, pngStream);
                System.Windows.Forms.Clipboard.SetDataObject(dataObj, true);
            });
        }
    }

    private static bool IsPngHeader(byte[] data)
    {
        return data.Length >= 8 &&
               data[0] == 0x89 && data[1] == 0x50 && data[2] == 0x4E && data[3] == 0x47 &&
               data[4] == 0x0D && data[5] == 0x0A && data[6] == 0x1A && data[7] == 0x0A;
    }

    public void ApplyReceivedFiles(IReadOnlyList<string> filePaths)
    {
        if (filePaths.Count == 0) return;

        var files = new System.Collections.Specialized.StringCollection();
        foreach (var path in filePaths)
        {
            if (!string.IsNullOrWhiteSpace(path))
            {
                files.Add(path);
            }
        }
        if (files.Count == 0) return;

        RetryClipboard(() => System.Windows.Forms.Clipboard.SetFileDropList(files));
    }

    private static void RetryClipboard(Action action)
    {
        for (int i = 0; i < 5; i++)
        {
            try
            {
                action();
                return;
            }
            catch
            {
                Thread.Sleep(50);
            }
        }
    }

    public void Dispose()
    {
        if (Handle != IntPtr.Zero)
        {
            RemoveClipboardFormatListener(Handle);
            DestroyHandle();
        }
    }
}
