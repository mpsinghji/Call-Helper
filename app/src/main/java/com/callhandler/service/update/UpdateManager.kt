package com.callhandler.service.update

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.util.Log
import android.widget.Toast
import androidx.core.content.FileProvider
import com.callhandler.service.debug.DebugLogStore
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONException
import org.json.JSONObject
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.SocketTimeoutException
import java.net.URL
import java.net.UnknownHostException
import java.security.MessageDigest

/**
 * Handles checking GitHub Releases for newer APKs, downloading the update asset,
 * verifying SHA-256 & production signing identity, and launching PackageInstaller.
 *
 * Implements resilient checking with:
 * - Persistent ETag caching (HTTP 304 Not Modified)
 * - Fallback to GitHub web redirect endpoint on API rate limiting (HTTP 403 / 429)
 * - Filtering of draft and pre-release builds
 * - Categorized error reporting
 * - SHA-256 checksum & production signer certificate verification before install
 */
object UpdateManager {

    private const val TAG = "UpdateManager"
    private const val PREF_UPDATE_CACHE = "update_manager_cache"
    private const val KEY_ETAG = "cached_etag"
    private const val KEY_LATEST_TAG = "cached_latest_tag"

    const val GITHUB_REPO_OWNER = "mpsinghji"
    const val GITHUB_REPO_NAME = "Call-Helper"
    const val GITHUB_LATEST_RELEASE_URL =
        "https://api.github.com/repos/$GITHUB_REPO_OWNER/$GITHUB_REPO_NAME/releases/latest"
    const val GITHUB_FALLBACK_RELEASE_URL =
        "https://github.com/$GITHUB_REPO_OWNER/$GITHUB_REPO_NAME/releases/latest"

    const val EXPECTED_PACKAGE_ID = "com.callhandler.service"
    const val EXPECTED_SIGNING_CERT_SHA256 =
        "23414c2ab95cddc0e1818a73fd00867b2578233462543585aa900e2090491c39"

    fun interface HttpConnectionFactory {
        fun openConnection(url: URL): HttpURLConnection
    }

    /**
     * Pluggable connection factory for unit testing without network dependencies.
     */
    internal var connectionFactory: HttpConnectionFactory = HttpConnectionFactory { url ->
        url.openConnection() as HttpURLConnection
    }

    internal var mainDispatcher: CoroutineDispatcher = Dispatchers.Main

    /** Cached ETag header from the latest successful release check. */
    @Volatile
    var cachedETag: String? = null
        internal set

    /** Cached release tag name corresponding to [cachedETag]. */
    @Volatile
    var cachedLatestTag: String? = null
        internal set

    fun resetCache(context: Context? = null) {
        cachedETag = null
        cachedLatestTag = null
        context?.let {
            runCatching {
                it.applicationContext
                    .getSharedPreferences(PREF_UPDATE_CACHE, Context.MODE_PRIVATE)
                    .edit()
                    .clear()
                    .apply()
            }
        }
    }

    private fun loadPersistedCache(context: Context?) {
        val ctx = context ?: return
        if (cachedETag != null && cachedLatestTag != null) return
        runCatching {
            val prefs = ctx.applicationContext
                .getSharedPreferences(PREF_UPDATE_CACHE, Context.MODE_PRIVATE)
            if (cachedETag == null) cachedETag = prefs.getString(KEY_ETAG, null)
            if (cachedLatestTag == null) cachedLatestTag = prefs.getString(KEY_LATEST_TAG, null)
        }
    }

    private fun persistCache(context: Context?, etag: String?, latestTag: String?) {
        val ctx = context ?: return
        runCatching {
            ctx.applicationContext
                .getSharedPreferences(PREF_UPDATE_CACHE, Context.MODE_PRIVATE)
                .edit()
                .apply {
                    if (etag != null) putString(KEY_ETAG, etag)
                    if (latestTag != null) putString(KEY_LATEST_TAG, latestTag)
                }
                .apply()
        }
    }

    data class UpdateInfo(
        val tagName: String,
        val versionName: String,
        val releaseName: String,
        val releaseNotes: String,
        val downloadUrl: String,
        val assetName: String,
        val assetSize: Long,
        val checksumDownloadUrl: String = ""
    )

