package com.callhandler.service.core

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.telephony.TelephonyManager
import androidx.core.content.ContextCompat
import java.util.concurrent.atomic.AtomicLong

/**
 * Coordinates incoming-call ring generations across [CallStateReceiver],
 * [FgsStarterActivity], and [CallHandlerService] so an instant answer (OFFHOOK)
 * or hangup (IDLE) immediately invalidates any in-flight trampoline launch
 * or queued ACTION_RINGING start.
 */
object CallSessionGuard {

    private val currentGeneration = AtomicLong(0L)
    private val terminatedGeneration = AtomicLong(0L)

    @Volatile
    private var lastScreenedNumber: String? = null
    @Volatile
    private var lastScreenedTimestampMs: Long = 0L

    /** Records an incoming call number captured instantaneously by [CallHelperScreeningService]. */
    fun recordScreenedNumber(number: String, nowMs: Long = System.currentTimeMillis()) {
        if (number.isBlank()) return
        lastScreenedNumber = number
        lastScreenedTimestampMs = nowMs
    }

    /** Returns and clears a recently screened incoming number if captured within [maxAgeMs]. */
    fun consumeRecentScreenedNumber(
        maxAgeMs: Long = SCREENED_NUMBER_TTL_MS,
        nowMs: Long = System.currentTimeMillis()
    ): String? {
        val num = lastScreenedNumber ?: return null
        val ts = lastScreenedTimestampMs
        lastScreenedNumber = null
        lastScreenedTimestampMs = 0L
        return if (nowMs - ts in 0..maxAgeMs) num else null
    }

    /** Records a new RINGING event and returns its monotonically increasing token. */
    fun onRingingBroadcast(): Long = currentGeneration.incrementAndGet()

    /** Marks all ring generations observed so far as answered or ended. */
    fun onTerminalCallState() {
        while (true) {
            val cur = currentGeneration.get()
            val prev = terminatedGeneration.get()
            if (cur <= prev) return
            if (terminatedGeneration.compareAndSet(prev, cur)) return
        }
    }

    /** Returns true if [generation] has already been superseded by OFFHOOK or IDLE. */
    fun isGenerationTerminated(generation: Long): Boolean {
        if (generation <= 0L) return false
        return generation <= terminatedGeneration.get()
    }

    /**
     * Checks live [TelephonyManager] call state when READ_PHONE_STATE is granted.
     * Returns true if the system is still ringing (or cannot be queried).
     */
    @Suppress("DEPRECATION")
    fun isSystemPhoneRinging(context: Context): Boolean {
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.READ_PHONE_STATE)
            != PackageManager.PERMISSION_GRANTED
        ) {
            return true
        }
        val tm = context.getSystemService(Context.TELEPHONY_SERVICE) as? TelephonyManager
            ?: return true
        return runCatching {
            tm.callState == TelephonyManager.CALL_STATE_RINGING
        }.getOrDefault(true)
    }

    fun currentGeneration(): Long = currentGeneration.get()

    fun reset() {
        currentGeneration.set(0L)
        terminatedGeneration.set(0L)
        lastScreenedNumber = null
        lastScreenedTimestampMs = 0L
    }

    private const val SCREENED_NUMBER_TTL_MS = 10_000L
}
