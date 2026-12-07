using System.Text.Json;

namespace ClipBridge.Win.Core;

public sealed class AppConfig
{
    public const string DefaultRelayUrl = "wss://broker.emqx.io:8084/mqtt";

    public string Token { get; set; } = string.Empty;
    public string SaveDirectory { get; set; } = GetDefaultSaveDirectory();
    public string AdbPath { get; set; } = string.Empty;
    public bool RelayEnabled { get; set; } = true;
    public string RelayUrl { get; set; } = DefaultRelayUrl;
    public string RelayPassphrase { get; set; } = string.Empty;

    public static string ConfigDir =>
        Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.ApplicationData), "ClipBridge");

    public static string ConfigFilePath => Path.Combine(ConfigDir, "config.json");
    private static string LegacyTokenFilePath => Path.Combine(ConfigDir, "token.txt");

    public static string GetDefaultSaveDirectory() =>
        Path.Combine(
            Environment.GetFolderPath(Environment.SpecialFolder.UserProfile),
            "Downloads",
            "ClipBridge");

    public static AppConfig LoadOrCreate()
    {
        Directory.CreateDirectory(ConfigDir);
        AppConfig? config = null;

        if (File.Exists(ConfigFilePath))
        {
            try
            {
                var json = File.ReadAllText(ConfigFilePath);
                config = JsonSerializer.Deserialize<AppConfig>(json);
            }
            catch (Exception ex)
            {
                AppLogger.LogError("AppConfig.LoadOrCreate", ex);
            }
        }

        config ??= new AppConfig();

        var dirty = !File.Exists(ConfigFilePath);

        if (string.IsNullOrWhiteSpace(config.Token) || config.Token.Trim().Length < 4)
        {
            var migrated = TryReadLegacyToken();
            config.Token = migrated ?? Random.Shared.Next(100000, 999999).ToString();
            dirty = true;
        }
        else
        {
            config.Token = config.Token.Trim();
        }

        if (string.IsNullOrWhiteSpace(config.SaveDirectory))
        {
            config.SaveDirectory = GetDefaultSaveDirectory();
            dirty = true;
        }

        if (string.IsNullOrWhiteSpace(config.RelayUrl))
        {
            config.RelayUrl = DefaultRelayUrl;
            dirty = true;
        }
        else
        {
            config.RelayUrl = config.RelayUrl.Trim();
        }

        config.AdbPath = (config.AdbPath ?? string.Empty).Trim();
        config.RelayPassphrase = (config.RelayPassphrase ?? string.Empty).Trim();

        try
        {
            Directory.CreateDirectory(config.SaveDirectory);
        }
        catch (Exception ex)
        {
            AppLogger.LogError("AppConfig.CreateSaveDirectory", ex);
            config.SaveDirectory = GetDefaultSaveDirectory();
            Directory.CreateDirectory(config.SaveDirectory);
            dirty = true;
        }

        if (dirty)
        {
            config.Save();
        }

        return config;
    }

    public void Save()
    {
        Directory.CreateDirectory(ConfigDir);
        var json = JsonSerializer.Serialize(this, new JsonSerializerOptions { WriteIndented = true });
        File.WriteAllText(ConfigFilePath, json);
    }

    private static string? TryReadLegacyToken()
    {
        try
        {
            if (File.Exists(LegacyTokenFilePath))
            {
                var existing = File.ReadAllText(LegacyTokenFilePath).Trim();
                if (existing.Length >= 4) return existing;
            }
        }
        catch
        {
            // 忽略旧文件读取异常
        }
        return null;
    }
}
