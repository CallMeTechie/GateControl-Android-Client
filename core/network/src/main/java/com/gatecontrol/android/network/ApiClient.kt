package com.gatecontrol.android.network

import com.google.gson.JsonObject
import retrofit2.Response
import okhttp3.RequestBody
import okhttp3.ResponseBody
import retrofit2.http.Body
import retrofit2.http.GET
import retrofit2.http.Header
import retrofit2.http.HEAD
import retrofit2.http.HTTP
import retrofit2.http.PATCH
import retrofit2.http.POST
import retrofit2.http.PUT
import retrofit2.http.Path
import retrofit2.http.Query
import retrofit2.http.QueryMap
import retrofit2.http.Streaming
import retrofit2.http.Url

interface ApiClient {

    @GET("api/v1/client/ping")
    suspend fun ping(): PingResponse

    /** Ping with an explicit, not yet stored token (side-effect free connection test). */
    @GET("api/v1/client/ping")
    suspend fun pingWithToken(@Header("X-API-Token") token: String): PingResponse

    @GET("api/v1/client/permissions")
    suspend fun getPermissions(): PermissionsResponse

    @POST("api/v1/client/register")
    suspend fun register(@Body request: RegisterRequest): RegisterResponse

    /** Register with a token that is not stored yet: a failed attempt leaves the present sign-in as it is. */
    @POST("api/v1/client/register")
    suspend fun registerWithToken(@Header("X-API-Token") token: String, @Body request: RegisterRequest): RegisterResponse

    /** Public: trades a one-shot setup code for a peer-bound token + config. */
    @POST("api/v1/client/enroll")
    suspend fun enroll(@Body request: EnrollRequest): EnrollResponse

    // ─── Pairing of GateControl TV (server ≥ 1.318.0; 404 before) ────
    // start and poll are public (the TV has no token yet), approve needs the phone's device token.

    @POST("api/v1/client/pair/start")
    suspend fun pairStart(@Body request: PairStartRequest): Response<PairStartResponse>

    @POST("api/v1/client/pair/poll")
    suspend fun pairPoll(@Body request: PairPollRequest): Response<PairPollResponse>

    @POST("api/v1/client/pair/approve")
    suspend fun pairApprove(@Body request: PairApproveRequest): Response<PairApproveResponse>

    // ─── Personal sign-in on a household device (server ≥ 1.330.0; 404 before) ────
    // The TV (household device token): start, poll, people, PIN, its session. The phone (own token): info, approve,
    // its sessions on TVs. Errors as 4xx with `error` (+ `retryAfter`, `attemptsLeft`).

    @POST("api/v1/client/household/signin/start")
    suspend fun householdSigninStart(@Body body: Map<String, String>): Response<HouseholdSigninStartResponse>

    @POST("api/v1/client/household/signin/poll")
    suspend fun householdSigninPoll(@Body request: HouseholdSigninPollRequest): Response<HouseholdSessionAnswer>

    @GET("api/v1/client/household/people")
    suspend fun householdPeople(): Response<HouseholdPeopleResponse>

    @POST("api/v1/client/household/signin/pin")
    suspend fun householdSigninPin(@Body request: HouseholdSigninPinRequest): Response<HouseholdSessionAnswer>

    /** The session the TV sends (header [DeviceSession.HEADER]); keeps it alive while somebody uses the TV. */
    @GET("api/v1/client/household/session")
    suspend fun householdSession(): Response<HouseholdSessionResponse>

    /** Signs out of [session] (given explicitly: the TV has forgotten it already when it tells the server). */
    @HTTP(method = "DELETE", path = "api/v1/client/household/session", hasBody = true)
    suspend fun householdSignOutWith(
        @Header(DeviceSession.HEADER) session: String,
        @Body request: HouseholdSignOutRequest,
    ): Response<HouseholdSignOutResponse>

    @POST("api/v1/client/household/signin/info")
    suspend fun householdSigninInfo(@Body request: HouseholdSigninApproveRequest): Response<HouseholdSigninInfoResponse>

    @POST("api/v1/client/household/signin/approve")
    suspend fun householdSigninApprove(@Body request: HouseholdSigninApproveRequest): Response<HouseholdSigninInfoResponse>

    @GET("api/v1/client/me/tv-sessions")
    suspend fun myTvSessions(): Response<TvSessionsResponse>

