# Changelog - Call Handler v1.4.7

**Release Date:** 2026-12-12  
**Version:** 1.4.7  
**VersionCode:** 14  
**Package ID:** `com.callhandler.service`  

---

## What's Changed in v1.4.7

### 1. Instant Call Answer Race & Audio Mode Fixes
- **Audio Mode Protection (`AudioRouter`):**
  - Prevented `finishAnnouncement()` and `cleanupAudio()` from overwriting `AudioManager.MODE_IN_CALL` back to `savedAudioMode` (`MODE_RINGTONE`) when a call is answered immediately during or right before an announcement.
  - Added early abort in `prepareForAnnouncement()` if `AudioManager.mode == AudioManager.MODE_IN_CALL`.
  - Removed post-answer `AUDIOFOCUS_GAIN_TRANSIENT` acquisition from `startCallVolumeHold()`, and gated `STREAM_VOICE_CALL` re-application strictly to `MODE_IN_CALL` / `MODE_IN_COMMUNICATION` so Telecom's ringer/vibrator teardown is never disrupted.
  - Fixed `scheduleSpeakerphoneOnAnswer()` so speakerphone requests survive `stopSession()` coroutine cancellation.
- **Ring / Answer Lifecycle Guard (`CallSessionGuard`, `CallStateReceiver`, `FgsStarterActivity`, `CallHandlerService`):**
  - Added monotonic ring-generation tracking (`CallSessionGuard`) and live `TelephonyManager.callState` checks so stale `FgsStarterActivity` launches or queued `ACTION_RINGING` intents abort cleanly when `OFFHOOK` / `IDLE` occurs immediately.
  - Avoided re-launching `FgsStarterActivity` on duplicate `RINGING` broadcasts while `CallHandlerService` is already ringing.
  - Added immediate in-process `OFFHOOK` and `IDLE` handling from `CallStateReceiver` and wired `PhoneStateListener.CALL_STATE_OFFHOOK` directly to `onCallAnswered()`.
- **VoIP Instant Answer Protection (`VoipAnnouncementService`):**
  - Added pre-start cancellation tracking (`cancelledSessionIds`, `cancelledNotificationKeys`) and preserved active VoIP call audio modes upon external cancellation.

### 2. Automated Test Coverage
- Added unit test suites covering instant-answer audio mode preservation and ring/VoIP cancellation race guards (`AudioRouterInstantAnswerTest`, `CallSessionGuardTest`).
- Full unit test suite: 99 tests passing, 0 failed.

### 3. Preservation of Core Functionality
- Preserved package ID `com.callhandler.service`, production signing identity, accessibility label `"Caller Identification Service"`, and all existing call-handling, Bluetooth announcement, voice-command, and auto-update features.
- Supports direct in-place update (`adb install -r`) over v1.4.6 (`versionCode 13`) and earlier versions.
