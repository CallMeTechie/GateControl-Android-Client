package com.gatecontrol.android.profile

import com.gatecontrol.android.account.PersonMark
import com.gatecontrol.android.data.EncryptedStorage
import com.gatecontrol.android.data.KeepsSignInData
import com.gatecontrol.android.data.SettingsRepository
import com.gatecontrol.android.data.SetupRepository
import com.gatecontrol.android.data.SignIn
import com.gatecontrol.android.data.keepSuspending
import com.gatecontrol.android.data.readSignIn
import com.gatecontrol.android.data.signIn
import com.gatecontrol.android.data.withSignIn
import com.gatecontrol.android.network.ApiClientProvider
import com.gatecontrol.android.support.CrashReports
import com.google.gson.JsonObject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import retrofit2.Response
import timber.log.Timber
import javax.inject.Inject
import javax.inject.Singleton

/** Does the server know profiles? */
enum class ProfileSupport {
    /** Not asked yet and nothing cached. */
    UNKNOWN,
    SUPPORTED,
    /** Server before 1.168 (404): the feature is hidden. */
    UNSUPPORTED,
    /** A token without a user (machine / service token, 403 NO_USER): hidden. */
    NO_USER,
}

data class ProfileState(
    val profile: MyProfile? = null,
    val support: ProfileSupport = ProfileSupport.UNKNOWN,
    /** The profile's fields (server 1.280+); null: the server has none, the page shows picture and colour only. */
    val details: ProfileDetails? = null,
) {
    /** Profile entry, own avatar on the start tab: only when the server has profiles. */
    val available: Boolean get() = support == ProfileSupport.SUPPORTED && profile != null
}

/** Result of a change; [code] names the reason of a failure (see [ProfileRepository.codeOf]). */
sealed interface ProfileResult {
    data object Ok : ProfileResult
    data class Failed(val code: String) : ProfileResult
}

/** Result of a change of the profile's fields. */
sealed interface ProfileEdit {
    /** Done: [details] is the whole profile from the answer; [codeSent] / [emailId] of a further address. */
    data class Done(val details: ProfileDetails, val codeSent: Boolean = false, val emailId: Long? = null) : ProfileEdit

    /** Refused: the server's [code] (`INVALID`, `LIMIT`, …, or [ProfileRepository.CODE_OFFLINE]), its [field] and its text (already translated). */
    data class Refused(val code: String, val field: String? = null, val message: String? = null) : ProfileEdit
}

/** „Meine Daten“: the file, or why not. */
sealed interface ProfileExport {
    class File(val name: String, val bytes: ByteArray) : ProfileExport {
        override fun toString(): String = "File($name, ${bytes.size} B)"
    }
    data class Refused(val code: String) : ProfileExport
}

/**
 * The own GateControl profile (core 1.168+): picture and favourite colour.
 * The last answer is cached in DataStore (bound to the login) for the
 * offline / fast start and refreshed on start, in the foreground (at most
 * every few minutes) and after each change.
 */