    @HTTP(method = "DELETE", path = "api/v1/client/me/tv-sessions/{id}")
    suspend fun endMyTvSession(@Path("id") id: Long): Response<HouseholdSignOutResponse>

    /**
     * Public (GateControl ≥ 1.201.0): company sign-in methods. 404 on older
     * servers — the app then offers only the setup code.
     */
    @GET("api/v1/client/signin")
    suspend fun signinMethods(): SigninMethodsResponse

    /** Public: account password (+ TOTP) → one-shot setup code. */
    @POST("api/v1/client/signin/password")
    suspend fun signinPassword(@Body request: SigninPasswordRequest): SigninCodeResponse

    /** Public: browser handoff of "Mit Microsoft anmelden" + PKCE verifier → one-shot setup code. */
    @POST("api/v1/client/signin/handoff")
    suspend fun signinHandoff(@Body request: SigninHandoffRequest): SigninCodeResponse

    @GET("api/v1/client/config")
    suspend fun getConfig(@Query("peerId") peerId: Int): ConfigResponse

    @GET("api/v1/client/config/check")
    suspend fun checkConfigUpdate(
        @Query("peerId") peerId: Int,
        @Query("hash") hash: String? = null
    ): ConfigCheckResponse

    @POST("api/v1/client/heartbeat")
    suspend fun sendHeartbeat(@Body request: HeartbeatRequest): HeartbeatResponse

    @POST("api/v1/client/peer/hostname")
    suspend fun reportHostname(@Body request: HostnameReportRequest): HostnameReportResponse

    /**
     * Upload a redacted support bundle (gzip JSON, see [SupportBundleUploader]).
     * Server: gatecontrol docs/feature-support-bundle.md.
     */
    @POST("api/v1/client/support-bundle")
    suspend fun uploadSupportBundle(
        @Query("peerId") peerId: Int,
        @Body body: RequestBody,
    ): SupportBundleUploadResponse

    /**
     * Mints a one-time automatic login link for the portal. Use
     * [getPortalLink], which validates the answer and never throws.
     */
    @POST("api/v1/client/portal-link")
    suspend fun requestPortalLink(@Body request: PortalLinkRequest = PortalLinkRequest()): Response<PortalLinkResponse>

    @GET("api/v1/client/peer-info")
    suspend fun getPeerInfo(@Query("peerId") peerId: Int): PeerInfoResponse

    @GET("api/v1/client/traffic")
    suspend fun getTraffic(@Query("peerId") peerId: Int): TrafficResponse

    @GET("api/v1/client/services")
    suspend fun getServices(): ServicesResponse

    /**
     * Address to open a service, with a one-time automatic login when the
     * route allows it. Use [getServiceLink], which validates the answer and
     * never throws.
     */
    @POST("api/v1/client/services/{id}/open")
    suspend fun requestServiceLink(@Path("id") id: Int): Response<ServiceOpenResponse>

    /** Quick actions of the plugins for this device's user (404 on older servers). */
    @GET("api/v1/client/actions")
    suspend fun getQuickActions(@Query("lang") lang: String? = null): Response<QuickActionsResponse>

    /**
     * Runs a quick action. [body] says where the tap came from (`app`, or
     * `notification` for a push's quick_action button, core 1.169+; older
     * servers ignore it).
     */
    @POST("api/v1/client/actions/{plugin}/{id}")
    suspend fun runQuickAction(
        @Path("plugin") plugin: String,
        @Path("id") id: String,
        @Query("lang") lang: String? = null,
        @Body body: QuickActionRunRequest = QuickActionRunRequest(),
    ): Response<QuickActionRunResponse>

    /** Plugins that answer the apps, with their app tab (404 on servers before 1.164). */
    /**
     * Start tiles of the plugins (values for the "Info" card on the start
     * tab); 404 on older servers.
     */
    @GET("api/v1/client/tiles")
    suspend fun getClientTiles(@Query("lang") lang: String? = null): Response<ClientTilesResponse>

    @GET("api/v1/client/plugins")
    suspend fun getClientPlugins(@Query("lang") lang: String? = null): Response<ClientPluginsResponse>