    enum class ErrorCategory {
        NO_NETWORK,
        TIMEOUT,
        RATE_LIMITED,
        NOT_FOUND,
        SERVER_ERROR,
        MALFORMED_DATA,
        UNKNOWN
    }

    sealed class CheckResult {
        data class UpdateAvailable(val info: UpdateInfo) : CheckResult()
        data class UpToDate(val currentVersion: String) : CheckResult()
        data class Error(
            val message: String,
            val category: ErrorCategory = ErrorCategory.UNKNOWN,
            val userMessage: String = message,
            val throwable: Throwable? = null
        ) : CheckResult()
    }

    /**
     * Determines whether an update check should execute given the user preference
     * and trigger context.
     */
    fun shouldCheckForUpdates(checkUpdatesEnabled: Boolean, manualTrigger: Boolean): Boolean {
        return manualTrigger || checkUpdatesEnabled
    }

    /**
     * Queries GitHub Releases for the latest published release.
     * Uses the REST API as the primary source with persistent ETag support, and falls back
     * to the GitHub web redirect endpoint if the API rate limit is exceeded.
     */
    @JvmOverloads
    suspend fun checkForUpdate(
        currentVersionName: String,
        context: Context? = null
    ): CheckResult = withContext(Dispatchers.IO) {
        loadPersistedCache(context)
        var connection: HttpURLConnection? = null
        try {
            val url = URL(GITHUB_LATEST_RELEASE_URL)
            connection = connectionFactory.openConnection(url).apply {
                connectTimeout = 10_000
                readTimeout = 15_000
                requestMethod = "GET"
                setRequestProperty("User-Agent", "CallHelper-Android-App")
                setRequestProperty("Accept", "application/vnd.github.v3+json")
                setRequestProperty("X-GitHub-Api-Version", "2022-11-28")
                cachedETag?.let { etag ->
                    if (etag.isNotBlank()) {
                        setRequestProperty("If-None-Match", etag)
                    }
                }
            }

            val responseCode = connection.responseCode

            // 1. Handle 304 Not Modified
            if (responseCode == HttpURLConnection.HTTP_NOT_MODIFIED) {
                DebugLogStore.log(TAG, "GitHub API returned 304 Not Modified (using cached release state)")
                val cachedTag = cachedLatestTag
                if (cachedTag != null && isNewerVersion(cleanVersion(cachedTag), cleanVersion(currentVersionName))) {
                    val assetName = "CallHelper-$cachedTag.apk"
                    val downloadUrl = "https://github.com/$GITHUB_REPO_OWNER/$GITHUB_REPO_NAME/releases/download/$cachedTag/$assetName"
                    val checksumUrl = "https://github.com/$GITHUB_REPO_OWNER/$GITHUB_REPO_NAME/releases/download/$cachedTag/SHA256SUMS.txt"
                    return@withContext CheckResult.UpdateAvailable(
                        UpdateInfo(
                            tagName = cachedTag,
                            versionName = cleanVersion(cachedTag),
                            releaseName = "Call Helper $cachedTag",
                            releaseNotes = "",
                            downloadUrl = downloadUrl,
                            assetName = assetName,
                            assetSize = 0L,
                            checksumDownloadUrl = checksumUrl
                        )
                    )
                }
                return@withContext CheckResult.UpToDate(currentVersionName)
            }

            // 2. Handle Rate Limiting (403 or 429) -> Fallback to web redirect
            if (responseCode == 403 || responseCode == 429) {
                val limitRemaining = connection.getHeaderField("X-RateLimit-Remaining")
                val limitReset = connection.getHeaderField("X-RateLimit-Reset")
                DebugLogStore.log(
                    TAG,
                    "GitHub API rate limit hit (HTTP $responseCode, remaining=$limitRemaining, reset=$limitReset). Attempting fallback redirect..."
                )
                Log.w(TAG, "GitHub API rate limit hit (HTTP $responseCode). Trying fallback redirect...")
                return@withContext fetchLatestReleaseViaRedirect(currentVersionName, context)
            }

            // 3. Handle Not Found (404)
            if (responseCode == HttpURLConnection.HTTP_NOT_FOUND) {
                DebugLogStore.log(TAG, "GitHub releases endpoint returned 404 Not Found")
                return@withContext CheckResult.Error(
                    message = "GitHub repository or release not found (HTTP 404)",
                    category = ErrorCategory.NOT_FOUND,
                    userMessage = "No releases found for Call Helper."
                )
            }

            // 4. Handle Server Errors (5xx)
            if (responseCode in 500..599) {
                DebugLogStore.log(TAG, "GitHub server error (HTTP $responseCode)")
                return@withContext CheckResult.Error(
                    message = "GitHub server error (HTTP $responseCode)",
                    category = ErrorCategory.SERVER_ERROR,
                    userMessage = "GitHub server error. Please try again later."
                )
            }

            // 5. Handle any other non-200 code
            if (responseCode != HttpURLConnection.HTTP_OK) {
                DebugLogStore.log(TAG, "GitHub API returned unexpected HTTP $responseCode")
                return@withContext CheckResult.Error(
                    message = "GitHub API returned HTTP $responseCode",
                    category = ErrorCategory.UNKNOWN,
                    userMessage = "Unable to check for updates (HTTP $responseCode)"
                )
            }

            // 6. Parse successful 200 OK response
            val etag = connection.getHeaderField("ETag")
            if (!etag.isNullOrBlank()) {
                cachedETag = etag
            }

            val responseBody = connection.inputStream.bufferedReader().use { it.readText() }
            val json = JSONObject(responseBody)

            val isDraft = json.optBoolean("draft", false)
            val isPrerelease = json.optBoolean("prerelease", false)
            if (isDraft || isPrerelease) {
                DebugLogStore.log(TAG, "Latest release is draft ($isDraft) or prerelease ($isPrerelease); skipping")
                return@withContext CheckResult.UpToDate(currentVersionName)
            }

            val tagName = json.optString("tag_name", "").trim()
            if (tagName.isEmpty()) {
                DebugLogStore.log(TAG, "Release JSON payload missing tag_name")
                return@withContext CheckResult.Error(
                    message = "Release payload missing tag_name",
                    category = ErrorCategory.MALFORMED_DATA,
                    userMessage = "Received invalid update data."
                )
            }

            cachedLatestTag = tagName
            persistCache(context, cachedETag, cachedLatestTag)

            val cleanRemoteVersion = cleanVersion(tagName)
            val cleanCurrentVersion = cleanVersion(currentVersionName)

            if (!isNewerVersion(cleanRemoteVersion, cleanCurrentVersion)) {
                DebugLogStore.log(TAG, "App is up to date: local=$currentVersionName, remote=$tagName")
                return@withContext CheckResult.UpToDate(currentVersionName)
            }

            val releaseName = json.optString("name", tagName)
            val releaseNotes = json.optString("body", "")

            val assetsArray = json.optJSONArray("assets")
            var apkDownloadUrl = ""
            var apkAssetName = ""
            var apkSize = 0L
            var checksumDownloadUrl = ""

            if (assetsArray != null) {
                for (i in 0 until assetsArray.length()) {
                    val asset = assetsArray.getJSONObject(i)
                    val name = asset.optString("name", "")
                    if (apkDownloadUrl.isEmpty() && name.endsWith(".apk", ignoreCase = true)) {
                        apkAssetName = name
                        apkDownloadUrl = asset.optString("browser_download_url", "")
                        apkSize = asset.optLong("size", 0L)
                    } else if (checksumDownloadUrl.isEmpty() && name.equals("SHA256SUMS.txt", ignoreCase = true)) {
                        checksumDownloadUrl = asset.optString("browser_download_url", "")
                    }
                }
            }

            // Fallback download URL if assets list did not contain an explicit .apk asset
            if (apkDownloadUrl.isEmpty()) {
                apkAssetName = "CallHelper-$tagName.apk"
                apkDownloadUrl = "https://github.com/$GITHUB_REPO_OWNER/$GITHUB_REPO_NAME/releases/download/$tagName/$apkAssetName"
                DebugLogStore.log(TAG, "No explicit APK asset in payload; synthesized fallback URL: $apkDownloadUrl")
            }
            if (checksumDownloadUrl.isEmpty()) {
                checksumDownloadUrl = "https://github.com/$GITHUB_REPO_OWNER/$GITHUB_REPO_NAME/releases/download/$tagName/SHA256SUMS.txt"
            }

            val info = UpdateInfo(
                tagName = tagName,
                versionName = cleanRemoteVersion,
                releaseName = releaseName,
                releaseNotes = releaseNotes,
                downloadUrl = apkDownloadUrl,
                assetName = apkAssetName,
                assetSize = apkSize,
                checksumDownloadUrl = checksumDownloadUrl
            )

            DebugLogStore.log(TAG, "Update available: $cleanRemoteVersion ($apkAssetName)")
            CheckResult.UpdateAvailable(info)
        } catch (e: UnknownHostException) {
            DebugLogStore.log(TAG, "No internet connection: ${e.message}")
            CheckResult.Error(
                message = "No internet connection: ${e.message}",
                category = ErrorCategory.NO_NETWORK,
                userMessage = "No internet connection available.",
                throwable = e
            )
        } catch (e: SocketTimeoutException) {
            DebugLogStore.log(TAG, "Update check timed out: ${e.message}")
            CheckResult.Error(
                message = "Update check timed out: ${e.message}",
                category = ErrorCategory.TIMEOUT,
                userMessage = "Update check timed out. Please try again.",
                throwable = e
            )
        } catch (e: JSONException) {
            DebugLogStore.log(TAG, "Malformed update JSON: ${e.message}")
            CheckResult.Error(
                message = "Malformed update JSON: ${e.message}",
                category = ErrorCategory.MALFORMED_DATA,
                userMessage = "Received invalid update information.",
                throwable = e
            )
        } catch (e: Exception) {
            DebugLogStore.log(TAG, "Unexpected error checking update: ${e.message}")
            Log.e(TAG, "Error checking for update: ${e.message}", e)
            CheckResult.Error(
                message = "Network error checking update: ${e.message}",
                category = ErrorCategory.UNKNOWN,
                userMessage = "Unable to check for updates.",
                throwable = e
            )
        } finally {
            connection?.disconnect()
        }
    }

