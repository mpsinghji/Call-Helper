# Keep TTS and speech recognition callbacks
-keep class android.speech.** { *; }

# Keep Android entry points & manifest-declared components
-keep class com.callhandler.service.App { *; }
-keep class com.callhandler.service.ui.MainActivity { *; }
-keep class com.callhandler.service.ui.MainActivity$SettingsFragment { *; }
-keep class com.callhandler.service.ui.PermissionsFragment { *; }
-keep class com.callhandler.service.ui.ToolsFragment { *; }
-keep class com.callhandler.service.core.CallHandlerService { *; }
-keep class com.callhandler.service.core.CallStateReceiver { *; }
-keep class com.callhandler.service.core.FgsStarterActivity { *; }
-keep class com.callhandler.service.core.CallHelperScreeningService { *; }
-keep class com.callhandler.service.audio.VoipAnnouncementService { *; }
-keep class com.callhandler.service.identity.CallNotificationListener { *; }
-keep class com.callhandler.service.debug.TruecallerAccessibilityService { *; }
-keep class com.callhandler.service.debug.DebugConsoleActivity { *; }

# Keep AndroidX Preferences inflated from res/xml/preferences.xml
-keep class androidx.preference.** { *; }
-keepclassmembers class * extends androidx.preference.Preference {
    public <init>(android.content.Context, android.util.AttributeSet);
    public <init>(android.content.Context, android.util.AttributeSet, int);
    public <init>(android.content.Context, android.util.AttributeSet, int, int);
}

# Keep Kotlin coroutines metadata/internals
-keepnames class kotlinx.coroutines.internal.MainDispatcherFactory {}
-keepnames class kotlinx.coroutines.CoroutineExceptionHandler {}
-dontwarn kotlinx.coroutines.**