    /**
     * Fernzugriff, stage 5 (core with gc.remote version 4): a single-use token (60 s) for one side of a screen
     * ticket — the phone's sending side (`senderRef` from the plugin) or a viewer. `{ ok, token, wsPath, ttl, role }`;
     * 404 unknown/expired/another device, 429 limit, 503 plugin not running.
     */
    @POST("api/v1/client/remote/screen-token")
    suspend fun remoteScreenToken(@Body body: JsonObject): Response<JsonObject>

    /**
     * Fernzugriff, stage 3 (core with gc.remote version 3): a single-use token (60 s) for a ticket of the SSH terminal
     * (`ref` from the plugin's `devices/<id>/connect` with `via: 'app'`), bound to this app token on first use.
     * `{ ok, token, wsPath, ttl }`; 404 unknown/expired/another device, 409, 429 limit, 503 plugin not running.
     */
    @POST("api/v1/client/remote/term-token")
    suspend fun remoteTermToken(@Body body: JsonObject): Response<JsonObject>

    // ─── Plugin APIs for the apps (`/api/v1/client/plugins/{id}/api/…`) ──
    // Forwarded to the plugin's own request handler with the token owner as
    // user. Raw JSON both ways: the app feature (e.g. Familie) parses it.
    // [path] is built by the app from fixed segments and server ids only.

    @GET("api/v1/client/plugins/{id}/api/{path}")
    suspend fun pluginGet(
        @Path("id") plugin: String,
        @Path(value = "path", encoded = true) path: String,
        @QueryMap query: Map<String, String> = emptyMap(),
    ): Response<JsonObject>

    /**
     * [pluginGet] with this device's LAN addresses in [HomeCache.HEADER_LOCAL] (null: no header) — the home cache's
     * site check for a `lan` hint (e.g. Drive's `nodes/<id>/content`). Only when the device is in its home network.
     */
    @GET("api/v1/client/plugins/{id}/api/{path}")
    suspend fun pluginGetWithLocal(
        @Path("id") plugin: String,
        @Path(value = "path", encoded = true) path: String,
        @QueryMap query: Map<String, String>,
        @Header(HomeCache.HEADER_LOCAL) local: String?,
    ): Response<JsonObject>

    @POST("api/v1/client/plugins/{id}/api/{path}")
    suspend fun pluginPost(
        @Path("id") plugin: String,
        @Path(value = "path", encoded = true) path: String,
        @Body body: JsonObject,
        @QueryMap query: Map<String, String> = emptyMap(),
    ): Response<JsonObject>

    /** [pluginPost] with this device's LAN addresses, as [pluginGetWithLocal]. */
    @POST("api/v1/client/plugins/{id}/api/{path}")
    suspend fun pluginPostWithLocal(
        @Path("id") plugin: String,
        @Path(value = "path", encoded = true) path: String,
        @Body body: JsonObject,
        @QueryMap query: Map<String, String>,
        @Header(HomeCache.HEADER_LOCAL) local: String?,
    ): Response<JsonObject>

    @PATCH("api/v1/client/plugins/{id}/api/{path}")
    suspend fun pluginPatch(
        @Path("id") plugin: String,
        @Path(value = "path", encoded = true) path: String,
        @Body body: JsonObject,
        @QueryMap query: Map<String, String> = emptyMap(),
    ): Response<JsonObject>

    @PUT("api/v1/client/plugins/{id}/api/{path}")
    suspend fun pluginPut(
        @Path("id") plugin: String,
        @Path(value = "path", encoded = true) path: String,
        @Body body: JsonObject,
        @QueryMap query: Map<String, String> = emptyMap(),
    ): Response<JsonObject>

    @HTTP(method = "DELETE", path = "api/v1/client/plugins/{id}/api/{path}")
    suspend fun pluginDelete(
        @Path("id") plugin: String,
        @Path(value = "path", encoded = true) path: String,
        @QueryMap query: Map<String, String> = emptyMap(),
    ): Response<JsonObject>

    /** A DELETE with a JSON body (e.g. Drive's `DELETE albums/<id>/items { ids }`). */
    @HTTP(method = "DELETE", path = "api/v1/client/plugins/{id}/api/{path}", hasBody = true)
    suspend fun pluginDeleteWithBody(
        @Path("id") plugin: String,
        @Path(value = "path", encoded = true) path: String,
        @Body body: JsonObject,
        @QueryMap query: Map<String, String> = emptyMap(),
    ): Response<JsonObject>