    /**
     * Fallback update checker using GitHub's canonical web redirect endpoint:
     * `https://github.com/mpsinghji/Call-Helper/releases/latest`
     */
    @JvmOverloads
    fun fetchLatestReleaseViaRedirect(
        currentVersionName: String,
        context: Context? = null
    ): CheckResult {
        var connection: HttpURLConnection? = null
        try {
            val url = URL(GITHUB_FALLBACK_RELEASE_URL)
            connection = connectionFactory.openConnection(url).apply {
                connectTimeout = 10_000
                readTimeout = 15_000
                requestMethod = "GET"
                instanceFollowRedirects = false
                setRequestProperty("User-Agent", "CallHelper-Android-App")
                setRequestProperty("Accept", "*/*")
            }

            val responseCode = connection.responseCode
            if (responseCode in listOf(
                    HttpURLConnection.HTTP_MOVED_PERM,
                    HttpURLConnection.HTTP_MOVED_TEMP,
                    HttpURLConnection.HTTP_SEE_OTHER,
                    307,
                    308
                )
            ) {
                val location = connection.getHeaderField("Location")
                if (!location.isNullOrBlank()) {
                    val extractedTag = extractTagFromReleaseUrl(location)
                    if (!extractedTag.isNullOrBlank()) {
                        cachedLatestTag = extractedTag
                        persistCache(context, cachedETag, cachedLatestTag)
                        val cleanRemote = cleanVersion(extractedTag)
                        val cleanCurrent = cleanVersion(currentVersionName)

                        if (!isNewerVersion(cleanRemote, cleanCurrent)) {
                            DebugLogStore.log(TAG, "Fallback redirect check: app is up to date ($currentVersionName)")
                            return CheckResult.UpToDate(currentVersionName)
                        }

                        val assetName = "CallHelper-$extractedTag.apk"
                        val downloadUrl = "https://github.com/$GITHUB_REPO_OWNER/$GITHUB_REPO_NAME/releases/download/$extractedTag/$assetName"
                        val checksumUrl = "https://github.com/$GITHUB_REPO_OWNER/$GITHUB_REPO_NAME/releases/download/$extractedTag/SHA256SUMS.txt"
                        val info = UpdateInfo(
                            tagName = extractedTag,
                            versionName = cleanRemote,
                            releaseName = "Call Helper $extractedTag",
                            releaseNotes = "",
                            downloadUrl = downloadUrl,
                            assetName = assetName,
                            assetSize = 0L,
                            checksumDownloadUrl = checksumUrl
                        )
                        DebugLogStore.log(TAG, "Fallback redirect check: update available $cleanRemote")
                        return CheckResult.UpdateAvailable(info)
                    }
                }
            }

            if (responseCode == 429 || responseCode == 403) {
                return CheckResult.Error(
                    message = "GitHub API rate limit exceeded and fallback redirect also rate limited (HTTP $responseCode)",
                    category = ErrorCategory.RATE_LIMITED,
                    userMessage = "Update server busy. Please try again later."
                )
            }

            return CheckResult.Error(
                message = "GitHub API rate limit hit and fallback redirect returned HTTP $responseCode",
                category = ErrorCategory.RATE_LIMITED,
                userMessage = "Update server busy. Please try again later."
            )
        } catch (e: Exception) {
            DebugLogStore.log(TAG, "Fallback check failed: ${e.message}")
            return CheckResult.Error(
                message = "GitHub API rate limit hit and fallback check failed: ${e.message}",
                category = ErrorCategory.RATE_LIMITED,
                userMessage = "Update server busy. Please try again later.",
                throwable = e
            )
        } finally {
            connection?.disconnect()
        }
    }

