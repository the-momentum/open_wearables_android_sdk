package com.openwearables.health.sdk

import android.app.Activity
import android.content.Context
import android.util.Log
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.ProcessLifecycleOwner
import kotlinx.coroutines.*
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.lang.ref.WeakReference
import java.util.UUID
import java.util.concurrent.TimeUnit

/**
 * Controls which log messages the SDK emits.
 *
 * - [NONE]:   No logs at all.
 * - [ALWAYS]: Logs are always emitted (Logcat + listener).
 * - [DEBUG]:  Logs are emitted only in debug builds (the default).
 */
enum class OWLogLevel { NONE, ALWAYS, DEBUG }

/**
 * Main entry point for the Open Wearables Health SDK.
 *
 * Provides a unified API for reading health data from Samsung Health and
 * Health Connect, and syncing it to a backend.
 *
 * Usage:
 * ```
 * val sdk = OpenWearablesHealthSDK.initialize(context)
 * sdk.configure("https://api.example.com")
 * sdk.signIn(userId, accessToken, refreshToken, null)
 * sdk.requestAuthorization(listOf("steps", "heartRate"))
 * sdk.startBackgroundSync()
 * ```
 */
class OpenWearablesHealthSDK private constructor(
    private val context: Context,
    private val dispatchers: DispatcherProvider = DefaultDispatcherProvider(),
    samsungHealthManagerFactory: ((Context, Activity?, DispatcherProvider, (String) -> Unit) -> SamsungHealthManager)? = null,
    healthConnectManagerFactory: ((Context, Activity?, DispatcherProvider, (String) -> Unit) -> HealthConnectManager)? = null
) {

    companion object {
        private const val TAG = "OpenWearablesHealthSDK"

        @Volatile
        private var instance: OpenWearablesHealthSDK? = null

        fun initialize(
            context: Context,
            dispatchers: DispatcherProvider = DefaultDispatcherProvider()
        ): OpenWearablesHealthSDK {
            return instance ?: synchronized(this) {
                instance ?: run {
                    // Install client certificate for mTLS endpoints if one is
                    // configured (KeyChain alias or assets-bundled .p12). No-op
                    // otherwise.
                    MtlsConfigurator.reload(context.applicationContext)
                    OpenWearablesHealthSDK(context.applicationContext, dispatchers).also {
                        instance = it
                        it.registerLifecycleObserver()
                    }
                }
            }
        }

        /**
         * Initialize with custom factories for testability. Allows injecting mock managers.
         */
        internal fun initializeForTesting(
            context: Context,
            dispatchers: DispatcherProvider,
            samsungFactory: ((Context, Activity?, DispatcherProvider, (String) -> Unit) -> SamsungHealthManager)? = null,
            healthConnectFactory: ((Context, Activity?, DispatcherProvider, (String) -> Unit) -> HealthConnectManager)? = null
        ): OpenWearablesHealthSDK {
            return synchronized(this) {
                OpenWearablesHealthSDK(context.applicationContext, dispatchers, samsungFactory, healthConnectFactory).also {
                    instance = it
                }
            }
        }

        fun getInstance(): OpenWearablesHealthSDK {
            return instance ?: throw IllegalStateException(
                "SDK not initialized. Call OpenWearablesHealthSDK.initialize(context) first."
            )
        }
    }

    // Listeners
    var logListener: ((String) -> Unit)? = null
    var authErrorListener: ((statusCode: Int, message: String) -> Unit)? = null

    /// Current log level. Default is DEBUG (logs only in debuggable builds).
    var logLevel: OWLogLevel = OWLogLevel.DEBUG

    // Components
    internal val secureStorage: SecureStorage by lazy { SecureStorage(context) }

    private val samsungHealthManager: SamsungHealthManager by lazy {
        samsungHealthManagerFactory?.invoke(context, activityRef?.get(), dispatchers, ::logMessage)
            ?: SamsungHealthManager(context, activityRef?.get(), dispatchers, ::logMessage)
    }
    private val healthConnectManager: HealthConnectManager by lazy {
        healthConnectManagerFactory?.invoke(context, activityRef?.get(), dispatchers, ::logMessage)
            ?: HealthConnectManager(context, activityRef?.get(), dispatchers, ::logMessage)
    }

    private var activeProvider: HealthDataProvider? = null
    private var syncManager: SyncManager? = null

    // Configuration
    private var host: String? = null
    private var customSyncUrl: String? = null

    // Activity reference via WeakReference to prevent memory leaks
    private var activityRef: WeakReference<Activity>? = null

    // Coroutine scope — recreated if destroy() was called
    private var scope = CoroutineScope(dispatchers.main + SupervisorJob())

    // Resume interrupted work when the process becomes active, without requiring
    // the host to call [onForeground].
    private var lifecycleRegistered = false
    private val lifecycleObserver = object : DefaultLifecycleObserver {
        override fun onStart(owner: LifecycleOwner) = onForeground()
        override fun onStop(owner: LifecycleOwner) = onBackground()
    }

    // -----------------------------------------------------------------------
    // Activity
    // -----------------------------------------------------------------------

    fun setActivity(activity: Activity?) {
        this.activityRef = activity?.let { WeakReference(it) }
        samsungHealthManager.setActivity(activity)
        healthConnectManager.setActivity(activity)
    }

    fun unregisterPermissionLauncher() {
        healthConnectManager.unregisterPermissionLauncher()
    }

    // -----------------------------------------------------------------------
    // mTLS client certificate (Android KeyChain)
    // -----------------------------------------------------------------------

    /**
     * Prompts the user to select a client certificate from the Android
     * KeyChain. The selected alias is persisted; on subsequent app launches
     * the SDK auto-installs it on the shared HTTP client. Requires an
     * Activity reference set via [setActivity].
     *
     * @param onResult invoked with the selected alias, or null if the user
     *   cancelled or no Activity is available. Called on a KeyChain-internal
     *   thread.
     */
    fun pickClientCertificate(hostHint: String? = null, onResult: (alias: String?) -> Unit) {
        val activity = activityRef?.get()
        if (activity == null) {
            logMessage("pickClientCertificate: no Activity available — call setActivity first")
            onResult(null)
            return
        }
        val effectiveHost = hostHint ?: host?.let { runCatching { java.net.URI(it).host }.getOrNull() }
        KeyChainCertProvider.pickAlias(activity, effectiveHost) { alias ->
            if (alias != null) {
                MtlsConfigurator.reload(context)
                logMessage("Selected client certificate alias: $alias")
            } else {
                logMessage("Client certificate selection cancelled")
            }
            onResult(alias)
        }
    }

    /**
     * Returns the currently selected KeyChain alias, or null if none has
     * been picked. Use to show the current selection in a settings UI.
     */
    fun getClientCertificateAlias(): String? = KeyChainCertProvider.storedAlias(context)

    /**
     * Forgets the selected KeyChain alias and rebuilds the shared HTTP
     * client without a client certificate. Subsequent requests will use
     * plain TLS unless an assets-based fallback is configured.
     */
    fun clearClientCertificate() {
        KeyChainCertProvider.storeAlias(context, null)
        MtlsConfigurator.reload(context)
        logMessage("Cleared client certificate")
    }

    /**
     * Redeems an invitation code via `{host}/api/v1/invitation-code/redeem`.
     * Goes through the SDK's shared OkHttp client, so the configured client
     * certificate (if any) is presented during the TLS handshake.
     *
     * @return a map with `statusCode` (Int), `body` (String), and `data`
     *   (Map<String, Any?> — parsed JSON, empty if non-JSON or missing).
     */
    suspend fun redeemInvitationCode(host: String, code: String): Map<String, Any?> =
        withContext(dispatchers.io) {
            val normalizedHost = host.trimEnd('/')
            val url = "$normalizedHost/api/v1/invitation-code/redeem"
            val payload = JSONObject().put("code", code).toString()
            val request = Request.Builder()
                .url(url)
                .post(payload.toRequestBody("application/json".toMediaType()))
                .build()
            SyncManager.sharedHttpClient.newCall(request).execute().use { response ->
                val responseBody = response.body?.string().orEmpty()
                val parsed: Map<String, Any?> = if (responseBody.isNotEmpty()) {
                    runCatching {
                        val obj = JSONObject(responseBody)
                        obj.keys().asSequence().associateWith { key ->
                            val v = obj.get(key)
                            if (v == JSONObject.NULL) null else v
                        }
                    }.getOrDefault(emptyMap())
                } else {
                    emptyMap()
                }
                mapOf(
                    "statusCode" to response.code,
                    "body" to responseBody,
                    "data" to parsed,
                )
            }
        }

    // -----------------------------------------------------------------------
    // Configuration
    // -----------------------------------------------------------------------

    /**
     * Configure the SDK with a backend host URL.
     * @return true if background sync was previously active and should be auto-restored
     */
    fun configure(host: String, customSyncUrl: String? = null): Boolean {
        secureStorage.clearIfReinstalled()
        this.host = host
        secureStorage.saveHost(host)

        this.customSyncUrl = customSyncUrl ?: secureStorage.getCustomSyncUrl()
        this.customSyncUrl?.let { secureStorage.saveCustomSyncUrl(it) }

        val provider = getOrCreateProvider()
        val storedTypes = secureStorage.getTrackedTypes()
        if (storedTypes.isNotEmpty()) {
            provider.setTrackedTypes(storedTypes)
            logMessage("Restored ${storedTypes.size} tracked types for ${provider.providerName}")
        }

        logMessage("Configured: host=$host, provider=${provider.providerName}")

        val isSyncActive = secureStorage.isSyncActive() && secureStorage.hasSession()
        if (isSyncActive && storedTypes.isNotEmpty()) {
            logMessage("Auto-restoring background sync...")
            scope.launch { autoRestoreSync() }
        }

        return isSyncActive
    }

    /**
     * Set the background sync interval in minutes. Minimum is 15 (Android limit).
     */
    fun setSyncInterval(minutes: Long) {
        val sm = ensureSyncManager()
        val clamped = maxOf(minutes, SyncDefaults.MIN_SYNC_INTERVAL_MINUTES)
        sm.syncIntervalMinutes = clamped
        val h = host
        if (secureStorage.isSyncActive() && h != null) {
            sm.reschedulePeriodicSync(h, customSyncUrl)
        }
        logMessage("Sync interval set to $clamped minutes")
    }

    /**
     * No-op. Background sync no longer runs as a foreground service, so there
     * is no sync notification to customize. Kept so existing callers compile.
     */
    @Deprecated("Background sync no longer shows a notification; this call does nothing.")
    @Suppress("UNUSED_PARAMETER")
    fun setSyncNotification(title: String? = null, text: String? = null) = Unit

    private suspend fun autoRestoreSync() {
        val h = host
        if (h == null || secureStorage.getUserId() == null || !secureStorage.hasAuth) {
            logMessage("Cannot auto-restore: no session or host")
            return
        }
        val sm = ensureSyncManager()
        sm.startBackgroundSync(h, customSyncUrl)
        // Resume an interrupted export, including one that never landed its first
        // payload (no progress to detect).
        if (sm.hasResumableSyncSession() || !sm.hasCompletedInitialExport()) {
            logMessage("Found interrupted sync, will resume...")
            sm.syncNow(h, customSyncUrl, fullExport = false)
        }
        logMessage("Background sync auto-restored")
    }

    // -----------------------------------------------------------------------
    // Authentication
    // -----------------------------------------------------------------------

    /**
     * Store credentials and reset anchors. Every sign-in starts a full export.
     * Filling gaps from a backend sync status will replace this later.
     */
    suspend fun signIn(userId: String, accessToken: String?, refreshToken: String?, apiKey: String?) {
        val hasTokens = accessToken != null && refreshToken != null
        val hasApiKey = apiKey != null
        if (!hasTokens && !hasApiKey) {
            logMessage("signIn error: Provide (accessToken + refreshToken) or (apiKey)")
            return
        }

        val sm = ensureSyncManager()
        sm.clearSyncSession()
        sm.resetAnchors()

        secureStorage.saveCredentials(userId, accessToken, refreshToken)
        if (apiKey != null) {
            secureStorage.saveApiKey(apiKey)
            logMessage("API key saved")
        }

        logMessage("Signed in: userId=$userId, mode=${if (accessToken != null) "token" else "apiKey"}")
    }

    /**
     * Sign out. Reports the disconnect to the backend first (#24), then clears
     * local state. A failed DELETE does not keep the user signed in.
     */
    suspend fun signOut() {
        logMessage("Signing out")
        notifyBackendOfDisconnect()
        val sm = ensureSyncManager()
        sm.stopBackgroundSync()
        sm.resetAnchors()
        sm.clearSyncSession()
        sm.clearDeletionIndex()
        activeProvider?.disconnect()
        secureStorage.clearAll()
        activeProvider = null
        syncManager = null
        logMessage("Sign out complete")
    }

    /**
     * Best-effort `DELETE {apiBaseUrl}/users/{userId}/connections/{provider}`.
     * Built while the credential is still in storage, 10s timeout, never throws.
     */
    private suspend fun notifyBackendOfDisconnect() {
        val userId = secureStorage.getUserId()
        val credential = secureStorage.authCredential
        val base = secureStorage.apiBaseUrl
        val provider = activeProvider?.providerId ?: secureStorage.getProvider()
        if (userId.isNullOrEmpty() || credential.isNullOrEmpty() || base.isNullOrEmpty() || provider.isNullOrEmpty()) {
            logMessage("Disconnect not sent - no session")
            return
        }
        val url = SyncAuth.disconnectUrl(base, userId, provider)
        withContext(dispatchers.io) {
            try {
                val client = SyncManager.sharedHttpClient.newBuilder()
                    .callTimeout(10, TimeUnit.SECONDS)
                    .connectTimeout(10, TimeUnit.SECONDS)
                    .readTimeout(10, TimeUnit.SECONDS)
                    .writeTimeout(10, TimeUnit.SECONDS)
                    .build()
                val requestBuilder = Request.Builder()
                    .url(url)
                    .delete()
                    .header("X-Request-Id", UUID.randomUUID().toString())
                if (secureStorage.isApiKeyAuth) {
                    requestBuilder.header("X-Open-Wearables-API-Key", credential)
                } else {
                    val bearer = if (credential.startsWith("Bearer ")) credential else "Bearer $credential"
                    requestBuilder.header("Authorization", bearer)
                }
                client.newCall(requestBuilder.build()).execute().use { response ->
                    if (response.isSuccessful) {
                        logMessage("Disconnect reported to backend")
                    } else {
                        logMessage("Disconnect rejected: HTTP ${response.code}")
                    }
                }
            } catch (e: Exception) {
                logMessage("Disconnect failed: ${e.message}")
            }
        }
    }

    fun restoreSession(): String? {
        return if (secureStorage.hasSession()) {
            val userId = secureStorage.getUserId()
            logMessage("Session restored: userId=$userId")
            userId
        } else {
            null
        }
    }

    fun isSessionValid(): Boolean = secureStorage.hasSession()

    fun isSyncActive(): Boolean = secureStorage.isSyncActive()

    fun updateTokens(accessToken: String, refreshToken: String?) {
        secureStorage.updateTokens(accessToken, refreshToken)
        logMessage("Tokens updated")
        ensureSyncManager().retryOutboxIfPossible()
    }

    fun getStoredCredentials(): Map<String, Any?> = mapOf(
        "userId" to secureStorage.getUserId(),
        "accessToken" to secureStorage.getAccessToken(),
        "refreshToken" to secureStorage.getRefreshToken(),
        "apiKey" to secureStorage.getApiKey(),
        "host" to secureStorage.getHost(),
        "customSyncUrl" to secureStorage.getCustomSyncUrl(),
        "isSyncActive" to secureStorage.isSyncActive(),
        "provider" to (activeProvider?.providerId ?: secureStorage.getProvider())
    )

    // -----------------------------------------------------------------------
    // Authorization
    // -----------------------------------------------------------------------

    suspend fun requestAuthorization(types: List<String>): Boolean {
        val provider = getOrCreateProvider()
        provider.setTrackedTypes(types)
        logMessage("Requesting auth for ${types.size} types via ${provider.providerName}")
        val authorized = provider.requestAuthorization(types)
        if (!authorized) {
            logMessage("Authorization denied — no health data types granted")
            return false
        }
        val grantedTypes = provider.getTrackedTypes().sorted()
        secureStorage.saveTrackedTypes(grantedTypes)
        logMessage("Authorized ${grantedTypes.size} type(s); denied types are not synced")
        if (provider is HealthConnectManager && provider.consumeHistoryReadJustGranted()) {
            logMessage("Health Connect history read granted — clearing anchors so the next sync re-exports older data")
            resetAnchors()
        }
        return true
    }

    // -----------------------------------------------------------------------
    // Sync
    // -----------------------------------------------------------------------

    /**
     * Start background health data synchronization.
     *
     * @param syncDaysBack How many days back to sync. Syncs from the start of the day
     *   that many days ago (inclusive). When `null` (the default), syncs all available history.
     */
    suspend fun startBackgroundSync(syncDaysBack: Int? = null) {
        val h = host ?: throw IllegalStateException("Not configured")
        if (!secureStorage.hasSession()) throw IllegalStateException("Not signed in")

        if (syncDaysBack != null) {
            secureStorage.saveSyncDaysBack(syncDaysBack)
            logMessage("Sync days back set to $syncDaysBack")
        }

        secureStorage.setSyncActive(true)
        logMessage("Background sync started (${getOrCreateProvider().providerName})")
        val sm = ensureSyncManager()
        sm.startBackgroundSync(h, customSyncUrl)
        // Do not wait for WorkManager (OEM delay / OnePlus).
        sm.syncNow(h, customSyncUrl, fullExport = false)
    }

    suspend fun stopBackgroundSync() {
        ensureSyncManager().stopBackgroundSync()
        secureStorage.setSyncActive(false)
        logMessage("Background sync stopped")
    }

    fun resetAnchors() {
        val sm = ensureSyncManager()
        sm.resetAnchors()
        sm.clearSyncSession()
        logMessage("Anchors reset")

        val h = host
        if (secureStorage.isSyncActive() && secureStorage.hasAuth && h != null) {
            logMessage("Triggering full export after reset...")
            scope.launch {
                try {
                    var waited = 0
                    while (SyncManager.processSyncLock.get() && waited < 60_000) {
                        delay(250)
                        waited += 250
                    }
                    sm.syncNow(h, customSyncUrl, fullExport = true)
                    logMessage("Full export after reset completed")
                } catch (e: Exception) {
                    logMessage("Full export after reset failed: ${e.message}")
                }
            }
        }
    }

    fun getSyncStatus(): Map<String, Any?> = ensureSyncManager().getSyncStatus()

    suspend fun resumeSync() {
        val h = host ?: throw IllegalStateException("Host not configured")
        val sm = ensureSyncManager()
        if (!sm.hasResumableSyncSession()) throw IllegalStateException("No resumable sync session")
        sm.syncNow(h, customSyncUrl, fullExport = false)
    }

    fun clearSyncSession() {
        ensureSyncManager().clearSyncSession()
    }

    fun hasResumableSyncSession(): Boolean = ensureSyncManager().hasResumableSyncSession()

    // -----------------------------------------------------------------------
    // Provider management
    // -----------------------------------------------------------------------

    fun setProvider(providerId: String): Boolean {
        if (providerId == ProviderIds.SAMSUNG && !samsungSdkAvailable()) return false
        val provider = when (providerId) {
            ProviderIds.SAMSUNG -> samsungHealthManager
            ProviderIds.GOOGLE -> healthConnectManager
            else -> {
                logMessage("Unknown provider: $providerId")
                return false
            }
        }

        if (!provider.isAvailable()) {
            logMessage("Provider $providerId is not available on this device")
            return false
        }

        val previousId = secureStorage.getProvider()
        activeProvider = provider
        secureStorage.saveProvider(providerId)
        rebuildSyncManager()
        if (previousId != null && previousId != providerId) {
            logMessage("Provider changed to ${provider.providerName} — clearing anchors so the next sync exports this store")
            resetAnchors()
        } else {
            logMessage("Active provider set to: ${provider.providerName}")
        }
        return true
    }

    fun getAvailableProviders(): List<Map<String, Any>> = listOf(
        buildMap {
            put("id", ProviderIds.SAMSUNG)
            put("displayName", ProviderDisplayNames.SAMSUNG_HEALTH)
            put("isAvailable", samsungHealthManager.isAvailable())
            if (!SamsungHealthSdk.isPresent) {
                put("unavailableReason", SamsungHealthSdk.UNAVAILABLE_REASON_SDK_MISSING)
            }
        },
        mapOf(
            "id" to ProviderIds.GOOGLE,
            "displayName" to ProviderDisplayNames.HEALTH_CONNECT,
            "isAvailable" to healthConnectManager.isAvailable()
        )
    )

    // -----------------------------------------------------------------------
    // Lifecycle
    // -----------------------------------------------------------------------

    fun onForeground() {
        logMessage("App came to foreground")

        if (secureStorage.isSyncActive() && secureStorage.hasSession()) {
            scope.launch {
                val sm = ensureSyncManager()
                // Incomplete full export has no observer trigger; waiting for
                // WorkManager on OEM skins drops it.
                if (sm.hasResumableSyncSession() || !sm.hasCompletedInitialExport()) {
                    logMessage("Resuming sync after foreground...")
                    host?.let { sm.syncNow(it, customSyncUrl, fullExport = false) }
                }
            }
        }
    }

    fun onBackground() {
        logMessage("App went to background")

        if (secureStorage.isSyncActive() && secureStorage.hasSession()) {
            if (SyncManager.processSyncLock.get()) {
                logMessage("Sync already running — not enqueueing another worker")
                return
            }
            host?.let { h ->
                logMessage("Scheduling background sync...")
                ensureSyncManager().scheduleExpeditedSync(h, customSyncUrl)
            }
        }
    }

    fun destroy() {
        unregisterLifecycleObserver()
        activeProvider?.disconnect()
        scope.cancel()
        synchronized(Companion) {
            instance = null
        }
    }

    // -----------------------------------------------------------------------
    // Internal
    // -----------------------------------------------------------------------

    internal fun registerLifecycleObserver() {
        if (lifecycleRegistered) return
        try {
            ProcessLifecycleOwner.get().lifecycle.addObserver(lifecycleObserver)
            lifecycleRegistered = true
        } catch (e: Exception) {
            logMessage("Could not register process lifecycle observer: ${e.message}")
        }
    }

    private fun unregisterLifecycleObserver() {
        if (!lifecycleRegistered) return
        try {
            ProcessLifecycleOwner.get().lifecycle.removeObserver(lifecycleObserver)
        } catch (_: Exception) {
        }
        lifecycleRegistered = false
    }

    internal fun getOrCreateProvider(): HealthDataProvider {
        activeProvider?.let { return it }
        val storedId = secureStorage.getProvider()
        val provider = resolveProvider(storedId)
        activeProvider = provider
        rebuildSyncManager()
        return provider
    }

    private fun resolveProvider(providerId: String?): HealthDataProvider {
        // Keep a stored Samsung provider even without the Samsung SDK: switching to
        // Health Connect would export a different store. Sync stays off until the app adds it.
        if (providerId == ProviderIds.SAMSUNG) samsungSdkAvailable()
        return selectProvider(providerId, { samsungHealthManager }, { healthConnectManager })
    }

    /**
     * Whether the app ships the Samsung Health Data SDK. Without it, debuggable apps
     * throw and release builds log, see [SamsungHealthSdk.checkRequested].
     */
    private fun samsungSdkAvailable(): Boolean =
        SamsungHealthSdk.isPresent ||
            SamsungHealthSdk.checkRequested(SamsungHealthSdk.isDebuggable(context), ::logMessage, isPresent = false)

    private fun rebuildSyncManager() {
        val provider = activeProvider ?: return
        syncManager = SyncManager(context, secureStorage, provider, dispatchers, ::logMessage, ::emitAuthError)
    }

    @Synchronized
    internal fun ensureSyncManager(): SyncManager {
        if (syncManager == null) {
            getOrCreateProvider()
        }
        return syncManager!!
    }

    private fun emitAuthError(statusCode: Int, message: String) {
        logMessage("Auth error: HTTP $statusCode - $message")
        authErrorListener?.invoke(statusCode, message)
    }

    // -----------------------------------------------------------------------
    // Logging
    // -----------------------------------------------------------------------

    // Note: `var logLevel` already exposes a `setLogLevel(OWLogLevel)` accessor
    // for Java callers; an explicit fun with that name would clash with it.

    internal fun logMessage(message: String) {
        when (logLevel) {
            OWLogLevel.NONE -> return
            OWLogLevel.ALWAYS -> { /* proceed */ }
            OWLogLevel.DEBUG -> {
                val isDebuggable = (context.applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE) != 0
                if (!isDebuggable) return
            }
        }
        Log.d(TAG, message)
        logListener?.invoke(message)
    }
}
