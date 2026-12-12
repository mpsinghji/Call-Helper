package com.callhandler.service.ui

import android.Manifest
import android.app.role.RoleManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import androidx.fragment.app.Fragment
import com.callhandler.service.R
import com.callhandler.service.debug.TruecallerAccessibilityService
import com.callhandler.service.identity.CallNotificationListener
import com.google.android.material.progressindicator.LinearProgressIndicator

class PermissionsFragment : Fragment() {

    private val permissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
            refreshPermissionState()
        }

    private val roleLauncher =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
            refreshPermissionState()
        }

    private lateinit var statusText: TextView
    private lateinit var setupProgressBar: LinearProgressIndicator
    private lateinit var setupSubtext: TextView

    private lateinit var badgeRuntime: TextView
    private lateinit var grantButton: Button

    private lateinit var badgeNotification: TextView
    private lateinit var notificationAccessButton: Button

    private lateinit var badgeOverlay: TextView
    private lateinit var overlayPermissionButton: Button

    private lateinit var badgeAccessibility: TextView
    private lateinit var accessibilitySettingsButton: Button

    private lateinit var badgeBattery: TextView
    private lateinit var batterySettingsButton: Button

    private lateinit var cardScreeningRole: View
    private lateinit var badgeScreeningRole: TextView
    private lateinit var screeningRoleButton: Button

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View? {
        return inflater.inflate(R.layout.fragment_permissions, container, false)
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)

        statusText = view.findViewById(R.id.statusText)
        setupProgressBar = view.findViewById(R.id.setupProgressBar)
        setupSubtext = view.findViewById(R.id.setupSubtext)

        badgeRuntime = view.findViewById(R.id.badgeRuntime)
        grantButton = view.findViewById(R.id.grantPermissionsButton)
        grantButton.setOnClickListener { requestRuntimePermissions() }

        badgeNotification = view.findViewById(R.id.badgeNotification)
        notificationAccessButton = view.findViewById(R.id.notificationAccessButton)
        notificationAccessButton.setOnClickListener { openNotificationListenerSettings() }

        badgeOverlay = view.findViewById(R.id.badgeOverlay)
        overlayPermissionButton = view.findViewById(R.id.overlayPermissionButton)
        overlayPermissionButton.setOnClickListener { openOverlaySettings() }

        badgeAccessibility = view.findViewById(R.id.badgeAccessibility)
        accessibilitySettingsButton = view.findViewById(R.id.accessibilitySettingsButton)
        accessibilitySettingsButton.setOnClickListener { openAccessibilitySettings() }

        badgeBattery = view.findViewById(R.id.badgeBattery)
        batterySettingsButton = view.findViewById(R.id.batterySettingsButton)
        batterySettingsButton.setOnClickListener { openBatterySettings() }

        cardScreeningRole = view.findViewById(R.id.cardScreeningRole)
        badgeScreeningRole = view.findViewById(R.id.badgeScreeningRole)
        screeningRoleButton = view.findViewById(R.id.screeningRoleButton)
        screeningRoleButton.setOnClickListener { requestCallScreeningRole() }
    }

    override fun onResume() {
        super.onResume()
        refreshPermissionState()
    }

    fun refreshPermissionState() {
        if (!isAdded) return
        val context = context ?: return

        val runtimeGranted = allRuntimePermissionsGranted()
        updateBadgeState(
            badge = badgeRuntime,
            button = grantButton,
            isGranted = runtimeGranted,
            grantedButtonText = getString(R.string.badge_granted),
            normalButtonText = getString(R.string.btn_grant_permissions)
        )

        val listenerEnabled = NotificationManagerCompat
            .getEnabledListenerPackages(context)
            .contains(context.packageName)
        updateBadgeState(
            badge = badgeNotification,
            button = notificationAccessButton,
            isGranted = listenerEnabled,
            grantedButtonText = getString(R.string.badge_granted),
            normalButtonText = getString(R.string.btn_notification_access)
        )

        val overlayEnabled = Settings.canDrawOverlays(context)
        updateBadgeState(
            badge = badgeOverlay,
            button = overlayPermissionButton,
            isGranted = overlayEnabled,
            grantedButtonText = getString(R.string.badge_granted),
            normalButtonText = getString(R.string.btn_overlay_permission)
        )

        val a11yEnabled = isAccessibilityServiceEnabled(context)
        updateOptionalBadgeState(
            badge = badgeAccessibility,
            button = accessibilitySettingsButton,
            isReady = a11yEnabled,
            readyBadgeText = getString(R.string.badge_active),
            pendingBadgeText = getString(R.string.badge_off),
            readyButtonText = getString(R.string.btn_a11y_settings),
            normalButtonText = getString(R.string.btn_a11y_settings),
            disableWhenReady = false
        )

        val batteryUnrestricted = isIgnoringBatteryOptimizations(context)
        updateOptionalBadgeState(
            badge = badgeBattery,
            button = batterySettingsButton,
            isReady = batteryUnrestricted,
            readyBadgeText = getString(R.string.badge_active),
            pendingBadgeText = getString(R.string.badge_restricted),
            readyButtonText = getString(R.string.btn_battery_settings),
            normalButtonText = getString(R.string.btn_battery_settings),
            disableWhenReady = false
        )

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            cardScreeningRole.visibility = View.VISIBLE
            val roleHeld = isCallScreeningRoleHeld(context)
            updateOptionalBadgeState(
                badge = badgeScreeningRole,
                button = screeningRoleButton,
                isReady = roleHeld,
                readyBadgeText = getString(R.string.badge_active),
                pendingBadgeText = getString(R.string.badge_optional),
                readyButtonText = getString(R.string.badge_active),
                normalButtonText = getString(R.string.btn_screening_role),
                disableWhenReady = true
            )
        } else {
            cardScreeningRole.visibility = View.GONE
        }

        val completedSteps = listOf(runtimeGranted, listenerEnabled, overlayEnabled).count { it }
        val totalSteps = 3

        statusText.text = getString(R.string.setup_status, completedSteps, totalSteps)
        setupProgressBar.max = totalSteps
        setupProgressBar.progress = completedSteps

        if (completedSteps == totalSteps) {
            setupSubtext.setText(R.string.perm_all_granted)
        } else {
            setupSubtext.setText(R.string.perm_action_required)
        }

        (activity as? MainActivity)?.updatePermissionBadge()
    }

    private fun updateBadgeState(
        badge: TextView,
        button: Button,
        isGranted: Boolean,
        grantedButtonText: String,
        normalButtonText: String,
        isOptional: Boolean = false
    ) {
        val context = requireContext()
        if (isGranted) {
            badge.text = getString(R.string.badge_granted)
            badge.setBackgroundResource(R.drawable.bg_badge_granted)
            badge.setTextColor(ContextCompat.getColor(context, R.color.status_granted))
            button.isEnabled = false
            button.text = grantedButtonText
        } else {
            if (isOptional) {
                badge.text = getString(R.string.badge_optional)
                badge.setBackgroundResource(R.drawable.bg_badge_optional)
                badge.setTextColor(ContextCompat.getColor(context, R.color.status_optional))
            } else {
                badge.text = getString(R.string.badge_required)
                badge.setBackgroundResource(R.drawable.bg_badge_required)
                badge.setTextColor(ContextCompat.getColor(context, R.color.status_required))
            }
            button.isEnabled = true
            button.text = normalButtonText
        }
    }

    private fun updateOptionalBadgeState(
        badge: TextView,
        button: Button,
        isReady: Boolean,
        readyBadgeText: String,
        pendingBadgeText: String,
        readyButtonText: String,
        normalButtonText: String,
        disableWhenReady: Boolean
    ) {
        val context = requireContext()
        if (isReady) {
            badge.text = readyBadgeText
            badge.setBackgroundResource(R.drawable.bg_badge_granted)
            badge.setTextColor(ContextCompat.getColor(context, R.color.status_granted))
            button.isEnabled = !disableWhenReady
            button.text = readyButtonText
        } else {
            badge.text = pendingBadgeText
            badge.setBackgroundResource(R.drawable.bg_badge_optional)
            badge.setTextColor(ContextCompat.getColor(context, R.color.status_optional))
            button.isEnabled = true
            button.text = normalButtonText
        }
    }

    private fun requestRuntimePermissions() {
        permissionLauncher.launch(getRuntimePermissions().toTypedArray())
    }

    private fun getRuntimePermissions(): List<String> = buildList {
        add(Manifest.permission.READ_PHONE_STATE)
        add(Manifest.permission.READ_CALL_LOG)
        add(Manifest.permission.READ_CONTACTS)
        add(Manifest.permission.RECORD_AUDIO)
        add(Manifest.permission.ANSWER_PHONE_CALLS)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            add(Manifest.permission.BLUETOOTH_CONNECT)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            add(Manifest.permission.POST_NOTIFICATIONS)
        }
    }

    private fun allRuntimePermissionsGranted(): Boolean {
        val context = context ?: return false
        return getRuntimePermissions().all {
            ContextCompat.checkSelfPermission(context, it) == PackageManager.PERMISSION_GRANTED
        }
    }

    private fun isAccessibilityServiceEnabled(context: Context): Boolean {
        if (TruecallerAccessibilityService.isServiceConnected) return true
        val expected = ComponentName(context, TruecallerAccessibilityService::class.java).flattenToString()
        val enabled = Settings.Secure.getString(
            context.contentResolver,
            Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
        ) ?: return false
        return enabled.split(':').any { it.equals(expected, ignoreCase = true) }
    }

    private fun isIgnoringBatteryOptimizations(context: Context): Boolean {
        val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return true
        return runCatching { pm.isIgnoringBatteryOptimizations(context.packageName) }.getOrDefault(false)
    }

    private fun isCallScreeningRoleHeld(context: Context): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return false
        val rm = context.getSystemService(Context.ROLE_SERVICE) as? RoleManager ?: return false
        return runCatching { rm.isRoleHeld(RoleManager.ROLE_CALL_SCREENING) }.getOrDefault(false)
    }

    private fun openNotificationListenerSettings() {
        val context = requireContext()
        val intent = Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)
        runCatching {
            intent.putExtra(
                "android.provider.extra.NOTIFICATION_LISTENER_COMPONENT_NAME",
                ComponentName(context, CallNotificationListener::class.java).flattenToString()
            )
        }
        runCatching { startActivity(intent) }
            .onFailure {
                runCatching { startActivity(Intent(Settings.ACTION_SETTINGS)) }
            }
    }

    private fun openOverlaySettings() {
        val context = requireContext()
        startActivity(
            Intent(
                Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                Uri.parse("package:${context.packageName}")
            )
        )
    }

    private fun openAccessibilitySettings() {
        runCatching { startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) }
            .onFailure { runCatching { startActivity(Intent(Settings.ACTION_SETTINGS)) } }
    }

    private fun openBatterySettings() {
        val context = requireContext()
        val appDetailsIntent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
            data = Uri.parse("package:${context.packageName}")
        }
        runCatching {
            startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
        }.onFailure {
            runCatching { startActivity(appDetailsIntent) }
        }
    }

    private fun requestCallScreeningRole() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return
        val context = requireContext()
        val rm = context.getSystemService(Context.ROLE_SERVICE) as? RoleManager ?: return
        if (!rm.isRoleAvailable(RoleManager.ROLE_CALL_SCREENING)) return
        runCatching {
            roleLauncher.launch(rm.createRequestRoleIntent(RoleManager.ROLE_CALL_SCREENING))
        }
    }
}