    /**
     * Extracts the release tag from a GitHub redirect Location header.
     * e.g. "https://github.com/mpsinghji/Call-Helper/releases/tag/v1.4.5" -> "v1.4.5"
     */
    fun extractTagFromReleaseUrl(url: String): String? {
        val regex = Regex("""/releases/tag/([^/?#]+)""")
        val match = regex.find(url)
        return match?.groupValues?.get(1)?.trim()?.trimEnd('/')
    }

    /**
     * Downloads the APK file to app cache/updates directory, prunes old update artifacts,
     * validates HTTP 200 OK, verifies SHA-256 against [expectedChecksumUrl] if published,
     * and verifies package ID + production signing certificate before returning success.
     */
    @JvmOverloads
    suspend fun downloadApk(
        context: Context,
        downloadUrl: String,
        targetFileName: String,
        expectedChecksumUrl: String? = null,
        verifyPackageAndSignature: Boolean = true,
        onProgress: (percent: Int, bytesRead: Long, totalBytes: Long) -> Unit
    ): Result<File> = withContext(Dispatchers.IO) {
        var connection: HttpURLConnection? = null
        var tempFile: File? = null
        try {
            val updatesDir = File(context.cacheDir, "updates").apply { mkdirs() }
            // Prune stale cached APKs / partial downloads
            updatesDir.listFiles()?.forEach { old ->
                runCatching { old.delete() }
            }

            val targetFile = File(updatesDir, targetFileName)
            val downloadTemp = File(updatesDir, "$targetFileName.download")
            tempFile = downloadTemp

            connection = openConnectionWithRedirects(downloadUrl)
            val responseCode = connection.responseCode
            if (responseCode != HttpURLConnection.HTTP_OK) {
                throw IOException("APK download failed with HTTP $responseCode")
            }

            val contentLength = connection.contentLengthLong

            connection.inputStream.use { input ->
                FileOutputStream(downloadTemp).use { output ->
                    val buffer = ByteArray(16 * 1024)
                    var bytesReadTotal = 0L
                    var read: Int

                    while (input.read(buffer).also { read = it } != -1) {
                        output.write(buffer, 0, read)
                        bytesReadTotal += read
                        val percent = if (contentLength > 0) {
                            ((bytesReadTotal * 100) / contentLength).toInt().coerceIn(0, 100)
                        } else {
                            -1
                        }
                        withContext(mainDispatcher) {
                            onProgress(percent, bytesReadTotal, contentLength)
                        }
                    }
                    output.flush()
                }
            }

            // Verify SHA-256 against SHA256SUMS.txt if available on the release
            if (!expectedChecksumUrl.isNullOrBlank()) {
                val expectedSha256 = fetchExpectedSha256(expectedChecksumUrl, targetFileName)
                if (expectedSha256 != null) {
                    val actualSha256 = computeFileSha256(downloadTemp)
                    if (!actualSha256.equals(expectedSha256, ignoreCase = true)) {
                        throw SecurityException(
                            "Downloaded APK SHA-256 mismatch! Expected=$expectedSha256, actual=$actualSha256"
                        )
                    }
                    DebugLogStore.log(TAG, "APK SHA-256 verified against SHA256SUMS.txt")
                }
            }

            // Verify APK package ID and production signing certificate
            if (verifyPackageAndSignature) {
                val verification = verifyDownloadedApk(context, downloadTemp)
                if (verification.isFailure) {
                    throw verification.exceptionOrNull()
                        ?: SecurityException("Downloaded APK signature verification failed")
                }
                DebugLogStore.log(TAG, "APK package ID & production signing certificate verified")
            }

            if (targetFile.exists()) targetFile.delete()
            if (!downloadTemp.renameTo(targetFile)) {
                throw IOException("Failed to rename temporary download file to $targetFileName")
            }

            Result.success(targetFile)
        } catch (e: Exception) {
            tempFile?.let { runCatching { if (it.exists()) it.delete() } }
            Log.e(TAG, "Failed to download/verify APK: ${e.message}", e)
            DebugLogStore.log(TAG, "APK download/verification failed: ${e.message}")
            Result.failure(e)
        } finally {
            connection?.disconnect()
        }
    }