@Singleton
class ProfileRepository @Inject constructor(
    private val setupRepository: SetupRepository,
    private val settingsRepository: SettingsRepository,
    private val apiClientProvider: ApiClientProvider,
    private val avatarLoader: AvatarLoader,
    /** The fields hold phone numbers: their copy only in the encrypted app storage (as the tokens). */
    private val secureStorage: EncryptedStorage,
) : KeepsSignInData {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO + CrashReports.coroutineHandler)
    private val mutex = Mutex()

    private val _state = MutableStateFlow(ProfileState())
    val state: StateFlow<ProfileState> = _state.asStateFlow()

    @Volatile private var lastRefreshMs = 0L

    init {
        // The cached copy first, then whenever server or token change.
        scope.launch {
            setupRepository.revision.collect {
                lastRefreshMs = 0L
                mutex.withLock { loadCache() }
            }
        }
    }

    override suspend fun dropFormer(owner: String) = mutex.withLock { loadCache() }

    /** Signed out by the server: name and phone numbers go, the user number stays (the next sign-in is compared with it). */
    override suspend fun signedOut() = mutex.withLock {
        val now = setupRepository.readSignIn() ?: return@withLock
        ProfileJson.decode(runCatching { settingsRepository.getProfileCache().first() }.getOrNull(), now.owner)?.let { setupRepository.rememberFormerPerson(it.id, PersonMark.of(now.serverUrl, it)) }
        runCatching { settingsRepository.setProfileCache(null) }
        writeDetails(null)
        _state.value = ProfileState()
    }

    private fun owner(): String = setupRepository.signIn().owner

    private suspend fun loadCache() {
        val raw = runCatching { settingsRepository.getProfileCache().first() }.getOrNull()
        val present = setupRepository.readSignIn()
        val cached = ProfileJson.decode(raw, present?.owner ?: owner())
        // Another sign-in's name, picture and phone numbers do not stay on the phone.
        if (cached == null && !raw.isNullOrEmpty() && present != null) {
            runCatching { settingsRepository.setProfileCache(null) }
            storeDetails(null)
        }
        val details = if (cached == null) null else withContext(Dispatchers.IO) {
            ProfileDetailsJson.decode(runCatching { secureStorage.getString(KEY_DETAILS, "") }.getOrNull(), owner())?.second
        }
        _state.value = if (cached != null) ProfileState(cached, ProfileSupport.SUPPORTED, details) else ProfileState()
    }

    /** On start / foreground: refresh unless it was done a moment ago. */
    fun refreshIfStale() {
        if (System.currentTimeMillis() - lastRefreshMs < MIN_INTERVAL_MS) return
        lastRefreshMs = System.currentTimeMillis()
        scope.launch { refresh() }
    }

    /** Asks the server; keeps the cached profile when it cannot be reached. */
    suspend fun refresh(): ProfileState = mutex.withLock { setupRepository.withSignIn(changed = { ProfileState() }) { load() } }

    private suspend fun load(): ProfileState {
        val url = setupRepository.getServerUrl()
        if (url.isBlank() || !setupRepository.isConfigured()) {
            _state.value = ProfileState()
            return _state.value
        }
        try {
            val response = withTimeoutOrNull(TIMEOUT_MS) { apiClientProvider.getClient(url).getMyProfile() }
                ?: return _state.value
            val body = response.body()
            when {
                response.isSuccessful && body != null -> ProfileJson.parse(body)?.let { p ->
                    val raw = body.get("profile")?.takeIf { it.isJsonObject }?.asJsonObject
                    val details = raw?.let(ProfileDetailsJson::parse)
                    storeDetails(if (details != null) raw else null)
                    store(p.copy(installation = p.installation ?: installation(url)), details)
                }
                response.code() == 404 -> forget(ProfileSupport.UNSUPPORTED)
                response.code() == 403 && com.gatecontrol.android.network.ServerAnswers.refused(response) -> forget(ProfileSupport.NO_USER)
                else -> Timber.d("Profile: HTTP %d", response.code())
            }
            if (!response.isSuccessful) response.errorBody()?.close()
            lastRefreshMs = System.currentTimeMillis()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Timber.d("Profile unavailable (%s)", e.javaClass.simpleName)
        }
        return _state.value
    }

    /** As the copy of this very sign-in has it: what is still shown may be the former one's, of another installation. */
    private suspend fun keptInstallation(): String? = ProfileJson.decode(runCatching { settingsRepository.getProfileCache().first() }.getOrNull(), owner())?.installation

    /** For which sign-in the server has said it in this run of the app: the same person's new token may be one of another installation. */
    private var namedFor: SignIn? = null

    private suspend fun installation(url: String): String? {
        val now = setupRepository.signIn()
        val kept = keptInstallation()
        if (kept != null && namedFor == now) return kept
        return try {
            PersonMark.installation(withTimeoutOrNull(TIMEOUT_MS) { apiClientProvider.getClient(url).ping() }?.installation)?.also { namedFor = now } ?: kept
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            kept
        }
    }

    // Cache first, then the state. Only under [mutex] (refresh, loadCache and the changes): loadCache() reads the cache,
    // suspends (the encrypted fields), then sets the state — a change stored in between would be overwritten by the
    // older copy it had read (the colour jumped back until the next refresh).
    private suspend fun store(answer: MyProfile, details: ProfileDetails? = _state.value.details) = kept {
        // the answer to a change may not name the installation
        val profile = answer.copy(installation = answer.installation ?: keptInstallation())
        runCatching { settingsRepository.setProfileCache(ProfileJson.encode(profile, owner())) }
        _state.value = ProfileState(profile, ProfileSupport.SUPPORTED, details)
    }

    /** The server's `profile` as it came (null: none) into the encrypted storage. */
    private suspend fun storeDetails(raw: JsonObject?) = kept { writeDetails(raw) }

    /** Only while the sign-in the answer was asked for with is the app's (a change waits for [mutex] to clean up). */
    private suspend fun <T> kept(store: suspend () -> T): T =
        setupRepository.keepSuspending(SignIn.bound() ?: setupRepository.signIn(), store)

    private suspend fun writeDetails(raw: JsonObject?) = withContext(Dispatchers.IO) {
        runCatching {
            val encoded = raw?.let { ProfileDetailsJson.encode(it, owner()) }
            if (encoded == null) secureStorage.remove(KEY_DETAILS) else secureStorage.putString(KEY_DETAILS, encoded)
        }
    }

    private suspend fun forget(support: ProfileSupport) = kept {
        runCatching { settingsRepository.setProfileCache(null) }
        storeDetails(null)
        _state.value = ProfileState(null, support)
    }

    // ─── The profile's fields: each answer carries the whole profile, which replaces ours ─────────

    /** `PATCH /me/profile` with a part of the fields (see [ProfileDetailsJson]'s bodies). */
    suspend fun updateFields(body: JsonObject): ProfileEdit = edit { it.patchMyProfile(body.toBody()) }

    suspend fun addPhone(kind: String, number: String, visibility: String, useForRecognition: Boolean): ProfileEdit =
        edit { it.addMyPhone(ProfileDetailsJson.phoneBody(kind, number, visibility, useForRecognition).toBody()) }

    /** Only the given fields change (a new number starts unconfirmed). */
    suspend fun updatePhone(id: Long, kind: String?, number: String?, visibility: String?, useForRecognition: Boolean?): ProfileEdit =
        edit { it.patchMyPhone(id, ProfileDetailsJson.phoneBody(kind, number, visibility, useForRecognition).toBody()) }

    suspend fun removePhone(id: Long): ProfileEdit = edit { it.deleteMyPhone(id) }

    suspend fun addEmail(address: String): ProfileEdit =
        edit { it.addMyEmail(JsonObject().apply { addProperty("address", address.trim()) }.toBody()) }

    suspend fun confirmEmail(id: Long, code: String): ProfileEdit =
        edit { it.confirmMyEmail(id, JsonObject().apply { addProperty("code", code.trim()) }.toBody()) }

    suspend fun resendEmail(id: Long): ProfileEdit = edit { it.resendMyEmail(id) }

    suspend fun removeEmail(id: Long): ProfileEdit = edit { it.deleteMyEmail(id) }

    private fun JsonObject.toBody(): RequestBody = toString().toRequestBody(JSON)

    private suspend fun edit(call: suspend (com.gatecontrol.android.network.ApiClient) -> Response<JsonObject>): ProfileEdit =
        setupRepository.withSignIn(changed = { ProfileEdit.Refused(CODE_OFFLINE) }) { sendEdit(call) }

    private suspend fun sendEdit(call: suspend (com.gatecontrol.android.network.ApiClient) -> Response<JsonObject>): ProfileEdit {
        val url = setupRepository.getServerUrl()
        if (url.isBlank()) return ProfileEdit.Refused(CODE_OFFLINE)
        return try {
            val response = withTimeoutOrNull(WRITE_TIMEOUT_MS) { call(apiClientProvider.getClient(url)) }
                ?: return ProfileEdit.Refused(CODE_OFFLINE)
            val body = response.body()
            if (!response.isSuccessful || body == null ||
                body.get("ok")?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isBoolean }?.asBoolean == false
            ) {
                return refusal(response.code(), errorJson(response) ?: body)
            }
            val raw = body.get("profile")?.takeIf { it.isJsonObject }?.asJsonObject
            val details = raw?.let(ProfileDetailsJson::parse)
            if (raw == null || details == null) {
                // Changed, but no usable profile in the answer: ask again.
                lastRefreshMs = 0L
                val now = refresh().details ?: return ProfileEdit.Refused(CODE_FAILED)
                return ProfileEdit.Done(now)
            }
            mutex.withLock {
                storeDetails(raw)
                _state.value = _state.value.copy(details = details)
            }
            val email = body.get("email")?.takeIf { it.isJsonObject }?.asJsonObject
            ProfileEdit.Done(
                details,
                codeSent = body.get("codeSent")?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isBoolean }?.asBoolean == true,
                emailId = email?.get("id")?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isNumber }?.asLong,
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Timber.d("Profile edit failed (%s)", e.javaClass.simpleName)
            ProfileEdit.Refused(CODE_OFFLINE)
        }
    }

    /** `GET /me/profile/export`: „Meine Daten“ as a file (at most [MAX_EXPORT] bytes). */
    suspend fun export(): ProfileExport = setupRepository.withSignIn(changed = { ProfileExport.Refused(CODE_OFFLINE) }) { loadExport() }

    private suspend fun loadExport(): ProfileExport {
        val url = setupRepository.getServerUrl()
        if (url.isBlank()) return ProfileExport.Refused(CODE_OFFLINE)
        return try {
            withTimeoutOrNull(EXPORT_TIMEOUT_MS) {
                val response = apiClientProvider.getClient(url).exportMyProfile()
                val body = response.body()
                if (!response.isSuccessful || body == null) {
                    val code = refusal(response.code(), errorJson(response)).code
                    response.errorBody()?.close()
                    return@withTimeoutOrNull ProfileExport.Refused(code)
                }
                body.use { b ->
                    if (b.contentLength() > MAX_EXPORT) return@withTimeoutOrNull ProfileExport.Refused(CODE_TOO_LARGE)
                    val bytes = withContext(Dispatchers.IO) { b.byteStream().use { readCapped(it, MAX_EXPORT + 1) } }
                    if (bytes.size > MAX_EXPORT) return@withTimeoutOrNull ProfileExport.Refused(CODE_TOO_LARGE)
                    ProfileExport.File(ProfileDetailsJson.exportName(response.headers()["Content-Disposition"], java.time.LocalDate.now()), bytes)
                }
            } ?: ProfileExport.Refused(CODE_OFFLINE)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Timber.d("Profile export failed (%s)", e.javaClass.simpleName)
            ProfileExport.Refused(CODE_OFFLINE)
        }
    }

    /** Up to [max] bytes of [input] (readNBytes needs API 33). */
    private fun readCapped(input: java.io.InputStream, max: Int): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        val buf = ByteArray(16 * 1024)
        while (out.size() < max) {
            val n = input.read(buf, 0, minOf(buf.size, max - out.size()))
            if (n < 0) break
            out.write(buf, 0, n)
        }
        return out.toByteArray()
    }

    private fun errorJson(response: Response<*>): JsonObject? = runCatching {
        val raw = response.errorBody()?.string()?.take(4_000) ?: return null
        com.google.gson.JsonParser.parseString(raw).asJsonObject
    }.getOrNull()

    /** Uploads [image] ([mime]: image/webp | image/jpeg | image/png), ≤ 96 KB, square. */
    suspend fun uploadAvatar(image: ByteArray, mime: String): ProfileResult = change(
        call = { url -> apiClientProvider.getClient(url).putMyAvatar(image.toRequestBody(mime.toMediaType())) },
        apply = { url, r ->
            // The picture is already here: the new (immutable) address shows it without a download.
            val newUrl = r.body()?.takeIf { r.isSuccessful }?.get("avatarUrl")
                ?.takeIf { it.isJsonPrimitive }?.asString?.let(ProfileJson::avatarUrl)
            if (newUrl != null) {
                AvatarUrls.resolve(url, newUrl)?.let { avatarLoader.prime(it, image) }
                mutex.withLock { _state.value.profile?.let { store(it.copy(avatarUrl = newUrl)) } }
            }
        },
    )

    suspend fun removeAvatar(): ProfileResult = change(
        call = { url -> apiClientProvider.getClient(url).deleteMyAvatar() },
        apply = { _, r ->
            if (r.isSuccessful) mutex.withLock { _state.value.profile?.let { store(it.copy(avatarUrl = null)) } }
        },
    )

    /** [key] from the palette, null = back to the server's default. */
    suspend fun setColor(key: String?): ProfileResult = change(
        call = call@{ url ->
            val json = if (key == null) """{"color":null}""" else """{"color":"${AvatarPalette.validKey(key) ?: return@call null}"}"""
            apiClientProvider.getClient(url).putMyColor(json.toRequestBody(JSON))
        },
        apply = { _, r ->
            val body = r.body()
            if (r.isSuccessful && body != null) {
                val newKey = body.get("color")?.takeIf { it.isJsonPrimitive }?.asString?.let(AvatarPalette::validKey)
                val hex = body.get("colorHex")?.takeIf { it.isJsonPrimitive }?.asString?.let(AvatarPalette::validHex)
                mutex.withLock {
                    _state.value.profile?.let { p ->
                        store(p.copy(color = newKey ?: key, colorHex = hex ?: AvatarPalette.hexOf(newKey ?: key, p.palette) ?: p.colorHex))
                    }
                }
            }
        },
    )

    /**
     * Runs a change ([call], under the timeout), takes over its answer ([apply], outside: waiting for the lock is no
     * network time), maps the answer, then refreshes the profile from the server.
     */
    private suspend fun change(
        call: suspend (serverUrl: String) -> Response<JsonObject>?,
        apply: suspend (serverUrl: String, response: Response<JsonObject>) -> Unit,
    ): ProfileResult = setupRepository.withSignIn(changed = { ProfileResult.Failed(CODE_OFFLINE) }) { sendChange(call, apply) }

    private suspend fun sendChange(
        call: suspend (serverUrl: String) -> Response<JsonObject>?,
        apply: suspend (serverUrl: String, response: Response<JsonObject>) -> Unit,
    ): ProfileResult {
        val url = setupRepository.getServerUrl()
        if (url.isBlank()) return ProfileResult.Failed(CODE_OFFLINE)
        val result = try {
            val response = withTimeoutOrNull(WRITE_TIMEOUT_MS) { call(url) }
            if (response != null) apply(url, response)
            when {
                response == null -> ProfileResult.Failed(CODE_OFFLINE)
                response.isSuccessful &&
                    response.body()?.get("ok")?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isBoolean }?.asBoolean != false ->
                    ProfileResult.Ok
                else -> ProfileResult.Failed(codeOf(response.code(), errorCode(response))).also { response.errorBody()?.close() }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Timber.d("Profile change failed (%s)", e.javaClass.simpleName)
            ProfileResult.Failed(CODE_OFFLINE)
        }
        if (result == ProfileResult.Ok) {
            lastRefreshMs = 0L
            scope.launch { refresh() }
        }
        return result
    }

    private fun errorCode(response: Response<JsonObject>): String? = runCatching {
        val raw = response.errorBody()?.string()?.take(4_000) ?: return null
        com.google.gson.JsonParser.parseString(raw).asJsonObject.get("code")?.asString
    }.getOrNull()

    companion object {
        const val CODE_OFFLINE = "offline"
        const val CODE_TOO_LARGE = "too_large"
        const val CODE_INVALID = "invalid"
        const val CODE_UNSUPPORTED_TYPE = "unsupported_type"
        const val CODE_INVALID_COLOR = "invalid_color"
        const val CODE_RATE_LIMITED = "rate_limited"
        const val CODE_UNSUPPORTED = "unsupported"
        const val CODE_NO_USER = "no_user"
        const val CODE_FAILED = "failed"

        private const val KEY_DETAILS = "profile_details_v1"
        private const val EXPORT_TIMEOUT_MS = 60_000L
        private const val MAX_EXPORT = 8 * 1024 * 1024
        private const val TIMEOUT_MS = 8_000L
        private const val WRITE_TIMEOUT_MS = 20_000L
        private const val MIN_INTERVAL_MS = 3 * 60_000L
        private val JSON = "application/json; charset=utf-8".toMediaType()

        /**
         * Pure: HTTP status and the server's `code` → the reason the app shows.
         * Core 1.168: 403 NO_USER, 429 RATE_LIMITED, 415 UNSUPPORTED_TYPE,
         * 413 TOO_LARGE, 400 INVALID_IMAGE (`reason`), 400 INVALID_COLOR, 404 = older server.
         */
        /**
         * Pure: the refusal of a change of the fields — the server's `code` (upper case), `field` and `error` (its own
         * translated text, plain and capped); without a code the status names it.
         */
        fun refusal(status: Int, o: JsonObject?): ProfileEdit.Refused {
            fun str(k: String) = o?.get(k)?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }?.asString
            val code = str("code")?.uppercase()?.takeIf { Regex("^[A-Z_]{2,40}$").matches(it) } ?: when (status) {
                400, 422 -> "INVALID"
                403 -> "NO_USER"
                404 -> "NOT_FOUND"
                409 -> "CONFLICT"
                410 -> "CODE_EXPIRED"
                429 -> "RATE_LIMITED"
                else -> CODE_FAILED
            }
            val field = str("field")?.takeIf { Regex("^[A-Za-z]{1,40}$").matches(it) }
            val message = str("error")?.filter { !it.isISOControl() }?.trim()?.take(300)?.ifEmpty { null }
            return ProfileEdit.Refused(code, field, message)
        }

        fun codeOf(status: Int, serverCode: String?): String {
            val c = serverCode?.uppercase()
            return when {
                c == "NO_USER" -> CODE_NO_USER
                c == "TOO_LARGE" || c == "PAYLOAD_TOO_LARGE" || status == 413 -> CODE_TOO_LARGE
                c == "RATE_LIMITED" || c == "TOO_MANY_REQUESTS" || status == 429 -> CODE_RATE_LIMITED
                c == "UNSUPPORTED_TYPE" || status == 415 -> CODE_UNSUPPORTED_TYPE
                c == "INVALID_COLOR" -> CODE_INVALID_COLOR
                status == 404 -> CODE_UNSUPPORTED
                status == 403 -> CODE_NO_USER
                status == 400 || status == 422 || c?.startsWith("INVALID") == true -> CODE_INVALID
                else -> CODE_FAILED
            }
        }
    }
}
