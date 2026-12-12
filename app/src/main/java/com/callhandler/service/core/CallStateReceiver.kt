package com.callhandler.service.core

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.telephony.TelephonyManager
import android.util.Log

/**
 * Receives PHONE_STATE broadcasts and forwards them to [CallHandlerService].
 *
 * For RINGING events, the service is started via [FgsStarterActivity] — a
 * transparent trampoline activity that briefly makes the app TOP. This
 * guarantees the foreground service can start with MICROPHONE type on
 * Android 14+, even on self-calls where the broadcast-receiver context
 * alone doesn't provide sufficient FGS type exemptions.
 *
 * Uses [CallSessionGuard] to invalidate stale RINGING launches when the user
 * picks up or rejects the call immediately (OFFHOOK / IDLE).
 */
class CallStateReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != TelephonyManager.ACTION_PHONE_STATE_CHANGED) return

        val state = intent.getStringExtra(TelephonyManager.EXTRA_STATE) ?: return
        val number = intent.getStringExtra(TelephonyManager.EXTRA_INCOMING_NUMBER)

        when (state) {
            TelephonyManager.EXTRA_STATE_RINGING -> {
                if (!CallSessionGuard.isSystemPhoneRinging(context)) {
                    Log.i(TAG, "Ignoring RINGING broadcast — system phone state is no longer RINGING")
                    return
                }

                // If service is already active and ringing, deliver number in-process without
                // re-launching the trampoline Activity.
                val existing = CallHandlerService.activeInstance
                if (existing != null && existing.isCurrentlyRinging()) {
                    Log.d(TAG, "Service already ringing — delivering incoming number in-process")
                    if (!number.isNullOrBlank()) {
                        existing.deliverIncomingNumber(number, CallHandlerService.IDENTITY_SOURCE_PHONE_STATE)
                    }
                    return
                }

                val ringGeneration = CallSessionGuard.onRingingBroadcast()

                // Start via trampoline activity so the app is TOP when
                // startForegroundService is called -> FGS mic type is granted.
                val trampolineIntent = FgsStarterActivity.createIntent(
                    context = context,
                    serviceAction = CallHandlerService.ACTION_RINGING,
                    number = number,
                    identitySource = CallHandlerService.IDENTITY_SOURCE_PHONE_STATE,
                    ringGeneration = ringGeneration
                )
                runCatching { context.startActivity(trampolineIntent) }
                    .onFailure {
                        if (CallSessionGuard.isGenerationTerminated(ringGeneration) ||
                            !CallSessionGuard.isSystemPhoneRinging(context)
                        ) {
                            Log.i(TAG, "Aborting direct FGS fallback — call already answered/ended")
                            return
                        }
                        // Fallback: try starting the service directly
                        Log.w(TAG, "Trampoline activity failed, falling back to direct start: ${it.message}")
                        val serviceIntent = Intent(context, CallHandlerService::class.java).apply {
                            action = CallHandlerService.ACTION_RINGING
                            if (number != null) putExtra(CallHandlerService.EXTRA_NUMBER, number)
                            putExtra(
                                CallHandlerService.EXTRA_IDENTITY_SOURCE,
                                CallHandlerService.IDENTITY_SOURCE_PHONE_STATE
                            )
                            putExtra(CallHandlerService.EXTRA_RING_GENERATION, ringGeneration)
                        }
                        runCatching { context.startForegroundService(serviceIntent) }
                            .onFailure { e2 ->
                                Log.e(
                                    TAG,
                                    "Foreground service start failed: ${e2.message}. " +
                                        "Check battery optimization and background execution restrictions."
                                )
                            }
                    }
            }

            TelephonyManager.EXTRA_STATE_OFFHOOK -> {
                CallSessionGuard.onTerminalCallState()
                com.callhandler.service.debug.CallDebugTracker.recordActiveCallState()
                val active = CallHandlerService.activeInstance
                if (active != null) {
                    active.onCallAnsweredFast()
                }
            }

            TelephonyManager.EXTRA_STATE_IDLE -> {
                CallSessionGuard.onTerminalCallState()
                com.callhandler.service.debug.CallDebugTracker.onCallEnded()
                val active = CallHandlerService.activeInstance
                if (active != null) {
                    active.cancelCurrentAnnouncement()
                    active.onCallEndedFast()
                }
            }
        }
    }

    companion object {
        private const val TAG = "CallStateReceiver"
    }
}