    /**
     * A PATCH with a body as it is (JSON the app wrote itself): Gson leaves out `null` members, which some plugin
     * routes need (Drive's `PATCH nodes/<id> { deleteAt: null }`).
     */
    @PATCH("api/v1/client/plugins/{id}/api/{path}")
    suspend fun pluginPatchRaw(
        @Path("id") plugin: String,
        @Path(value = "path", encoded = true) path: String,
        @Body body: RequestBody,
        @QueryMap query: Map<String, String> = emptyMap(),
    ): Response<JsonObject>

    // ─── Plugin media (core 1.177+, plugin.json `media`; 404 before) ──
    // Raw files, never JSON: the upload's Content-Type must be one of the
    // plugin's types and the body must know its length (no chunked upload).
    // Run on ApiClientProvider.mediaClient (long timeouts).

    /** Raw file → `{ ok, mediaId, mime, bytes }`; 411 / 413 / 415 / 507 as the core documents. */
    @PUT("api/v1/client/plugins/{id}/media")
    suspend fun pluginMediaUpload(
        @Path("id") plugin: String,
        @Body body: RequestBody,
        /** `sha-256=:<base64>:` of the whole file: the server refuses anything else (`digest_mismatch`). */
        @Header("Content-Digest") digest: String? = null,
    ): Response<JsonObject>

    /**
     * Resumable variant (core 1.193+, `media.resumable`): `?uploadId=<id>&offset=<n>`
     * with `Content-Range: bytes n-(size-1)/size` continues an interrupted upload.
     */
    @PUT("api/v1/client/plugins/{id}/media")
    suspend fun pluginMediaUploadPart(
        @Path("id") plugin: String,
        @QueryMap query: Map<String, String>,
        @Header("Content-Range") contentRange: String?,
        @Body body: RequestBody,
        /** Of the whole file, as [pluginMediaUpload]. */
        @Header("Content-Digest") digest: String? = null,
    ): Response<JsonObject>

    /** Status of a resumable upload: `HEAD …/media?uploadId=` (`Upload-Offset` header; core 1.193+). */
    @HEAD("api/v1/client/plugins/{id}/media")
    suspend fun pluginMediaHead(
        @Path("id") plugin: String,
        @Query("uploadId") uploadId: String,
    ): Response<Void>

    /** Status of a resumable upload as JSON: `GET …/media?uploadId=` → `{ offset, total, mime }`. */
    @GET("api/v1/client/plugins/{id}/media")
    suspend fun pluginMediaStatus(
        @Path("id") plugin: String,
        @Query("uploadId") uploadId: String,
    ): Response<JsonObject>

    /** How much of a resumable upload the server has (`Upload-Offset` header), older path form. */
    @HEAD("api/v1/client/plugins/{id}/media/uploads/{uploadId}")
    suspend fun pluginMediaUploadHead(
        @Path("id") plugin: String,
        @Path("uploadId") uploadId: String,
    ): Response<Void>

    /** The same as JSON `{ offset }`, for servers that answer it with a body. */
    @GET("api/v1/client/plugins/{id}/media/uploads/{uploadId}")
    suspend fun pluginMediaUploadStatus(
        @Path("id") plugin: String,
        @Path("uploadId") uploadId: String,
    ): Response<JsonObject>

    /** A plugin file (404 unless the plugin lets the token's owner see it); [range] `bytes=a-b`. */
    @Streaming
    @GET("api/v1/client/plugins/{id}/media/{mediaId}")
    suspend fun pluginMediaGet(
        @Path("id") plugin: String,
        @Path("mediaId") mediaId: String,
        @Header("Range") range: String? = null,
    ): Response<ResponseBody>

    /**
     * The preview of a plugin file (plugin.json `media.previews`, core 1.208+): `image/jpeg`, [size] `small`
     * (≤ 320 px, default) or `large` (≤ 1280 px), same access as the file; 404 none, 503 `preview_pending`.
     */
    @Streaming
    @GET("api/v1/client/plugins/{id}/media/{mediaId}/preview")
    suspend fun pluginMediaPreview(
        @Path("id") plugin: String,
        @Path("mediaId") mediaId: String,
        @Query("size") size: String? = null,
    ): Response<ResponseBody>

