package com.swiftconnect.bluetooth

import android.app.Activity
import android.companion.AssociationInfo
import android.companion.AssociationRequest
import android.companion.BluetoothDeviceFilter
import android.companion.CompanionDeviceManager
import android.content.Context
import android.content.IntentSender
import android.util.Log

sealed interface AssociationResult {
    data class Created(val associationId: Int, val name: String, val address: String) : AssociationResult
    data class Failed(val reason: String) : AssociationResult
}

/** Wraps the Companion Device Manager association, as tested in BTProbe. */
object CompanionAssociation {
    private const val TAG = "SwiftConnect"

    /**
     * Shows Android's device chooser. [onPending] must launch the given IntentSender
     * (MainActivity does this). [onResult] fires once the user picks a device.
     */
    fun start(
        activity: Activity,
        onPending: (IntentSender) -> Unit,
        onResult: (AssociationResult) -> Unit
    ) {
        val cdm = activity.getSystemService(CompanionDeviceManager::class.java)
        val request = AssociationRequest.Builder()
            .addDeviceFilter(BluetoothDeviceFilter.Builder().build())
            .build()

        cdm.associate(request, activity.mainExecutor, object : CompanionDeviceManager.Callback() {
            override fun onAssociationPending(intentSender: IntentSender) {
                onPending(intentSender)
            }

            override fun onAssociationCreated(associationInfo: AssociationInfo) {
                val address = associationInfo.deviceMacAddress?.toString()?.uppercase()
                if (address == null) {
                    onResult(AssociationResult.Failed("Association has no Bluetooth address"))
                    return
                }
                val name = associationInfo.displayName?.toString() ?: address
                Log.i(TAG, "associated: $name ($address) id=${associationInfo.id}")
                onResult(AssociationResult.Created(associationInfo.id, name, address))
            }

            override fun onFailure(error: CharSequence?) {
                onResult(AssociationResult.Failed(error?.toString() ?: "Association failed"))
            }
        })
    }

    fun disassociate(context: Context, associationId: Int) {
        try {
            context.getSystemService(CompanionDeviceManager::class.java).disassociate(associationId)
        } catch (e: Exception) {
            Log.i(TAG, "disassociate failed: $e")
        }
    }
}