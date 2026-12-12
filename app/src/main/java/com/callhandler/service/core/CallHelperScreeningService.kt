package com.callhandler.service.core

import android.os.Build
import android.telecom.Call
import android.telecom.CallScreeningService
import android.util.Log
import androidx.annotation.RequiresApi

/**
 * Optional passive [CallScreeningService] (API 29+) that delivers the incoming
 * phone number instantaneously when the user grants the Caller ID & Spam role.
 *
 * Never blocks, rejects, or silences calls — strictly forwards the incoming
 * number to [CallSessionGuard] / [CallHandlerService] to avoid CallLog polling delays.
 */
@RequiresApi(Build.VERSION_CODES.Q)
class CallHelperScreeningService : CallScreeningService() {

    override fun onScreenCall(callDetails: Call.Details) {
        try {
            if (callDetails.callDirection == Call.Details.DIRECTION_INCOMING) {
                val number = callDetails.handle?.schemeSpecificPart?.takeIf { it.isNotBlank() }
                if (number != null) {
                    Log.d(TAG, "CallScreeningService captured incoming call number")
                    CallSessionGuard.recordScreenedNumber(number)
                    CallHandlerService.activeInstance?.deliverIncomingNumber(number, "CALL_SCREENING")
                }
            }
        } finally {
            respondToCall(callDetails, CallResponse.Builder().build())
        }
    }

    companion object {
        private const val TAG = "CallScreeningSvc"
    }
}
