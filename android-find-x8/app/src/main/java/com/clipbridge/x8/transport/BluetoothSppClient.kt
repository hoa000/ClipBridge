package com.clipbridge.x8.transport

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothSocket
import android.content.Context
import com.clipbridge.x8.protocol.ClipFrame
import com.clipbridge.x8.protocol.FrameType
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.OutputStream
import java.util.UUID

class BluetoothSppClient(
    private val context: Context,
    private val onStateChanged: (Boolean) -> Unit,
    private val onFrameReceived: (ClipFrame) -> Unit
) {
    private val serviceUuid: UUID = UUID.fromString("8f3c6b20-9a14-4d2e-8b71-5c9e1a3f7d02")
    private var socket: BluetoothSocket? = null
    private var outStream: OutputStream? = null

    @Volatile
    var isConnected: Boolean = false
        private set

    companion object {
        @SuppressLint("MissingPermission")
        fun getBondedDevices(context: Context): List<BluetoothDevice> {
            val manager = context.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager
            val adapter: BluetoothAdapter = manager.adapter ?: return emptyList()
            return adapter.bondedDevices?.toList() ?: emptyList()
        }
    }

    @SuppressLint("MissingPermission")
    fun getBondedDevices(): List<BluetoothDevice> = getBondedDevices(context)

    @SuppressLint("MissingPermission")
    suspend fun connectAndListen(macAddress: String, token: String) = withContext(Dispatchers.IO) {
        disconnect()
        val manager = context.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager
        val device = manager.adapter?.getRemoteDevice(macAddress) ?: return@withContext

        try {
            val s = device.createRfcommSocketToServiceRecord(serviceUuid)
            s.connect()
            socket = s
            outStream = s.outputStream
            outStream?.write(ClipFrame.createAuth(token).serialize())
            outStream?.flush()

            isConnected = true
            onStateChanged(true)

            val input = s.inputStream
            while (isConnected) {
                val frame = ClipFrame.readFromStream(input) ?: break
                if (frame.type == FrameType.TEXT) {
                    onFrameReceived(frame)
                }
            }
        } catch (_: Exception) {
        } finally {
            disconnect()
        }
    }

    @Synchronized
    fun sendText(frame: ClipFrame): Boolean {
        if (!isConnected || frame.type != FrameType.TEXT) return false
        return try {
            outStream?.write(frame.serialize())
            outStream?.flush()
            true
        } catch (_: Exception) {
            false
        }
    }

    fun disconnect() {
        val wasConnected = isConnected
        isConnected = false
        try { socket?.close() } catch (_: Exception) {}
        socket = null
        outStream = null
        if (wasConnected) onStateChanged(false)
    }
}
