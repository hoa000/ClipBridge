using System.Buffers.Binary;
using System.Security.Cryptography;
using System.Text;

namespace ClipBridge.Win.Protocol;

public enum FrameType : byte
{
    Text = 0x01,
    Image = 0x02,
    Heartbeat = 0x03,
    Auth = 0x04,
    FileOffer = 0x05,
    FileStart = 0x06,
    FileChunk = 0x07,
    FileEnd = 0x08,
    FileAbort = 0x09,
    FilePause = 0x0A,
    FileResumeQuery = 0x0B,
    FileResumeOffset = 0x0C
}

public sealed record ClipFrame(FrameType Type, byte[] Sha256, byte[] Payload)
{
    public const int HeaderSize = 1 + 32 + 4; // 37 bytes
    public const int MaxPayloadBytes = 10 * 1024 * 1024; // 10 MB
    public const int FileChunkBytes = 32 * 1024; // 32 KB

    public string HashHex => Convert.ToHexString(Sha256);

    public static ClipFrame CreateText(string text)
    {
        var bytes = Encoding.UTF8.GetBytes(text);
        return new ClipFrame(FrameType.Text, SHA256.HashData(bytes), bytes);
    }

    public static ClipFrame CreateImage(byte[] imageBytes)
    {
        if (imageBytes.Length > MaxPayloadBytes)
            throw new InvalidOperationException("图片超过 10MB 上限");
        return new ClipFrame(FrameType.Image, SHA256.HashData(imageBytes), imageBytes);
    }

    public static ClipFrame CreateAuth(string token)
    {
        var bytes = Encoding.UTF8.GetBytes(token);
        return new ClipFrame(FrameType.Auth, SHA256.HashData(bytes), bytes);
    }

    public static ClipFrame CreateHeartbeat(string tag = "")
    {
        var bytes = string.IsNullOrEmpty(tag) ? Array.Empty<byte>() : Encoding.UTF8.GetBytes(tag);
        return new ClipFrame(FrameType.Heartbeat, new byte[32], bytes);
    }

    public static ClipFrame CreateFileOffer(string offerJson)
    {
        var bytes = Encoding.UTF8.GetBytes(offerJson);
        return new ClipFrame(FrameType.FileOffer, SHA256.HashData(bytes), bytes);
    }

    public static ClipFrame CreateFileStart(string metaJson)
    {
        var bytes = Encoding.UTF8.GetBytes(metaJson);
        return new ClipFrame(FrameType.FileStart, SHA256.HashData(bytes), bytes);
    }

    public static ClipFrame CreateFileChunk(byte[] chunk)
    {
        return new ClipFrame(FrameType.FileChunk, new byte[32], chunk);
    }

    public static ClipFrame CreateFileEnd(string transferId = "")
    {
        var bytes = string.IsNullOrEmpty(transferId) ? Array.Empty<byte>() : Encoding.UTF8.GetBytes(transferId);
        return new ClipFrame(FrameType.FileEnd, new byte[32], bytes);
    }

    public static ClipFrame CreateFileAbort(string transferId = "")
    {
        var bytes = string.IsNullOrEmpty(transferId) ? Array.Empty<byte>() : Encoding.UTF8.GetBytes(transferId);
        return new ClipFrame(FrameType.FileAbort, new byte[32], bytes);
    }

    public static ClipFrame CreateFilePause(string json)
    {
        var bytes = string.IsNullOrEmpty(json) ? Array.Empty<byte>() : Encoding.UTF8.GetBytes(json);
        return new ClipFrame(FrameType.FilePause, new byte[32], bytes);
    }

    public static ClipFrame CreateFileResumeQuery(string json)
    {
        var bytes = Encoding.UTF8.GetBytes(json);
        return new ClipFrame(FrameType.FileResumeQuery, new byte[32], bytes);
    }

    public static ClipFrame CreateFileResumeOffset(string json)
    {
        var bytes = Encoding.UTF8.GetBytes(json);
        return new ClipFrame(FrameType.FileResumeOffset, new byte[32], bytes);
    }

    public byte[] Serialize()
    {
        var buffer = new byte[HeaderSize + Payload.Length];
        buffer[0] = (byte)Type;
        Buffer.BlockCopy(Sha256, 0, buffer, 1, 32);
        BinaryPrimitives.WriteInt32BigEndian(buffer.AsSpan(33, 4), Payload.Length);
        if (Payload.Length > 0)
        {
            Buffer.BlockCopy(Payload, 0, buffer, HeaderSize, Payload.Length);
        }
        return buffer;
    }

    public static ClipFrame? Deserialize(ReadOnlySpan<byte> data)
    {
        if (data.Length < HeaderSize) return null;
        var type = (FrameType)data[0];
        var hash = data.Slice(1, 32).ToArray();
        var len = BinaryPrimitives.ReadInt32BigEndian(data.Slice(33, 4));
        if (len < 0 || len > MaxPayloadBytes || data.Length < HeaderSize + len) return null;
        var payload = data.Slice(HeaderSize, len).ToArray();
        return new ClipFrame(type, hash, payload);
    }

    public static async Task<ClipFrame?> ReadFromStreamAsync(Stream stream, CancellationToken ct)
    {
        var header = new byte[HeaderSize];
        if (!await ReadExactAsync(stream, header, ct)) return null;

        var type = (FrameType)header[0];
        var hash = new byte[32];
        Buffer.BlockCopy(header, 1, hash, 0, 32);
        var len = BinaryPrimitives.ReadInt32BigEndian(header.AsSpan(33, 4));
        if (len < 0 || len > MaxPayloadBytes) return null;

        var payload = len == 0 ? Array.Empty<byte>() : new byte[len];
        if (len > 0 && !await ReadExactAsync(stream, payload, ct)) return null;

        return new ClipFrame(type, hash, payload);
    }

    private static async Task<bool> ReadExactAsync(Stream stream, byte[] buffer, CancellationToken ct)
    {
        int offset = 0;
        while (offset < buffer.Length)
        {
            int read = await stream.ReadAsync(buffer.AsMemory(offset, buffer.Length - offset), ct);
            if (read == 0) return false;
            offset += read;
        }
        return true;
    }
}