    /** The uploader's own preview of a file the server cannot read (HEIC, video): raw `image/jpeg`, ≤ 512 KB. */
    @PUT("api/v1/client/plugins/{id}/media/{mediaId}/preview")
    suspend fun pluginMediaPreviewPut(
        @Path("id") plugin: String,
        @Path("mediaId") mediaId: String,
        @Body image: RequestBody,
    ): Response<JsonObject>

    // ─── Own profile: picture and favourite colour (core 1.168+, 404 before) ──
    // Raw JSON: the app parses it (ProfileJson). Tokens without a user → 403 NO_USER.

    @GET("api/v1/client/me/profile")
    suspend fun getMyProfile(): Response<JsonObject>

    /** Whose token is it (`user.id`)? Asked before it is stored. */
    @GET("api/v1/client/me/profile")
    suspend fun getMyProfileWithToken(@Header("X-API-Token") token: String): Response<JsonObject>

    /** Raw image body (`image/webp` | `image/jpeg` | `image/png`, ≤ 96 KB, square). */
    @PUT("api/v1/client/me/avatar")
    suspend fun putMyAvatar(@Body image: RequestBody): Response<JsonObject>

    @HTTP(method = "DELETE", path = "api/v1/client/me/avatar")
    suspend fun deleteMyAvatar(): Response<JsonObject>

    /** `{"color": key | null}` as a prepared JSON body (null must reach the server). */
    @PUT("api/v1/client/me/color")
    suspend fun putMyColor(@Body body: RequestBody): Response<JsonObject>

    // ─── The profile's fields (server 1.280+: `profile` in getMyProfile's answer) ──
    // Each change answers with the whole `profile`. Bodies are prepared JSON (null must reach the server).

    @PATCH("api/v1/client/me/profile")
    suspend fun patchMyProfile(@Body body: RequestBody): Response<JsonObject>

    @POST("api/v1/client/me/profile/phones")
    suspend fun addMyPhone(@Body body: RequestBody): Response<JsonObject>

    @PATCH("api/v1/client/me/profile/phones/{id}")
    suspend fun patchMyPhone(@Path("id") id: Long, @Body body: RequestBody): Response<JsonObject>

    @HTTP(method = "DELETE", path = "api/v1/client/me/profile/phones/{id}")
    suspend fun deleteMyPhone(@Path("id") id: Long): Response<JsonObject>

    @POST("api/v1/client/me/profile/emails")
    suspend fun addMyEmail(@Body body: RequestBody): Response<JsonObject>

    @POST("api/v1/client/me/profile/emails/{id}/confirm")
    suspend fun confirmMyEmail(@Path("id") id: Long, @Body body: RequestBody): Response<JsonObject>

    @POST("api/v1/client/me/profile/emails/{id}/resend")
    suspend fun resendMyEmail(@Path("id") id: Long): Response<JsonObject>

    @HTTP(method = "DELETE", path = "api/v1/client/me/profile/emails/{id}")
    suspend fun deleteMyEmail(@Path("id") id: Long): Response<JsonObject>

    // ─── „Meine Orte“ (server 1.299+, 404 before). Raw JSON: the app parses it (MyPlaces). ──

    @GET("api/v1/client/me/profile/places")
    suspend fun getMyPlaces(): Response<JsonObject>

    @POST("api/v1/client/me/profile/places")
    suspend fun addMyPlace(@Body body: RequestBody): Response<JsonObject>

    @PATCH("api/v1/client/me/profile/places/{id}")
    suspend fun patchMyPlace(@Path("id") id: Long, @Body body: RequestBody): Response<JsonObject>

    /** `force=1`: also when a plugin still uses the place (else 409 IN_USE with `usedBy`). */
    @HTTP(method = "DELETE", path = "api/v1/client/me/profile/places/{id}")
    suspend fun deleteMyPlace(@Path("id") id: Long, @Query("force") force: Int? = null): Response<JsonObject>

    /** Sets the place's `lastUsedAt` (the order of the choice). */
    @POST("api/v1/client/me/profile/places/{id}/used")
    suspend fun markMyPlaceUsed(@Path("id") id: Long): Response<JsonObject>

    /** The server's address search (`q` 3–120 characters, `near` rounded to ~1 km), only on an explicit „Suchen“. */
    @GET("api/v1/client/me/places/search")
    suspend fun searchPlaces(@Query("q") q: String, @Query("near") near: String? = null): Response<JsonObject>

