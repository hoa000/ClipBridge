using System.Diagnostics;
using ClipBridge.Win.Core;

namespace ClipBridge.Win.Transport;

/// <summary>
/// 后台自动维护 USB 有线直连隧道（adb -s &lt;serial&gt; reverse tcp:45888 tcp:45888）。
/// 本机未安装 ADB 时静默禁用，绝不弹窗报错或影响其他通道。
/// </summary>
public sealed class UsbAdbReverseManager : IDisposable
{
    private const int ReversePort = LanWebSocketServer.WsPort;
    private static readonly TimeSpan PollInterval = TimeSpan.FromSeconds(3);
    private static readonly TimeSpan CommandTimeout = TimeSpan.FromSeconds(4);

    private readonly Func<string> _getCustomAdbPath;
    private readonly CancellationTokenSource _cts = new();
    private readonly SemaphoreSlim _refreshSignal = new(0, 1);
    private readonly object _stateLock = new();

    private string? _resolvedAdbPath;
    private bool _missingAdbLogged;
    private HashSet<string> _knownSerials = new(StringComparer.Ordinal);
    private int _mappedDeviceCount;
    private bool _adbAvailable;
    private bool _forceRebind;
    private string _statusText = "USB 隧道：未检测到设备";

    public string StatusText
    {
        get
        {
            lock (_stateLock)
            {
                return _statusText;
            }
        }
    }

    public int MappedDeviceCount
    {
        get
        {
            lock (_stateLock)
            {
                return _mappedDeviceCount;
            }
        }
    }

    public bool IsAdbAvailable
    {
        get
        {
            lock (_stateLock)
            {
                return _adbAvailable;
            }
        }
    }

    public event Action<string>? StatusChanged;

    public UsbAdbReverseManager(Func<string>? getCustomAdbPath = null)
    {
        _getCustomAdbPath = getCustomAdbPath ?? (() => string.Empty);
    }

    public void Start()
    {
        _ = Task.Run(() => MonitorLoopAsync(_cts.Token));
    }

    /// <summary>
    /// 手动刷新 USB 隧道（重新检测 ADB 并对当前所有在线设备重新执行 reverse）。
    /// </summary>
    public void RequestRefresh()
    {
        lock (_stateLock)
        {
            _forceRebind = true;
            _resolvedAdbPath = null;
        }
        try
        {
            if (_refreshSignal.CurrentCount == 0)
            {
                _refreshSignal.Release();
            }
        }
        catch
        {
            // 忽略并发释放异常
        }
    }

    private async Task MonitorLoopAsync(CancellationToken ct)
    {
        while (!ct.IsCancellationRequested)
        {
            try
            {
                await CheckOnceAsync(ct);
            }
            catch (OperationCanceledException)
            {
                break;
            }
            catch (Exception ex)
            {
                AppLogger.LogError("UsbAdbReverseManager.MonitorLoopAsync", ex);
            }

            try
            {
                await _refreshSignal.WaitAsync(PollInterval, ct);
            }
            catch (OperationCanceledException)
            {
                break;
            }
        }
    }

    private async Task CheckOnceAsync(CancellationToken ct)
    {
        var forceRebind = false;
        lock (_stateLock)
        {
            forceRebind = _forceRebind;
            _forceRebind = false;
        }

        var adbPath = _resolvedAdbPath;
        if (string.IsNullOrEmpty(adbPath) || !File.Exists(adbPath))
        {
            adbPath = ResolveAdbPath(_getCustomAdbPath());
            _resolvedAdbPath = adbPath;
        }

        if (string.IsNullOrEmpty(adbPath))
        {
            if (!_missingAdbLogged)
            {
                _missingAdbLogged = true;
                AppLogger.LogInfo("UsbAdbReverseManager", "未检测到 adb.exe，已静默禁用 USB 有线隧道（可在 config.json 中通过 AdbPath 指定路径）。");
            }
            UpdateState(adbAvailable: false, mappedCount: 0, statusText: "USB 隧道：未安装 ADB");
            _knownSerials.Clear();
            return;
        }

        _missingAdbLogged = false;

        var devicesOutput = await RunAdbCommandAsync(adbPath, "devices", ct);
        if (devicesOutput == null)
        {
            UpdateState(adbAvailable: true, mappedCount: 0, statusText: "USB 隧道：未检测到设备");
            _knownSerials.Clear();
            return;
        }

        var currentSerials = ParseOnlineSerials(devicesOutput);
        var setChanged = !currentSerials.SetEquals(_knownSerials);

        if (!setChanged && !forceRebind)
        {
            // 保持既有状态不变，避免每 3 秒重复执行 adb reverse
            if (currentSerials.Count == 0)
            {
                UpdateState(adbAvailable: true, mappedCount: 0, statusText: "USB 隧道：未检测到设备");
            }
            return;
        }

        _knownSerials = currentSerials;

        if (currentSerials.Count == 0)
        {
            UpdateState(adbAvailable: true, mappedCount: 0, statusText: "USB 隧道：未检测到设备");
            return;
        }

        int mapped = 0;
        foreach (var serial in currentSerials)
        {
            var result = await RunAdbCommandAsync(
                adbPath,
                $"-s \"{serial}\" reverse tcp:{ReversePort} tcp:{ReversePort}",
                ct);
            if (result != null)
            {
                mapped++;
            }
        }

        var status = mapped > 0
            ? $"USB 隧道：已映射 ({mapped} 台设备)"
            : "USB 隧道：映射失败，请重试";
        UpdateState(adbAvailable: true, mappedCount: mapped, statusText: status);
    }

