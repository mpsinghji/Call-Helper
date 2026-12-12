package com.callhandler.service.core

import android.Manifest
import android.app.Notification
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.graphics.PixelFormat
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.provider.Settings
import android.telephony.PhoneStateListener
import android.telephony.TelephonyCallback
import android.telephony.TelephonyManager
import android.util.Log
import android.view.Gravity
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.ImageView
import android.widget.TextView
import androidx.annotation.RequiresApi
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.callhandler.service.App
import com.callhandler.service.R
import com.callhandler.service.audio.AnnouncementManager
import com.callhandler.service.audio.AudioRouter
import com.callhandler.service.identity.CallerIdentityManager
import com.callhandler.service.settings.SettingsManager
import com.callhandler.service.ui.MainActivity
import com.callhandler.service.voice.VoiceCommand
import com.callhandler.service.voice.VoiceCommandManager
import com.callhandler.service.voice.VoiceListenerState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import android.content.Context
import com.callhandler.service.debug.CallDebugTracker
import com.callhandler.service.debug.DebugLogStore
import com.callhandler.service.debug.LogRedactor

/**
 * Foreground orchestrator for one incoming-call session.
 *
 * - Listens for voice commands (answer, reject, speaker, silent)
 * - Announces caller ID through Bluetooth earphones only (never speaker)
 * - Shows a draggable floating overlay with mic-state icon
 */
