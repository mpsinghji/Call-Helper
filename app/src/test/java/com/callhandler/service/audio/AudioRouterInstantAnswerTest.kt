package com.callhandler.service.audio

import android.content.Context
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.Handler
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.mockito.ArgumentMatchers.any
import org.mockito.ArgumentMatchers.anyInt
import org.mockito.ArgumentMatchers.eq
import org.mockito.Mockito.mock
import org.mockito.Mockito.never
import org.mockito.Mockito.verify
import org.mockito.Mockito.`when`

/**
 * Unit tests verifying that [AudioRouter] never overwrites active call audio modes
 * (e.g. MODE_IN_CALL -> MODE_RINGTONE) or steals audio focus post-answer when a call
 * is picked up immediately.
 */
class AudioRouterInstantAnswerTest {

    private fun createRouter(
        mockAudioManager: AudioManager,
        mockHandler: Handler = mock(Handler::class.java)
    ): AudioRouter {
        val mockContext = mock(Context::class.java)
        return AudioRouter(mockContext, mockAudioManager, mockHandler)
    }

    @Test
    fun prepareForAnnouncement_skipsWhenAlreadyInCallMode() {
        val am = mock(AudioManager::class.java)
        `when`(am.mode).thenReturn(AudioManager.MODE_IN_CALL)
        val router = createRouter(am)

        val shouldPlay = router.prepareForAnnouncement(100)

        assertFalse("Must not take over audio mode when already in MODE_IN_CALL", shouldPlay)
        verify(am, never()).mode = anyInt()
        verify(am, never()).requestAudioFocus(any(AudioFocusRequest::class.java))
    }

    @Test
    fun finishAnnouncement_doesNotRestoreRingtoneOverInCallMode() {
        val am = mock(AudioManager::class.java)
        // Ringing when announcement starts -> savedAudioMode captures MODE_RINGTONE
        `when`(am.mode).thenReturn(
            AudioManager.MODE_RINGTONE,
            // Call gets answered before finishAnnouncement runs -> OS sets MODE_IN_CALL
            AudioManager.MODE_IN_CALL
        )
        `when`(am.getStreamMaxVolume(AudioManager.STREAM_VOICE_CALL)).thenReturn(10)
        `when`(am.getStreamMaxVolume(AudioManager.STREAM_MUSIC)).thenReturn(15)
        `when`(am.getStreamVolume(AudioManager.STREAM_MUSIC)).thenReturn(5)

        val router = createRouter(am)
        assertTrue(router.prepareForAnnouncement(100))

        // Simulate instant answer: finishAnnouncement runs while OS is now in MODE_IN_CALL
        router.finishAnnouncement(preserveSystemAudioMode = false)

        verify(am, never()).mode = AudioManager.MODE_RINGTONE
        verify(am).setStreamVolume(AudioManager.STREAM_MUSIC, 5, 0)
    }

    @Test
    fun finishAnnouncement_withPreserveSystemAudioMode_doesNotRestoreRingtone() {
        val am = mock(AudioManager::class.java)
        `when`(am.mode).thenReturn(
            AudioManager.MODE_RINGTONE,
            AudioManager.MODE_IN_COMMUNICATION
        )
        `when`(am.getStreamMaxVolume(AudioManager.STREAM_VOICE_CALL)).thenReturn(10)
        `when`(am.getStreamMaxVolume(AudioManager.STREAM_MUSIC)).thenReturn(15)
        `when`(am.getStreamVolume(AudioManager.STREAM_MUSIC)).thenReturn(6)

        val router = createRouter(am)
        assertTrue(router.prepareForAnnouncement(80))

        // onCallAnswered passes preserveSystemAudioMode = true even if OS hasn't flipped mode yet
        router.cleanupAudio(preserveSystemAudioMode = true)

        verify(am, never()).mode = AudioManager.MODE_RINGTONE
        verify(am).setStreamVolume(AudioManager.STREAM_MUSIC, 6, 0)
    }