    /**
     * Fetches SHA256SUMS.txt from [checksumUrl] and parses the expected hash for [assetName].
     * Returns null if SHA256SUMS.txt is absent (HTTP 404) or unreachable; throws SecurityException
     * if HTTP 200 returns content without a valid matching entry.
     */
    internal fun fetchExpectedSha256(checksumUrl: String, assetName: String): String? {
        var conn: HttpURLConnection? = null
        return try {
            conn = openConnectionWithRedirects(checksumUrl)
            val status = conn.responseCode
            if (status == HttpURLConnection.HTTP_NOT_FOUND) {
                return null
            }
            if (status != HttpURLConnection.HTTP_OK) {
                Log.w(TAG, "SHA256SUMS.txt fetch returned HTTP $status — relying on APK signature check")
                return null
            }
            val body = conn.inputStream.bufferedReader().use { it.readText() }
            parseSha256FromSums(body, assetName)
                ?: throw SecurityException("SHA256SUMS.txt does not contain an entry for $assetName")
        } catch (se: SecurityException) {
            throw se
        } catch (e: Exception) {
            Log.w(TAG, "Could not fetch SHA256SUMS.txt (${e.message}) — relying on APK signature check")
            null
        } finally {
            conn?.disconnect()
        }
    }

    fun parseSha256FromSums(sumsContent: String, assetFileName: String): String? {
        val lineRegex = Regex("""^\s*([a-fA-F0-9]{64})\s+\*?(\S+)\s*$""")
        for (line in sumsContent.lineSequence()) {
            val match = lineRegex.matchEntire(line) ?: continue
            val hash = match.groupValues[1].lowercase()
            val file = match.groupValues[2].substringAfterLast('/')
            if (file == assetFileName) return hash
        }
        return null
    }

