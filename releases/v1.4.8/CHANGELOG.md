# Changelog - Call Handler v1.4.8

**Release Date:** 2026-12-12  
**Version:** 1.4.8  
**VersionCode:** 15  
**Package ID:** `com.callhandler.service`  

---

## What's Changed in v1.4.8

### 1. Voice Commands & Ringing Reliability
- **Non-Destructive `Silent` Command:** `AudioRouter.silenceRinger()` now saves `STREAM_RING` volume and restores it via `restoreRingVolumeIfSilenced()` after the call ends or is answered (unless manually adjusted by the user).
- **Voice Commands During Announcement Repeats:** Interleaved `VoiceCommandManager.startOrResume()` / `pause()` between repeat TTS segments so users can answer, reject, or silence calls right after the first announcement instead of waiting 12–15 seconds.
- **False-Positive Answer Prevention:** Conversational words (`"yes"`, `"yeah"`, `"yep"`, `"okay"`, `"ok"`, `"hello"`, `"ans"`, `"answ"`) now trigger only on final speech results (`isPartial = false`), avoiding accidental answers from ambient speech on partial transcripts.
- **Headset-Hook Fallback Safety:** Guarded `answerViaHeadsetHook()` fallback with `CallSessionGuard.isSystemPhoneRinging(...)` so already-answered calls never receive an extra `KEYCODE_HEADSETHOOK`.

### 2. Audio Routing & Preferences
- **Bluetooth LE Audio Support:** Added `AudioDeviceInfo.TYPE_BLE_HEADSET` and `BluetoothProfile.LE_AUDIO` detection and communication device routing on Android 12+ / 13+.
- **Separate Call Volume Option:** Added **"Use announcement volume for calls"** (`pref_keep_call_volume_enabled`, default `true`) in Settings -> Audio so users can optionally restore their prior `STREAM_VOICE_CALL` volume after the announcement.

### 3. In-App Updater Security & Caching
- **Integrity & Signature Verification:** `UpdateManager.downloadApk()` now enforces HTTP `200`, verifies SHA-256 against `SHA256SUMS.txt` when present, and verifies package ID (`com.callhandler.service`) plus the production signing certificate fingerprint before launching `PackageInstaller`.
- **Persistent ETag Cache & Cleanup:** Persisted GitHub API `ETag` and latest tag in `SharedPreferences` across app restarts and pruned stale files in `cacheDir/updates`.

### 4. Instant Caller-ID Screening, Modern APIs & Readiness UI
- **Optional `CallScreeningService` (API 29+):** Added passive `CallHelperScreeningService` + `CallSessionGuard` number cache for zero-delay incoming number capture when the user enables the Caller-ID role.
- **Modern Telephony API:** Migrated to `TelephonyCallback.CallStateListener` on API 31+ while keeping `PhoneStateListener` on API 26–30.
- **System Readiness UI:** Added Accessibility Service, Unrestricted Battery Usage, and Instant Caller-ID Role status cards to the Permissions tab.

### 5. Build Quality, Privacy & Verification
- **Zero Lint Errors:** Fixed all 9 pre-existing Android Lint errors across `AudioRouter`, `VoipCallDetector`, and `TelecomHelper`.
- **Release Log Redaction & R8:** Added `LogRedactor` to mask phone numbers and caller names in release `Logcat` logs, and enabled R8 code/resource shrinking (`isMinifyEnabled = true`, `isShrinkResources = true`) with explicit ProGuard rules.
- **Automated Tests:** 109 unit tests passing, 0 failed, 0 skipped.
- Supports direct in-place update (`adb install -r`) over `v1.4.7` (`versionCode 14`) and earlier versions.
