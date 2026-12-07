namespace ClipBridge.Win.Transport;

/// <summary>
/// 统一多通道优先级枚举（数值越小优先级越高，None 表示未连接）。
/// </summary>
public enum ChannelKind
{
    None = 0,
    Usb = 1,
    Lan = 2,
    WifiDirect = 3, // 预留占位，第二批实现
    Mesh = 4,
    CloudRelay = 5,
    Bluetooth = 6
}
