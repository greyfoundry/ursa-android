package dev.astoris.ursa.core.network

import dev.astoris.ursa.data.model.CertInfo
import dev.astoris.ursa.data.model.Heartbeat
import dev.astoris.ursa.data.model.LoginResult
import dev.astoris.ursa.data.model.ManagedPushNotification
import dev.astoris.ursa.data.model.KumaDockerHost
import dev.astoris.ursa.data.model.KumaGameType
import dev.astoris.ursa.data.model.KumaPm2Process
import dev.astoris.ursa.data.model.KumaNotification
import dev.astoris.ursa.data.model.KumaRemoteBrowser
import dev.astoris.ursa.data.model.KumaTag
import dev.astoris.ursa.data.model.Monitor
import dev.astoris.ursa.data.model.MonitorChartPoint
import dev.astoris.ursa.data.model.RequestHeader
import dev.astoris.ursa.data.model.MonitorTagAssignment
import io.socket.client.Ack
import io.socket.client.IO
import io.socket.client.Socket
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import org.json.JSONObject
import java.util.UUID
import java.io.IOException
import java.util.concurrent.TimeUnit
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import kotlin.coroutines.resume

enum class ConnectionState {
    Disconnected,
    Connecting,
    Connected,
    Authenticated,
    AuthenticationFailed,
    Error,
}

/**
 * Wraps a single Socket.IO connection to one Uptime Kuma server. Parsing of the
 * (internal, unstable) wire protocol lives in [KumaParse]; this class handles the
 * transport, auth, and flow plumbing only.
 */
