package com.swiftconnect.data

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import kotlinx.coroutines.flow.Flow

@Dao
interface MobileDeviceDao {
    @Query("SELECT * FROM mobile_devices ORDER BY name")
    fun observeAll(): Flow<List<MobileDeviceEntity>>

    @Query("SELECT * FROM mobile_devices")
    suspend fun getAll(): List<MobileDeviceEntity>

    @Query("SELECT * FROM mobile_devices WHERE deviceId = :id")
    suspend fun get(id: String): MobileDeviceEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(device: MobileDeviceEntity)

    @Query("DELETE FROM mobile_devices WHERE deviceId = :id")
    suspend fun deleteById(id: String)
}

@Dao
interface PeripheralDao {
    @Query("SELECT * FROM peripherals ORDER BY name")
    fun observeAll(): Flow<List<PeripheralEntity>>

    @Query("SELECT * FROM peripherals")
    suspend fun getAll(): List<PeripheralEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(peripheral: PeripheralEntity)

    @Query("DELETE FROM peripherals WHERE address = :address")
    suspend fun deleteByAddress(address: String)

    @Query("SELECT * FROM peripherals WHERE address = :address")
    suspend fun get(address: String): PeripheralEntity?
}