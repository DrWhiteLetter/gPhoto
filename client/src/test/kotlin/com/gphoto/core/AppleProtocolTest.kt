package com.gphoto.core

import com.google.gson.JsonParser
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.OutputStream
import java.nio.file.Files
import java.time.Instant
import java.time.ZoneOffset
import java.time.temporal.ChronoUnit
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.TimeUnit
import kotlin.test.*
import kotlinx.coroutines.*
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.mockwebserver.SocketPolicy
import okio.Buffer

class AppleProtocolTest {
    @Test
    fun `browse verifies the newest edge against capture dates and keeps the corrected rank order`() = runBlocking {
        MockWebServer().use { server ->
            val library = server.restoredLibrary()
            val dates = mapOf(
                "older" to Instant.parse("2025-03-01T00:00:00Z").toEpochMilli(),
                "recent" to Instant.parse("2026-12-01T00:00:00Z").toEpochMilli(),
            )
            server.enqueue(json("""{"isICDRSDisabled":false}"""))
            server.enqueue(server.records("older", "recent", dates = dates))
            server.enqueue(server.records("recent", "older", dates = dates))
            server.enqueue(server.records("older", dates = dates))

            val newest = library.browsePage(0, 1)
            assertEquals("recent", newest.photos.single().id)
            assertEquals("older", library.browsePage(assertNotNull(newest.nextCursor), 1).photos.single().id)

            server.recorded()
            val directions = List(3) {
                val query = JsonParser.parseString(server.recorded().body.readUtf8()).asJsonObject
                val direction = query["query"].asJsonObject["filterBy"].asJsonArray[0].asJsonObject
                direction["fieldValue"].asJsonObject["value"].asString
            }
            assertEquals(listOf("DESCENDING", "ASCENDING", "ASCENDING"), directions)
        }
    }

    @Test
    fun `browse starts at the newest rank and uses the same order for older pages and date jumps`() = runBlocking {
        MockWebServer().use { server ->
            val library = server.restoredLibrary()
            val older = Instant.parse("2025-03-01T00:00:00Z")
            val recent = Instant.parse("2026-12-01T00:00:00Z")
            val dates = mapOf("recent" to recent.toEpochMilli(), "older" to older.toEpochMilli())
            server.enqueue(json("""{"isICDRSDisabled":false}"""))
            server.enqueue(server.records("recent", dates = dates))
            server.enqueue(server.records("older", dates = dates))
            server.enqueue(distribution(dateDistribution(86_400_000, listOf(older to 1L, recent to 1L))))
            server.enqueue(server.records("recent", "older", dates = dates))

            val newest = library.browsePage(0, 1)
            assertEquals("recent", newest.photos.single().id)
            assertEquals("older", library.browsePage(assertNotNull(newest.nextCursor), 1).photos.single().id)
            val jump = assertNotNull(library.findBrowseDate(PhotoDateRange(older, older.plus(31, ChronoUnit.DAYS))))
            assertEquals("older", jump.firstMatch.id)
            assertEquals(0L, jump.startCursor)

            server.recorded()
            fun assertBrowseQuery(rank: Long) {
                val query = JsonParser.parseString(server.recorded().body.readUtf8()).asJsonObject
                val filters = query["query"].asJsonObject["filterBy"].asJsonArray
                assertEquals("DESCENDING", filters[0].asJsonObject["fieldValue"].asJsonObject["value"].asString)
                assertEquals(rank, filters[1].asJsonObject["fieldValue"].asJsonObject["value"].asLong)
            }
            assertBrowseQuery(0)
            assertBrowseQuery(1)
            assertTrue(server.recorded().requestUrl?.encodedPath.orEmpty().endsWith("/records/lookup"))
            assertBrowseQuery(0)
        }
    }

    @Test
    fun `thumbnail requests the tile dimensions and falls back to the existing rendition`() = runBlocking {
        MockWebServer().use { server ->
            val library = server.restoredLibrary()
            val template = server.url("/scaled").toString() + "?format=\${f}&edge=\${m}"
            val jpeg = byteArrayOf(0xff.toByte(), 0xd8.toByte(), 0xff.toByte(), 0xd9.toByte())
            server.enqueue(json("""{"isICDRSDisabled":false}"""))
            server.enqueue(server.records("alpha", thumbnailTemplate = template))
            server.enqueue(MockResponse().setBody(Buffer().write(jpeg)))
            server.enqueue(MockResponse().setBody("not an image"))
            server.enqueue(MockResponse().setBody("regular thumbnail"))
            val photo = library.page(0).photos.single()
            val sized = assertNotNull(library.thumbnail(photo, 96))
            assertTrue(sized.scaledToRequest)
            assertContentEquals(jpeg, sized.bytes)
            val fallback = assertNotNull(library.thumbnail(photo, 480))
            assertFalse(fallback.scaledToRequest)
            assertEquals("regular thumbnail", fallback.bytes.decodeToString())
            server.recorded()
            server.recorded()
            for (edge in listOf("96", "480")) {
                val request = server.recorded().requestUrl
                assertEquals("/scaled", request?.encodedPath)
                assertEquals(edge, request?.queryParameter("edge"))
                assertEquals("public.jpeg", request?.queryParameter("format"))
            }
            assertEquals("/alpha/thumb", server.recorded().requestUrl?.encodedPath)
        }
    }

    @Test
    fun `year overview and date jump share one distribution lookup and fetch the target page directly`() = runBlocking {
        MockWebServer().use { server ->
            val library = server.restoredLibrary()
            val olderBucket = Instant.parse("2017-01-01T00:00:00Z")
            val target = Instant.parse("2025-01-01T00:00:00Z")
            val range = PhotoDateRange(target, target.plus(31, ChronoUnit.DAYS))
            val field = dateDistribution(86_400_000, listOf(olderBucket to 80_000L, target to 65L))
            server.enqueue(json("""{"isICDRSDisabled":false}"""))
            server.enqueue(distribution(field))
            server.enqueue(server.records(
                "previous", "target", date = target.toEpochMilli(),
                dates = mapOf("previous" to target.minusSeconds(1).toEpochMilli()),
            ))

            assertEquals(PhotoYearSpan(2017, 2025), library.yearSpan(ZoneOffset.UTC))
            assertEquals(PhotoYearSpan(2017, 2025), library.yearSpan(ZoneOffset.UTC))
            val result = assertNotNull(library.findDate(range))
            assertEquals(79_999L, result.startCursor)
            assertEquals("target", result.firstMatch.id)
            server.recorded()
            val indexRequest = server.recorded()
            assertTrue(indexRequest.requestUrl?.encodedPath.orEmpty().endsWith("/records/lookup"))
            val lookup = JsonParser.parseString(indexRequest.body.readUtf8()).asJsonObject
            assertEquals(DATE_INDEX_RECORD, lookup["records"].asJsonArray[0].asJsonObject["recordName"].asString)
            val page = JsonParser.parseString(server.recorded().body.readUtf8()).asJsonObject
            assertEquals(79_999L, page["query"].asJsonObject["filterBy"].asJsonArray[1]
                .asJsonObject["fieldValue"].asJsonObject["value"].asLong)
            assertNull(server.takeRequest(50, TimeUnit.MILLISECONDS))

            library.invalidateDateIndex()
            server.enqueue(distribution(field))
            assertNotNull(library.yearSpan(ZoneOffset.UTC))
            assertTrue(server.recorded().requestUrl?.encodedPath.orEmpty().endsWith("/records/lookup"))
        }
    }