    fun computeFileSha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        FileInputStream(file).use { input ->
            val buf = ByteArray(16 * 1024)
            var read: Int
            while (input.read(buf).also { read = it } != -1) {
                digest.update(buf, 0, read)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    /**
     * Verifies that [apkFile] parses cleanly, has package ID [EXPECTED_PACKAGE_ID],
     * and carries the production signing certificate [EXPECTED_SIGNING_CERT_SHA256].
     */
    @Suppress("DEPRECATION")
    fun verifyDownloadedApk(context: Context, apkFile: File): Result<Unit> {
        return runCatching {
            val pm = context.packageManager
                ?: throw SecurityException("PackageManager unavailable for APK verification")
            val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                PackageManager.GET_SIGNING_CERTIFICATES
            } else {
                PackageManager.GET_SIGNATURES
            }
            val pkgInfo = pm.getPackageArchiveInfo(apkFile.absolutePath, flags)
                ?: throw SecurityException("Failed to parse downloaded APK archive")

            if (pkgInfo.packageName != EXPECTED_PACKAGE_ID) {
                throw SecurityException(
                    "Package ID mismatch: expected $EXPECTED_PACKAGE_ID, found ${pkgInfo.packageName}"
                )
            }

            val signatures = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                val signingInfo = pkgInfo.signingInfo
                    ?: throw SecurityException("Missing signingInfo on downloaded APK")
                if (signingInfo.hasMultipleSigners()) {
                    signingInfo.apkContentsSigners
                } else {
                    signingInfo.signingCertificateHistory
                }
            } else {
                pkgInfo.signatures
            }

            if (signatures.isNullOrEmpty()) {
                throw SecurityException("Downloaded APK has no signing certificates")
            }

            val sha256Digests = signatures.map { sig ->
                MessageDigest.getInstance("SHA-256")
                    .digest(sig.toByteArray())
                    .joinToString("") { "%02x".format(it) }
            }

            if (EXPECTED_SIGNING_CERT_SHA256 !in sha256Digests) {
                throw SecurityException(
                    "Production signing certificate mismatch! Found=${sha256Digests.joinToString()}"
                )
            }
        }
    }

