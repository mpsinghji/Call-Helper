package com.callhandler.service.debug

import com.callhandler.service.BuildConfig

/**
 * Redacts PII (phone numbers and caller names) when writing to system Logcat
 * in release builds, while preserving full diagnostics in debug builds.
 */
object LogRedactor {

    fun maskPhone(number: String?, isDebug: Boolean = BuildConfig.DEBUG): String {
        if (number.isNullOrBlank()) return "<none>"
        if (isDebug) return number
        val trimmed = number.trim()
        return if (trimmed.length <= 4) "****" else "***${trimmed.takeLast(4)}"
    }

    fun maskName(name: String?, isDebug: Boolean = BuildConfig.DEBUG): String {
        if (name.isNullOrBlank()) return "<none>"
        if (isDebug) return name
        return "<redacted(${name.trim().length})>"
    }
}
