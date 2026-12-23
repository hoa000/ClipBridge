using System.Text.Json;
using ClipBridge.Win.Transport;

namespace ClipBridge.Win.Core;

public enum TransferTaskStatus
{
    Active,
    Paused,
    Completed,
    Cancelled,
    Failed
}

public sealed class TransferTaskItem
{
    public string TransferId { get; set; } = string.Empty;
    public string BatchId { get; set; } = string.Empty;
    public TransferDirection Direction { get; set; }
    public bool ViaBluetooth { get; set; }
    public string ChannelLabel { get; set; } = string.Empty;
    public string FileName { get; set; } = string.Empty;
    public string? LocalPath { get; set; }
    public string? PartPath { get; set; }
    public string? MimeType { get; set; }
    public int FileIndex { get; set; }
    public int TotalFiles { get; set; } = 1;
    public long TransferredBytes { get; set; }
    public long TotalBytes { get; set; }
    public double BytesPerSecond { get; set; }
    public TransferTaskStatus Status { get; set; } = TransferTaskStatus.Active;
    public string? Message { get; set; }
    public DateTime UpdatedAtUtc { get; set; } = DateTime.UtcNow;

    public int Percent => TotalBytes > 0
        ? (int)Math.Clamp(Math.Round((double)TransferredBytes * 100.0 / TotalBytes), 0, 100)
        : (Status == TransferTaskStatus.Completed ? 100 : 0);

    public TransferTaskItem Clone() => new()
    {
        TransferId = TransferId,
        BatchId = BatchId,
        Direction = Direction,
        ViaBluetooth = ViaBluetooth,
        ChannelLabel = ChannelLabel,
        FileName = FileName,
        LocalPath = LocalPath,
        PartPath = PartPath,
        MimeType = MimeType,
        FileIndex = FileIndex,
        TotalFiles = TotalFiles,
        TransferredBytes = TransferredBytes,
        TotalBytes = TotalBytes,
        BytesPerSecond = BytesPerSecond,
        Status = Status,
        Message = Message,
        UpdatedAtUtc = UpdatedAtUtc
    };
}

public sealed class TransferManager
{
    private const int MaxHistoryItems = 100;
    private static readonly string StorePath = Path.Combine(
        Environment.GetFolderPath(Environment.SpecialFolder.LocalApplicationData),
        "ClipBridge",
        "transfers.json");

    private readonly object _lock = new();
    private readonly List<TransferTaskItem> _items = new();
    private long _lastPersistTick;

    public event Action<IReadOnlyList<TransferTaskItem>>? TasksChanged;

    public TransferManager()
    {
        LoadFromDisk();
    }

    public static string GetPartsDirectory(string saveDir)
    {
        var baseDir = string.IsNullOrWhiteSpace(saveDir) ? AppConfig.GetDefaultSaveDirectory() : saveDir;
        var partsDir = Path.Combine(baseDir, ".clipbridge_parts");
        Directory.CreateDirectory(partsDir);
        return partsDir;
    }

    public static string GetPartFilePath(string saveDir, string transferId)
    {
        var safeId = SanitizeId(transferId);
        return Path.Combine(GetPartsDirectory(saveDir), $"{safeId}.part");
    }

    public static string SanitizeId(string raw)
    {
        if (string.IsNullOrWhiteSpace(raw)) return Guid.NewGuid().ToString("N");
        var chars = raw.Where(c => char.IsLetterOrDigit(c) || c == '-' || c == '_').ToArray();
        return chars.Length == 0 ? Guid.NewGuid().ToString("N") : new string(chars);
    }

    public IReadOnlyList<TransferTaskItem> GetSnapshot()
    {
        lock (_lock)
        {
            return _items
                .OrderByDescending(x => x.Status == TransferTaskStatus.Active)
                .ThenByDescending(x => x.Status == TransferTaskStatus.Paused)
                .ThenByDescending(x => x.UpdatedAtUtc)
                .Select(x => x.Clone())
                .ToList();
        }
    }

    public TransferTaskItem? GetById(string id)
    {
        if (string.IsNullOrWhiteSpace(id)) return null;
        lock (_lock)
        {
            var found = _items.FirstOrDefault(x =>
                string.Equals(x.TransferId, id, StringComparison.Ordinal) ||
                string.Equals(x.BatchId, id, StringComparison.Ordinal));
            return found?.Clone();
        }
    }

    public IReadOnlyList<TransferTaskItem> GetBatchItems(string batchId)
    {
        if (string.IsNullOrWhiteSpace(batchId)) return Array.Empty<TransferTaskItem>();
        lock (_lock)
        {
            return _items
                .Where(x => string.Equals(x.BatchId, batchId, StringComparison.Ordinal))
                .OrderBy(x => x.FileIndex)
                .Select(x => x.Clone())
                .ToList();
        }
    }