    /** „Meine Daten“ as a JSON file (`Content-Disposition: attachment; filename=…`). */
    @Streaming
    @GET("api/v1/client/me/profile/export")
    suspend fun exportMyProfile(): Response<ResponseBody>

    /**
     * Fetches an avatar image (`/avatars/<id>.<ext>`, a capability URL that
     * needs no login). [url] is absolute, built by the app from the server
     * address (AvatarUrls); never a host the server did not name.
     */
    @Streaming
    @GET
    suspend fun fetchAvatar(@Url url: String): Response<ResponseBody>

    /**
     * Fetches the picture of a push message (`/notify-media/<id>.<ext>`, a
     * capability URL that needs no login, core 1.169+). [url] is absolute,
     * built by the app from the own server address; never another host.
     */
    @Streaming
    @GET
    suspend fun fetchNotifyMedia(@Url url: String): Response<ResponseBody>

    /**
     * Fetches a still or thumbnail of a home camera (`/camera-media/<token>/<file>` of the door
     * plugin, GateControl 1.240+): a capability URL that needs no login, token 10 min / 1 h.
     * [url] is absolute, built by the app from the own server address; never another host.
     */
    @Streaming
    @GET
    suspend fun fetchCameraMedia(@Url url: String): Response<ResponseBody>

    /**
     * A file of the server by its own address (a short-lived download a plugin handed out, e.g. Drive's ZIP of a
     * selection). The caller makes sure [url] is on this server; relative to the base URL.
     */
    @Streaming
    @GET
    suspend fun getRaw(@Url url: String): Response<ResponseBody>

    /** Location sharing: may this device send, last stored position (404 on older servers). */
    @GET("api/v1/client/location")
    suspend fun getLocationStatus(): Response<LocationStatusResponse>

    /** Sends one position, only after the user tapped the satellite button. */
    @POST("api/v1/client/location")
    suspend fun reportLocation(@Body request: LocationReportRequest): Response<LocationReportResponse>

    /** Deletes every position the server keeps for this device. */
    @HTTP(method = "DELETE", path = "api/v1/client/location")
    suspend fun deleteLocations(): Response<LocationDeleteResponse>

    @GET("api/v1/client/dns-check")
    suspend fun dnsCheck(): DnsCheckResponse

    // ─── Speed test against the own server (diagnosis) ──────────────
    // Run on ApiClientProvider.speedTestClient (longer timeouts), see
    // SpeedTestClient. 404 on servers without the endpoints.

    @GET("api/v1/client/speedtest")
    suspend fun getSpeedTestInfo(): Response<SpeedTestInfoResponse>

    /** [bytes] of filler as application/octet-stream; read it as a stream. */
    @Streaming
    @GET("api/v1/client/speedtest/download")
    suspend fun speedTestDownload(@Query("bytes") bytes: Long): Response<ResponseBody>

    @POST("api/v1/client/speedtest/upload")
    suspend fun speedTestUpload(@Body body: RequestBody): Response<SpeedTestUploadResponse>

    @GET("api/v1/client/split-tunnel")
    suspend fun getSplitTunnelPreset(): SplitTunnelPresetResponse

    /**
     * Is this device in the server's home network ("Heimnetz")? The server
     * decides (`same_lan`). [local] = the device's private IPv4 addresses on
     * Wi-Fi / Ethernet, comma-separated (core 1.167+ uses them for gateway
     * sites; older servers ignore them). Encoded as given: only digits, dots
     * and commas, built by [homeNetworkLocalQuery]. Raw [Response]: 404
     * means an older server without the endpoint. Use [probeHomeNetwork],
     * which classifies and never throws.
     */
    @GET("api/v1/client/home-network")
    suspend fun getHomeNetwork(@Query("local", encoded = true) local: String? = null): Response<HomeNetworkResponse>

    /**
     * Effective client policy. With the cached version as If-None-Match the
     * server answers 304 when nothing changed (hence the raw [Response]).
     */
    @GET("api/v1/client/policy")
    suspend fun getClientPolicy(@Header("If-None-Match") ifNoneMatch: String? = null): Response<ClientPolicyResponse>

    @GET("api/v1/client/rdp")
    suspend fun getRdpRoutes(): RdpRoutesResponse

    @GET("api/v1/client/rdp/{id}/connect")
    suspend fun getRdpConnection(
        @Path("id") routeId: Int,
        @Query("ecdhPublicKey") ecdhPublicKey: String? = null
    ): RdpConnectResponse

