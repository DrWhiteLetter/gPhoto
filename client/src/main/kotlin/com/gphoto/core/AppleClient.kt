package com.gphoto.core

import com.google.gson.Gson
import com.google.gson.GsonBuilder
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.Strictness
import java.io.File
import java.io.IOException
import java.time.ZonedDateTime
import java.util.Base64
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.Cookie
import okhttp3.CookieJar
import okhttp3.Dispatcher
import okhttp3.Headers
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.RequestBody
import okio.BufferedSink
import okio.source

class AppleClient internal constructor(
    private val store: SessionStore,
    private val endpoints: Endpoints,
    transport: OkHttpClient,
) : AccountSession {
    constructor(store: SessionStore) : this(store, Endpoints.production, defaultTransport())

    internal class Services(
        val accountId: String, val photos: HttpUrl?, val clientId: String, val photoUploads: HttpUrl?,
    )
    private data class StoredSession(val version: Int, val cookies: List<String>, val clientId: String)
    private var lastSavedSession: StoredSession? = null
    private var photoAuthorized = false
    private class Pending(val challenge: TwoFactorChallenge, var selectedPhone: String? = null, var sent: Boolean = false)
    private class Reply(val status: Int, val headers: Headers, val body: String, val phase: ApplePhase) {
        fun json(): JsonElement = try {
            gson.fromJson(body, JsonElement::class.java) ?: invalidResponse()
        } catch (_: com.google.gson.JsonParseException) {
            invalidResponse()
        }
    }

    private val mutex = Mutex()
    private val cookies = SessionCookies()
    private val api = transport.newBuilder().followRedirects(false).followSslRedirects(false).retryOnConnectionFailure(false).cookieJar(cookies).build()
    private val contentClient = api.newBuilder().cookieJar(CookieJar.NO_COOKIES)
        .callTimeout(0, TimeUnit.MILLISECONDS)
        .dispatcher(Dispatcher().apply { maxRequestsPerHost = 12 }).build()
    private val uploadClient = contentClient.newBuilder().callTimeout(5, TimeUnit.MINUTES).build()
    private val authHeaders = mutableMapOf<String, String>()
    private var frame = ""
    private var pending: Pending? = null
    @Volatile private var services: Services? = null
    internal val photoSession: Services? get() = services?.takeIf { it.photos != null }
    internal val photoAccountId: String? get() = photoSession?.accountId

    override suspend fun login(username: String, password: CharArray): TwoFactorChallenge? = try {
        mutex.withLock {
            require(username.isNotBlank() && password.isNotEmpty())
            reset()
            frame = "auth-${UUID.randomUUID()}"
            val initPage = mapOf(
                "frame_id" to frame, "iframeId" to frame, "state" to frame, "language" to "en_US",
                "skVersion" to "7", "client_id" to CLIENT_ID, "redirect_uri" to ORIGIN,
                "response_type" to "code", "response_mode" to "web_message", "authVersion" to "latest",
            )
            auth("/authorize/signin", query = initPage, parseBody = false).requireSuccess()
            val remember = mapOf("isRememberMeEnabled" to "true")
            auth("/federate", "POST", mapOf("accountName" to username, "rememberMe" to true),
                remember, parseBody = false).requireSuccess()
            val srp = AppleSrp()
            val challenge = auth("/signin/init", "POST", mapOf(
                "a" to encode(srp.publicValue), "accountName" to username, "protocols" to listOf("s2k", "s2k_fo"),
            )).objectBody()
            val salt = decode(challenge.string("salt"))
            val rounds = challenge.number("iteration")
            if (rounds !in 1..1_000_000) invalidResponse()
            val key = try {
                AppleSrp.deriveKey(password, salt, rounds.toInt(), challenge.string("protocol"))
            } finally {
                password.fill('\u0000')
            }
            val proof = try {
                srp.prove(username, key, salt, decode(challenge.string("b")))
            } finally {
                key.fill(0)
            }
            val complete = auth("/signin/complete", "POST", mapOf(
                "accountName" to username, "m1" to encode(proof.m1), "m2" to encode(proof.m2),
                "c" to challenge.string("c"), "rememberMe" to true, "trustTokens" to emptyList<String>(),
            ), remember, parseBody = false)
            when (complete.status) {
                200 -> {
                    accountLogin()
                    null
                }
                409 -> authState().also { pending = Pending(it) }
                403 -> throw AppleFailure(FailureReason.SignInRejected, complete.status, ApplePhase.SignIn)
                412 -> throw AppleFailure(FailureReason.AccountConfirmation, complete.status, ApplePhase.SignIn)
                else -> complete.requireSuccess().let { invalidResponse() }
            }
        }
    } finally {
        password.fill('\u0000')
    }

    override suspend fun requestCode(phoneNumberId: String?) = mutex.withLock {
        val current = pending ?: error("Keine 2FA ausstehend")
        val challenge = current.challenge
        if (phoneNumberId == null) {
            require(challenge.supportsDevice)
            auth("/verify/trusteddevice/securitycode", "PUT", parseBody = false).requireSuccess()
        } else {
            require(challenge.phones.any { it.id == phoneNumberId })
            auth("/verify/phone", "PUT", phonePayload(phoneNumberId), parseBody = false).requireSuccess()
        }
        current.selectedPhone = phoneNumberId
        current.sent = true
    }

    override suspend fun verifyCode(code: CharArray) = try {
        mutex.withLock {
            val current = pending ?: error("Keine 2FA ausstehend")
            check(current.sent)
            require(code.size == 6 && code.all { it in '0'..'9' })
            val phone = current.selectedPhone
            val path = if (phone == null) "/verify/trusteddevice/securitycode" else "/verify/phone/securitycode"
            val payload = mutableMapOf<String, Any>("securityCode" to mapOf("code" to String(code)))
            if (phone != null) payload.putAll(phonePayload(phone))
            val reply = auth(path, "POST", payload)
            if (reply.status != 409 || reply.headers[SESSION_TOKEN].isNullOrBlank()) {
                if (reply.status == 400 && reply.hasServiceError("-21669")) {
                    throw AppleFailure(FailureReason.InvalidCode, reply.status, ApplePhase.Verification)
                }
                reply.requireSuccess()
            }
            auth("/2sv/trust", parseBody = false).requireSuccess()
            accountLogin()
            pending = null
        }
    } finally {
        code.fill('\u0000')
    }

    override suspend fun restore(): SessionState = mutex.withLock {
        if (services != null) return@withLock SessionState.Restored
        val saved = store.load() ?: return@withLock SessionState.SignedOut
        val blob = parseSession(saved)
        val serialized = blob?.get("cookies")?.takeIf(JsonElement::isJsonArray)?.asJsonArray
        val clientId = blob?.optionalString("clientId").orEmpty()
        if (blob?.optionalString("version") != "1" || clientId.isBlank() || serialized == null ||
            serialized.any { !it.isJsonPrimitive || !it.asJsonPrimitive.isString }
        ) {
            expire()
            return@withLock SessionState.ReauthenticationRequired
        }
        val savedCookies = serialized.map { it.asString }
        cookies.restore(savedCookies)
        lastSavedSession = StoredSession(1, savedCookies, clientId)
        try {
            acceptServices(request(endpoints.setup, "/validate", "POST").objectBody(), clientId)
            SessionState.Restored
        } catch (failure: AppleFailure) {
            if (failure.reason != FailureReason.Reauthenticate) throw failure
            expire()
            SessionState.ReauthenticationRequired
        }
    }

    override suspend fun logout() = mutex.withLock { reset() }

    internal suspend fun requestPhotoAccess() = withPhotoService { current ->
        val state = webAccessState(current)
        if (state.flag("isICDRSDisabled")) {
            if (!state.flag("isDeviceConsentedForPCS")) {
                val consent = request(endpoints.setup, "/enableDeviceConsentForPCS", "POST", query = current.parameters())
                    .objectBody()
                consent.requireWebAccess()
                throw AppleFailure(FailureReason.ApprovalRequired, phase = ApplePhase.Approval)
            }
            val pcs = request(endpoints.setup, "/requestPCS", "POST",
                mapOf("appName" to "photos", "derivedFromUserAction" to true), current.parameters()).objectBody()
            pcs.requireWebAccess()
            if (pcs.optionalString("status") != "success") {
                throw AppleFailure(FailureReason.ApprovalRequired, phase = ApplePhase.Approval)
            }
        }
        saveSession(current)
        photoAuthorized = true
    }

    internal suspend fun queryPhotos(query: Map<String, Any>): PhotoQuery = withPhotoService { current ->
        ensurePhotoAuthorization(current)
        val result = request(requireNotNull(current.photos), PHOTO_QUERY, "POST", query,
            current.parameters() + mapOf("remapEnums" to "true", "getCurrentSyncToken" to "true"),
            photos = true).objectBody()
        saveSession(current)
        PhotoQuery(current, result)
    }

    internal suspend fun checkPhotoAccess() = withPhotoService { ensurePhotoAuthorization(it) }

    private suspend fun ensurePhotoAuthorization(current: Services) {
        if (photoAuthorized) return
        val state = webAccessState(current)
        if (state.flag("isICDRSDisabled")) {
            throw AppleFailure(FailureReason.ApprovalRequired, phase = ApplePhase.Approval)
        }
        photoAuthorized = true
    }

    // The private-library upload is a reservation, a raw transfer, and a register request.
    internal suspend fun uploadJpeg(file: File, filename: String): UploadReceipt = withPhotoService { current ->
        val host = current.photoUploads ?: throw AppleFailure(FailureReason.UploadUnavailable, phase = ApplePhase.Upload)
        ensurePhotoAuthorization(current)
        val size = file.length()
        require(file.isFile && size in 1..MAX_JPEG_UPLOAD_BYTES)
        val key = UUID.randomUUID().toString()
        val params = current.parameters() + mapOf("remapEnums" to "true", "getCurrentSyncToken" to "true")
        val reservation = request(host, "/photosupload/createUploadUrl", "POST",
            mapOf("zoneName" to "PrimarySync", "assets" to mapOf(key to size)), params,
            phaseOverride = ApplePhase.Upload).objectBody()
        val rawUrl = reservation.child("uploadUrls")?.optionalString(key).orEmpty()
        val target = try {
            checkedUrl(rawUrl, content = true)
        } catch (_: AppleFailure) {
            throw AppleFailure(FailureReason.InvalidResponse, phase = ApplePhase.Upload)
        }
        val payload = object : RequestBody() {
            override fun contentType() = null
            override fun contentLength() = size
            override fun isOneShot() = true
            override fun writeTo(sink: BufferedSink) {
                file.source().use { sink.writeAll(it) }
            }
        }
        val transferred = network(ApplePhase.Upload) {
            uploadClient.newCall(Request.Builder().url(target).post(payload).build()).readResponse {
                it.toReply(it.isSuccessful, ApplePhase.Upload)
            }
        }
        if (transferred.status in setOf(401, 403, 421, 423)) {
            throw AppleFailure(FailureReason.UploadRejected, transferred.status, ApplePhase.Upload)
        }
        val receipt = transferred.objectBody().child("singleFile")?.takeUnless { it.size() == 0 }
            ?: throw AppleFailure(FailureReason.InvalidResponse, phase = ApplePhase.Upload)
        val now = ZonedDateTime.now()
        val registration = mapOf(
            "zoneName" to "PrimarySync",
            "files" to listOf(mapOf(
                "fileName" to filename,
                "lastModDate" to file.lastModified(),
                "timeZoneOffset" to -now.offset.totalSeconds / 60,
                "singleFileUploadRequest" to receipt,
            )),
            "localTimeZoneId" to now.zone.id,
            "importGroup" to key,
        )
        try {
            val reply = request(host, "/photosupload/putAsset", "POST", registration, params,
                phaseOverride = ApplePhase.Upload)
            reply.requireSuccess()
            val records = reply.json().takeIf(JsonElement::isJsonArray)?.asJsonArray
            val record = records?.singleOrNull()?.takeIf(JsonElement::isJsonObject)?.asJsonObject
                ?: throw AppleFailure(FailureReason.InvalidResponse, reply.status, ApplePhase.Upload)
            val status = record.child("response")?.optionalString("status")?.toIntOrNull()
            if (status != null && status >= 400 && status != 409) {
                // Use the per-file status even when the HTTP response itself succeeded.
                Reply(status, reply.headers, "", ApplePhase.Upload).requireSuccess()
            }
            if (record.optionalString("cplMaster").isBlank() || record.optionalString("cplAsset").isBlank()) {
                throw AppleFailure(FailureReason.InvalidResponse, status ?: reply.status, ApplePhase.Upload)
            }
            if (status == 409) UploadReceipt.AlreadyInLibrary else UploadReceipt.Accepted
        } catch (failure: AppleFailure) {
            if (failure.reason in setOf(FailureReason.Network, FailureReason.InvalidResponse) ||
                (failure.httpStatus ?: 0) >= 500
            ) {
                throw AppleFailure(FailureReason.UploadUnconfirmed, failure.httpStatus, ApplePhase.Upload)
            }
            throw failure
        }
    }

    internal suspend fun lookupMedia(session: Services, query: Map<String, Any>): JsonObject = withPhotoService(expectedSession = session) {
        if (!photoAuthorized) throw AppleFailure(FailureReason.ApprovalRequired, phase = ApplePhase.Approval)
        lookupPhotoRecords(session, query)
    }

    internal suspend fun lookupPhotoMetadata(session: Services, query: Map<String, Any>): JsonObject =
        withPhotoService(expectedSession = session) {
            ensurePhotoAuthorization(it)
            lookupPhotoRecords(it, query).also { saveSession(session) }
        }

    private suspend fun lookupPhotoRecords(session: Services, query: Map<String, Any>): JsonObject =
        request(requireNotNull(session.photos), PHOTO_LOOKUP, "POST", query,
            session.parameters() + ("remapEnums" to "true"), photos = true).objectBody()

    internal suspend fun updatePhoto(session: Services, mutation: Map<String, Any>): JsonObject = withPhotoService { current ->
        if (session !== current) throw AppleFailure(FailureReason.TrashRejected, phase = ApplePhase.Trash)
        if (!photoAuthorized) throw AppleFailure(FailureReason.ApprovalRequired, phase = ApplePhase.Approval)
        try {
            request(requireNotNull(current.photos), PHOTO_MODIFY, "POST", mutation,
                current.parameters() + ("remapEnums" to "true"), photos = true).objectBody()
        } catch (failure: AppleFailure) {
            if (failure.reason in setOf(FailureReason.Network, FailureReason.InvalidResponse) ||
                (failure.httpStatus ?: 0) >= 500
            ) {
                throw AppleFailure(FailureReason.TrashUnconfirmed, failure.httpStatus, ApplePhase.Trash)
            }
            throw failure
        }
    }

    private suspend fun <T> withPhotoService(
        expectedSession: Services? = null,
        action: suspend (Services) -> T,
    ): T = mutex.withLock {
        if (expectedSession != null && expectedSession !== services) {
            throw AppleFailure(FailureReason.Reauthenticate, phase = ApplePhase.Media)
        }
        try {
            action(requirePhotosService())
        } catch (failure: AppleFailure) {
            if (failure.reason == FailureReason.Reauthenticate) expire()
            if (failure.reason == FailureReason.ApprovalRequired) photoAuthorized = false
            throw failure
        }
    }

    internal class PhotoQuery(val session: Services, val json: JsonObject)

    internal suspend fun <T> readMedia(
        session: Services, url: String, read: (okhttp3.ResponseBody) -> T,
    ): T {
        if (session !== services) throw AppleFailure(FailureReason.Reauthenticate, phase = ApplePhase.Media)
        val request = Request.Builder().url(checkedUrl(url, content = true)).build()
        return network(ApplePhase.Media) {
            contentClient.newCall(request).readResponse { response ->
                when (response.code) {
                    200 -> read(response.body ?: invalidResponse())
                    401, 403, 404, 410 -> throw AppleFailure(FailureReason.InvalidResponse, response.code, ApplePhase.Media)
                    else -> Reply(response.code, response.headers, "", ApplePhase.Media).run {
                        requireSuccess()
                        invalidResponse()
                    }
                }
            }
        }
    }

    private fun Services.parameters() = mapOf(
        "dsid" to accountId,
        "clientId" to clientId,
        "clientBuildNumber" to "2534Project66",
        "clientMasteringNumber" to "2534B22",
    )

    private suspend fun webAccessState(current: Services): JsonObject =
        request(endpoints.setup, "/requestWebAccessState", "POST", query = current.parameters())
            .objectBody().also { it.requireWebAccess() }

    private fun JsonObject.requireWebAccess() {
        val allowed = get("isWebAccessAllowed") as? com.google.gson.JsonPrimitive
        if (allowed?.isBoolean == true && !allowed.asBoolean) {
            throw AppleFailure(FailureReason.WebAccess, phase = ApplePhase.Approval)
        }
    }

    private fun requirePhotosService(): Services {
        val current = services ?: throw AppleFailure(FailureReason.Reauthenticate)
        if (current.photos == null) throw AppleFailure(FailureReason.PhotoAccessDenied, phase = ApplePhase.Photos)
        return current
    }

    private fun acceptServices(account: JsonObject, clientId: String) {
        if (account.flag("hsaChallengeRequired")) throw AppleFailure(FailureReason.Reauthenticate)
        val id = account.fieldObject("dsInfo").string("dsid")
        val webservices = account.child("webservices")
        val photo = webservices?.child("ckdatabasews")?.optionalString("url")?.takeIf(String::isNotBlank)
        val uploads = webservices?.child("photosupload")?.optionalString("url")?.takeIf(String::isNotBlank)?.let {
            try {
                checkedUrl(it)
            } catch (_: AppleFailure) {
                null
            }
        }
        val current = Services(id, photo?.let { checkedUrl(it) }, clientId, uploads)
        saveSession(current)
        services = current
        photoAuthorized = false
    }

    private inline fun <T> network(phase: ApplePhase, read: () -> T): T = try {
        read()
    } catch (failure: AppleFailure) {
        throw failure
    } catch (_: IOException) {
        throw AppleFailure(FailureReason.Network, phase = phase)
    }

    private suspend fun accountLogin() {
        val sessionToken = authHeaders[SESSION_TOKEN] ?: invalidResponse()
        val account = request(endpoints.setup, "/accountLogin", "POST", mapOf(
            "accountCountryCode" to authHeaders[COUNTRY].orEmpty(),
            "dsWebAuthToken" to sessionToken, "extended_login" to true,
            "trustToken" to authHeaders[TRUST_TOKEN].orEmpty(),
        )).objectBody()
        acceptServices(account, UUID.randomUUID().toString())
        authHeaders.clear()
    }

    private suspend fun authState(): TwoFactorChallenge {
        val outer = auth("").objectBody()
        val state = outer.child("phoneNumberVerification") ?: outer
        val states = listOf(state, outer).distinct()
        val numbers = states.flatMap { entry ->
            (entry.get("trustedPhoneNumbers") as? com.google.gson.JsonArray)?.mapNotNull { it as? JsonObject }.orEmpty() +
                listOfNotNull(entry.child("trustedPhoneNumber"))
        }.map { phone ->
            val id = phone.number("id").takeIf { it in 1..Int.MAX_VALUE }?.toString() ?: invalidResponse()
            TrustedPhone(id, phone.optionalString("obfuscatedNumber").takeIf { it.isNotBlank() })
        }.distinctBy { it.id }
        return TwoFactorChallenge(states.none { it.flag("noTrustedDevices") }, numbers)
    }

    private fun phonePayload(id: String): Map<String, Any> =
        mapOf("phoneNumber" to mapOf("id" to id.toInt()), "mode" to "sms")

    private suspend fun auth(
        path: String, method: String = "GET", data: Any? = null,
        query: Map<String, String> = emptyMap(), parseBody: Boolean = true,
    ): Reply = request(endpoints.auth, path, method, data, query, true, parseBody).also { reply ->
        for (header in AUTH_STATE) reply.headers[header]?.takeIf { it.isNotBlank() }?.let { authHeaders[header] = it }
    }

    private suspend fun request(
        base: HttpUrl, path: String, method: String, data: Any? = null, query: Map<String, String> = emptyMap(),
        auth: Boolean = false, parseBody: Boolean = true, photos: Boolean = false, phaseOverride: ApplePhase? = null,
    ): Reply {
        val phase = phaseOverride ?: when {
            path == PHOTO_MODIFY -> ApplePhase.Trash
            photos -> ApplePhase.Photos
            path.startsWith("/verify/") -> ApplePhase.Verification
            path == "/2sv/trust" -> ApplePhase.Trust
            path == "/signin/complete" || path == "/accountLogin" -> ApplePhase.SignIn
            auth -> ApplePhase.Setup
            path == "/validate" -> ApplePhase.Restore
            else -> ApplePhase.Approval
        }
        val url = base.newBuilder()
        if (path.isNotEmpty()) url.encodedPath(base.encodedPath.trimEnd('/') + path)
        query.forEach { (key, value) -> url.addQueryParameter(key, value) }
        val origin = if (auth) "https://idmsa.apple.com" else ORIGIN
        val request = Request.Builder().url(url.build())
            .header("Accept", "application/json").header("User-Agent", USER_AGENT)
            .header("Origin", origin).header("Referer", "$origin/")
        if (auth) {
            mapOf(
                "X-Apple-Widget-Key" to CLIENT_ID, "X-Apple-OAuth-Client-Id" to CLIENT_ID,
                "X-Apple-OAuth-Client-Type" to "firstPartyAuth", "X-Apple-OAuth-Redirect-URI" to ORIGIN,
                "X-Apple-OAuth-Require-Grant-Code" to "true", "X-Apple-OAuth-Response-Mode" to "web_message",
                "X-Apple-OAuth-Response-Type" to "code", "X-Apple-OAuth-State" to frame, "X-Apple-Frame-Id" to frame,
                "X-Requested-With" to "XMLHttpRequest", "X-Apple-Mandate-Security-Upgrade" to "0",
                "X-Apple-I-Require-UE" to "true",
                "X-Apple-I-FD-Client-Info" to gson.toJson(mapOf("U" to USER_AGENT, "L" to "en-US",
                    "Z" to "GMT-05:00", "V" to "1.1", "F" to "")),
            ).forEach { (key, value) -> request.header(key, value) }
            for (key in listOf("scnt", "X-Apple-ID-Session-Id", "X-Apple-Auth-Attributes")) {
                authHeaders[key]?.let { request.header(key, it) }
            }
        }
        val body = if (method == "GET") null else {
            val payload = (data?.let(gson::toJson) ?: "").toRequestBody(if (photos) PHOTO_JSON else JSON)
            object : RequestBody() {
                override fun contentType() = payload.contentType()
                override fun contentLength() = payload.contentLength()
                override fun writeTo(sink: BufferedSink) = payload.writeTo(sink)
                override fun isOneShot() = true
            }
        }
        return network(phase) {
            api.newCall(request.method(method, body).build()).readResponse { response ->
                val readCodeError = auth && path.endsWith("/securitycode") && response.code == 400
                response.toReply((parseBody && response.isSuccessful) || readCodeError, phase)
            }
        }
    }

    private fun okhttp3.Response.toReply(parseBody: Boolean, phase: ApplePhase): Reply {
        val content = if (parseBody) {
            val source = body?.source() ?: invalidResponse()
            if (source.request(8L * 1024 * 1024 + 1)) invalidResponse()
            source.readUtf8()
        } else ""
        return Reply(code, headers, content, phase)
    }

    private fun Reply.hasServiceError(code: String): Boolean {
        val content = try {
            json() as? JsonObject ?: return false
        } catch (_: AppleFailure) {
            return false
        }
        val errors = content.get("serviceErrors")?.takeIf(JsonElement::isJsonArray)?.asJsonArray
        return content.optionalString("code") == code ||
            errors?.any { it.isJsonObject && it.asJsonObject.optionalString("code") == code } == true
    }

    private fun Reply.requireSuccess() {
        if (phase == ApplePhase.Upload && status in listOf(400, 409, 413, 415, 422)) {
            throw AppleFailure(FailureReason.UploadRejected, status, phase)
        }
        if (phase == ApplePhase.Trash && status in listOf(400, 409, 412)) {
            throw AppleFailure(FailureReason.TrashRejected, status, phase)
        }
        when (status) {
            in 200..299 -> Unit
            401, 421 -> throw AppleFailure(FailureReason.Reauthenticate, status, phase)
            423 -> throw AppleFailure(FailureReason.ApprovalRequired, status, phase)
            403 -> throw AppleFailure(
                if (phase in setOf(ApplePhase.Photos, ApplePhase.Approval, ApplePhase.Trash, ApplePhase.Upload)) FailureReason.PhotoAccessDenied
                else FailureReason.SignInRejected, status, phase,
            )
            429, in 500..599 -> throw AppleFailure(FailureReason.ServiceUnavailable, status, phase)
            else -> throw AppleFailure(FailureReason.InvalidResponse, status, phase)
        }
    }

    private fun Reply.objectBody(): JsonObject {
        requireSuccess()
        val json = json()
        return json.takeIf { it.isJsonObject }?.asJsonObject ?: invalidResponse()
    }

    private fun checkedUrl(value: String, content: Boolean = false): HttpUrl {
        val url = value.toHttpUrlOrNull() ?: invalidResponse()
        if (url.username.isNotEmpty() || url.password.isNotEmpty()) invalidResponse()
        if (endpoints.local && url.scheme == endpoints.setup.scheme && url.host == endpoints.setup.host && url.port == endpoints.setup.port) return url
        val knownHost = url.host.endsWith(".icloud.com") ||
            (content && (url.host.endsWith(".icloud-content.com") || url.host.endsWith(".cdn-apple.com")))
        if (!url.isHttps || url.port != 443 || !knownHost || url.fragment != null) invalidResponse()
        return url
    }

    private fun parseSession(saved: String): JsonObject? = try {
        gson.fromJson(saved, JsonObject::class.java)
    } catch (_: com.google.gson.JsonParseException) {
        null
    }

    private fun saveSession(current: Services) {
        val session = StoredSession(1, cookies.snapshot(), current.clientId)
        if (session == lastSavedSession) return
        store.save(gson.toJson(session))
        lastSavedSession = session
    }

    private fun expire() {
        try {
            store.save(gson.toJson(mapOf("version" to 1, "reauth" to true)))
        } finally {
            clearMemory()
        }
    }

    private fun reset() {
        try {
            store.clear()
        } finally {
            clearMemory()
        }
    }

    private fun clearMemory() {
        cookies.clear()
        authHeaders.clear()
        services = null
        lastSavedSession = null
        pending = null
        photoAuthorized = false
    }

    internal class Endpoints(val auth: HttpUrl, val setup: HttpUrl, val local: Boolean = false) {
        companion object {
            val production = Endpoints(
                "https://idmsa.apple.com/appleauth/auth".toHttpUrl(),
                "https://setup.icloud.com/setup/ws/1".toHttpUrl(),
            )
        }
    }

    private companion object {
        const val PHOTO_RECORDS = "/database/1/com.apple.photos.cloud/production/private/records"
        const val PHOTO_QUERY = "$PHOTO_RECORDS/query"
        const val PHOTO_MODIFY = "$PHOTO_RECORDS/modify"
        const val PHOTO_LOOKUP = "$PHOTO_RECORDS/lookup"
        const val ORIGIN = "https://www.icloud.com"
        const val CLIENT_ID = "d39ba9916b7251055b22c7f910e2ea796ee65e98b2ddecea8f5dde8d9d1a815d"
        const val SESSION_TOKEN = "X-Apple-Session-Token"
        const val COUNTRY = "X-Apple-ID-Account-Country"
        const val TRUST_TOKEN = "X-Apple-TwoSV-Trust-Token"
        const val USER_AGENT = "Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7) AppleWebKit/605.1.15 (KHTML, like Gecko) Version/18.3.1 Safari/605.1.15"
        val AUTH_STATE = listOf(SESSION_TOKEN, COUNTRY, TRUST_TOKEN, "scnt", "X-Apple-ID-Session-Id", "X-Apple-Auth-Attributes")
        val PHOTO_JSON = "text/plain".toMediaType()
        val JSON = "application/json".toMediaType()
        val gson: Gson = GsonBuilder().setStrictness(Strictness.STRICT).create()
        fun encode(bytes: ByteArray): String = Base64.getEncoder().encodeToString(bytes)
        fun decode(value: String): ByteArray = try {
            Base64.getDecoder().decode(value)
        } catch (_: IllegalArgumentException) {
            invalidResponse()
        }
        fun JsonObject.optionalString(name: String): String =
            get(name)?.takeIf { it.isJsonPrimitive }?.asString.orEmpty()
        fun JsonObject.string(name: String): String =
            optionalString(name).ifBlank { invalidResponse() }
        fun JsonObject.number(name: String): Long =
            string(name).toLongOrNull() ?: invalidResponse()
        fun JsonObject.child(name: String): JsonObject? = get(name) as? JsonObject
        fun JsonObject.flag(name: String): Boolean = (get(name) as? com.google.gson.JsonPrimitive)?.let {
            it.isBoolean && it.asBoolean
        } == true
        fun JsonObject.fieldObject(name: String): JsonObject =
            get(name)?.takeIf { it.isJsonObject }?.asJsonObject ?: invalidResponse()
        fun defaultTransport(): OkHttpClient = OkHttpClient.Builder().followRedirects(false)
            .retryOnConnectionFailure(false).callTimeout(45, TimeUnit.SECONDS).build()
    }
}

