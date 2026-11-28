package com.swiftconnect

enum class DeviceType { MOBILE, PERIPHERAL }

sealed interface DeviceStatus {
    data class ConnectedTo(val name: String, val isThisPhone: Boolean = false) : DeviceStatus
    data object Nearby : DeviceStatus
    data object Offline : DeviceStatus
}

data class Device(
    val id: String,
    val address: String,
    val name: String,
    val type: DeviceType,
    val status: DeviceStatus,
)

fun DeviceStatus.label(): String = when (this) {
    is DeviceStatus.ConnectedTo -> "Connected to $name"
    DeviceStatus.Nearby -> "Nearby"
    DeviceStatus.Offline -> "Offline"
}