    @Test
    fun finishAnnouncement_normalWhileStillRinging_restoresSavedMode() {
        val am = mock(AudioManager::class.java)
        `when`(am.mode).thenReturn(
            AudioManager.MODE_RINGTONE,
            AudioManager.MODE_IN_COMMUNICATION
        )
        `when`(am.getStreamMaxVolume(AudioManager.STREAM_VOICE_CALL)).thenReturn(10)
        `when`(am.getStreamMaxVolume(AudioManager.STREAM_MUSIC)).thenReturn(15)
        `when`(am.getStreamVolume(AudioManager.STREAM_MUSIC)).thenReturn(4)

        val router = createRouter(am)
        assertTrue(router.prepareForAnnouncement(100))

        router.finishAnnouncement(preserveSystemAudioMode = false)

        verify(am).mode = AudioManager.MODE_IN_COMMUNICATION
        verify(am).mode = AudioManager.MODE_RINGTONE
        verify(am).setStreamVolume(AudioManager.STREAM_MUSIC, 4, 0)
    }

    @Test
    fun startCallVolumeHold_doesNotRequestAudioFocusPostAnswer() {
        val am = mock(AudioManager::class.java)
        `when`(am.getStreamMaxVolume(AudioManager.STREAM_VOICE_CALL)).thenReturn(10)
        `when`(am.mode).thenReturn(AudioManager.MODE_RINGTONE)

        val handler = mock(Handler::class.java)
        val router = createRouter(am, handler)

        router.startCallVolumeHold(100)

        // Never compete with Telecom's call/ringer teardown for audio focus
        verify(am, never()).requestAudioFocus(any(AudioFocusRequest::class.java))
        // Never touch stream volume while still in MODE_RINGTONE
        verify(am, never()).setStreamVolume(eq(AudioManager.STREAM_VOICE_CALL), anyInt(), anyInt())
    }

    @Test
    fun silenceRinger_savesAndRestoresRingVolumeOnCleanup() {
        val am = mock(AudioManager::class.java)
        `when`(am.getStreamVolume(AudioManager.STREAM_RING)).thenReturn(5, 0)
        val router = createRouter(am)

        router.silenceRinger()
        verify(am).setStreamVolume(AudioManager.STREAM_RING, 0, 0)

        router.cleanupAudio(preserveSystemAudioMode = true)
        verify(am).setStreamVolume(AudioManager.STREAM_RING, 5, 0)
    }

    @Test
    fun silenceRinger_doesNotOverrideIfUserManuallyRaisedVolume() {
        val am = mock(AudioManager::class.java)
        // Was 5 when silenced; user manually raised to 3 before call ended
        `when`(am.getStreamVolume(AudioManager.STREAM_RING)).thenReturn(5, 3)
        val router = createRouter(am)

        router.silenceRinger()
        router.restoreRingVolumeIfSilenced()

        verify(am, never()).setStreamVolume(eq(AudioManager.STREAM_RING), eq(5), anyInt())
    }

    @Test
    fun prepareForAnnouncement_withKeepCallVolumeFalse_restoresVoiceCallVolume() {
        val am = mock(AudioManager::class.java)
        `when`(am.mode).thenReturn(AudioManager.MODE_RINGTONE, AudioManager.MODE_IN_COMMUNICATION)
        `when`(am.getStreamMaxVolume(AudioManager.STREAM_VOICE_CALL)).thenReturn(10)
        `when`(am.getStreamVolume(AudioManager.STREAM_VOICE_CALL)).thenReturn(3)
        `when`(am.getStreamMaxVolume(AudioManager.STREAM_MUSIC)).thenReturn(15)
        `when`(am.getStreamVolume(AudioManager.STREAM_MUSIC)).thenReturn(4)

        val router = createRouter(am)
        assertTrue(router.prepareForAnnouncement(100, keepCallVolume = false))
        verify(am).setStreamVolume(AudioManager.STREAM_VOICE_CALL, 10, 0)

        router.finishAnnouncement(preserveSystemAudioMode = true)
        verify(am).setStreamVolume(AudioManager.STREAM_VOICE_CALL, 3, 0)
        verify(am).setStreamVolume(AudioManager.STREAM_MUSIC, 4, 0)
    }
}