    private void UpdateState(bool adbAvailable, int mappedCount, string statusText)
    {
        bool changed;
        lock (_stateLock)
        {
            changed = _adbAvailable != adbAvailable ||
                      _mappedDeviceCount != mappedCount ||
                      !string.Equals(_statusText, statusText, StringComparison.Ordinal);
            _adbAvailable = adbAvailable;
            _mappedDeviceCount = mappedCount;
            _statusText = statusText;
        }

        if (changed)
        {
            StatusChanged?.Invoke(statusText);
        }
    }

    private static string? ResolveAdbPath(string? customPath)
    {
        try
        {
            if (!string.IsNullOrWhiteSpace(customPath))
            {
                var expanded = Environment.ExpandEnvironmentVariables(customPath.Trim().Trim('"'));
                if (File.Exists(expanded))
                {
                    return expanded;
                }
            }

            // 1. 优先搜索系统 PATH 中的 adb.exe
            var envPath = Environment.GetEnvironmentVariable("PATH");
            if (!string.IsNullOrWhiteSpace(envPath))
            {
                foreach (var rawDir in envPath.Split(Path.PathSeparator, StringSplitOptions.RemoveEmptyEntries))
                {
                    try
                    {
                        var dir = rawDir.Trim().Trim('"');
                        if (string.IsNullOrEmpty(dir)) continue;
                        var candidate = Path.Combine(dir, "adb.exe");
                        if (File.Exists(candidate))
                        {
                            return candidate;
                        }
                    }
                    catch
                    {
                        // 忽略格式异常的 PATH 项
                    }
                }
            }

            // 2. 自动尝试 %LocalAppData%\Android\Sdk\platform-tools\adb.exe
            var localAppData = Environment.GetFolderPath(Environment.SpecialFolder.LocalApplicationData);
            if (!string.IsNullOrWhiteSpace(localAppData))
            {
                var sdkAdb = Path.Combine(localAppData, "Android", "Sdk", "platform-tools", "adb.exe");
                if (File.Exists(sdkAdb))
                {
                    return sdkAdb;
                }
            }
        }
        catch (Exception ex)
        {
            AppLogger.LogError("UsbAdbReverseManager.ResolveAdbPath", ex);
        }

        return null;
    }

    private static HashSet<string> ParseOnlineSerials(string output)
    {
        var serials = new HashSet<string>(StringComparer.Ordinal);
        using var reader = new StringReader(output);
        string? line;
        while ((line = reader.ReadLine()) != null)
        {
            var trimmed = line.Trim();
            if (string.IsNullOrEmpty(trimmed) ||
                trimmed.StartsWith("List of devices", StringComparison.OrdinalIgnoreCase) ||
                trimmed.StartsWith("*"))
            {
                continue;
            }

            var parts = trimmed.Split(new[] { ' ', '\t' }, StringSplitOptions.RemoveEmptyEntries);
            if (parts.Length >= 2 && string.Equals(parts[1], "device", StringComparison.OrdinalIgnoreCase))
            {
                serials.Add(parts[0]);
            }
        }
        return serials;
    }

    private static async Task<string?> RunAdbCommandAsync(string adbPath, string arguments, CancellationToken ct)
    {
        try
        {
            using var process = new Process
            {
                StartInfo = new ProcessStartInfo
                {
                    FileName = adbPath,
                    Arguments = arguments,
                    UseShellExecute = false,
                    CreateNoWindow = true,
                    RedirectStandardOutput = true,
                    RedirectStandardError = true
                }
            };

            if (!process.Start())
            {
                return null;
            }

            using var timeoutCts = CancellationTokenSource.CreateLinkedTokenSource(ct);
            timeoutCts.CancelAfter(CommandTimeout);

            var stdoutTask = process.StandardOutput.ReadToEndAsync(timeoutCts.Token);
            var stderrTask = process.StandardError.ReadToEndAsync(timeoutCts.Token);

            try
            {
                await process.WaitForExitAsync(timeoutCts.Token);
            }
            catch (OperationCanceledException)
            {
                try { process.Kill(entireProcessTree: true); } catch { }
                return null;
            }

            var stdout = await stdoutTask;
            _ = await stderrTask;
            return process.ExitCode == 0 ? stdout : null;
        }
        catch (OperationCanceledException)
        {
            throw;
        }
        catch (Exception ex)
        {
            AppLogger.LogError($"UsbAdbReverseManager.RunAdbCommandAsync({arguments})", ex);
            return null;
        }
    }

    public void Dispose()
    {
        _cts.Cancel();
        _cts.Dispose();
        _refreshSignal.Dispose();
    }
}
