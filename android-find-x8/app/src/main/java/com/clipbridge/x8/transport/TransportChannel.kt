package com.clipbridge.x8.transport

/**
 * 统一多通道优先级枚举（按从高到低排列，与 Win11 端严格对齐）。
 */
enum class TransportChannel(val priority: Int, val capsuleLabel: String) {
    USB(1, "USB"),
    LAN(2, "Wi-Fi"),
    WIFI_DIRECT(3, "直连"), // 预留占位，第二批实现
    MESH(4, "组网"),
    CLOUD_RELAY(5, "云端"),
    BLUETOOTH(6, "蓝牙"),
    NONE(99, "待连接");

    val isDirectTcp: Boolean
        get() = this == USB || this == LAN || this == MESH
}