private class SessionCookies : CookieJar {
    private val cookies = mutableListOf<Cookie>()
    private var cachedSnapshot: List<String>? = null
    private var nextExpiry = Long.MAX_VALUE

    @Synchronized
    override fun saveFromResponse(url: HttpUrl, cookies: List<Cookie>) {
        val now = System.currentTimeMillis()
        for (cookie in cookies) {
            val index = this.cookies.indexOfFirst { it.name == cookie.name && it.domain == cookie.domain && it.path == cookie.path }
            val expired = cookie.expiresAt <= now
            if (index >= 0) {
                if (!expired && this.cookies[index] == cookie) continue
                this.cookies.removeAt(index)
            } else if (expired) continue
            if (!expired) this.cookies.add(cookie)
            cachedSnapshot = null
        }
    }

    @Synchronized
    override fun loadForRequest(url: HttpUrl): List<Cookie> =
        cookies.filter { it.expiresAt > System.currentTimeMillis() && it.matches(url) }

    @Synchronized
    fun snapshot(): List<String> {
        val now = System.currentTimeMillis()
        if (now < nextExpiry) cachedSnapshot?.let { return it }
        cookies.removeAll { it.expiresAt <= now }
        nextExpiry = cookies.minOfOrNull { it.expiresAt } ?: Long.MAX_VALUE
        return cookies.map { "https://${it.domain}\n$it" }.also { cachedSnapshot = it }
    }

    @Synchronized
    fun restore(serialized: List<String>) {
        clear()
        for (entry in serialized) {
            val parts = entry.split('\n', limit = 2)
            if (parts.size == 2) {
                val url = parts.first().toHttpUrlOrNull() ?: continue
                Cookie.parse(url, parts.last())?.let { saveFromResponse(url, listOf(it)) }
            }
        }
    }

    @Synchronized
    fun clear() {
        cookies.clear()
        cachedSnapshot = null
        nextExpiry = Long.MAX_VALUE
    }
}