    @Test
    fun `a period starting inside a bucket is resolved within that bucket`() = runBlocking {
        MockWebServer().use { server ->
            val library = server.restoredLibrary()
            val bucket = Instant.parse("2025-01-01T00:00:00Z")
            val target = bucket.plus(9, ChronoUnit.HOURS)
            val rank = 270L
            val count = 700L
            val fields = dateDistribution(86_400_000, listOf(bucket to count))
            val pageRanks = ConcurrentLinkedQueue<Long>()
            fun dateAt(rank: Long) = bucket.plus(rank * 2, ChronoUnit.MINUTES).toEpochMilli()
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    if (request.path.orEmpty().startsWith("/setup/requestWebAccessState")) {
                        return json("""{"isICDRSDisabled":false}""")
                    }
                    if (request.requestUrl?.encodedPath.orEmpty().endsWith("/records/lookup")) return distribution(fields)
                    val body = JsonParser.parseString(request.body.readUtf8()).asJsonObject
                    val query = body["query"].asJsonObject
                    if (query["recordType"].asString == "HyperionIndexCountLookup") {
                        return MockResponse().setResponseCode(500)
                    }
                    val start = query["filterBy"].asJsonArray[1].asJsonObject["fieldValue"].asJsonObject["value"].asLong
                    val limit = body["resultsLimit"].asInt / 2
                    val ranks = start until minOf(start + limit, count)
                    if (body["desiredKeys"].asJsonArray.size() == 1) {
                        val records = ranks.joinToString(",") {
                            """{"recordType":"CPLAsset","fields":{"assetDate":{"value":${dateAt(it)}}}}"""
                        }
                        return json("""{"records":[$records]}""")
                    }
                    pageRanks += start
                    val ids = ranks.map { "photo-$it" }
                    val dates = ranks.associate { "photo-$it" to dateAt(it) }
                    return server.records(*ids.toTypedArray(), dates = dates)
                }
            }
            val result = assertNotNull(library.findDate(PhotoDateRange(target, target.plusSeconds(3_600))))
            assertEquals(rank, result.startCursor)
            assertEquals("photo-$rank", result.firstMatch.id)
            assertEquals(listOf(0L, rank), pageRanks.toList())
        }
    }

    @Test
    fun `a shifted distribution does not skip earlier matches`() = runBlocking {
        MockWebServer().use { server ->
            val library = server.restoredLibrary()
            val target = Instant.parse("2025-01-01T00:00:00Z")
            val earlier = target.minus(2, ChronoUnit.DAYS)
            val field = dateDistribution(86_400_000, listOf(earlier to 4L, target to 1L))
            server.enqueue(json("""{"isICDRSDisabled":false}"""))
            server.enqueue(distribution(field))
            server.enqueue(server.records("late", date = target.toEpochMilli()))
            server.enqueue(json("""{"records":[{"fields":{"itemCount":{"value":5}}}]}"""))
            fun asset(date: Instant) = json(
                """{"records":[{"recordType":"CPLAsset","fields":{"assetDate":{"value":${date.toEpochMilli()}}}}]}""",
            )
            server.enqueue(asset(earlier))
            server.enqueue(asset(target))
            server.enqueue(asset(target))
            server.enqueue(asset(target))
            server.enqueue(server.records("first", date = target.toEpochMilli()))

            val result = assertNotNull(library.findDate(PhotoDateRange(target, target.plusSeconds(3_600))))
            assertEquals(1L, result.startCursor)
            assertEquals("first", result.firstMatch.id)
        }
    }

    @Test
    fun `year navigation uses three metadata requests even for a large library`() = runBlocking {
        MockWebServer().use { server ->
            val library = server.restoredLibrary()
            server.enqueue(json("""{"isICDRSDisabled":false}"""))
            server.enqueue(distribution("invalid"))
            server.enqueue(json("""{"records":[{"fields":{"itemCount":{"value":80000}}}]}"""))
            fun asset(date: Long) = """{"recordType":"CPLAsset","fields":{"assetDate":{"value":$date}}}"""
            val newest = Instant.parse("2026-03-01T10:00:00Z").toEpochMilli()
            val oldest = Instant.parse("1999-02-01T10:00:00Z").toEpochMilli()
            server.enqueue(json("""{"records":[${asset(0)},${asset(newest)}]}"""))
            server.enqueue(json("""{"records":[${asset(oldest)},${asset(0)}]}"""))

            val span = assertNotNull(library.yearSpan(ZoneOffset.UTC))
            assertEquals((2026 downTo 1999).toList(), span.years.toList())
            server.recorded()
            assertTrue(server.recorded().requestUrl?.encodedPath.orEmpty().endsWith("/records/lookup"))
            val count = JsonParser.parseString(server.recorded().body.readUtf8()).asJsonObject
            assertEquals("HyperionIndexCountLookup", count["query"].asJsonObject["recordType"].asString)
            for (rank in listOf(0L, 79_992L)) {
                val body = JsonParser.parseString(server.recorded().body.readUtf8()).asJsonObject
                assertEquals(listOf("assetDate"), body["desiredKeys"].asJsonArray.map { it.asString })
                assertEquals(16, body["resultsLimit"].asInt)
                assertEquals(rank, body["query"].asJsonObject["filterBy"].asJsonArray[1]
                    .asJsonObject["fieldValue"].asJsonObject["value"].asLong)
            }
            assertNull(server.takeRequest(50, TimeUnit.MILLISECONDS))
        }
    }

    @Test
    fun `photo pages only persist the session when cookies change`() = runBlocking {
        MockWebServer().use { server ->
            val store = MemoryStore()
            val library = server.restoredLibrary(store)
            assertEquals(0, store.saves)
            server.enqueue(json("""{"isICDRSDisabled":false}"""))
            server.enqueue(server.records("alpha").addHeader("Set-Cookie", "fixture=alpha; Path=/"))
            server.enqueue(server.records("beta").addHeader("Set-Cookie", "fixture=alpha; Path=/"))
            server.enqueue(server.records("gamma"))
            server.enqueue(server.records("delta").addHeader("Set-Cookie", "fixture=; Max-Age=0; Path=/"))

            var cursor = 0L
            for (expectedWrites in listOf(1, 1, 1, 2)) {
                cursor = assertNotNull(library.page(cursor).nextCursor)
                assertEquals(expectedWrites, store.saves)
            }
            assertFalse(store.blob.orEmpty().contains("fixture=alpha"))
            server.recorded()
            assertNull(server.recorded().getHeader("Cookie"))
            repeat(3) { assertEquals("fixture=alpha", server.recorded().getHeader("Cookie")) }
        }
    }

    @Test
    fun `date jump requests only the matching full page in either index order`() = runBlocking {
        val base = Instant.parse("2000-01-01T00:00:00Z")
        val count = 4_096
        val targetDay = 3_823L
        val target = base.plus(targetDay, ChronoUnit.DAYS)
        val range = PhotoDateRange(target, target.plus(1, ChronoUnit.DAYS))
        for ((ascending, sparse) in listOf(true to false, false to false, true to true, false to true)) {
            MockWebServer().use { server ->
                val library = server.restoredLibrary()
                val expectedRank = if (ascending) targetDay else count - 1 - targetDay
                val fullPages = ConcurrentLinkedQueue<Long>()
                server.dispatcher = object : Dispatcher() {
                    override fun dispatch(request: RecordedRequest): MockResponse {
                        if (request.path.orEmpty().startsWith("/setup/requestWebAccessState")) {
                            return json("""{"isICDRSDisabled":false}""")
                        }
                        if (request.requestUrl?.encodedPath.orEmpty().endsWith("/records/lookup")) {
                            return json("""{"records":[]}""")
                        }
                        val body = JsonParser.parseString(request.body.readUtf8()).asJsonObject
                        val query = body["query"].asJsonObject
                        if (query["recordType"].asString == "HyperionIndexCountLookup") {
                            return json("""{"records":[{"fields":{"itemCount":{"value":$count}}}]}""")
                        }
                        val rank = query["filterBy"].asJsonArray[1].asJsonObject["fieldValue"].asJsonObject["value"].asLong
                        fun dateAt(index: Long): Long {
                            if (sparse && index in setOf(0L, count - 1L, 2_048L)) return 0
                            val day = if (ascending) index else count - 1 - index
                            return base.plus(day, ChronoUnit.DAYS).toEpochMilli()
                        }
                        if (body["desiredKeys"].asJsonArray.size() == 1) {
                            val end = minOf(count.toLong(), rank + body["resultsLimit"].asInt / 2)
                            val records = (rank until end).joinToString(",") { index ->
                                """{"recordType":"CPLAsset","fields":{"assetDate":{"value":${dateAt(index)}}}}"""
                            }
                            return json("""{"records":[$records]}""")
                        }
                        fullPages += rank
                        return server.records("target", date = dateAt(rank), screenshot = "target")
                    }
                }

                val result = assertNotNull(library.findDate(range))
                assertEquals(expectedRank, result.startCursor)
                assertEquals("target", result.firstMatch.id)
                assertEquals(target, result.firstMatch.metadata.capturedAt)
                assertTrue(result.firstMatch.metadata.isScreenshot)
                assertEquals(listOf(expectedRank), fullPages.toList())
                assertTrue(server.requestCount < 25, "Expected logarithmic rank probes")
            }
        }
    }

    @Test
    fun `date jump falls back to paging when the count query is unsupported`() = runBlocking {
        MockWebServer().use { server ->
            val library = server.restoredLibrary()
            val target = Instant.ofEpochMilli(1_700_000_000_000)
            server.enqueue(json("""{"isICDRSDisabled":false}"""))
            server.enqueue(json("""{"records":[]}"""))
            server.enqueue(json("""{"serverErrorCode":"BAD_REQUEST"}"""))
            server.enqueue(server.records("earlier", date = target.minusSeconds(1).toEpochMilli()))
            server.enqueue(server.records("target"))

            val result = assertNotNull(library.findDate(PhotoDateRange(target, target.plusSeconds(1))))
            assertEquals(1L, result.startCursor)
            assertEquals("target", result.firstMatch.id)
            assertFalse(result.firstMatch.metadata.isScreenshot)
        }
    }

    @Test
    fun `SMS sign in persists cookies and restarts then signs out`() = runBlocking {
        MockWebServer().use { server ->
            val store = MemoryStore()
            val account = server.client(store)
            server.challenge("""{"phoneNumberVerification":{"noTrustedDevices":true,"trustedPhoneNumber":{"id":7,"obfuscatedNumber":"••42"}}}""")
            server.enqueue(MockResponse().setResponseCode(204))
            server.enqueue(MockResponse().setResponseCode(409).setHeader("X-Apple-Session-Token", "synthetic-token"))
            server.enqueue(MockResponse().setResponseCode(204).setHeader("X-Apple-TwoSV-Trust-Token", "synthetic-trust"))
            server.enqueue(server.account().setHeader("Set-Cookie", "session=mock-value; Path=/"))
            val password = "test-password".toCharArray()
            val challenge = assertNotNull(account.login(TEST_ACCOUNT, password))
            assertTrue(password.all { it == '\u0000' })
            assertFalse(challenge.supportsDevice)
            assertEquals(listOf(TrustedPhone("7", "••42")), challenge.phones)
            account.requestCode("7")
            val code = "123456".toCharArray()
            account.verifyCode(code)
            assertTrue(code.all { it == '\u0000' })
            val requests = List(9) { server.recorded() }
            assertEquals(listOf(
                "/auth/authorize/signin", "/auth/federate", "/auth/signin/init", "/auth/signin/complete",
                "/auth", "/auth/verify/phone", "/auth/verify/phone/securitycode", "/auth/2sv/trust", "/setup/accountLogin",
            ), requests.map { it.requestUrl?.encodedPath })
            assertEquals("mock-auth-state", requests[2].getHeader("scnt"))
            val proof = requests[3].body.readUtf8()
            assertTrue(proof.contains("\"m1\""))
            assertFalse(proof.contains("test-password"))
            assertTrue(requests[5].body.readUtf8().contains("\"id\":7"))
            assertTrue(requests[8].body.readUtf8().contains("synthetic-trust"))
            assertFalse(store.blob.orEmpty().contains("synthetic-token"))
            assertFalse(store.blob.orEmpty().contains("123456"))

            val restarted = server.client(store)
            server.enqueue(server.account())
            assertEquals(SessionState.Restored, restarted.restore())
            assertEquals("session=mock-value", server.recorded().getHeader("Cookie"))
            restarted.logout()
            assertEquals(SessionState.SignedOut, server.client(store).restore())
            assertNull(store.blob)
        }
    }

    @Test
    fun `trusted device code rejection has a safe diagnostic and permits retry`() = runBlocking {
        MockWebServer().use { server ->
            val account = server.client()
            server.challenge("""{"noTrustedDevices":false}""")
            server.enqueue(MockResponse().setResponseCode(204))
            assertTrue(assertNotNull(account.login(TEST_ACCOUNT, "synthetic".toCharArray())).supportsDevice)
            account.requestCode()
            server.enqueue(MockResponse().setResponseCode(400)
                .setBody("""{"serviceErrors":[{"code":"-21669","message":"secret synthetic filename.png https://local.invalid"}]}"""))
            val rejected = assertFailsWith<AppleFailure> { account.verifyCode("123456".toCharArray()) }
            assertEquals(FailureReason.InvalidCode, rejected.reason)
            assertEquals(ApplePhase.Verification, rejected.phase)
            assertEquals(400, rejected.httpStatus)
            assertEquals("InvalidCode", rejected.message)
            server.finishLogin()
            account.verifyCode("123457".toCharArray())
            assertEquals(SessionState.Restored, account.restore())
            val requests = List(10) { server.recorded() }
            assertEquals(listOf("PUT", "POST", "POST"), requests.subList(5, 8).map { it.method })
            assertTrue(requests.subList(5, 8).all { it.path == "/auth/verify/trusteddevice/securitycode" })
        }
    }

    @Test
    fun `private pages advance by raw asset count and select separate renditions`() = runBlocking {
        MockWebServer().use { server ->
            val library = server.restoredLibrary()
            server.enqueue(json("""{"isICDRSDisabled":false}"""))
            server.enqueue(server.records("alpha", "beta"))
            server.enqueue(server.records("beta", "gamma", video = "gamma"))
            server.enqueue(json("""{"records":[]}"""))
            val first = library.page(0)
            val second = library.page(assertNotNull(first.nextCursor))
            val third = library.page(assertNotNull(second.nextCursor))
            val merged = LibraryPage().append(first).append(second).append(third)
            assertEquals(listOf("alpha", "beta", "gamma"), merged.photos.map(Photo::id))
            assertTrue(merged.photos.last().isVideo)
            assertNull(merged.nextCursor)
            assertEquals("/setup/requestWebAccessState", server.recorded().requestUrl?.encodedPath)
            for (rank in listOf(0, 2, 4)) {
                val query = server.recorded()
                assertEquals("/photos/database/1/com.apple.photos.cloud/production/private/records/query", query.requestUrl?.encodedPath)
                assertEquals("123", query.requestUrl?.queryParameter("dsid"))
                assertEquals("https://www.icloud.com", query.getHeader("Origin"))
                val request = JsonParser.parseString(query.body.readUtf8()).asJsonObject
                assertEquals("PrimarySync", request["zoneID"].asJsonObject["zoneName"].asString)
                val filters = request["query"].asJsonObject["filterBy"].asJsonArray
                assertEquals(rank, filters[1].asJsonObject["fieldValue"].asJsonObject["value"].asInt)
            }

            val photo = merged.photos.first()
            assertEquals("sample.jpg", photo.filename)
            assertEquals(java.time.Instant.ofEpochMilli(1_700_000_000_000), photo.metadata.capturedAt)
            assertEquals(4032, photo.metadata.width)
            assertEquals(3024, photo.metadata.height)
            assertEquals(8L, photo.metadata.bytes)
            server.enqueue(MockResponse().setBody("thumb"))
            assertContentEquals("thumb".encodeToByteArray(), library.preview(photo, PreviewSize.Thumbnail))
            server.enqueue(MockResponse().setBody("detail"))
            assertContentEquals("detail".encodeToByteArray(), library.preview(photo, PreviewSize.Detail))
            server.enqueue(MockResponse().setBody("original"))
            val bytes = ByteArrayOutputStream()
            library.download(photo, bytes)
            assertEquals("original", bytes.toString())
            listOf("/alpha/thumb", "/alpha/detail", "/alpha/original").forEach { path ->
                val request = server.recorded()
                assertEquals(path, request.path)
                assertNull(request.getHeader("Cookie"))
            }
        }
    }

    @Test
    fun `enabled web access permits the photo query even when the descriptor advertises PCS`() = runBlocking {
        MockWebServer().use { server ->
            val library = server.restoredLibrary(pcsRequired = true)
            server.enqueue(json("""{"isWebAccessAllowed":true}"""))
            server.enqueue(server.records("alpha"))
            assertEquals("alpha", library.page(0).photos.single().id)
            assertEquals("/setup/requestWebAccessState", server.recorded().requestUrl?.encodedPath)
            assertTrue(server.recorded().requestUrl?.encodedPath.orEmpty().endsWith("/private/records/query"))
        }
    }

    @Test
    fun `explicitly disabled web access stops both browsing and approval attempts`() = runBlocking {
        MockWebServer().use { server ->
            val library = server.restoredLibrary()
            val disabled = """{"isWebAccessAllowed":false,"isICDRSDisabled":true,"isDeviceConsentedForPCS":false}"""
            server.enqueue(json(disabled))
            assertEquals(FailureReason.WebAccess, assertFailsWith<AppleFailure> { library.page(0) }.reason)
            server.enqueue(json(disabled))
            assertEquals(FailureReason.WebAccess, assertFailsWith<AppleFailure> { library.requestPhotoAccess() }.reason)
            repeat(2) { assertEquals("/setup/requestWebAccessState", server.recorded().requestUrl?.encodedPath) }
            assertNull(server.takeRequest(50, TimeUnit.MILLISECONDS))
        }
    }

    @Test
    fun `missing device notification does not report disabled web access`() = runBlocking {
        MockWebServer().use { server ->
            val library = server.restoredLibrary()
            server.enqueue(json("""{"isWebAccessAllowed":true,"isICDRSDisabled":true,"isDeviceConsentedForPCS":false}"""))
            server.enqueue(json("""{"isWebAccessAllowed":true,"isDeviceConsentNotificationSent":false}"""))
            assertEquals(FailureReason.ApprovalRequired, assertFailsWith<AppleFailure> { library.requestPhotoAccess() }.reason)
            assertEquals("/setup/requestWebAccessState", server.recorded().requestUrl?.encodedPath)
            assertEquals("/setup/enableDeviceConsentForPCS", server.recorded().requestUrl?.encodedPath)
        }
    }

    @Test
    fun `ADP prompts only on user action and requires Apple approval before querying photos`() = runBlocking {
        MockWebServer().use { server ->
            val library = server.restoredLibrary()
            val pending = """{"isICDRSDisabled":true,"isDeviceConsentedForPCS":false}"""
            val approved = """{"isICDRSDisabled":true,"isDeviceConsentedForPCS":true}"""
            server.enqueue(json(pending))
            assertEquals(FailureReason.ApprovalRequired, assertFailsWith<AppleFailure> { library.page(0) }.reason)
            assertEquals("/setup/requestWebAccessState", server.recorded().requestUrl?.encodedPath)
            assertNull(server.takeRequest(50, TimeUnit.MILLISECONDS))
            server.enqueue(json(pending))
            server.enqueue(json("""{"isDeviceConsentNotificationSent":true}"""))
            assertEquals(FailureReason.ApprovalRequired, assertFailsWith<AppleFailure> { library.requestPhotoAccess() }.reason)
            assertEquals("/setup/requestWebAccessState", server.recorded().requestUrl?.encodedPath)
            assertEquals("/setup/enableDeviceConsentForPCS", server.recorded().requestUrl?.encodedPath)
            server.enqueue(json(approved))
            server.enqueue(json("""{"status":"success"}"""))
            library.requestPhotoAccess()
            assertEquals("/setup/requestWebAccessState", server.recorded().requestUrl?.encodedPath)
            val pcs = server.recorded()
            assertEquals("/setup/requestPCS", pcs.requestUrl?.encodedPath)
            assertEquals("""{"appName":"photos","derivedFromUserAction":true}""", pcs.body.readUtf8())
            server.enqueue(server.records("approved"))
            assertEquals("approved", library.page(0).photos.single().id)
        }
    }

    @Test
    fun `missing service, HTTP denial, service error and expired cookies have distinct outcomes`() = runBlocking {
        MockWebServer().use { server ->
            val missing = server.restoredLibrary(service = false)
            assertEquals(FailureReason.PhotoAccessDenied, assertFailsWith<AppleFailure> { missing.page(0) }.reason)
            assertNull(server.takeRequest(50, TimeUnit.MILLISECONDS))
            val store = MemoryStore()
            val library = server.restoredLibrary(store)
            server.enqueue(json("{}"))
            server.enqueue(MockResponse().setResponseCode(403).setBody("secret URL and filename"))
            val denied = assertFailsWith<AppleFailure> { library.page(0) }
            assertEquals(FailureReason.PhotoAccessDenied, denied.reason)
            assertEquals(403, denied.httpStatus)
            assertEquals("PhotoAccessDenied", denied.message)
            server.enqueue(MockResponse().setResponseCode(503))
            assertEquals(FailureReason.ServiceUnavailable, assertFailsWith<AppleFailure> { library.page(0) }.reason)
            server.enqueue(MockResponse().setResponseCode(421))
            assertEquals(FailureReason.Reauthenticate, assertFailsWith<AppleFailure> { library.page(0) }.reason)
            assertEquals(SessionState.ReauthenticationRequired, server.client(store).restore())
        }
    }

    @Test
    fun `a failed or cancelled HTTP transfer discards staging before creating a document`() = runBlocking {
        MockWebServer().use { server ->
            val library = server.restoredLibrary()
            server.enqueue(json("{}"))
            server.enqueue(server.records("alpha", bytes = 262144))
            val photo = library.page(0).photos.single()
            repeat(2) { server.recorded() }
            val staging = Files.createTempDirectory("gphoto-abort").toFile()
            try {
                val exporter = PhotoExporter(staging)
                server.enqueue(MockResponse().setBody("x".repeat(262144))
                    .setSocketPolicy(SocketPolicy.DISCONNECT_DURING_RESPONSE_BODY))
                assertFailsWith<AppleFailure> { exporter.export(library, photo) { error("Opened export target early") } }
                assertEquals("/alpha/original", server.recorded().path)
                assertTrue(staging.listFiles().orEmpty().isEmpty())

                server.enqueue(MockResponse().setBody("x".repeat(262144)).throttleBody(32 * 1024, 600, TimeUnit.MILLISECONDS))
                val job = launch { exporter.export(library, photo) { error("Opened export target early") } }
                assertEquals("/alpha/original", withContext(Dispatchers.IO) { server.recorded() }.path)
                withTimeout(5_000) {
                    while (staging.listFiles().orEmpty().none { it.length() > 0 }) delay(10)
                }
                job.cancelAndJoin()
                assertTrue(job.isCancelled)
                assertTrue(staging.listFiles().orEmpty().isEmpty())
            } finally {
                staging.deleteRecursively()
            }
        }
    }

    @Test
    fun `failed provider write removes the published partial document and verified export keeps it`() = runBlocking {
        MockWebServer().use { server ->
            val library = server.restoredLibrary()
            server.enqueue(json("{}"))
            server.enqueue(server.records("alpha"))
            val photo = library.page(0).photos.single()
            val root = Files.createTempDirectory("gphoto-target").toFile()
            try {
                val staging = File(root, "staging")
                val destination = File(root, "destination.jpg")
                val exporter = PhotoExporter(staging)
                server.enqueue(MockResponse().setBody("original"))
                assertFailsWith<IOException> {
                    exporter.export(library, photo) {
                        object : ExportTarget {
                            override fun open(): OutputStream = object : OutputStream() {
                                override fun write(value: Int) {
                                    destination.writeBytes(byteArrayOf(value.toByte()))
                                    throw IOException("fixture")
                                }
                            }
                            override fun remove() { assertTrue(destination.delete()) }
                        }
                    }
                }
                server.enqueue(MockResponse().setBody("original"))
                val writeFailure = IOException("provider write")
                val cleanupFailure = IOException("provider delete")
                val failure = assertFailsWith<IOException> {
                    exporter.export(library, photo) {
                        object : ExportTarget {
                            override fun open(): OutputStream = throw writeFailure
                            override fun remove(): Unit = throw cleanupFailure
                        }
                    }
                }
                assertEquals(writeFailure.message, failure.message)
                assertEquals(listOf(cleanupFailure), writeFailure.suppressed.toList())
                assertFalse(destination.exists())
                assertTrue(staging.listFiles().orEmpty().isEmpty())
                server.enqueue(MockResponse().setBody("original"))
                exporter.export(library, photo) {
                    object : ExportTarget {
                        override fun open() = destination.outputStream()
                        override fun remove() { fail("Unexpected rollback") }
                    }
                }
                assertEquals("original", destination.readText())
            } finally {
                root.deleteRecursively()
            }
        }
    }

    @Test
    fun `trash updates exactly the selected asset revision and requires explicit confirmation`() = runBlocking {
        MockWebServer().use { server ->
            val library = server.restoredLibrary()
            server.enqueue(json("{}"))
            server.enqueue(server.records("alpha", "beta"))
            val photos = library.page(0).photos
            repeat(2) { server.recorded() }
            val selected = photos.last()
            assertTrue(library.canMoveToTrash(selected))
            server.enqueue(json("""{"records":[{"recordType":"CPLAsset","recordName":"beta","fields":{"isDeleted":{"value":1}}}]}"""))
            library.moveToTrash(selected)

            val request = server.recorded()
            assertTrue(request.requestUrl?.encodedPath.orEmpty().endsWith("/production/private/records/modify"))
            assertEquals("POST", request.method)
            val payload = JsonParser.parseString(request.body.readUtf8()).asJsonObject
            assertTrue(payload["atomic"].asBoolean)
            assertEquals("PrimarySync", payload["zoneID"].asJsonObject["zoneName"].asString)
            val operation = payload["operations"].asJsonArray.single().asJsonObject
            assertEquals("update", operation["operationType"].asString)
            val record = operation["record"].asJsonObject
            assertEquals("beta", record["recordName"].asString)
            assertEquals("asset-beta-revision", record["recordChangeTag"].asString)
            val fields = record["fields"].asJsonObject
            assertEquals(setOf("isDeleted"), fields.keySet())
            assertEquals(1, fields["isDeleted"].asJsonObject["value"].asInt)
            assertNull(server.takeRequest(50, TimeUnit.MILLISECONDS))
        }
    }

    @Test
    fun `trash rejects stale revisions and does not replay an unconfirmed update`() = runBlocking {
        MockWebServer().use { server ->
            val library = server.restoredLibrary()
            server.enqueue(json("{}"))
            server.enqueue(server.records("alpha"))
            val photo = library.page(0).photos.single()
            repeat(2) { server.recorded() }

            server.enqueue(MockResponse().setResponseCode(409))
            val rejected = assertFailsWith<AppleFailure> { library.moveToTrash(photo) }
            assertEquals(FailureReason.TrashRejected, rejected.reason)
            assertEquals(409, rejected.httpStatus)
            assertEquals(ApplePhase.Trash, rejected.phase)
            server.recorded()

            server.enqueue(json("""{"records":[{"recordType":"CPLAsset","recordName":"other","fields":{"isDeleted":{"value":1}}}]}"""))
            val unconfirmed = assertFailsWith<AppleFailure> { library.moveToTrash(photo) }
            assertEquals(FailureReason.TrashUnconfirmed, unconfirmed.reason)
            server.recorded()

            server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST))
            val interrupted = assertFailsWith<AppleFailure> { library.moveToTrash(photo) }
            assertEquals(FailureReason.TrashUnconfirmed, interrupted.reason)
            assertTrue(server.recorded().requestUrl?.encodedPath.orEmpty().endsWith("/records/modify"))
            assertNull(server.takeRequest(100, TimeUnit.MILLISECONDS))
        }
    }

    @Test
    fun `an asset without a revision cannot be moved to trash`() = runBlocking {
        MockWebServer().use { server ->
            val library = server.restoredLibrary()
            server.enqueue(json("{}"))
            server.enqueue(server.records("alpha", revision = false))
            val photo = library.page(0).photos.single()
            repeat(2) { server.recorded() }
            assertFalse(library.canMoveToTrash(photo))
            assertEquals(FailureReason.TrashRejected, assertFailsWith<AppleFailure> { library.moveToTrash(photo) }.reason)
            assertNull(server.takeRequest(50, TimeUnit.MILLISECONDS))
        }
    }

    @Test
    fun `expired thumbnails renew both exact records and reuse the refreshed link`() = runBlocking {
        MockWebServer().use { server ->
            val library = server.restoredLibrary()
            server.enqueue(json("{}"))
            server.enqueue(server.records("alpha"))
            val photo = library.page(0).photos.single()
            repeat(2) { server.recorded() }
            server.enqueue(MockResponse().setResponseCode(403))
            server.enqueue(MockResponse().setResponseCode(403))
            server.enqueue(server.records("alpha", mediaSuffix = "-fresh"))
            server.enqueue(json("new-thumbnail"))
            server.enqueue(json("reused-thumbnail"))

            assertContentEquals("new-thumbnail".encodeToByteArray(), library.preview(photo, PreviewSize.Thumbnail))
            assertContentEquals("reused-thumbnail".encodeToByteArray(), library.preview(photo, PreviewSize.Thumbnail))
            assertEquals("/alpha/thumb", server.recorded().path)
            assertEquals("/alpha/detail", server.recorded().path)
            val lookup = server.recorded()
            assertTrue(lookup.requestUrl?.encodedPath.orEmpty().endsWith("/production/private/records/lookup"))
            val records = JsonParser.parseString(lookup.body.readUtf8()).asJsonObject["records"].asJsonArray
            assertEquals(listOf("alpha", "m-alpha"), records.map { it.asJsonObject["recordName"].asString })
            repeat(2) { assertEquals("/alpha-fresh/thumb", server.recorded().path) }
        }
    }

    @Test
    fun `link lookup invalidates stale photo approval or an expired session`() = runBlocking {
        for ((status, reason) in listOf(423 to FailureReason.ApprovalRequired, 421 to FailureReason.Reauthenticate)) {
            MockWebServer().use { server ->
                val store = MemoryStore()
                val library = server.restoredLibrary(store)
                server.enqueue(json("{}"))
                server.enqueue(server.records("alpha"))
                val photo = library.page(0).photos.single()
                repeat(2) { server.recorded() }
                repeat(2) { server.enqueue(MockResponse().setResponseCode(403)) }
                server.enqueue(MockResponse().setResponseCode(status))
                assertEquals(reason, assertFailsWith<AppleFailure> { library.preview(photo, PreviewSize.Thumbnail) }.reason)
                repeat(3) { server.recorded() }
                if (reason == FailureReason.ApprovalRequired) {
                    server.enqueue(json("{}"))
                    server.enqueue(server.records("beta"))
                    assertEquals("beta", library.page(30).photos.single().id)
                    assertTrue(server.recorded().requestUrl?.encodedPath.orEmpty().endsWith("/requestWebAccessState"))
                    server.recorded()
                } else {
                    assertEquals(SessionState.ReauthenticationRequired, server.client(store).restore())
                }
            }
        }
    }

    @Test
    fun `a pending photo page does not block CDN previews`() = runBlocking {
        MockWebServer().use { server ->
            val library = server.restoredLibrary()
            server.enqueue(json("{}"))
            server.enqueue(server.records("alpha"))
            val photo = library.page(0).photos.single()
            repeat(2) { server.recorded() }
            server.enqueue(server.records("beta").setBodyDelay(4, TimeUnit.SECONDS))
            val nextPage = async { library.page(30) }
            try {
                assertTrue(withContext(Dispatchers.IO) { server.recorded() }
                    .requestUrl?.encodedPath.orEmpty().endsWith("/records/query"))
                server.enqueue(json("thumbnail"))
                assertContentEquals("thumbnail".encodeToByteArray(), withTimeout(3_000) {
                    library.preview(photo, PreviewSize.Thumbnail)
                })
            } finally {
                nextPage.cancelAndJoin()
            }
        }
    }

    @Test
    fun `video uses a small clip for a poster and the medium rendition for playback`() = runBlocking {
        MockWebServer().use { server ->
            val library = server.restoredLibrary()
            server.enqueue(json("{}"))
            server.enqueue(server.records("clip", video = "clip", includeVideoRenditions = true))
            val video = library.page(0).photos.single()
            repeat(2) { server.recorded() }
            assertTrue(video.isVideo)
            assertNull(library.preview(video, PreviewSize.Thumbnail))
            server.enqueue(json("tiny"))
            server.enqueue(json("medium"))
            val poster = ByteArrayOutputStream()
            val playback = ByteArrayOutputStream()
            assertTrue(library.video(video, VideoPurpose.Poster, poster))
            assertTrue(library.video(video, VideoPurpose.Playback, playback))
            assertEquals("tiny", poster.toString())
            assertEquals("medium", playback.toString())
            assertEquals("/clip/video-small", server.recorded().path)
            assertEquals("/clip/video-medium", server.recorded().path)
        }
    }

    @Test
    fun `video with unknown size enforces the limit before writing an oversized transfer`() = runBlocking {
        MockWebServer().use { server ->
            val library = server.restoredLibrary()
            server.enqueue(json("{}"))
            server.enqueue(server.records("clip", video = "clip", includeVideoRenditions = true))
            val video = library.page(0).photos.single()
            repeat(2) { server.recorded() }
            server.enqueue(MockResponse().setHeader("Content-Length", VideoPurpose.Poster.byteLimit + 1))
            val poster = ByteArrayOutputStream()
            assertFailsWith<VideoLimitExceeded> { library.video(video, VideoPurpose.Poster, poster) }
            assertEquals(0, poster.size())
            assertEquals("/clip/video-small", server.recorded().path)
        }
    }

    @Test
    fun `JPEG upload reserves bytes streams without cookies and registers accepted and duplicate files`() = runBlocking {
        for ((status, expected) in listOf(200 to UploadReceipt.Accepted, 409 to UploadReceipt.AlreadyInLibrary, 503 to null)) {
            MockWebServer().use { server ->
                val library = server.restoredLibrary(uploads = true)
                val file = Files.createTempFile("gphoto-upload-test", ".jpg").toFile()
                try {
                    val bytes = byteArrayOf(-1, -40, 0, 7, -1, -39)
                    file.writeBytes(bytes)
                    server.enqueue(json("{}"))
                    val upload = async {
                        try {
                            Result.success(library.uploadJpeg(file, "test.jpg"))
                        } catch (failure: AppleFailure) {
                            Result.failure(failure)
                        }
                    }
                    assertTrue(withContext(Dispatchers.IO) { server.recorded() }.path.orEmpty().startsWith("/setup/requestWebAccessState"))
                    val reservation = withContext(Dispatchers.IO) { server.recorded() }
                    assertEquals("/upload/photosupload/createUploadUrl", reservation.requestUrl?.encodedPath)
                    val request = JsonParser.parseString(reservation.body.readUtf8()).asJsonObject
                    assertEquals("PrimarySync", request["zoneName"].asString)
                    val asset = request["assets"].asJsonObject.entrySet().single()
                    assertEquals(bytes.size, asset.value.asInt)
                    server.enqueue(json("""{"uploadUrls":{"${asset.key}":"${server.url("/transfer?token=placeholder")}"}}"""))
                    val sent = withContext(Dispatchers.IO) { server.recorded() }
                    assertEquals("POST", sent.method)
                    assertEquals("/transfer", sent.requestUrl?.encodedPath)
                    assertEquals("mock_upload_session=fixture", reservation.getHeader("Cookie"))
                    assertNull(sent.getHeader("Cookie"))
                    assertNull(sent.getHeader("Origin"))
                    assertContentEquals(bytes, sent.body.readByteArray())
                    server.enqueue(json("""{"singleFile":{"receipt":"placeholder","size":${bytes.size}}}"""))
                    val register = withContext(Dispatchers.IO) { server.recorded() }
                    assertEquals("/upload/photosupload/putAsset", register.requestUrl?.encodedPath)
                    val commit = JsonParser.parseString(register.body.readUtf8()).asJsonObject
                    assertEquals(asset.key, commit["importGroup"].asString)
                    assertEquals("PrimarySync", commit["zoneName"].asString)
                    val entry = commit["files"].asJsonArray.single().asJsonObject
                    assertEquals("test.jpg", entry["fileName"].asString)
                    assertEquals("placeholder", entry["singleFileUploadRequest"].asJsonObject["receipt"].asString)
                    server.enqueue(json("""[{"cplMaster":"master","cplAsset":"asset","response":{"status":$status}}]"""))
                    val outcome = upload.await()
                    if (expected != null) {
                        assertEquals(expected, outcome.getOrThrow())
                    } else {
                        val failure = assertIs<AppleFailure>(outcome.exceptionOrNull())
                        assertEquals(FailureReason.UploadUnconfirmed, failure.reason)
                        assertEquals(503, failure.httpStatus)
                        assertNull(server.takeRequest(50, TimeUnit.MILLISECONDS))
                    }
                } finally {
                    file.delete()
                }
            }
        }
    }

    @Test
    fun `upload rejects an untrusted reservation and does not transmit the file`() = runBlocking {
        MockWebServer().use { server ->
            val library = server.restoredLibrary(uploads = true)
            val file = Files.createTempFile("gphoto-upload-test", ".jpg").toFile()
            try {
                file.writeText("fixture")
                server.enqueue(json("{}"))
                val upload = async {
                    assertFailsWith<AppleFailure> { library.uploadJpeg(file, "test.jpg") }
                }
                withContext(Dispatchers.IO) { server.recorded() }
                val request = withContext(Dispatchers.IO) { server.recorded() }
                val key = JsonParser.parseString(request.body.readUtf8()).asJsonObject["assets"].asJsonObject.keySet().single()
                server.enqueue(json("""{"uploadUrls":{"$key":"https://example.invalid/path?secret=fixture"}}"""))
                val failure = upload.await()
                assertEquals(FailureReason.InvalidResponse, failure.reason)
                assertEquals(ApplePhase.Upload, failure.phase)
                assertFalse(failure.message.orEmpty().contains("fixture"))
                assertNull(server.takeRequest(100, TimeUnit.MILLISECONDS))
            } finally {
                file.delete()
            }
        }
    }

    @Test
    fun `upload availability and web approval are required before reservation`() = runBlocking {
        val file = Files.createTempFile("gphoto-upload-test", ".jpg").toFile()
        try {
            file.writeText("fixture")
            MockWebServer().use { server ->
                val library = server.restoredLibrary()
                assertEquals(FailureReason.UploadUnavailable,
                    assertFailsWith<AppleFailure> { library.uploadJpeg(file, "test.jpg") }.reason)
                assertNull(server.takeRequest(50, TimeUnit.MILLISECONDS))
            }
            MockWebServer().use { server ->
                val library = server.restoredLibrary(uploads = true)
                server.enqueue(json("""{"isICDRSDisabled":true}"""))
                assertEquals(FailureReason.ApprovalRequired,
                    assertFailsWith<AppleFailure> { library.uploadJpeg(file, "test.jpg") }.reason)
                assertTrue(server.recorded().path.orEmpty().startsWith("/setup/requestWebAccessState"))
                assertNull(server.takeRequest(50, TimeUnit.MILLISECONDS))
            }
        } finally {
            file.delete()
        }
    }

    private fun MockWebServer.client(store: MemoryStore = MemoryStore()) =
        AppleClient(store, AppleClient.Endpoints(url("/auth"), url("/setup"), true),
            OkHttpClient.Builder().callTimeout(5, TimeUnit.SECONDS).build())

    private suspend fun MockWebServer.restoredLibrary(
        store: MemoryStore = MemoryStore(), service: Boolean = true, pcsRequired: Boolean = false, uploads: Boolean = false,
    ): ApplePhotoLibrary {
        val client = client(store)
        store.blob = """{"version":1,"clientId":"mock","cookies":[]}"""
        enqueue(account(service, pcsRequired, uploads))
        assertEquals(SessionState.Restored, client.restore())
        recorded()
        return ApplePhotoLibrary(client)
    }

    private fun MockWebServer.account(service: Boolean = true, pcsRequired: Boolean = false, uploads: Boolean = false): MockResponse {
        val services = listOfNotNull(
            if (service) """"ckdatabasews":{"url":"${url("/photos")}","pcsRequired":$pcsRequired}""" else null,
            if (uploads) """"photosupload":{"url":"${url("/upload")}"}""" else null,
        ).joinToString(",")
        return json("""{"dsInfo":{"dsid":"123"},"webservices":{$services}}""").apply {
            if (uploads) addHeader("Set-Cookie", "mock_upload_session=fixture; Path=/")
        }
    }

    private fun MockWebServer.challenge(state: String) {
        enqueue(MockResponse().setHeader("scnt", "mock-auth-state"))
        enqueue(MockResponse())
        enqueue(json("""{"iteration":100,"salt":"dGVzdA==","protocol":"s2k","b":"Ag==","c":"mock"}"""))
        enqueue(MockResponse().setResponseCode(409))
        enqueue(json(state))
    }

    private fun MockWebServer.finishLogin() {
        enqueue(MockResponse().setResponseCode(204).setHeader("X-Apple-Session-Token", "fixture-token"))
        enqueue(MockResponse().setResponseCode(204))
        enqueue(account())
    }

    private fun MockWebServer.records(vararg ids: String, video: String? = null, bytes: Int = 8, revision: Boolean = true,
        mediaSuffix: String = "", includeVideoRenditions: Boolean = false,
        date: Long = 1_700_000_000_000, screenshot: String? = null, dates: Map<String, Long> = emptyMap(),
        thumbnailTemplate: String? = null,
    ): MockResponse {
        val entries = ids.joinToString(",") { id ->
            val type = if (id == video) "public.mpeg-4" else "public.jpeg"
            val changeTag = if (revision) """"recordChangeTag":"asset-$id-revision",""" else ""
            val subtype = if (id == screenshot) ""","assetSubtypeV2":{"value":3}""" else ""
            val plugin = thumbnailTemplate?.let {
                ""","pluginFields":{"dynamic_resJPEGThumbResScaledTemplate":{"value":"$it"}}"""
            }.orEmpty()
            val previewFields = if (includeVideoRenditions) """
                "resVidSmallRes":{"value":{"downloadURL":"${url("/$id/video-small")}"}},
                "resVidMedRes":{"value":{"downloadURL":"${url("/$id/video-medium")}","size":6}},
            """.trimIndent() else """
                "resJPEGThumbRes":{"value":{"downloadURL":"${url("/$id$mediaSuffix/thumb")}"}},
                "resJPEGMedRes":{"value":{"downloadURL":"${url("/$id$mediaSuffix/detail")}"}},
            """.trimIndent()
            """
            {"recordType":"CPLAsset","recordName":"$id",${changeTag}"fields":{"masterRef":{"value":{"recordName":"m-$id"}},"assetDate":{"value":${dates[id] ?: date}}$subtype}$plugin},
            {"recordType":"CPLMaster","recordName":"m-$id","fields":{
                "filenameEnc":{"value":"c2FtcGxlLmpwZw=="},"resOriginalFileType":{"value":"$type"},
                "resOriginalWidth":{"value":4032},"resOriginalHeight":{"value":3024},
                $previewFields
                "resOriginalRes":{"value":{"downloadURL":"${url("/$id/original")}","size":$bytes}}
            }}""".trimIndent()
        }
        return json("""{"records":[$entries]}""")
    }

    private fun json(body: String) = MockResponse().setHeader("Content-Type", "application/json").setBody(body)
    private fun distribution(value: String) = json(
        """{"records":[{"recordName":"$DATE_INDEX_RECORD","recordType":"CPLLibraryInfo","fields":{"cplAssetDistribution":{"value":"$value"}}}]}""",
    )
    private fun MockWebServer.recorded() = requireNotNull(takeRequest(2, TimeUnit.SECONDS))

    private class MemoryStore : SessionStore {
        var blob: String? = null
        var saves = 0
            private set
        override fun load() = blob
        override fun save(session: String) {
            blob = session
            saves++
        }
        override fun clear() { blob = null }
    }

    private companion object {
        const val DATE_INDEX_RECORD = "PrimarySync-0000-CI-CPLAssetByAssetDateWithoutHiddenOrDeleted"
        const val TEST_ACCOUNT = "test@example.invalid"
    }
}