    /**
     * Launches system PackageInstaller for the verified downloaded APK using FileProvider.
     */
    fun installApk(activity: Activity, apkFile: File) {
        if (!apkFile.exists()) {
            Toast.makeText(activity, "Update file not found", Toast.LENGTH_SHORT).show()
            return
        }

        val verification = verifyDownloadedApk(activity, apkFile)
        if (verification.isFailure) {
            Log.e(TAG, "Blocking install of unverified APK: ${verification.exceptionOrNull()?.message}")
            Toast.makeText(activity, "Update verification failed", Toast.LENGTH_LONG).show()
            return
        }

        // On Android 8.0+ (API 26+), verify install unknown packages permission
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            if (!activity.packageManager.canRequestPackageInstalls()) {
                Toast.makeText(
                    activity,
                    "Please allow installing updates from this app",
                    Toast.LENGTH_LONG
                ).show()
                val settingsIntent = Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES).apply {
                    data = Uri.parse("package:${activity.packageName}")
                }
                activity.startActivity(settingsIntent)
                return
            }
        }

        try {
            val apkUri: Uri = FileProvider.getUriForFile(
                activity,
                "${activity.packageName}.fileprovider",
                apkFile
            )

            val installIntent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(apkUri, "application/vnd.android.package-archive")
                flags = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK
            }

            activity.startActivity(installIntent)
        } catch (e: Exception) {
            Log.e(TAG, "Failed to launch package installer: ${e.message}", e)
            Toast.makeText(activity, "Error launching installer: ${e.message}", Toast.LENGTH_LONG).show()
        }
    }

    /**
     * Follows HTTP redirects up to maxRedirects to support AWS S3 / CDN redirections.
     */
    private fun openConnectionWithRedirects(initialUrl: String, maxRedirects: Int = 5): HttpURLConnection {
        var currentUrl = initialUrl
        var redirects = 0

        while (redirects < maxRedirects) {
            val conn = connectionFactory.openConnection(URL(currentUrl)).apply {
                connectTimeout = 15_000
                readTimeout = 30_000
                instanceFollowRedirects = false
                setRequestProperty("User-Agent", "CallHelper-Android-App")
                setRequestProperty("Accept", "*/*")
            }

            val status = conn.responseCode
            if (status in listOf(
                    HttpURLConnection.HTTP_MOVED_PERM,
                    HttpURLConnection.HTTP_MOVED_TEMP,
                    HttpURLConnection.HTTP_SEE_OTHER,
                    307,
                    308
                )
            ) {
                val newLocation = conn.getHeaderField("Location")
                conn.disconnect()
                if (!newLocation.isNullOrEmpty()) {
                    currentUrl = newLocation
                    redirects++
                    continue
                }
            }
            return conn
        }
        throw IOException("Too many redirects: $maxRedirects")
    }

    /**
     * Compares remote semantic version against current local version.
     * Returns true if remote is strictly newer.
     */
    fun isNewerVersion(remoteVersion: String, currentVersion: String): Boolean {
        val cleanRemote = cleanVersion(remoteVersion)
        val cleanCurrent = cleanVersion(currentVersion)

        val remoteParts = cleanRemote.split("-")[0].split(".").mapNotNull { it.toIntOrNull() }
        val currentParts = cleanCurrent.split("-")[0].split(".").mapNotNull { it.toIntOrNull() }

        val maxLen = maxOf(remoteParts.size, currentParts.size)
        for (i in 0 until maxLen) {
            val rem = remoteParts.getOrElse(i) { 0 }
            val cur = currentParts.getOrElse(i) { 0 }
            if (rem > cur) return true
            if (rem < cur) return false
        }
        return false
    }

    fun cleanVersion(raw: String): String {
        return raw.trim().removePrefix("v").removePrefix("V")
    }
}