class CallHandlerService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private lateinit var settings: SettingsManager
    private lateinit var stateMachine: CallStateMachine
    private lateinit var audioRouter: AudioRouter
    private lateinit var announcer: AnnouncementManager
    private lateinit var voiceCommands: VoiceCommandManager
    private lateinit var identityManager: CallerIdentityManager
    private lateinit var telecom: TelecomHelper

    private var sessionJob: Job? = null
    private var overlayView: View? = null
    private var micIconView: ImageView? = null
    private var debugTextView: TextView? = null
    private var overlayStateJob: Job? = null
    private var heardTextJob: Job? = null
    private var speakerRequested = false
    private var fgsMicGranted = false
    private var currentIdentity: CallerIdentity = CallerIdentity.unknown(null)
    @Volatile
    private var currentSessionId: Long = 0L

    private val mainHandler by lazy { Handler(Looper.getMainLooper()) }

    @Suppress("DEPRECATION")
    private var phoneStateListener: PhoneStateListener? = null
    private var telephonyCallback: Any? = null

    override fun onCreate() {
        super.onCreate()
        activeInstance = this
        settings = SettingsManager(this)
        stateMachine = CallStateMachine { from, to ->
            Log.d(TAG, "State: $from -> $to")
        }
        audioRouter = AudioRouter(this)
        announcer = AnnouncementManager(this, settings)
        telecom = TelecomHelper(this)
        identityManager = CallerIdentityManager(this)
        voiceCommands = VoiceCommandManager(
            context = this,
            settings = settings,
            onCommand = { command, _ -> onVoiceCommand(command) },
            onUnrecognizedPhrases = { phrases ->
                if (phrases.isNotEmpty()) {
                    phrases.forEachIndexed { i, p -> Log.d(TAG, "Unrecognized[$i] = '$p'") }
                }
            }
        )
        registerPhoneStateListener()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        Log.d(TAG, "onStartCommand: action=${intent?.action}")
        when (intent?.action) {
            ACTION_RINGING -> {
                val number = intent.getStringExtra(EXTRA_NUMBER)
                val source = intent.getStringExtra(EXTRA_IDENTITY_SOURCE)
                    ?: "PHONE_STATE"
                val ringGen = intent.getLongExtra(EXTRA_RING_GENERATION, 0L)
                Log.d(TAG, "ACTION_RINGING received: numberPresent=${!number.isNullOrBlank()} (source=$source, gen=$ringGen)")
                startForegroundCompat()

                if (CallSessionGuard.isGenerationTerminated(ringGen) ||
                    !CallSessionGuard.isSystemPhoneRinging(this)
                ) {
                    Log.i(TAG, "Ignoring stale ACTION_RINGING (gen=$ringGen; call already answered/ended)")
                    stopSelfSafely()
                    return START_NOT_STICKY
                }

                Log.d(TAG, "FGS started, now showing overlay...")
                showStatusOverlay()
                Log.d(TAG, "Overlay show attempted, now processing ringing...")
                onRinging(number, source)
            }

            ACTION_ANSWERED -> {
                Log.d(TAG, "ACTION_ANSWERED received")
                onCallAnswered()
                if (stateMachine.current == CallState.IDLE) {
                    stopSelfSafely()
                }
            }
            
            ACTION_ENDED -> {
                Log.d(TAG, "ACTION_ENDED received")
                onCallEnded()
                if (stateMachine.current == CallState.IDLE) {
                    stopSelfSafely()
                }
            }

            ACTION_TRUECALLER_UPDATE -> {
                val name = intent.getStringExtra(EXTRA_CALLER_NAME)
                val tcNumber = intent.getStringExtra(EXTRA_CALLER_NUMBER)
                val spamStatusStr = intent.getStringExtra(EXTRA_SPAM_STATUS)
                val spamStatus = spamStatusStr?.let { runCatching { SpamStatus.valueOf(it) }.getOrNull() } ?: SpamStatus.UNKNOWN
                Log.d(
                    TAG,
                    "ACTION_TRUECALLER_UPDATE: name=${LogRedactor.maskName(name)}, number=${LogRedactor.maskPhone(tcNumber)}, spam=$spamStatus"
                )
                if (name != null) identityManager.onTruecallerName(name, spamStatus, tcNumber)
            }
        }
        return START_NOT_STICKY
    }

    fun deliverTruecallerUpdate(name: String, spamStatus: SpamStatus, number: String?) {
        if (name.isBlank()) return
        mainHandler.post {
            identityManager.onTruecallerName(name, spamStatus, number)
        }
    }

    fun isCurrentlyRinging(): Boolean = stateMachine.isRinging

    fun deliverIncomingNumber(number: String, source: String) {
        if (number.isBlank()) return
        scope.launch(Dispatchers.IO) {
            identityManager.onIncomingNumber(number, source)
        }
    }

    fun onCallAnsweredFast() {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            onCallAnswered()
        } else {
            mainHandler.post { onCallAnswered() }
        }
    }

    fun onCallEndedFast() {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            onCallEnded()
        } else {
            mainHandler.post { onCallEnded() }
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    // ---------------------------------------------------------------- ringing

    private fun onRinging(number: String?, source: String) {
        if (!CallSessionGuard.isSystemPhoneRinging(this)) {
            Log.i(TAG, "onRinging aborted — system phone state is no longer RINGING (source=$source)")
            if (!stateMachine.isRinging) {
                stopSelfSafely()
            }
            return
        }
        val screenedNumber = if (number.isNullOrBlank()) CallSessionGuard.consumeRecentScreenedNumber() else null
        val effectiveNumber = number?.takeIf { it.isNotBlank() } ?: screenedNumber
        val effectiveSource = if (number.isNullOrBlank() && screenedNumber != null) "CALL_SCREENING" else source

        Log.d(TAG, "onRinging: source=$effectiveSource, numberPresent=${!effectiveNumber.isNullOrBlank()}")
        CallDebugTracker.onCallDetected(effectiveNumber, effectiveSource)
        currentSessionId = CallDebugTracker.activeSession.value?.id ?: 0L

        if (!effectiveNumber.isNullOrBlank()) {
            scope.launch(Dispatchers.IO) {
                identityManager.onIncomingNumber(effectiveNumber, effectiveSource)
            }
        }

        if (stateMachine.isRinging) {
            Log.d(TAG, "Already in RINGING state. Duplicate event from $effectiveSource merged.")
            return
        }
        if (!stateMachine.transitionTo(CallState.RINGING)) return

        // Observe listener state for overlay icon
        overlayStateJob = scope.launch {
            voiceCommands.listenerState.collect { updateOverlayMicIcon(it) }
        }

        // Observe heard text for debug display in overlay
        heardTextJob = scope.launch {
            voiceCommands.lastHeardText.collect { text ->
                debugTextView?.text = text
            }
        }

        // Show initial phase on overlay
        debugTextView?.text = "📞 Incoming call"

        // Record Bluetooth diagnostics
        CallDebugTracker.recordBluetoothDiagnostics(
            connected = audioRouter.isBluetoothAudioConnected(),
            deviceName = null,
            ttsRoute = "BLUETOOTH SCO",
            speakerRoute = "SYSTEM RINGTONE"
        )

        // Session: identity resolution → BT announcement → voice commands
        // Flow: overlay appears → TTS plays → listener starts after TTS
        sessionJob = scope.launch {
            // Subscribe to identity updates
            launch {
                identityManager.identity.filterNotNull().collect { updated ->
                    if (updated.displayName != null &&
                        updated.displayName != currentIdentity.displayName
                    ) {
                        Log.i(TAG, "Identity update: ${LogRedactor.maskName(updated.displayName)} (${updated.source})")
                        currentIdentity = updated
                    }
                }
            }

            // Resolve identity (contacts first, then wait for Truecaller)
            currentIdentity = identityManager.resolveIdentity(
                number = effectiveNumber,
                source = effectiveSource,
                waitMs = TRUECALLER_WAIT_MS
            )

            // Lock the identity immediately after resolution to prevent
            // stale Truecaller observations from mutating the announced source.
            identityManager.lockAnnouncementIdentity()

            Log.i(
                TAG,
                "Identity selected: source=${currentIdentity.source}, " +
                    "hasName=${currentIdentity.displayName != null}, " +
                    "numberPresent=${currentIdentity.number != null}"
            )

            // Announce through BT earphones only
            if (settings.announcementEnabled && audioRouter.isBluetoothAudioConnected()) {
                announceViaBluetooth(currentIdentity)
            }

            // Start or resume voice commands after announcement completes
            if (settings.voiceCommandsEnabled && stateMachine.isRinging) {
                Log.d(TAG, "Voice commands: STARTING/RESUMING (after announcement)")
                debugTextView?.text = "🎤 Listening..."
                voiceCommands.startOrResume(viaBluetooth = audioRouter.isBluetoothAudioConnected())
            }
        }
    }

    // --------------------------------------------------- BT-only announcement

    /**
     * Announces the caller through Bluetooth earphones.
     *
     * Steps:
     * 1. Connect SCO (BT phone-call audio channel)
     * 2. prepareForAnnouncement: request audio focus + set MODE_IN_COMMUNICATION
     *    (routes VOICE_CALL through SCO) + set slider-proportional volume
     * 3. Speak via TTS through SCO (STREAM_VOICE_CALL)
     * 4. finishAnnouncement: restore audio mode + abandon focus
     *    (volume is intentionally left at the slider value for the call)
     *
     * Voice commands are NOT running yet — they start after this returns.
     * STREAM_RING (speaker ringtone) is NEVER touched.
     */
    private suspend fun announceViaBluetooth(identity: CallerIdentity) {
        val sessionId = currentSessionId
        if (!stateMachine.isRinging || announcer.isSessionCancelled(sessionId)) return

        val repeatEnabled = settings.repeatAnnouncementEnabled
        if (!CallDebugTracker.canStartAnnouncement(repeatEnabled)) {
            Log.d(TAG, "Duplicate announcement request suppressed by CallDebugTracker guard (repeatEnabled=$repeatEnabled)")
            DebugLogStore.log("DIAG", "Duplicate announcement request suppressed (repeatEnabled=$repeatEnabled)")
            return
        }

        val scoOk = audioRouter.connectBluetoothAudio()
        if (!scoOk) {
            Log.w(TAG, "SCO connection failed — skipping announcement (never plays on speaker)")
            return
        }

        // Terminal-state and cancellation check immediately after SCO connection
        if (!stateMachine.isRinging || announcer.isSessionCancelled(sessionId) || !currentCoroutineContext().isActive) {
            Log.d(TAG, "Announcement cancelled after SCO connection (session=$sessionId)")
            return
        }

        // Apply spam announcement policy
        val isSpam = identity.spamStatus == SpamStatus.SPAM || identity.spamStatus == SpamStatus.POSSIBLE_SPAM
        val name = identity.displayName ?: getString(R.string.unknown_caller)
        var text = getString(R.string.announce_incoming_call, name)

        if (isSpam) {
            when (settings.spamAnnouncementPolicy) {
                com.callhandler.service.settings.SpamAnnouncementPolicy.BLOCK -> {
                    Log.w(TAG, "Spam call announcement blocked by policy for '${LogRedactor.maskName(name)}' (${identity.spamStatus})")
                    CallDebugTracker.onAnnouncementBlocked("SPAM POLICY")
                    return
                }
                com.callhandler.service.settings.SpamAnnouncementPolicy.WARNING -> {
                    val warningSuffix = if (identity.spamStatus == SpamStatus.SPAM) {
                        getString(R.string.spam_danger_suffix)
                    } else {
                        getString(R.string.spam_warning_suffix)
                    }
                    text = "$text $warningSuffix"
                }
                com.callhandler.service.settings.SpamAnnouncementPolicy.NORMAL -> {
                    // Announce normally
                }
            }
        }

        Log.i(TAG, "Announcing via Bluetooth [session=$sessionId]: '${LogRedactor.maskName(name)}' (spam=${identity.spamStatus})")
        CallDebugTracker.onAnnouncementPrepared(
            name = name,
            text = text,
            source = identity.source.name
        )

        debugTextView?.text = "🔊 Announcing..."
        val keepCallVol = settings.keepCallVolumeEnabled
        val volPct = settings.announcementVolumePct
        try {
            var repeatCount = 0
            val maxRepeats = if (repeatEnabled) MAX_ANNOUNCEMENT_REPEATS else 1

            while (repeatCount < maxRepeats) {
                // Terminal-state and cancellation checks before starting TTS and before each repeat segment
                if (!stateMachine.isRinging ||
                    announcer.isSessionCancelled(sessionId) ||
                    !currentCoroutineContext().isActive
                ) {
                    Log.d(TAG, "Announcement stopped before utterance (session=$sessionId, repeat=$repeatCount)")
                    break
                }

                if (settings.voiceCommandsEnabled) {
                    voiceCommands.pause()
                }
                debugTextView?.text = "🔊 Announcing..."
                val shouldPlay = audioRouter.prepareForAnnouncement(volPct, keepCallVolume = keepCallVol)
                if (!shouldPlay) {
                    Log.d(TAG, "Announcement skipped (volume=0% or already in call)")
                    break
                }

                announcer.announce(text, sessionId) {
                    !stateMachine.isRinging || announcer.isSessionCancelled(sessionId)
                }

                repeatCount++

                // Before next repeat segment: check again and allow voice commands during gap
                if (repeatCount < maxRepeats && repeatEnabled) {
                    if (!stateMachine.isRinging ||
                        announcer.isSessionCancelled(sessionId) ||
                        !currentCoroutineContext().isActive
                    ) {
                        break
                    }
                    audioRouter.finishAnnouncement(preserveSystemAudioMode = !stateMachine.isRinging)
                    if (settings.voiceCommandsEnabled && stateMachine.isRinging) {
                        debugTextView?.text = "🎤 Listening..."
                        voiceCommands.startOrResume(viaBluetooth = true)
                    }
                    delay(REPEAT_INTERVAL_MS)
                }
            }
        } finally {
            // Restore audio mode + abandon focus ONLY if still ringing (never overwrite MODE_IN_CALL)
            audioRouter.finishAnnouncement(preserveSystemAudioMode = !stateMachine.isRinging)
        }
    }

    // -------------------------------------------------------- voice commands

    private fun onVoiceCommand(command: VoiceCommand) {
        if (!stateMachine.isRinging) return

        Log.i(TAG, "Voice command: $command")
        when (command) {
            VoiceCommand.ANSWER -> answerWithFallback(speakerAfter = false)

            VoiceCommand.SPEAKER -> {
                speakerRequested = true
                answerWithFallback(speakerAfter = true)
            }

            VoiceCommand.REJECT -> {
                if (!telecom.rejectCall()) {
                    telecom.silenceRinger()
                }
            }

            VoiceCommand.SILENT -> {
                telecom.silenceRinger()
                audioRouter.silenceRinger()
            }
        }
    }

    private fun answerWithFallback(speakerAfter: Boolean) {
        announcer.stopSpeaking()
        telecom.answerCall()
        scope.launch {
            delay(ANSWER_FALLBACK_MS)
            if (stateMachine.isRinging && CallSessionGuard.isSystemPhoneRinging(this@CallHandlerService)) {
                Log.w(TAG, "Still ringing — using headset-hook fallback")
                telecom.answerViaHeadsetHook()
            }
            repeat(10) {
                if (!stateMachine.isRinging) {
                    if (speakerAfter) audioRouter.requestSpeakerphoneOnAnswer()
                    return@launch
                }
                delay(200)
            }
        }
    }

    // ------------------------------------------------------------- lifecycle

    private fun onCallAnswered() {
        if (!stateMachine.transitionTo(CallState.ANSWERED)) return
        CallSessionGuard.onTerminalCallState()
        CallDebugTracker.recordActiveCallState()

        // Hold VOICE_CALL volume through Android's SCO re-initialization when enabled.
        val volumePct = settings.announcementVolumePct
        if (settings.keepCallVolumeEnabled && volumePct > 0 && audioRouter.isBluetoothAudioConnected()) {
            audioRouter.startCallVolumeHold(volumePct)
        } else {
            Log.d(
                TAG,
                "Post-answer volume hold: skipped " +
                    "(keep=${settings.keepCallVolumeEnabled}, pct=$volumePct, bt=${audioRouter.isBluetoothAudioConnected()})"
            )
        }

        val shouldEnableSpeaker = speakerRequested
        stopSession(preserveSystemAudioMode = true)
        if (shouldEnableSpeaker) {
            audioRouter.scheduleSpeakerphoneOnAnswer(500L)
        }
        stopSelfSafely()
    }

    fun cancelCurrentAnnouncement() {
        val sid = currentSessionId
        Log.i(TAG, "cancelCurrentAnnouncement called for session=$sid")
        announcer.cancelAnnouncement(sid)
        announcer.stopSpeaking()
        sessionJob?.cancel()
        audioRouter.cleanupAudio(preserveSystemAudioMode = true)
    }

    fun onCallEnded() {
        Log.d(TAG, "onCallEnded: state=${stateMachine.current}, session=$currentSessionId")
        CallSessionGuard.onTerminalCallState()
        val sid = currentSessionId
        announcer.cancelAnnouncement(sid)
        announcer.stopSpeaking()
        CallDebugTracker.onCallEnded()
        identityManager.reset()
        if (stateMachine.current == CallState.IDLE) return
        stateMachine.transitionTo(CallState.ENDED)
        audioRouter.stopCallVolumeHold()
        stopSession(preserveSystemAudioMode = true)
        stopSelfSafely()
    }

    private fun stopSession(preserveSystemAudioMode: Boolean = false) {
        val sid = currentSessionId
        sessionJob?.cancel()
        sessionJob = null
        overlayStateJob?.cancel()
        overlayStateJob = null
        heardTextJob?.cancel()
        heardTextJob = null
        scope.coroutineContext.cancelChildren()
        announcer.cancelAnnouncement(sid)
        announcer.stopSpeaking()
        voiceCommands.stopListening()
        hideStatusOverlay()
        audioRouter.cleanupAudio(preserveSystemAudioMode = preserveSystemAudioMode)
        identityManager.reset()
        currentIdentity = CallerIdentity.unknown(null)
        speakerRequested = false
    }

    private fun stopSelfSafely() {
        stateMachine.reset()
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        if (activeInstance == this) activeInstance = null
        unregisterPhoneStateListener()
        audioRouter.stopCallVolumeHold()
        stopSession()
        announcer.shutdown()
        voiceCommands.destroy()
        scope.coroutineContext[Job]?.cancel()
        super.onDestroy()
    }

    // --------------------------------------------------------- status overlay

    private fun showStatusOverlay() {
        Log.d(TAG, "showStatusOverlay() called")
        
        if (overlayView != null) {
            Log.d(TAG, "Overlay already exists, skipping")
            return
        }
        
        if (!Settings.canDrawOverlays(this)) {
            Log.e(TAG, "⚠️ OVERLAY PERMISSION DENIED - Check Settings > Apps > Call Handler > Display over other apps")
            return
        }
        
        Log.d(TAG, "Overlay permission: OK")

        val wm = getSystemService(WINDOW_SERVICE) as WindowManager
        Log.d(TAG, "Inflating overlay layout...")
        val view = LayoutInflater.from(this).inflate(R.layout.overlay_status, null)
        micIconView = view.findViewById(R.id.overlayMicIcon)
        debugTextView = view.findViewById(R.id.overlayDebugText)
        
        Log.d(TAG, "Overlay views: micIcon=${micIconView != null}, debugText=${debugTextView != null}")

        // Show mic-blocked warning immediately if FGS mic type failed
        if (!fgsMicGranted) {
            debugTextView?.text = "⚠ Mic unavailable"
            Log.d(TAG, "Set mic warning text (FGS mic not granted)")
        }

        val (savedX, savedY) = loadOverlayPosition()
        Log.d(TAG, "Loaded overlay position: x=$savedX, y=$savedY")

        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED or
                WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.END
            x = savedX
            y = savedY
        }

        // Draggable with position persistence
        view.setOnTouchListener(object : View.OnTouchListener {
            private var initialX = 0
            private var initialY = 0
            private var initialTouchX = 0f
            private var initialTouchY = 0f

            override fun onTouch(v: View, event: MotionEvent): Boolean {
                when (event.action) {
                    MotionEvent.ACTION_DOWN -> {
                        initialX = params.x
                        initialY = params.y
                        initialTouchX = event.rawX
                        initialTouchY = event.rawY
                        return true
                    }
                    MotionEvent.ACTION_MOVE -> {
                        params.x = initialX - (event.rawX - initialTouchX).toInt()
                        params.y = initialY + (event.rawY - initialTouchY).toInt()
                        runCatching { wm.updateViewLayout(view, params) }
                        return true
                    }
                    MotionEvent.ACTION_UP -> {
                        saveOverlayPosition(params.x, params.y)
                        return true
                    }
                }
                return false
            }
        })

        Log.d(TAG, "Adding overlay to WindowManager...")
        runCatching { wm.addView(view, params) }
            .onSuccess { 
                overlayView = view
                Log.i(TAG, "✓✓✓ OVERLAY SUCCESSFULLY DISPLAYED at ($savedX, $savedY) ✓✓✓")
            }
            .onFailure { e ->
                Log.e(TAG, "✗✗✗ OVERLAY ADD FAILED: ${e.message} ✗✗✗", e)
            }
    }

    private fun hideStatusOverlay() {
        Log.d(TAG, "hideStatusOverlay() called, overlayView=${overlayView != null}")
        overlayView?.let { v ->
            Log.d(TAG, "Removing overlay from WindowManager...")
            runCatching {
                (getSystemService(WINDOW_SERVICE) as WindowManager).removeView(v)
            }.onSuccess {
                Log.d(TAG, "✓ Overlay removed successfully")
            }.onFailure { e ->
                Log.w(TAG, "✗ Overlay removal failed: ${e.message}")
            }
        }
        overlayView = null
        micIconView = null
        debugTextView = null
    }

    private fun updateOverlayMicIcon(state: VoiceListenerState) {
        val icon = micIconView ?: return
        when (state) {
            VoiceListenerState.LISTENING -> {
                icon.setImageResource(R.drawable.ic_mic_listening)
                icon.contentDescription = getString(R.string.overlay_mic_listening)
            }
            VoiceListenerState.PAUSED -> {
                icon.setImageResource(R.drawable.ic_mic_paused)
                icon.contentDescription = getString(R.string.overlay_mic_paused)
            }
            VoiceListenerState.OFF -> {
                icon.setImageResource(R.drawable.ic_mic_off)
                icon.contentDescription = getString(R.string.overlay_mic_off)
            }
        }
    }

    private fun saveOverlayPosition(x: Int, y: Int) {
        getSharedPreferences(OVERLAY_PREFS, MODE_PRIVATE)
            .edit().putInt("overlay_x", x).putInt("overlay_y", y).apply()
    }

    private fun loadOverlayPosition(): Pair<Int, Int> {
        val prefs = getSharedPreferences(OVERLAY_PREFS, MODE_PRIVATE)
        return Pair(
            prefs.getInt("overlay_x", DEFAULT_OVERLAY_X),
            prefs.getInt("overlay_y", DEFAULT_OVERLAY_Y)
        )
    }

    // ------------------------------------------------------------ foreground

    private fun startForegroundCompat() {
        val notification = buildNotification()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val phone = ServiceInfo.FOREGROUND_SERVICE_TYPE_PHONE_CALL
            val mic = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
            } else 0
            try {
                startForeground(NOTIFICATION_ID, notification, phone or mic)
                fgsMicGranted = true
                Log.i(TAG, "FGS started with phoneCall|microphone type")
            } catch (e: Exception) {
                fgsMicGranted = false
                Log.w(TAG, "FGS with mic type failed: ${e.message}; retrying without")
                Log.e(TAG, "\u26a0 Voice commands will NOT work this session \u2014 mic FGS type denied by system")
                try {
                    startForeground(NOTIFICATION_ID, notification, phone)
                } catch (e2: Exception) {
                    startForeground(NOTIFICATION_ID, notification)
                }
            }
        } else {
            fgsMicGranted = true
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun buildNotification(): Notification {
        val contentIntent = PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(this, App.CHANNEL_SERVICE)
            .setSmallIcon(R.drawable.ic_launcher_foreground)
            .setContentTitle(getString(R.string.notif_title))
            .setContentText(getString(R.string.notif_text))
            .setOngoing(true)
            .setContentIntent(contentIntent)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .build()
    }

    // ------------------------------------------ PhoneStateListener (parallel number source)

    /**
     * Registers an in-process telephony state listener:
     * - API 31+ (Android 12+): [TelephonyCallback.CallStateListener]
     * - API 26–30: legacy [PhoneStateListener] (also delivers phone number)
     */
    private fun registerPhoneStateListener() {
        val telephonyManager = getSystemService(Context.TELEPHONY_SERVICE) as? TelephonyManager
        if (telephonyManager == null) {
            Log.w(TAG, "TelephonyManager not available - state listener not registered")
            return
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.READ_PHONE_STATE)
                == PackageManager.PERMISSION_GRANTED
            ) {
                registerModernTelephonyCallback(telephonyManager)
            } else {
                Log.w(TAG, "READ_PHONE_STATE not granted - TelephonyCallback not registered")
            }
            return
        }
        registerLegacyPhoneStateListener(telephonyManager)
    }

    @RequiresApi(Build.VERSION_CODES.S)
    private fun registerModernTelephonyCallback(telephonyManager: TelephonyManager) {
        val callback = object : TelephonyCallback(), TelephonyCallback.CallStateListener {
            private var initialCallbackIgnored = false

            override fun onCallStateChanged(state: Int) {
                when (state) {
                    TelephonyManager.CALL_STATE_RINGING -> {
                        initialCallbackIgnored = true
                        onRinging(null, "TELEPHONY_CALLBACK")
                    }
                    TelephonyManager.CALL_STATE_OFFHOOK -> {
                        initialCallbackIgnored = true
                        Log.d(TAG, "TelephonyCallback: OFFHOOK")
                        CallSessionGuard.onTerminalCallState()
                        CallDebugTracker.recordActiveCallState()
                        onCallAnswered()
                    }
                    TelephonyManager.CALL_STATE_IDLE -> {
                        if (!initialCallbackIgnored) {
                            initialCallbackIgnored = true
                            return
                        }
                        Log.d(TAG, "TelephonyCallback: IDLE")
                        CallSessionGuard.onTerminalCallState()
                        onCallEnded()
                    }
                }
            }
        }
        telephonyCallback = callback
        runCatching {
            telephonyManager.registerTelephonyCallback(mainExecutor, callback)
            Log.d(TAG, "TelephonyCallback registered")
        }.onFailure {
            telephonyCallback = null
            Log.w(TAG, "TelephonyCallback registration failed: ${it.message}")
        }
    }

    @Suppress("DEPRECATION")
    private fun registerLegacyPhoneStateListener(telephonyManager: TelephonyManager) {
        val listener = object : PhoneStateListener() {
            private var initialCallbackIgnored = false

            override fun onCallStateChanged(state: Int, phoneNumber: String?) {
                when (state) {
                    TelephonyManager.CALL_STATE_RINGING -> {
                        initialCallbackIgnored = true
                        if (!phoneNumber.isNullOrBlank()) {
                            Log.d(TAG, "PhoneStateListener: RINGING with number (length=${phoneNumber.length})")
                            DebugLogStore.log("CALLER_ID", "PHONE_STATE_LISTENER = number received")
                        } else {
                            Log.d(TAG, "PhoneStateListener: RINGING without number")
                        }
                        onRinging(phoneNumber, "PHONE_STATE_LISTENER")
                    }
                    TelephonyManager.CALL_STATE_OFFHOOK -> {
                        initialCallbackIgnored = true
                        Log.d(TAG, "PhoneStateListener: OFFHOOK")
                        CallSessionGuard.onTerminalCallState()
                        CallDebugTracker.recordActiveCallState()
                        onCallAnswered()
                    }
                    TelephonyManager.CALL_STATE_IDLE -> {
                        if (!initialCallbackIgnored) {
                            Log.d(TAG, "PhoneStateListener: Ignoring initial IDLE callback upon registration")
                            initialCallbackIgnored = true
                            return
                        }
                        Log.d(TAG, "PhoneStateListener: IDLE")
                        CallSessionGuard.onTerminalCallState()
                        onCallEnded()
                    }
                }
            }
        }
        phoneStateListener = listener
        telephonyManager.listen(listener, PhoneStateListener.LISTEN_CALL_STATE)
        Log.d(TAG, "PhoneStateListener registered as parallel number source")
    }

    @Suppress("DEPRECATION")
    private fun unregisterPhoneStateListener() {
        val telephonyManager = getSystemService(Context.TELEPHONY_SERVICE) as? TelephonyManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            (telephonyCallback as? TelephonyCallback)?.let { cb ->
                runCatching { telephonyManager?.unregisterTelephonyCallback(cb) }
                Log.d(TAG, "TelephonyCallback unregistered")
            }
            telephonyCallback = null
        }
        phoneStateListener?.let { listener ->
            telephonyManager?.listen(listener, PhoneStateListener.LISTEN_NONE)
            Log.d(TAG, "PhoneStateListener unregistered")
        }
        phoneStateListener = null
    }

    companion object {
        private const val TAG = "CallHandlerService"
        private const val OVERLAY_PREFS = "overlay_prefs"
        private const val DEFAULT_OVERLAY_X = 16
        private const val DEFAULT_OVERLAY_Y = 400

        const val ACTION_RINGING = "com.callhandler.action.RINGING"
        const val ACTION_ANSWERED = "com.callhandler.action.ANSWERED"
        const val ACTION_ENDED = "com.callhandler.action.ENDED"
        const val ACTION_TRUECALLER_UPDATE = "com.callhandler.action.TRUECALLER_UPDATE"

        const val EXTRA_NUMBER = "extra_number"
        const val EXTRA_IDENTITY_SOURCE = "extra_identity_source"
        const val EXTRA_RING_GENERATION = "extra_ring_generation"

        const val IDENTITY_SOURCE_PHONE_STATE = "PHONE_STATE"
        const val EXTRA_CALLER_NAME = "extra_caller_name"
        const val EXTRA_CALLER_NUMBER = "extra_caller_number"
        const val EXTRA_SPAM_STATUS = "extra_spam_status"

        private const val NOTIFICATION_ID = 42
        private const val TRUECALLER_WAIT_MS = 2500L
        private const val ANSWER_FALLBACK_MS = 700L
        private const val REPEAT_INTERVAL_MS = 3000L
        private const val MAX_ANNOUNCEMENT_REPEATS = 3

        @Volatile
        var activeInstance: CallHandlerService? = null
            private set
    }
}