    public void Upsert(TransferTaskItem item, bool forcePersist = true)
    {
        List<TransferTaskItem> snapshot;
        lock (_lock)
        {
            var existing = _items.FirstOrDefault(x =>
                string.Equals(x.TransferId, item.TransferId, StringComparison.Ordinal));
            if (existing != null)
            {
                existing.BatchId = item.BatchId;
                existing.Direction = item.Direction;
                existing.ViaBluetooth = item.ViaBluetooth;
                existing.ChannelLabel = item.ChannelLabel;
                existing.FileName = item.FileName;
                if (!string.IsNullOrEmpty(item.LocalPath)) existing.LocalPath = item.LocalPath;
                if (!string.IsNullOrEmpty(item.PartPath)) existing.PartPath = item.PartPath;
                if (!string.IsNullOrEmpty(item.MimeType)) existing.MimeType = item.MimeType;
                existing.FileIndex = item.FileIndex;
                existing.TotalFiles = item.TotalFiles;
                existing.TransferredBytes = item.TransferredBytes;
                if (item.TotalBytes > 0) existing.TotalBytes = item.TotalBytes;
                existing.BytesPerSecond = item.BytesPerSecond;
                existing.Status = item.Status;
                existing.Message = item.Message;
                existing.UpdatedAtUtc = DateTime.UtcNow;
            }
            else
            {
                var copy = item.Clone();
                copy.UpdatedAtUtc = DateTime.UtcNow;
                _items.Add(copy);
                TrimHistoryLocked();
            }

            if (forcePersist || Environment.TickCount64 - _lastPersistTick >= 1500)
            {
                SaveToDiskLocked();
            }
            snapshot = BuildSnapshotLocked();
        }
        TasksChanged?.Invoke(snapshot);
    }

    public void UpdateProgress(
        string transferId,
        long transferredBytes,
        long totalBytes,
        double bytesPerSecond,
        TransferTaskStatus status = TransferTaskStatus.Active,
        string? message = null,
        string? localPath = null,
        string? partPath = null,
        bool forcePersist = false)
    {
        List<TransferTaskItem>? snapshot = null;
        lock (_lock)
        {
            var existing = _items.FirstOrDefault(x =>
                string.Equals(x.TransferId, transferId, StringComparison.Ordinal));
            if (existing == null) return;

            existing.TransferredBytes = transferredBytes;
            if (totalBytes > 0) existing.TotalBytes = totalBytes;
            existing.BytesPerSecond = bytesPerSecond;
            existing.Status = status;
            if (message != null) existing.Message = message;
            if (!string.IsNullOrEmpty(localPath)) existing.LocalPath = localPath;
            if (!string.IsNullOrEmpty(partPath)) existing.PartPath = partPath;
            existing.UpdatedAtUtc = DateTime.UtcNow;

            if (forcePersist || status != TransferTaskStatus.Active || Environment.TickCount64 - _lastPersistTick >= 1500)
            {
                SaveToDiskLocked();
            }
            snapshot = BuildSnapshotLocked();
        }
        TasksChanged?.Invoke(snapshot);
    }

    public void Remove(string transferId)
    {
        List<TransferTaskItem> snapshot;
        lock (_lock)
        {
            _items.RemoveAll(x => string.Equals(x.TransferId, transferId, StringComparison.Ordinal));
            SaveToDiskLocked();
            snapshot = BuildSnapshotLocked();
        }
        TasksChanged?.Invoke(snapshot);
    }

    public void ClearCompleted()
    {
        List<TransferTaskItem> snapshot;
        lock (_lock)
        {
            _items.RemoveAll(x => x.Status is TransferTaskStatus.Completed or TransferTaskStatus.Cancelled or TransferTaskStatus.Failed);
            SaveToDiskLocked();
            snapshot = BuildSnapshotLocked();
        }
        TasksChanged?.Invoke(snapshot);
    }

    private void TrimHistoryLocked()
    {
        if (_items.Count <= MaxHistoryItems) return;
        var removable = _items
            .Where(x => x.Status is TransferTaskStatus.Completed or TransferTaskStatus.Cancelled or TransferTaskStatus.Failed)
            .OrderBy(x => x.UpdatedAtUtc)
            .Take(_items.Count - MaxHistoryItems)
            .ToList();
        foreach (var item in removable)
        {
            _items.Remove(item);
        }
    }

    private List<TransferTaskItem> BuildSnapshotLocked() =>
        _items
            .OrderByDescending(x => x.Status == TransferTaskStatus.Active)
            .ThenByDescending(x => x.Status == TransferTaskStatus.Paused)
            .ThenByDescending(x => x.UpdatedAtUtc)
            .Select(x => x.Clone())
            .ToList();

    private void LoadFromDisk()
    {
        try
        {
            if (!File.Exists(StorePath)) return;
            var json = File.ReadAllText(StorePath);
            var loaded = JsonSerializer.Deserialize<List<TransferTaskItem>>(json);
            if (loaded == null) return;

            lock (_lock)
            {
                _items.Clear();
                foreach (var item in loaded)
                {
                    if (string.IsNullOrWhiteSpace(item.TransferId)) continue;
                    // 上次退出时仍处于 Active 的任务，恢复为 Paused 以便用户继续
                    if (item.Status == TransferTaskStatus.Active)
                    {
                        item.Status = TransferTaskStatus.Paused;
                        item.BytesPerSecond = 0;
                        item.Message = "上次传输已中断，可点击继续";
                    }
                    _items.Add(item);
                }
            }
        }
        catch (Exception ex)
        {
            AppLogger.LogError("TransferManager.LoadFromDisk", ex);
        }
    }

    private void SaveToDiskLocked()
    {
        try
        {
            _lastPersistTick = Environment.TickCount64;
            var dir = Path.GetDirectoryName(StorePath);
            if (!string.IsNullOrEmpty(dir)) Directory.CreateDirectory(dir);
            var json = JsonSerializer.Serialize(_items, new JsonSerializerOptions { WriteIndented = false });
            File.WriteAllText(StorePath, json);
        }
        catch (Exception ex)
        {
            AppLogger.LogError("TransferManager.SaveToDiskLocked", ex);
        }
    }
}