    @POST("api/v1/client/rdp/{id}/session")
    suspend fun startRdpSession(@Path("id") routeId: Int): RdpSessionResponse

    @PATCH("api/v1/client/rdp/{id}/session")
    suspend fun rdpHeartbeat(
        @Path("id") routeId: Int,
        @Body request: RdpHeartbeatRequest
    ): SimpleResponse

    @HTTP(method = "DELETE", path = "api/v1/client/rdp/{id}/session", hasBody = true)
    suspend fun endRdpSession(
        @Path("id") routeId: Int,
        @Body request: RdpEndSessionRequest
    ): RdpSessionResponse

    @POST("api/v1/rdp/{id}/sessions/disconnect-all")
    suspend fun disconnectAllSessions(@Path("id") routeId: Int): SimpleResponse

    @POST("api/v1/rdp/{id}/wol")
    suspend fun sendWol(@Path("id") routeId: Int): WolResponse

    @GET("api/v1/client/rdp/{id}/status")
    suspend fun getRdpRouteStatus(@Path("id") routeId: Int): RdpRouteStatusResponse

    @GET("api/v1/client/update/check")
    suspend fun checkUpdate(
        @Query("version") version: String,
        @Query("platform") platform: String = "android",
        @Query("client") client: String = "gatecontrol"
    ): UpdateCheckResponse

    /**
     * The update check right before the app downloads the update itself (GitHub build): with the device's LAN
     * addresses ([HomeCache.HEADER_LOCAL], only while at home) the answer may carry `lan`, the update from the home
     * gateway's cache (GateControl ≥ 1.231.0), and `sha256` of the APK (GateControl ≥ 1.253.0).
     */
    @GET("api/v1/client/update/check")
    suspend fun checkUpdateWithLocal(
        @Query("version") version: String,
        @Query("platform") platform: String,
        @Query("client") client: String,
        @Header(HomeCache.HEADER_LOCAL) local: String?,
    ): UpdateCheckResponse

    // ─── Order of the start and Familie tabs per account (core 1.181+, 404 before) ──

    @GET("api/v1/client/layout")
    suspend fun getClientLayout(): Response<ClientLayoutResponse>

    @PUT("api/v1/client/layout")
    suspend fun putClientLayout(@Body request: ClientLayoutRequest): Response<ClientLayoutPutResponse>

    // ─── Notification center (push) ─────────────────────────────────
    // The stream itself (GET api/v1/client/push) runs on its own client,
    // see ApiClientProvider.streamingClient and core/notify.

    @POST("api/v1/client/push/ack")
    suspend fun pushAck(@Body request: PushAckRequest): SimpleResponse

    @GET("api/v1/client/push/inbox")
    suspend fun pushInbox(
        @Query("limit") limit: Int = 100,
        @Query("before") before: Long? = null,
    ): PushInboxResponse

    /**
     * Stored device preferences plus the person's quiet hours (read only).
     * Raw JSON: whether `quiet` is missing (older server) or null (none set)
     * matters, see core/notify PushEventParser.quietInfo.
     */
    @GET("api/v1/client/push/prefs")
    suspend fun getPushPrefs(): JsonObject

    @PUT("api/v1/client/push/prefs")
    suspend fun pushPrefs(@Body request: PushPrefsRequest): SimpleResponse

    /** „Auch per E-Mail“ of plugin topics (core 1.225.0+; 400 invalid_email_topics, 403 no_user). */
    @PUT("api/v1/client/push/prefs")
    suspend fun pushEmailPrefs(@Body request: PushEmailPrefsRequest): SimpleResponse

    @POST("api/v1/client/push/test")
    suspend fun pushTest(): PushTestResponse

    /**
     * Where each kind of notification appears (core 1.191+, 404 before):
     * `{ ok, sink, canFamily, groups: [ { source, label, topics } ] }`.
     * Raw JSON, read from the Gson tree (app push.routes.NotifyRoutesJson).
     */
    @GET("api/v1/client/push/routes")
    suspend fun getPushRoutes(): Response<JsonObject>

    /** `{ topic, dest: inbox | own | family }`; 403 family_not_allowed, 409 locked / no_sink. */
    @PUT("api/v1/client/push/routes")
    suspend fun putPushRoutes(@Body body: JsonObject): Response<JsonObject>
}