class KumaClient(
    private val baseUrl: String,
    private val insecure: Boolean = false,
    private val headers: List<RequestHeader> = emptyList(),
) {

    private var socket: Socket? = null
    private val sessionCookies = KumaSessionCookies(
        baseUrl.trimEnd('/').plus('/').toHttpUrl(),
        headers.mapNotNull { it.normalizedOrNull() }.filter { it.name.equals("Cookie", ignoreCase = true) }
            .joinToString("; ") { it.value },
    )
    private val http by lazy {
        (if (insecure) TlsTrust.sessionPinnedClient() else OkHttpClient()).newBuilder()
            .cookieJar(sessionCookies)
            .followRedirects(false)
            .followSslRedirects(false)
            .readTimeout(60, TimeUnit.SECONDS)
            .build()
    }
    @Volatile private var betterAuth: Boolean? = null

    /** Last known JWT, kept so we can silently re-authenticate after a reconnect. */
    @Volatile private var jwt: String? = null

    private val _state = MutableStateFlow(ConnectionState.Disconnected)
    val state: StateFlow<ConnectionState> = _state.asStateFlow()
    private val _failure = MutableStateFlow<ConnectionFailureReason?>(null)
    val failure: StateFlow<ConnectionFailureReason?> = _failure.asStateFlow()

    private val _compatibility = MutableStateFlow(KumaCapabilities.evaluate(null))
    val compatibility: StateFlow<KumaCompatibility> = _compatibility.asStateFlow()

    private val _monitors = MutableStateFlow<Map<Int, Monitor>>(emptyMap())
    val monitors: StateFlow<Map<Int, Monitor>> = _monitors.asStateFlow()
    private val _monitorListReady = MutableStateFlow(false)
    val monitorListReady: StateFlow<Boolean> = _monitorListReady.asStateFlow()

    private val _heartbeats = MutableSharedFlow<Heartbeat>(extraBufferCapacity = 64)
    val heartbeats: SharedFlow<Heartbeat> = _heartbeats.asSharedFlow()

    private val _certs = MutableStateFlow<Map<Int, CertInfo>>(emptyMap())
    val certs: StateFlow<Map<Int, CertInfo>> = _certs.asStateFlow()

    private val _managedPushNotifications = MutableStateFlow<List<ManagedPushNotification>>(emptyList())
    val managedPushNotifications: StateFlow<List<ManagedPushNotification>> =
        _managedPushNotifications.asStateFlow()
    private val _notifications = MutableStateFlow<List<KumaNotification>>(emptyList())
    val notifications: StateFlow<List<KumaNotification>> = _notifications.asStateFlow()
    private val _notificationListReady = MutableStateFlow(false)
    val notificationListReady: StateFlow<Boolean> = _notificationListReady.asStateFlow()
    private val _dockerHosts = MutableStateFlow<List<KumaDockerHost>>(emptyList())
    val dockerHosts: StateFlow<List<KumaDockerHost>> = _dockerHosts.asStateFlow()
    private val _remoteBrowsers = MutableStateFlow<List<KumaRemoteBrowser>>(emptyList())
    val remoteBrowsers: StateFlow<List<KumaRemoteBrowser>> = _remoteBrowsers.asStateFlow()
    private val _maintenances = MutableStateFlow<Map<Int, MaintenanceDraft>>(emptyMap())
    val maintenances: StateFlow<Map<Int, MaintenanceDraft>> = _maintenances.asStateFlow()

    /** Recent heartbeat history per monitor, for the list sparklines. Seeded by
     *  `heartbeatList` on connect and appended from live `heartbeat` events. */
    private val _beatHistory = MutableStateFlow<Map<Int, List<Heartbeat>>>(emptyMap())
    val beatHistory: StateFlow<Map<Int, List<Heartbeat>>> = _beatHistory.asStateFlow()

    fun connect() {
        if (socket != null) return
        _state.value = ConnectionState.Connecting
        _failure.value = null
        val opts = IO.Options().apply {
            transports = arrayOf("polling", "websocket") // polling first, then upgrade
            reconnection = true
            extraHeaders = headers.mapNotNull { it.normalizedOrNull() }
                .associate { it.name to listOf(it.value) }
        }
        opts.callFactory = http
        opts.webSocketFactory = http
        val s = try {
            IO.socket(baseUrl, opts)
        } catch (e: Exception) {
            _failure.value = ConnectionFailure.classify(e)
            _state.value = ConnectionState.Error
            return
        }
        socket = s
        wireEvents(s)
        s.connect()
    }

    private fun wireEvents(s: Socket) {
        s.on(Socket.EVENT_CONNECT) { _ ->
            _failure.value = null
            _monitorListReady.value = false
            _state.value = ConnectionState.Connected
            // On (re)connect, silently re-authenticate if we already have a token so a
            // dropped socket doesn't kick the user back to the login screen.
            jwt?.let { token ->
                if (KumaSessionCookies.isSession(token)) return@let
                s.emit("loginByToken", token, Ack { args ->
                    if ((args.getOrNull(0) as? JSONObject)?.optBoolean("ok") == true) {
                        _state.value = ConnectionState.Authenticated
                    } else {
                        _failure.value = ConnectionFailureReason.AUTHENTICATION
                        _state.value = ConnectionState.AuthenticationFailed
                    }
                })
            }
        }
        s.on(Socket.EVENT_CONNECT_ERROR) { args ->
            // A failed transport upgrade can arrive after polling has already connected.
            // Keep the authenticated session authoritative while the socket remains live.
            if (s.connected()) return@on
            val raw = args.firstOrNull()
            val error = raw as? Throwable ?: raw?.toString()?.let(::IllegalStateException)
            _failure.value = ConnectionFailure.classify(error)
            _state.value = ConnectionState.Error
        }
        s.on(Socket.EVENT_DISCONNECT) { _ -> _state.value = ConnectionState.Disconnected }
        s.on("session") { _ ->
            betterAuth = true
            _failure.value = null
            _state.value = ConnectionState.Authenticated
        }
        s.on("loginRequired") { _ ->
            if (jwt?.let(KumaSessionCookies::isSession) == true) {
                _failure.value = ConnectionFailureReason.AUTHENTICATION
                _state.value = ConnectionState.AuthenticationFailed
            }
        }

        s.on("info") { args ->
            args.jsonAt(0)?.let { info ->
                _compatibility.value = KumaCapabilities.evaluate(KumaParse.serverVersion(info)).copy(
                    isContainer = KumaParse.serverIsContainer(info),
                )
            }
        }

        s.on("monitorList") { args ->
            val payload = args.jsonAt(0)
            if (payload == null && args.isNotEmpty()) {
                _failure.value = ConnectionFailureReason.INCOMPATIBLE_RESPONSE
                _state.value = ConnectionState.Error
            } else {
                payload?.let {
                    _monitors.value = withKnownStatus(KumaParse.monitorList(it))
                    // v3 sends initial statuses in a later batch; fleet clients must wait for it.
                    _monitorListReady.value = MonitorStatusMerge.listReady(
                        _monitorListReady.value, _monitors.value.isEmpty(), betterAuth == true,
                    )
                }
            }
        }
        s.on("notificationList") { args ->
            args.jsonArrayAt(0)?.let {
                _notifications.value = KumaParse.notifications(it)
                _managedPushNotifications.value = KumaParse.managedPushNotifications(it)
                _notificationListReady.value = true
            }
        }
        s.on("dockerHostList") { args ->
            args.jsonArrayAt(0)?.let { _dockerHosts.value = KumaParse.dockerHosts(it) }
        }
        s.on("remoteBrowserList") { args ->
            args.jsonArrayAt(0)?.let { _remoteBrowsers.value = KumaParse.remoteBrowsers(it) }
        }
        s.on("maintenanceList") { args ->
            args.jsonAt(0)?.let { _maintenances.value = MaintenanceCodec.list(it) }
        }
        s.on("updateMonitorIntoList") { args ->
            args.jsonAt(0)?.let { obj ->
                val updates = withKnownStatus(KumaParse.monitorList(obj))
                _monitors.update { it + updates }
            }
        }
        s.on("deleteMonitorFromList") { args ->
            KumaParse.positionalInt(args.getOrNull(0))?.let { id -> _monitors.update { it - id } }
        }

        // heartbeat is an OBJECT (camelCase)
        s.on("heartbeat") { args ->
            args.jsonAt(0)?.let { obj ->
                val beat = KumaParse.heartbeat(obj) ?: return@let
                _heartbeats.tryEmit(beat)
                updateMonitor(beat.monitorId) { it.copy(status = beat.status, ping = beat.ping) }
                _beatHistory.update { current ->
                    current + (beat.monitorId to (current[beat.monitorId].orEmpty() + beat).takeLast(100))
                }
            }
        }

        // heartbeatList: POSITIONAL (monitorID, snake_case beat rows, overwrite) on connect.
        s.on("heartbeatList") { args ->
            val id = KumaParse.positionalInt(args.getOrNull(0)) ?: return@on
            args.jsonArrayAt(1)?.let { arr ->
                val rows = KumaParse.beatRows(arr)
                _beatHistory.update { it + (id to rows) }
                updateMonitor(id) { MonitorStatusMerge.withNewestBeat(it, rows) }
            }
        }

        s.on("heartbeatLists") { args ->
            args.jsonAt(0)?.let { payload ->
                val histories = KumaParse.beatLists(payload)
                _beatHistory.update { it + histories }
                histories.forEach { (id, rows) ->
                    updateMonitor(id) { MonitorStatusMerge.withNewestBeat(it, rows) }
                }
                _monitorListReady.value = true
            }
        }

        // POSITIONAL events: (monitorID, value...) - NOT objects
        s.on("avgPing") { args ->
            val id = KumaParse.positionalInt(args.getOrNull(0)) ?: return@on
            val avg = KumaParse.positionalDouble(args.getOrNull(1))?.toInt()
            updateMonitor(id) { it.copy(avgPing = avg) }
        }
        s.on("uptime") { args ->
            val id = KumaParse.positionalInt(args.getOrNull(0)) ?: return@on
            val period = KumaParse.positionalInt(args.getOrNull(1))
            val fraction = KumaParse.positionalDouble(args.getOrNull(2))
            if (period == 24 && fraction != null) updateMonitor(id) { it.copy(uptime24h = fraction) }
        }
        s.on("certInfo") { args ->
            val id = KumaParse.positionalInt(args.getOrNull(0)) ?: return@on
            val text = when (val raw = args.getOrNull(1)) {
                is JSONObject -> raw.toString()
                is String -> raw
                else -> null
            } ?: return@on
            runCatching { Json.parseToJsonElement(text).jsonObject }.getOrNull()?.let { obj ->
                _certs.update { it + (id to KumaParse.cert(obj)) }
            }
        }
    }

    /** Create the first admin (fresh instance). */
    suspend fun setup(username: String, password: String): Boolean =
        emitAck("setup", username, password)?.optBoolean("ok") == true

    suspend fun login(username: String, password: String, token: String = ""): LoginResult {
        if (usesBetterAuth()) return loginBetterAuth(username, password, token)
        val payload = JSONObject()
            .put("username", username)
            .put("password", password)
            .put("token", token)
        val res = emitAck("login", payload) ?: run {
            _failure.value = ConnectionFailureReason.SERVER_UNREACHABLE
            _state.value = ConnectionState.Error
            return LoginResult.Failure("Server did not respond within 15 seconds")
        }
        return when {
            res.optBoolean("tokenRequired") -> LoginResult.TwoFactorRequired
            res.optBoolean("ok") -> {
                jwt = res.optString("token").ifEmpty { null }
                _state.value = ConnectionState.Authenticated
                LoginResult.Success(jwt)
            }
            else -> {
                _failure.value = ConnectionFailureReason.AUTHENTICATION
                _state.value = ConnectionState.AuthenticationFailed
                LoginResult.Failure(res.optString("msg").ifEmpty { "Login failed" })
            }
        }
    }

    suspend fun loginByToken(token: String): Boolean {
        if (KumaSessionCookies.isSession(token)) {
            if (!sessionCookies.restore(token) || authRequest("get-session")?.optJSONObject("session") == null) {
                sessionCookies.clear()
                return false
            }
            return reconnectSession(token)
        }
        if (usesBetterAuth()) return false
        val res = emitAck("loginByToken", token) ?: run {
            _failure.value = ConnectionFailureReason.SERVER_UNREACHABLE
            _state.value = ConnectionState.Error
            return false
        }
        val ok = res.optBoolean("ok")
        if (ok) {
            jwt = token
            _state.value = ConnectionState.Authenticated
        } else {
            _failure.value = ConnectionFailureReason.AUTHENTICATION
            _state.value = ConnectionState.AuthenticationFailed
        }
        return ok
    }

    private suspend fun usesBetterAuth(): Boolean = betterAuth ?: (
        _compatibility.value.reportedVersion?.startsWith("3.") == true ||
            authRequest("ok")?.optBoolean("ok") == true
        ).also { betterAuth = it }

    private suspend fun loginBetterAuth(username: String, password: String, code: String): LoginResult {
        val signedIn = authRequest("sign-in/username", JSONObject()
            .put("username", username).put("password", password).put("rememberMe", true))
            ?: return LoginResult.Failure("Authentication request failed")
        if (signedIn.optBoolean("twoFactorRedirect")) {
            if (code.isBlank()) return LoginResult.TwoFactorRequired
            val verified = authRequest("two-factor/verify-totp", JSONObject().put("code", code))
            if (verified == null || verified.has("code")) return LoginResult.Failure("Two-factor authentication failed")
        } else if (signedIn.has("code")) {
            return LoginResult.Failure("Login failed")
        }
        val session = sessionCookies.sessionToken() ?: return LoginResult.Failure("Server did not issue a session")
        return if (reconnectSession(session)) LoginResult.Success(session)
        else LoginResult.Failure("Server did not authenticate the live connection")
    }

    private suspend fun reconnectSession(token: String): Boolean {
        val s = socket ?: return false
        jwt = token
        s.disconnect()
        _state.value = ConnectionState.Connecting
        s.connect()
        return withTimeoutOrNull(ACK_TIMEOUT_MS) {
            state.first { it == ConnectionState.Authenticated || it == ConnectionState.AuthenticationFailed ||
                it == ConnectionState.Error } == ConnectionState.Authenticated
        } == true
    }

    private suspend fun authRequest(path: String, payload: JSONObject? = null): JSONObject? = withContext(Dispatchers.IO) {
        val request = Request.Builder().url("${baseUrl.trimEnd('/')}/api/auth/$path")
            .header("Accept", "application/json")
        headers.mapNotNull { it.normalizedOrNull() }.forEach { request.header(it.name, it.value) }
        request.header("Origin", baseUrl.toHttpUrl().newBuilder().encodedPath("/")
            .query(null).fragment(null).build().toString().trimEnd('/'))
        payload?.let { request.post(it.toString().toRequestBody("application/json".toMediaType())) }
        try {
            val call = http.newCall(request.build())
            call.timeout().timeout(15, TimeUnit.SECONDS)
            call.execute().use { response ->
                if (!response.isSuccessful) return@withContext null
                val body = response.body?.string()?.takeIf { it.length <= 65_536 } ?: return@withContext null
                runCatching { JSONObject(body) }.getOrNull()
            }
        } catch (_: IOException) {
            null
        }
    }

    suspend fun pauseMonitor(id: Int): Boolean = emitAck("pauseMonitor", id)?.optBoolean("ok") == true
    suspend fun resumeMonitor(id: Int): Boolean = emitAck("resumeMonitor", id)?.optBoolean("ok") == true

    suspend fun monitorDraft(id: Int): MonitorDraft? {
        val raw = rawMonitor(id) ?: return null
        val json = runCatching { Json.parseToJsonElement(raw.toString()).jsonObject }.getOrNull() ?: return null
        return MonitorDraftCodec.from(json)
    }

    suspend fun serverTags(): List<KumaTag>? {
        val response = emitAck("getTags") ?: return null
        if (!response.optBoolean("ok")) return null
        val raw = response.optJSONArray("tags") ?: return emptyList()
        val json = runCatching { Json.parseToJsonElement(raw.toString()).jsonArray }.getOrNull()
            ?: return null
        return KumaParse.tagDefinitions(json)
    }

    suspend fun gameTypes(): List<KumaGameType>? {
        val response = emitAck("getGameList") ?: return null
        if (!response.optBoolean("ok")) return null
        val raw = response.optJSONArray("gameList") ?: return emptyList()
        val json = runCatching { Json.parseToJsonElement(raw.toString()).jsonArray }.getOrNull()
            ?: return null
        return KumaParse.gameTypes(json)
    }

    suspend fun pm2Processes(): List<KumaPm2Process>? {
        val response = emitAck("getPM2ProcessList") ?: return null
        if (!response.optBoolean("ok")) return null
        val raw = response.optJSONArray("processList") ?: return emptyList()
        val json = runCatching { Json.parseToJsonElement(raw.toString()).jsonArray }.getOrNull()
            ?: return null
        return KumaParse.pm2Processes(json)
    }

    /** Creates a supported monitor or safely patches typed fields on any registered type. */
    suspend fun saveMonitor(draft: MonitorDraft): MonitorMutationResult {
        if (!MonitorEditorRegistry.writeVerified(draft.type, _compatibility.value)) {
            return MonitorMutationResult(
                false,
                message = "This monitor type is not write-verified for the connected Uptime Kuma version.",
            )
        }
        MonitorDraftCodec.validate(draft)?.let { error ->
            return MonitorMutationResult(false, message = error.name)
        }
        val currentTags: List<MonitorTagAssignment>
        val payload = if (draft.isNew) {
            currentTags = emptyList()
            MonitorDraftCodec.newPayload(draft)
        } else {
            val raw = rawMonitor(draft.id ?: return MonitorMutationResult(false, message = "MONITOR_UNAVAILABLE"))
                ?: return MonitorMutationResult(false, message = "MONITOR_UNAVAILABLE")
            val json = runCatching { Json.parseToJsonElement(raw.toString()).jsonObject }.getOrNull()
                ?: return MonitorMutationResult(false, message = "MONITOR_UNAVAILABLE")
            currentTags = KumaParse.tagAssignments(json)
            MonitorDraftCodec.safeExistingPayload(json, draft)
                ?: return MonitorMutationResult(false, message = "ROUND_TRIP_GUARD_FAILED")
        }
        val event = if (draft.isNew) "add" else "editMonitor"
        val response = emitAck(event, JSONObject(payload.toString()))
            ?: return MonitorMutationResult(false, message = "Server did not respond within 15 seconds")
        if (!response.optBoolean("ok")) {
            return MonitorMutationResult(false, message = response.optString("msg").ifBlank { "Save failed" })
        }
        val id = response.optInt("monitorID").takeIf { it > 0 } ?: draft.id
        if (id != null && !reconcileMonitorTags(id, currentTags, draft.tagAssignments)) {
            return MonitorMutationResult(false, id, "Saved, but tag assignments could not be fully updated")
        }
        if (!draft.isNew && id != null) {
            val originalActive = _monitors.value[id]?.active
            if (originalActive != null && originalActive != draft.active) {
                val activeChanged = if (draft.active) resumeMonitor(id) else pauseMonitor(id)
                if (!activeChanged) {
                    return MonitorMutationResult(false, id, "Saved, but the active state could not be changed")
                }
            }
        }
        return MonitorMutationResult(true, id)
    }

    private suspend fun reconcileMonitorTags(
        monitorId: Int,
        current: List<MonitorTagAssignment>,
        desired: List<MonitorTagAssignment>,
    ): Boolean {
        fun MonitorTagAssignment.key() = tagId to value
        val currentByKey = current.associateBy(MonitorTagAssignment::key)
        val desiredByKey = desired.filter { it.tagId > 0 }.associateBy(MonitorTagAssignment::key)
        var ok = true
        (currentByKey.keys - desiredByKey.keys).forEach { key ->
            if (emitAck("deleteMonitorTag", key.first, monitorId, key.second)?.optBoolean("ok") != true) ok = false
        }
        (desiredByKey.keys - currentByKey.keys).forEach { key ->
            if (emitAck("addMonitorTag", key.first, monitorId, key.second)?.optBoolean("ok") != true) ok = false
        }
        return ok
    }

    suspend fun deleteMonitor(id: Int, deleteChildren: Boolean = false): MonitorMutationResult {
        if (id <= 0) return MonitorMutationResult(false, message = "Invalid monitor")
        val response = emitAck("deleteMonitor", id, deleteChildren)
            ?: return MonitorMutationResult(false, message = "Server did not respond within 15 seconds")
        return if (response.optBoolean("ok")) {
            MonitorMutationResult(true, id)
        } else {
            MonitorMutationResult(false, id, response.optString("msg").ifBlank { "Delete failed" })
        }
    }

    suspend fun maintenanceDraft(id: Int): MaintenanceDraft? {
        val response = emitAck("getMaintenance", id) ?: return null
        if (!response.optBoolean("ok")) return null
        val raw = response.optJSONObject("maintenance") ?: return null
        val json = runCatching { Json.parseToJsonElement(raw.toString()).jsonObject }.getOrNull() ?: return null
        val draft = MaintenanceCodec.from(json) ?: return null
        val relations = emitAck("getMonitorMaintenance", id) ?: return null
        if (!relations.optBoolean("ok")) return null
        val monitors = relations.optJSONArray("monitors") ?: org.json.JSONArray()
        val ids = (0 until monitors.length()).mapNotNull { index ->
            monitors.optJSONObject(index)?.optInt("id")?.takeIf { it > 0 }
        }.toSet()
        return draft.copy(monitorIds = ids)
    }

    suspend fun saveMaintenance(draft: MaintenanceDraft): MonitorMutationResult {
        MaintenanceCodec.validate(draft)?.let { return MonitorMutationResult(false, message = it.name) }
        val event = if (draft.isNew) "addMaintenance" else "editMaintenance"
        val response = emitAck(event, JSONObject(MaintenanceCodec.payload(draft).toString()))
            ?: return MonitorMutationResult(false, message = "Server did not respond within 15 seconds")
        if (!response.optBoolean("ok")) {
            return MonitorMutationResult(false, draft.id, response.optString("msg").ifBlank { "Save failed" })
        }
        val id = response.optInt("maintenanceID").takeIf { it > 0 } ?: draft.id
            ?: return MonitorMutationResult(false, message = "Maintenance ID missing")
        val monitors = org.json.JSONArray(MaintenanceCodec.monitorRelationPayload(draft.monitorIds).toString())
        val relation = emitAck("addMonitorMaintenance", id, monitors)
        return if (relation?.optBoolean("ok") == true) {
            MonitorMutationResult(true, id)
        } else {
            MonitorMutationResult(false, id, "Saved, but affected monitors could not be updated")
        }
    }

    suspend fun pauseMaintenance(id: Int): Boolean =
        emitAck("pauseMaintenance", id)?.optBoolean("ok") == true

    suspend fun resumeMaintenance(id: Int): Boolean =
        emitAck("resumeMaintenance", id)?.optBoolean("ok") == true

    suspend fun deleteMaintenance(id: Int): Boolean =
        emitAck("deleteMaintenance", id)?.optBoolean("ok") == true

    suspend fun createPublicIncident(draft: PublicIncidentDraft): IncidentMutationResult {
        incidentWriteRejection(draft, requireId = false)?.let { return it }
        val response = emitAck(
            "postIncident",
            draft.target.statusPageSlug,
            JSONObject(PublicIncidentCodec.payload(draft).toString()),
        ) ?: return incidentIndeterminate()
        return incidentResponse(response, draft.target, requireIncident = true)
    }

    suspend fun editPublicIncident(draft: PublicIncidentDraft): IncidentMutationResult {
        incidentWriteRejection(draft, requireId = true)?.let { return it }
        val response = emitAck(
            "editIncident",
            draft.target.statusPageSlug,
            draft.id!!,
            JSONObject(PublicIncidentCodec.payload(draft).toString()),
        ) ?: return incidentIndeterminate()
        return incidentResponse(response, draft.target, requireIncident = true)
    }

    suspend fun unpinPublicIncident(target: PublicIncidentTarget): IncidentMutationResult {
        incidentTargetRejection(target)?.let { return it }
        val response = emitAck("unpinIncident", target.statusPageSlug) ?: return incidentIndeterminate()
        return incidentResponse(response, target)
    }

    suspend fun resolvePublicIncident(incident: PublicIncident): IncidentMutationResult {
        incidentWriteRejection(incident.toDraft(), requireId = true)?.let { return it }
        val response = emitAck(
            "resolveIncident",
            incident.target.statusPageSlug,
            incident.id,
        ) ?: return incidentIndeterminate()
        return incidentResponse(response, incident.target, requireIncident = true)
    }

    suspend fun deletePublicIncident(incident: PublicIncident): IncidentMutationResult {
        incidentWriteRejection(incident.toDraft(), requireId = true)?.let { return it }
        val response = emitAck(
            "deleteIncident",
            incident.target.statusPageSlug,
            incident.id,
        ) ?: return incidentIndeterminate()
        return incidentResponse(response, incident.target)
    }

    suspend fun publicIncidentHistory(target: PublicIncidentTarget): PublicIncidentHistory? {
        if (target.serverUrl != baseUrl || !StatusPageAddress.isValidSlug(target.statusPageSlug)) return null
        val response = emitAck("getIncidentHistory", target.statusPageSlug, JSONObject.NULL) ?: return null
        if (!response.optBoolean("ok")) return null
        val raw = response.optJSONArray("incidents") ?: return null
        val array = runCatching { Json.parseToJsonElement(raw.toString()).jsonArray }.getOrNull() ?: return null
        val incidents = PublicIncidentCodec.incidents(array, target)
        return PublicIncidentHistory(
            incidents = incidents,
            total = response.optInt("total", incidents.size).coerceAtLeast(incidents.size),
            hasMore = response.optBoolean("hasMore"),
        )
    }

    private fun incidentWriteRejection(
        draft: PublicIncidentDraft,
        requireId: Boolean,
    ): IncidentMutationResult? =
        PublicIncidentCodec.validate(draft, requireId)?.let(::incidentRejected)
            ?: incidentTargetRejection(draft.target)

    private fun incidentTargetRejection(target: PublicIncidentTarget): IncidentMutationResult? = when {
        !_compatibility.value.supports(KumaFeature.PUBLIC_INCIDENT_WRITE) ->
            incidentRejected("Public incident actions are not verified for this Uptime Kuma version")
        target.serverUrl != baseUrl -> incidentRejected("Status page belongs to another server")
        !StatusPageAddress.isValidSlug(target.statusPageSlug) -> incidentRejected("Invalid status page")
        else -> null
    }

    private fun incidentResponse(
        response: JSONObject,
        target: PublicIncidentTarget,
        requireIncident: Boolean = false,
    ): IncidentMutationResult {
        if (!response.optBoolean("ok")) {
            return incidentRejected(response.optString("msg").ifBlank { "Incident action failed" })
        }
        val incident = response.optJSONObject("incident")?.let { raw ->
            runCatching { Json.parseToJsonElement(raw.toString()).jsonObject }.getOrNull()
                ?.let { PublicIncidentCodec.incident(it, target) }
        }
        return if (requireIncident && incident == null) {
            incidentIndeterminate("Server applied the action but returned an incomplete response; refresh before retrying")
        } else {
            IncidentMutationResult(IncidentMutationOutcome.APPLIED, incident)
        }
    }

    private fun incidentRejected(message: String) = IncidentMutationResult(
        IncidentMutationOutcome.REJECTED,
        message = message,
    )

    private fun incidentIndeterminate(
        message: String = "Server did not confirm the action within 15 seconds; refresh before retrying",
    ) = IncidentMutationResult(IncidentMutationOutcome.INDETERMINATE, message = message)

    /** Recent heartbeat history for the detail view. Rows are snake_case (see KumaParse). */
    suspend fun getBeats(id: Int, hours: Int = 24): List<Heartbeat> =
        getBeatsOrNull(id, hours).orEmpty()

    /** Nullable variant used when callers must distinguish a failed request from no retained rows. */
    suspend fun getBeatsOrNull(id: Int, hours: Int = 24): List<Heartbeat>? {
        if (id <= 0 || hours !in 1..HeartbeatHistoryRange.MAX_LOOKBACK_HOURS) return null
        val res = emitAck("getMonitorBeats", id, hours) ?: return null
        if (!res.optBoolean("ok")) return null
        val data = res.optJSONArray("data") ?: return null
        val arr = runCatching { Json.parseToJsonElement(data.toString()).jsonArray }.getOrNull() ?: return null
        return KumaParse.beatRows(arr)
    }

    /** Newest durable state transitions across the account, fetched only when requested. */
    suspend fun getImportantBeats(limit: Int = IMPORTANT_BEAT_LIMIT): List<Heartbeat>? {
        val bounded = limit.coerceIn(1, IMPORTANT_BEAT_LIMIT)
        val res = emitAck(
            "monitorImportantHeartbeatListPaged",
            JSONObject.NULL,
            0,
            bounded,
        ) ?: return null
        if (!res.optBoolean("ok")) return null
        val data = res.optJSONArray("data") ?: return null
        val arr = runCatching { Json.parseToJsonElement(data.toString()).jsonArray }.getOrNull()
            ?: return null
        return KumaParse.heartbeatRows(arr).sortedBy(Heartbeat::time)
    }

    suspend fun saveManagedPushNotification(
        webhookUrl: String,
        isDefault: Boolean,
    ): ManagedPushNotification? {
        val existing = _managedPushNotifications.value.firstOrNull()
        val serverId = existing?.serverId?.takeIf(ManagedPushNotification::isValidServerId)
            ?: UUID.randomUUID().toString().replace("-", "")
        val notification = managedPushNotification(webhookUrl, isDefault, serverId)
        val existingId = existing?.id
        val res = emitAck("addNotification", notification, existingId ?: JSONObject.NULL) ?: return null
        if (!res.optBoolean("ok")) return null
        val id = res.optInt("id").takeIf { it > 0 } ?: existingId ?: return null
        return ManagedPushNotification(
            id = id,
            name = ManagedPushNotification.MANAGED_NAME,
            webhookUrl = webhookUrl,
            isDefault = isDefault,
            serverId = serverId,
            schemaVersion = ManagedPushNotification.CURRENT_SCHEMA,
        )
    }

    suspend fun testManagedPushNotification(name: String): Boolean {
        val managed = _managedPushNotifications.value.firstOrNull() ?: return false
        val serverId = managed.serverId?.takeIf(ManagedPushNotification::isValidServerId) ?: return false
        val notification = managedPushNotification(managed.webhookUrl, managed.isDefault, serverId, name)
        return emitAck("testNotification", notification)?.optBoolean("ok") == true
    }

    suspend fun deleteManagedPushNotification(id: Int): Boolean =
        emitAck("deleteNotification", id)?.optBoolean("ok") == true

    /** Notification IDs attached to a monitor. Sensitive monitor fields never leave this method. */
    suspend fun monitorNotificationIds(monitorId: Int): Set<Int>? {
        val monitor = rawMonitor(monitorId) ?: return null
        val ids = monitor.optJSONObject("notificationIDList") ?: return emptySet()
        return ids.keys().asSequence().mapNotNull { key ->
            key.toIntOrNull()?.takeIf { ids.optBoolean(key) }
        }.toSet()
    }

    /** Updates only the notification relation while round-tripping Kuma's complete monitor object. */
    suspend fun setMonitorNotification(
        monitorId: Int,
        notificationId: Int,
        enabled: Boolean,
    ): Boolean {
        val monitor = rawMonitor(monitorId) ?: return false
        val ids = monitor.optJSONObject("notificationIDList") ?: JSONObject().also {
            monitor.put("notificationIDList", it)
        }
        val alreadyEnabled = ids.optBoolean(notificationId.toString())
        if (alreadyEnabled == enabled) return true
        if (enabled) ids.put(notificationId.toString(), true) else ids.remove(notificationId.toString())
        return emitAck("editMonitor", monitor)?.optBoolean("ok") == true
    }

    private suspend fun rawMonitor(monitorId: Int): JSONObject? {
        val res = emitAck("getMonitor", monitorId) ?: return null
        if (!res.optBoolean("ok")) return null
        return res.optJSONObject("monitor")
    }

    private fun managedPushNotification(
        webhookUrl: String,
        isDefault: Boolean,
        serverId: String,
        name: String = ManagedPushNotification.MANAGED_NAME,
    ) = JSONObject().apply {
        put("name", name)
        put("type", "webhook")
        put("isDefault", isDefault)
        put("applyExisting", false)
        put("webhookURL", webhookUrl)
        put("httpMethod", "post")
        put("webhookContentType", "custom")
        put("webhookCustomBody", ManagedPushNotification.customWebhookBody(serverId))
        put(ManagedPushNotification.MANAGED_MARKER, true)
        put(ManagedPushNotification.SERVER_ID_FIELD, serverId)
        put(ManagedPushNotification.SCHEMA_FIELD, ManagedPushNotification.CURRENT_SCHEMA)
    }

    /** Server-aggregated uptime and latency buckets, or null when the request failed. */
    suspend fun getChartData(id: Int, hours: Int): List<MonitorChartPoint>? {
        val res = emitAck("getMonitorChartData", id, hours) ?: return null
        if (!res.optBoolean("ok")) return null
        val data = res.optJSONArray("data") ?: return null
        val arr = runCatching { Json.parseToJsonElement(data.toString()).jsonArray }.getOrNull()
            ?: return null
        return KumaParse.chartRows(arr)
    }

    fun disconnect() {
        socket?.disconnect()
        socket?.off()
        socket = null
        jwt = null
        sessionCookies.clear()
        _monitors.value = emptyMap()
        _monitorListReady.value = false
        _managedPushNotifications.value = emptyList()
        _notifications.value = emptyList()
        _dockerHosts.value = emptyList()
        _remoteBrowsers.value = emptyList()
        _maintenances.value = emptyMap()
        _notificationListReady.value = false
        _state.value = ConnectionState.Disconnected
        _failure.value = null
    }

    /** Emit with an ack callback once the transport is ready, within one shared timeout. */
    private suspend fun emitAck(event: String, vararg data: Any): JSONObject? =
        withTimeoutOrNull(ACK_TIMEOUT_MS) timeout@{
            val s = socket ?: return@timeout null
            if (!s.connected()) {
                state.first { current ->
                    s.connected() ||
                        current == ConnectionState.Error ||
                        current == ConnectionState.Disconnected
                }
            }
            if (!s.connected()) return@timeout null
            suspendCancellableCoroutine { cont ->
                val ack = Ack { args -> if (cont.isActive) cont.resume(args.getOrNull(0) as? JSONObject) }
                s.emit(event, data, ack)
            }
        }

    private fun withKnownStatus(fresh: Map<Int, Monitor>): Map<Int, Monitor> =
        MonitorStatusMerge.withKnownStatus(fresh, _monitors.value, _beatHistory.value)

    private inline fun updateMonitor(id: Int, transform: (Monitor) -> Monitor) {
        _monitors.update { current -> current[id]?.let { current + (id to transform(it)) } ?: current }
    }

    /** Convert a Socket.IO org.json payload at [index] into a kotlinx JsonObject for [KumaParse]. */
    private fun Array<Any?>.jsonAt(index: Int): kotlinx.serialization.json.JsonObject? {
        val raw = getOrNull(index) as? JSONObject ?: return null
        return runCatching { Json.parseToJsonElement(raw.toString()).jsonObject }.getOrNull()
    }

    /** Convert a Socket.IO org.json array at [index] into a kotlinx JsonArray for [KumaParse]. */
    private fun Array<Any?>.jsonArrayAt(index: Int): kotlinx.serialization.json.JsonArray? {
        val raw = getOrNull(index) as? org.json.JSONArray ?: return null
        return runCatching { Json.parseToJsonElement(raw.toString()).jsonArray }.getOrNull()
    }

    private companion object {
        const val ACK_TIMEOUT_MS = 15_000L
        const val IMPORTANT_BEAT_LIMIT = 500
    }
}
