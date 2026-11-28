package com.swiftconnect.data

import androidx.room.Entity
import androidx.room.PrimaryKey

@Entity(tableName = "mobile_devices")
data class MobileDeviceEntity(
    @PrimaryKey val deviceId: String,   // app-generated ID, also advertised over BLE (Step 5)
    val name: String,
    val btAddress: String,              // shown in the popup
    val sharedSecret: String,           // from the one-time code (Step 6), base64
    val lastSeen: Long = 0L
)

@Entity(tableName = "peripherals")
data class PeripheralEntity(
    @PrimaryKey val address: String,    // earbuds' classic Bluetooth address
    val name: String,
    val cdmAssociationId: Int? = null
)