package com.clipbridge.x8.protocol

import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest

enum class FrameType(val code: Byte) {
    TEXT(0x01),
    IMAGE(0x02),
    HEARTBEAT(0x03),
    AUTH(0x04),
    FILE_OFFER(0x05),
    FILE_START(0x06),
    FILE_CHUNK(0x07),
    FILE_END(0x08),
    FILE_ABORT(0x09),
    FILE_PAUSE(0x0A),
    FILE_RESUME_QUERY(0x0B),
    FILE_RESUME_OFFSET(0x0C);

    companion object {
        fun fromCode(code: Byte): FrameType? = entries.firstOrNull { it.code == code }
    }
}

class ClipFrame(
    val type: FrameType,
    val sha256: ByteArray,
    val payload: ByteArray
) {
    val hashHex: String by lazy { sha256.joinToString("") { "%02X".format(it) } }

    fun serialize(): ByteArray {
        val buf = ByteBuffer.allocate(HEADER_SIZE + payload.size).order(ByteOrder.BIG_ENDIAN)
        buf.put(type.code)
        buf.put(sha256)
        buf.putInt(payload.size)
        buf.put(payload)
        return buf.array()
    }

    companion object {
        const val HEADER_SIZE = 37 // 1 + 32 + 4
        const val MAX_PAYLOAD_BYTES = 10 * 1024 * 1024 // 10 MB
        const val FILE_CHUNK_BYTES = 32 * 1024 // 32 KB

        private fun sha256(bytes: ByteArray): ByteArray =
            MessageDigest.getInstance("SHA-256").digest(bytes)

        fun createText(text: String): ClipFrame {
            val bytes = text.toByteArray(Charsets.UTF_8)
            return ClipFrame(FrameType.TEXT, sha256(bytes), bytes)
        }

        fun createImage(bytes: ByteArray): ClipFrame {
            require(bytes.size <= MAX_PAYLOAD_BYTES) { "图片超过 10MB 上限" }
            return ClipFrame(FrameType.IMAGE, sha256(bytes), bytes)
        }

        fun createAuth(token: String): ClipFrame {
            val bytes = token.toByteArray(Charsets.UTF_8)
            return ClipFrame(FrameType.AUTH, sha256(bytes), bytes)
        }

        fun createHeartbeat(tag: String = ""): ClipFrame {
            val bytes = if (tag.isEmpty()) ByteArray(0) else tag.toByteArray(Charsets.UTF_8)
            return ClipFrame(FrameType.HEARTBEAT, ByteArray(32), bytes)
        }

        fun createFileStart(metaJson: String): ClipFrame {
            val bytes = metaJson.toByteArray(Charsets.UTF_8)
            return ClipFrame(FrameType.FILE_START, sha256(bytes), bytes)
        }

        fun createFileChunk(chunk: ByteArray): ClipFrame {
            return ClipFrame(FrameType.FILE_CHUNK, ByteArray(32), chunk)
        }

        fun createFileEnd(transferId: String = ""): ClipFrame {
            val bytes = transferId.toByteArray(Charsets.UTF_8)
            return ClipFrame(FrameType.FILE_END, ByteArray(32), bytes)
        }

        fun createFileAbort(transferId: String = ""): ClipFrame {
            val bytes = transferId.toByteArray(Charsets.UTF_8)
            return ClipFrame(FrameType.FILE_ABORT, ByteArray(32), bytes)
        }

        fun createFilePause(json: String): ClipFrame {
            val bytes = json.toByteArray(Charsets.UTF_8)
            return ClipFrame(FrameType.FILE_PAUSE, ByteArray(32), bytes)
        }

        fun createFileResumeQuery(json: String): ClipFrame {
            val bytes = json.toByteArray(Charsets.UTF_8)
            return ClipFrame(FrameType.FILE_RESUME_QUERY, ByteArray(32), bytes)
        }

        fun createFileResumeOffset(json: String): ClipFrame {
            val bytes = json.toByteArray(Charsets.UTF_8)
            return ClipFrame(FrameType.FILE_RESUME_OFFSET, ByteArray(32), bytes)
        }

        fun deserialize(bytes: ByteArray): ClipFrame? {
            if (bytes.size < HEADER_SIZE) return null
            val type = FrameType.fromCode(bytes[0]) ?: return null
            val hash = bytes.copyOfRange(1, 33)
            val len = ByteBuffer.wrap(bytes, 33, 4).order(ByteOrder.BIG_ENDIAN).int
            if (len < 0 || len > MAX_PAYLOAD_BYTES || bytes.size < HEADER_SIZE + len) return null
            val payload = bytes.copyOfRange(HEADER_SIZE, HEADER_SIZE + len)
            return ClipFrame(type, hash, payload)
        }

        fun readFromStream(input: InputStream): ClipFrame? {
            val header = ByteArray(HEADER_SIZE)
            if (!readExact(input, header)) return null
            val type = FrameType.fromCode(header[0]) ?: return null
            val hash = header.copyOfRange(1, 33)
            val len = ByteBuffer.wrap(header, 33, 4).order(ByteOrder.BIG_ENDIAN).int
            if (len < 0 || len > MAX_PAYLOAD_BYTES) return null
            val payload = ByteArray(len)
            if (len > 0 && !readExact(input, payload)) return null
            return ClipFrame(type, hash, payload)
        }

        private fun readExact(input: InputStream, target: ByteArray): Boolean {
            var offset = 0
            while (offset < target.size) {
                val read = input.read(target, offset, target.size - offset)
                if (read <= 0) return false
                offset += read
            }
            return true
        }
    }
}
