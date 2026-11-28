package com.swiftconnect.data

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase

@Database(
    entities = [MobileDeviceEntity::class, PeripheralEntity::class],
    version = 1,
    exportSchema = false
)
abstract class AppDatabase : RoomDatabase() {
    abstract fun mobileDao(): MobileDeviceDao
    abstract fun peripheralDao(): PeripheralDao

    companion object {
        @Volatile private var instance: AppDatabase? = null

        // Singleton: the foreground service (Step 7) will use the same instance.
        fun get(context: Context): AppDatabase =
            instance ?: synchronized(this) {
                instance ?: Room.databaseBuilder(
                    context.applicationContext,
                    AppDatabase::class.java,
                    "swiftconnect.db"
                ).build().also { instance = it }
            }
    }
}