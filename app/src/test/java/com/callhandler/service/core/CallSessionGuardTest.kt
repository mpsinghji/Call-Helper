package com.callhandler.service.core

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.telephony.TelephonyManager
import com.callhandler.service.audio.VoipAnnouncementService
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.mockito.Mockito.mock
import org.mockito.Mockito.`when`

/**
 * Unit tests verifying [CallSessionGuard] and [VoipAnnouncementService] pre-start
 * cancellation guards against out-of-order / instant-answer race conditions.
 */
class CallSessionGuardTest {

    @Before
    fun setUp() {
        CallSessionGuard.reset()
        VoipAnnouncementService.clearPreStartCancellations()
    }

    @After
    fun tearDown() {
        CallSessionGuard.reset()
        VoipAnnouncementService.clearPreStartCancellations()
    }

    @Test
    fun ringingGeneration_notTerminatedUntilOffhookOrIdle() {
        val gen1 = CallSessionGuard.onRingingBroadcast()
        assertFalse(CallSessionGuard.isGenerationTerminated(gen1))

        // Duplicate RINGING broadcast for the same call
        val gen2 = CallSessionGuard.onRingingBroadcast()
        assertFalse(CallSessionGuard.isGenerationTerminated(gen1))
        assertFalse(CallSessionGuard.isGenerationTerminated(gen2))

        // User picks up instantly (OFFHOOK) -> both pending launches must be invalidated
        CallSessionGuard.onTerminalCallState()
        assertTrue(CallSessionGuard.isGenerationTerminated(gen1))
        assertTrue(CallSessionGuard.isGenerationTerminated(gen2))
    }

    @Test
    fun nextIncomingCall_getsFreshNonTerminatedGeneration() {
        val call1Gen = CallSessionGuard.onRingingBroadcast()
        CallSessionGuard.onTerminalCallState()
        assertTrue(CallSessionGuard.isGenerationTerminated(call1Gen))

        // New call arrives later
        val call2Gen = CallSessionGuard.onRingingBroadcast()
        assertFalse(CallSessionGuard.isGenerationTerminated(call2Gen))
        assertTrue(CallSessionGuard.isGenerationTerminated(call1Gen))
    }

    @Test
    @Suppress("DEPRECATION")
    fun isSystemPhoneRinging_reflectsTelephonyManagerCallState() {
        val context = mock(Context::class.java)
        val tm = mock(TelephonyManager::class.java)
        `when`(context.checkPermission(
            Manifest.permission.READ_PHONE_STATE,
            android.os.Process.myPid(),
            android.os.Process.myUid()
        )).thenReturn(PackageManager.PERMISSION_GRANTED)
        `when`(context.getSystemService(Context.TELEPHONY_SERVICE)).thenReturn(tm)

        `when`(tm.callState).thenReturn(TelephonyManager.CALL_STATE_RINGING)
        assertTrue(CallSessionGuard.isSystemPhoneRinging(context))

        `when`(tm.callState).thenReturn(TelephonyManager.CALL_STATE_OFFHOOK)
        assertFalse(CallSessionGuard.isSystemPhoneRinging(context))

        `when`(tm.callState).thenReturn(TelephonyManager.CALL_STATE_IDLE)
        assertFalse(CallSessionGuard.isSystemPhoneRinging(context))
    }

    @Test
    fun voipPreStartCancellation_stopsPendingStartAndClearsOnNextCall() {
        val context = mock(Context::class.java)
        val notifKey = "0|com.whatsapp|100|null|101"

        // Stop arrives before VoipAnnouncementService finishes starting
        VoipAnnouncementService.stopAnnouncement(context, sessionId = 42L, notificationKey = notifKey)
        assertTrue(VoipAnnouncementService.isPreStartCancelled(42L, notifKey))

        // Next call reusing the same notification key clears pre-start cancellation
        VoipAnnouncementService.announce(context, "WhatsApp voice call from Bob", sessionId = 43L, notificationKey = notifKey)
        assertFalse(VoipAnnouncementService.isPreStartCancelled(43L, notifKey))
    }

    @Test
    fun screenedNumberCache_returnsWithinTtlAndConsumesOnce() {
        CallSessionGuard.recordScreenedNumber("+919876543210", nowMs = 1000L)
        val first = CallSessionGuard.consumeRecentScreenedNumber(maxAgeMs = 10_000L, nowMs = 2000L)
        assertEquals("+919876543210", first)

        // Second consume returns null
        assertNull(CallSessionGuard.consumeRecentScreenedNumber(maxAgeMs = 10_000L, nowMs = 2100L))

        // Expired entry returns null
        CallSessionGuard.recordScreenedNumber("+911111111111", nowMs = 1000L)
        assertNull(CallSessionGuard.consumeRecentScreenedNumber(maxAgeMs = 10_000L, nowMs = 15_000L))
    }
}
