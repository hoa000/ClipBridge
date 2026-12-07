namespace ClipBridge.Win.Core;

public static class AppLogger
{
    private static readonly object FileLock = new();

    public static string LogFilePath
    {
        get
        {
            var dir = Path.Combine(
                Environment.GetFolderPath(Environment.SpecialFolder.ApplicationData),
                "ClipBridge");
            return Path.Combine(dir, "error.log");
        }
    }

    public static void LogError(string context, Exception? ex)
    {
        var body = ex == null ? "Unknown error" : ex.ToString();
        WriteLine("ERROR", context, body);
    }

    public static void LogInfo(string context, string message)
    {
        WriteLine("INFO", context, message);
    }

    private static void WriteLine(string level, string context, string body)
    {
        try
        {
            var path = LogFilePath;
            var dir = Path.GetDirectoryName(path);
            if (!string.IsNullOrEmpty(dir))
            {
                Directory.CreateDirectory(dir);
            }

            var message = $"[{DateTime.Now:yyyy-MM-dd HH:mm:ss}] [{level}] [{context}] {body}{Environment.NewLine}";

            lock (FileLock)
            {
                File.AppendAllText(path, message);
            }
        }
        catch
        {
            // 日志写入失败不再抛出二次异常
        }
    }
}
