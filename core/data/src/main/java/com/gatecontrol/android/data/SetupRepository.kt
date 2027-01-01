package com.gatecontrol.android.data

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class SetupRepository @Inject constructor(private val storage: EncryptedStorage) {

    companion object {
        private const val KEY_SERVER_URL = "server_url"
        private const val KEY_API_TOKEN = "api_token"
        private const val KEY_PEER_ID = "peer_id"
        private const val KEY_CONFIG_HASH = "config_hash"
        private const val KEY_WG_CONFIG = "wg_config"
        private const val KEY_PORTAL_URL = "portal_url"
    }

    private val _revision = MutableStateFlow(0L)

    /** Bumped whenever server URL or token are saved or the setup is reset (never carries them). */
    val revision: StateFlow<Long> = _revision.asStateFlow()

    fun save(serverUrl: String, apiToken: String, peerId: Int) {
        // Use synchronous commit (not apply) so the values are immediately
        // readable by AuthInterceptor when testConnection() calls ping()
        // right after save(). Three separate apply() calls created a race
        // condition where getApiToken() returned stale data.
        // [SignIn.lock]: an answer of the former sign-in is stored before or not at all ([keep]).
        synchronized(SignIn.lock) {
            storage.commitBatch(
                KEY_SERVER_URL to serverUrl,
                KEY_API_TOKEN to apiToken,
                KEY_PEER_ID to peerId,
            )
            _revision.value += 1
        }
    }

    fun getServerUrl(): String = storage.getString(KEY_SERVER_URL, "")

    fun getApiToken(): String = storage.getString(KEY_API_TOKEN, "")

    /** A server URL is stored (possibly unreadable for a moment); false when it is really missing. */
    fun hasStoredServerUrl(): Boolean = storage.contains(KEY_SERVER_URL)

    /** An API token is stored (possibly unreadable for a moment); false when it is really missing. */
    fun hasStoredApiToken(): Boolean = storage.contains(KEY_API_TOKEN)

    /**
     * Puts back a server URL that was lost while the token stayed (older
     * versions dropped it on a passing Keystore error). Only when none is
     * stored, so a real setup is never overwritten. Returns true when restored.
     */
    fun restoreServerUrl(serverUrl: String): Boolean {
        if (serverUrl.isBlank() || hasStoredServerUrl()) return false
        synchronized(SignIn.lock) {
            storage.commitBatch(KEY_SERVER_URL to serverUrl)
            _revision.value += 1
        }
        return true
    }

    fun getPeerId(): Int = storage.getInt(KEY_PEER_ID, -1)

    fun saveConfigHash(hash: String) {
        storage.putString(KEY_CONFIG_HASH, hash)
    }

    fun getConfigHash(): String = storage.getString(KEY_CONFIG_HASH, "")

    fun saveWireGuardConfig(config: String) {
        storage.putString(KEY_WG_CONFIG, config)
    }

    fun getWireGuardConfig(): String = storage.getString(KEY_WG_CONFIG, "")

    fun hasWireGuardConfig(): Boolean = getWireGuardConfig().isNotEmpty()

    fun getPortalUrl(): String? = storage.getString(KEY_PORTAL_URL, "").ifBlank { null }

    fun setPortalUrl(url: String?) { storage.putString(KEY_PORTAL_URL, url ?: "") }

    fun isConfigured(): Boolean = getServerUrl().isNotEmpty() && getApiToken().isNotEmpty()

    fun isRegistered(): Boolean = getPeerId() > 0

    /** Reset the setup. The device ID stays so machine binding survives a reset. */
    fun clear() {
        synchronized(SignIn.lock) {
            storage.clear(keep = setOf(MachineFingerprint.FALLBACK_KEY))
            _revision.value += 1
        }
    }
}
