package com.gatecontrol.android.data

import com.gatecontrol.android.common.LoginOwner
import com.gatecontrol.android.common.ServerAddress
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** The app's sign-in; one for the whole process (DataModule). */
class SetupRepository(
    private val storage: EncryptedStorage,
    private val last: LastOwner = object : LastOwner { override var owner: String? = null },
) {

    companion object {
        private const val KEY_SERVER_URL = "server_url"
        private const val KEY_API_TOKEN = "api_token"
        private const val KEY_PEER_ID = "peer_id"
        private const val KEY_CONFIG_HASH = "config_hash"
        private const val KEY_WG_CONFIG = "wg_config"
        private const val KEY_PORTAL_URL = "portal_url"
        /** `<hash of the present login> <key its data is kept under>`: the same person went on with a new token. */
        private const val KEY_KEPT = "data_owner"
        /** The server no longer takes the token (401): signed out, but what is unsent waits for the next sign-in. */
        private const val KEY_EXPIRED = "signed_out_by_server"
        /** User number of the sign-in the server refused ([expire]): decides whether the next one is the same person. */
        private const val KEY_PERSON = "former_person"
        private const val KEY_PERSON_MARK = "former_person_mark"
    }

    private val _revision = MutableStateFlow(0L)

    /** Bumped whenever server URL or token are saved or the setup is reset (never carries them); together with them ([atOneMoment]). */
    val revision: StateFlow<Long> = _revision.asStateFlow()

    init {
        SignIn.last = this to last
        LoginOwner.kept = object : LoginOwner.Kept {
            override fun keyOf(raw: String): String? = keptPair()?.takeIf { it.first == raw }?.second
            override fun unreadable(): Boolean = storage.contains(KEY_KEPT) && keptPair() == null
        }
        rememberOwner()
    }

    /** Here, in [save] and after [restoreServerUrl] only: a look at the sign-in takes no lock and writes nothing. */
    private fun rememberOwner() {
        readSignIn()?.takeIf { it.complete }?.let { if (last.owner != it.owner) last.owner = it.owner }
    }

    private fun keptPair(): Pair<String, String>? = storage.getString(KEY_KEPT, "").split(' ').takeIf { it.size == 2 }?.let { it[0] to it[1] }

    /** Hash of the login whose data is kept under another key (proof of a lost address, ServerUrlRecovery). */
    fun keptLogin(): String? = keptPair()?.first

    /**
     * Saves the sign-in. The same server in another spelling keeps the one it has, and with the same token — or a new one
     * of the same person ([samePerson], confirmed by the server) — the data on the phone stays this sign-in's.
     */
    fun save(serverUrl: String, apiToken: String, peerId: Int, samePerson: Boolean = false) {
        // [SignIn.lock]: an answer of the former sign-in is stored before or not at all ([keep]).
        synchronized(SignIn.lock) {
            val oldUrl = getServerUrl()
            val oldToken = getApiToken()
            val sameServer = ServerAddress.same(oldUrl, serverUrl)
            val url = if (sameServer) oldUrl else ServerAddress.normal(serverUrl)
            val kept = if (samePerson && sameServer && oldToken.isNotEmpty() && oldToken != apiToken) {
                arrayOf(KEY_KEPT to "${LoginOwner.raw(url, apiToken)} ${LoginOwner.key(oldUrl, oldToken)}")
            } else {
                emptyArray()
            }
            // Use synchronous commit (not apply) so the values are immediately
            // readable by AuthInterceptor when the next request goes out right
            // after save(). Separate apply() calls created a race condition
            // where getApiToken() returned stale data.
            SignIn.changing {
                storage.commitBatch(
                    KEY_SERVER_URL to url,
                    KEY_API_TOKEN to apiToken,
                    KEY_PEER_ID to peerId,
                    *kept,
                )
                if (storage.contains(KEY_EXPIRED)) storage.remove(KEY_EXPIRED)
                if (storage.contains(KEY_PERSON)) storage.remove(KEY_PERSON)
                if (storage.contains(KEY_PERSON_MARK)) storage.remove(KEY_PERSON_MARK)
                last.owner = LoginOwner.key(url, apiToken)
                _revision.value += 1
            }
        }
    }

    /** The server no longer takes the token ([expire]): not signed in, the data of that sign-in is still here. */
    fun isExpired(): Boolean = storage.contains(KEY_EXPIRED)

    /** Whose sign-in the server refused; their profile itself does not stay on the phone. */
    fun formerPerson(): Int? = storage.getInt(KEY_PERSON, 0).takeIf { it > 0 }

    /** What tells them from somebody else with the same number, at a server set up anew (hashes only); empty: an older version did not keep it. */
    fun formerPersonMark(): String = storage.getString(KEY_PERSON_MARK, "")

    fun rememberFormerPerson(userId: Int, mark: String) = synchronized(SignIn.lock) {
        if (isExpired()) {
            // the number last: with it alone only the number would be compared
            storage.putString(KEY_PERSON_MARK, mark)
            storage.putInt(KEY_PERSON, userId)
        }
    }

    /**
     * The server refused the token for good (401). The app is signed out and its tunnel goes, but what the person has not
     * sent yet stays until the next sign-in says whose it is: the same person's goes on, another's is asked about first.
     */
    fun expire() {
        synchronized(SignIn.lock) {
            storage.putString(KEY_EXPIRED, "1")
            SignIn.changing {
                storage.clear(keep = setOf(MachineFingerprint.FALLBACK_KEY, KEY_SERVER_URL, KEY_API_TOKEN, KEY_KEPT, KEY_EXPIRED))
                _revision.value += 1
            }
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
            SignIn.changing {
                storage.commitBatch(KEY_SERVER_URL to serverUrl)
                _revision.value += 1
            }
            rememberOwner()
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

    fun isConfigured(): Boolean = getServerUrl().isNotEmpty() && getApiToken().isNotEmpty() && !isExpired()

    fun isRegistered(): Boolean = getPeerId() > 0

    /** Reset the setup. The device ID stays so machine binding survives a reset. */
    fun clear() {
        synchronized(SignIn.lock) {
            SignIn.changing {
                storage.clear(keep = setOf(MachineFingerprint.FALLBACK_KEY))
                last.owner = null
                _revision.value += 1
            }
        }
    }
}
