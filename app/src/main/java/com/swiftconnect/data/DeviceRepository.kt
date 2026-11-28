package com.swiftconnect.data

import kotlinx.coroutines.flow.Flow

class DeviceRepository(db: AppDatabase) {
    private val mobileDao = db.mobileDao()
    private val peripheralDao = db.peripheralDao()

    val mobiles: Flow<List<MobileDeviceEntity>> = mobileDao.observeAll()
    val peripherals: Flow<List<PeripheralEntity>> = peripheralDao.observeAll()

    suspend fun addMobile(device: MobileDeviceEntity) = mobileDao.upsert(device)
    suspend fun addPeripheral(peripheral: PeripheralEntity) = peripheralDao.upsert(peripheral)
    suspend fun deleteMobile(deviceId: String) = mobileDao.deleteById(deviceId)
    suspend fun deletePeripheral(address: String) = peripheralDao.deleteByAddress(address)

    suspend fun getPeripheral(address: String) = peripheralDao.get(address)

    suspend fun getMobile(deviceId: String) = mobileDao.get(deviceId)
    suspend fun getPeripherals() = peripheralDao.getAll()
    suspend fun getMobiles() = mobileDao.getAll()
}