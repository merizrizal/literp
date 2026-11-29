package com.literp.verticle

import com.literp.common.ErrorCodes
import com.literp.repository.LocationRepository
import com.literp.repository.ProductRepository
import com.literp.test.HttpResult
import com.literp.test.HttpTestSupport
import com.literp.test.SecurityTestFixture
import com.literp.test.TestDatabase
import io.vertx.core.Vertx
import io.vertx.core.json.JsonObject
import io.vertx.rxjava3.sqlclient.Pool
import io.vertx.rxjava3.sqlclient.Tuple
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import java.math.BigDecimal
import java.time.Instant
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import io.vertx.rxjava3.core.Vertx as RxVertx

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class AuthenticationHttpIntegrationTest {
    private lateinit var coreVertx: Vertx
    private lateinit var rxVertx: RxVertx
    private lateinit var deploymentId: String
    private lateinit var pool: Pool
    private lateinit var locationRepository: LocationRepository
    private lateinit var productRepository: ProductRepository
    private lateinit var http: HttpTestSupport
    private lateinit var securityFixture: SecurityTestFixture

    @BeforeAll
    fun setUp() {
        coreVertx = Vertx.vertx()
        rxVertx = RxVertx.newInstance(coreVertx)
        pool = TestDatabase.createPool(rxVertx)
        TestDatabase.assumeAvailable(pool)
        locationRepository = LocationRepository(pool)
        productRepository = ProductRepository(pool)
        securityFixture = SecurityTestFixture(coreVertx)
        deploymentId = coreVertx.deployVerticle(HttpServerVerticle(rxVertx, securityFixture.securityHandler))
            .toCompletionStage()
            .toCompletableFuture()
            .get()
        http = HttpTestSupport("http://127.0.0.1:8010")
    }

    @AfterAll
    fun tearDown() {
        if (::deploymentId.isInitialized && ::coreVertx.isInitialized) {
            coreVertx.undeploy(deploymentId)
                .toCompletionStage()
                .toCompletableFuture()
                .get()
        }
        if (::securityFixture.isInitialized) {
            securityFixture.close()
        }
        if (::pool.isInitialized) {
            pool.rxClose().blockingAwait()
        }
        if (::coreVertx.isInitialized) {
            coreVertx.close().toCompletionStage().toCompletableFuture().get()
        }
    }

    @Test
    fun publicExceptionsAreGetOnlyAndOperationalRoutesRequireEligibleIdentity() {
        val root = http.request("GET", "/")
        assertEquals(200, root.status)
        assertTrue(requireNotNull(root.json).getBoolean("success"))

        val live = http.request("GET", "/health/live")
        assertEquals(200, live.status)
        assertEquals("UP", requireNotNull(live.json).getString("status"))

        val postLive = http.request("POST", "/health/live")
        assertEquals(401, postLive.status)
        HttpTestSupport.assertErrorEnvelope(requireNotNull(postLive.json), 401, ErrorCodes.UNAUTHENTICATED)

        val anonymousMetrics = http.request("GET", "/metrics", headers = mapOf("X-Request-ID" to "auth-request"))
        assertEquals(401, anonymousMetrics.status)
        HttpTestSupport.assertErrorEnvelope(requireNotNull(anonymousMetrics.json), 401, ErrorCodes.UNAUTHENTICATED)
        assertEquals("Bearer", anonymousMetrics.header("WWW-Authenticate"))
        assertEquals("auth-request", anonymousMetrics.header("X-Request-ID"))

        val ineligibleMetrics = http.request(
            "GET",
            "/metrics",
            headers = securityFixture.authorization(
                capabilities = setOf("operations.read"),
                operator = false,
                principalKind = "human"
            )
        )
        assertEquals(403, ineligibleMetrics.status)
        HttpTestSupport.assertErrorEnvelope(requireNotNull(ineligibleMetrics.json), 403, ErrorCodes.FORBIDDEN)

        val serviceMetrics = http.request(
            "GET",
            "/metrics",
            headers = securityFixture.authorization(
                capabilities = setOf("operations.read"),
                operator = false,
                principalKind = "service"
            )
        )
        assertEquals(200, serviceMetrics.status)
        assertNotNull(serviceMetrics.json?.getNumber("requestCount"))
    }

    @Test
    fun everyRegisteredBusinessOperationRejectsAnonymousRequests() {
        val routeRequests = listOf(
            Request("GET", "/api/v1/uom"),
            Request("POST", "/api/v1/uom"),
            Request("GET", "/api/v1/uom/${UUID.randomUUID()}"),
            Request("PUT", "/api/v1/uom/${UUID.randomUUID()}"),
            Request("DELETE", "/api/v1/uom/${UUID.randomUUID()}"),
            Request("GET", "/api/v1/products"),
            Request("POST", "/api/v1/products"),
            Request("GET", "/api/v1/products/${UUID.randomUUID()}"),
            Request("PUT", "/api/v1/products/${UUID.randomUUID()}"),
            Request("DELETE", "/api/v1/products/${UUID.randomUUID()}"),
            Request("GET", "/api/v1/products/${UUID.randomUUID()}/variants"),
            Request("POST", "/api/v1/products/${UUID.randomUUID()}/variants"),
            Request("GET", "/api/v1/products/${UUID.randomUUID()}/variants/${UUID.randomUUID()}"),
            Request("PUT", "/api/v1/products/${UUID.randomUUID()}/variants/${UUID.randomUUID()}"),
            Request("DELETE", "/api/v1/products/${UUID.randomUUID()}/variants/${UUID.randomUUID()}"),
            Request("GET", "/api/v1/locations"),
            Request("POST", "/api/v1/locations"),
            Request("GET", "/api/v1/locations/${UUID.randomUUID()}"),
            Request("GET", "/api/v1/locations/by-code/TEST-CODE"),
            Request("PUT", "/api/v1/locations/${UUID.randomUUID()}"),
            Request("DELETE", "/api/v1/locations/${UUID.randomUUID()}"),
            Request("GET", "/api/v1/orders"),
            Request("POST", "/api/v1/orders"),
            Request("GET", "/api/v1/orders/${UUID.randomUUID()}"),
            Request("GET", "/api/v1/stock/current?productId=${UUID.randomUUID()}&locationId=${securityFixture.locationId}"),
            Request("GET", "/api/v1/stock/available?productId=${UUID.randomUUID()}&locationId=${securityFixture.locationId}"),
            Request("POST", "/api/v1/orders/${UUID.randomUUID()}/lines"),
            Request("POST", "/api/v1/orders/${UUID.randomUUID()}/confirm"),
            Request("POST", "/api/v1/orders/${UUID.randomUUID()}/payments"),
            Request("POST", "/api/v1/orders/${UUID.randomUUID()}/fulfill"),
            Request("POST", "/api/v1/orders/${UUID.randomUUID()}/cancel"),
            Request("GET", "/api/v1/pos/terminals"),
            Request("POST", "/api/v1/pos/terminals"),
            Request("GET", "/api/v1/pos/terminals/${UUID.randomUUID()}"),
            Request("PATCH", "/api/v1/pos/terminals/${UUID.randomUUID()}"),
            Request("POST", "/api/v1/pos/terminals/${UUID.randomUUID()}/deactivate"),
            Request("POST", "/api/v1/pos/terminals/${UUID.randomUUID()}/shifts"),
            Request("GET", "/api/v1/pos/terminals/${UUID.randomUUID()}/current-shift"),
            Request("POST", "/api/v1/pos/shifts/${UUID.randomUUID()}/close"),
            Request("GET", "/api/v1/pos/receipts/by-number/receipt-1"),
            Request("GET", "/api/v1/pos/orders/${UUID.randomUUID()}/receipts"),
            Request("POST", "/api/v1/pos/orders/${UUID.randomUUID()}/receipts"),
            Request("POST", "/api/v1/pos/receipts/${UUID.randomUUID()}/refunds")
        )

        assertEquals(43, routeRequests.size)
        routeRequests.forEach { request ->
            val response = http.request(request.method, request.path)
            assertEquals(401, response.status, "Expected anonymous ${request.method} ${request.path} to be rejected")
            HttpTestSupport.assertErrorEnvelope(requireNotNull(response.json), 401, ErrorCodes.UNAUTHENTICATED)
            assertEquals("Bearer", response.header("WWW-Authenticate"))
        }
    }

    @Test
    fun authenticatedPosReadsEnforceScopesAndWritesHideMissingResources() {
        val terminalId = UUID.randomUUID().toString()
        val shiftId = UUID.randomUUID().toString()
        val salesOrderId = UUID.randomUUID().toString()
        val receiptId = UUID.randomUUID().toString()
        val paymentId = UUID.randomUUID().toString()
        val grantedReadHeaders = securityFixture.authorization(
            capabilities = setOf("pos.terminal.read"),
            locationIds = setOf(securityFixture.locationId),
            operator = false,
            principalKind = "service"
        )

        val grantedList = http.request("GET", "/api/v1/pos/terminals", headers = grantedReadHeaders)
        assertEquals(200, grantedList.status)
        HttpTestSupport.assertListEnvelope(requireNotNull(grantedList.json))

        val outsideLocation = UUID.randomUUID().toString()
        val outOfScopeList = http.request(
            "GET",
            "/api/v1/pos/terminals?locationId=$outsideLocation",
            headers = grantedReadHeaders
        )
        assertEquals(403, outOfScopeList.status)
        HttpTestSupport.assertErrorEnvelope(requireNotNull(outOfScopeList.json), 403, ErrorCodes.FORBIDDEN)

        val missingTerminal = http.request(
            "GET",
            "/api/v1/pos/terminals/$terminalId",
            headers = grantedReadHeaders
        )
        assertEquals(404, missingTerminal.status)
        HttpTestSupport.assertErrorEnvelope(requireNotNull(missingTerminal.json), 404, ErrorCodes.RESOURCE_NOT_FOUND)

        val emptyGrantList = http.request(
            "GET",
            "/api/v1/pos/terminals",
            headers = securityFixture.authorization(
                capabilities = setOf("pos.terminal.read"),
                locationIds = emptySet(),
                operator = false,
                principalKind = "service"
            )
        )
        assertEquals(403, emptyGrantList.status)
        HttpTestSupport.assertErrorEnvelope(requireNotNull(emptyGrantList.json), 403, ErrorCodes.FORBIDDEN)

        val receiptReadHeaders = securityFixture.authorization(
            capabilities = setOf("pos.receipt.read"),
            locationIds = setOf(securityFixture.locationId),
            operator = false,
            principalKind = "service"
        )
        val missingReceipt = http.request(
            "GET",
            "/api/v1/pos/receipts/by-number/receipt-1",
            headers = receiptReadHeaders
        )
        assertEquals(404, missingReceipt.status)
        HttpTestSupport.assertErrorEnvelope(requireNotNull(missingReceipt.json), 404, ErrorCodes.RESOURCE_NOT_FOUND)

        val missingOrderReceipts = http.request(
            "GET",
            "/api/v1/pos/orders/$salesOrderId/receipts",
            headers = receiptReadHeaders
        )
        assertEquals(404, missingOrderReceipts.status)
        HttpTestSupport.assertErrorEnvelope(requireNotNull(missingOrderReceipts.json), 404, ErrorCodes.RESOURCE_NOT_FOUND)

        val noGrantReceiptRead = http.request(
            "GET",
            "/api/v1/pos/orders/$salesOrderId/receipts",
            headers = securityFixture.authorization(
                capabilities = setOf("pos.receipt.read"),
                locationIds = emptySet(),
                operator = false,
                principalKind = "service"
            )
        )
        assertEquals(403, noGrantReceiptRead.status)
        HttpTestSupport.assertErrorEnvelope(requireNotNull(noGrantReceiptRead.json), 403, ErrorCodes.FORBIDDEN)

        val requests = listOf(
            PosPlaceholderRequest(
                method = "POST",
                path = "/api/v1/pos/receipts/$receiptId/refunds",
                capability = "pos.refund.create",
                body = JsonObject()
                    .put("paymentId", paymentId)
                    .put("amount", BigDecimal("5.00"))
                    .put("shiftId", shiftId)
                    .put("reason", "Customer requested refund"),
                headers = mapOf("Idempotency-Key" to "refund-receipt-$receiptId"),
                principalKind = "human"
            )
        )

        requests.forEachIndexed { index, request ->
            val requestId = "pos-placeholder-$index"
            val result = http.request(
                request.method,
                request.path,
                request.body,
                headers = securityFixture.authorization(
                    capabilities = setOf(request.capability),
                    locationIds = setOf(securityFixture.locationId),
                    operator = false,
                    principalKind = request.principalKind
                ) + request.headers + ("X-Request-ID" to requestId)
            )

            assertEquals(404, result.status, "Unexpected status for ${request.method} ${request.path}")
            HttpTestSupport.assertErrorEnvelope(requireNotNull(result.json), 404, ErrorCodes.RESOURCE_NOT_FOUND)
            assertEquals(requestId, result.header("X-Request-ID"))
        }

        val missingIssuance = http.request(
            "POST", "/api/v1/pos/orders/$salesOrderId/receipts",
            headers = securityFixture.authorization(
                capabilities = setOf("pos.receipt.write"), locationIds = setOf(securityFixture.locationId),
                principalKind = "human"
            ) + ("Idempotency-Key" to "missing-issue-$salesOrderId")
        )
        assertEquals(404, missingIssuance.status)
        HttpTestSupport.assertErrorEnvelope(requireNotNull(missingIssuance.json), 404, ErrorCodes.RESOURCE_NOT_FOUND)

        val noGrantReceipt = http.request(
            "POST",
            "/api/v1/pos/orders/$salesOrderId/receipts",
            headers = securityFixture.authorization(
                capabilities = setOf("pos.receipt.write"),
                locationIds = emptySet(),
                principalKind = "human"
            ) + ("Idempotency-Key" to "no-grant-$salesOrderId")
        )
        assertEquals(403, noGrantReceipt.status)
        HttpTestSupport.assertErrorEnvelope(requireNotNull(noGrantReceipt.json), 403, ErrorCodes.FORBIDDEN)

        val serviceOpen = http.request(
            "POST",
            "/api/v1/pos/terminals/$terminalId/shifts",
            JsonObject().put("openingBalance", BigDecimal("250.00")).put("currency", "USD"),
            securityFixture.authorization(
                capabilities = setOf("pos.shift.open"),
                operator = false,
                principalKind = "service"
            ) + ("Idempotency-Key" to "pos-service-open-$shiftId")
        )
        assertEquals(403, serviceOpen.status)
        HttpTestSupport.assertErrorEnvelope(requireNotNull(serviceOpen.json), 403, ErrorCodes.FORBIDDEN)

        val missingCapability = http.request(
            "GET",
            "/api/v1/pos/terminals",
            headers = securityFixture.authorization(
                capabilities = setOf("master-data.read"),
                operator = false,
                principalKind = "service"
            )
        )
        assertEquals(403, missingCapability.status)
        HttpTestSupport.assertErrorEnvelope(requireNotNull(missingCapability.json), 403, ErrorCodes.FORBIDDEN)
    }

    @Test
    fun requestCorrelationSurvivesConcurrentProxyCallbacksAndDirectScopeQueries() {
        val suffix = UUID.randomUUID().toString().take(8)
        val events = java.util.concurrent.CopyOnWriteArrayList<JsonObject>()
        val root = java.util.logging.Logger.getLogger("")
        val capture = object : java.util.logging.Handler() {
            override fun publish(record: java.util.logging.LogRecord) {
                if (record.message?.startsWith("{") == true) {
                    runCatching { JsonObject(record.message) }.getOrNull()
                        ?.takeIf { it.getString("event") == "repository.execution" }?.let(events::add)
                }
            }
            override fun flush() {}
            override fun close() {}
        }
        root.addHandler(capture)
        val codes = listOf("TRACE-A-${suffix.uppercase()}", "TRACE-B-${suffix.uppercase()}")
        val ids = listOf("trace-a-$suffix", "trace-b-$suffix")
        val headers = securityFixture.authorization(capabilities = setOf("master-data.write", "master-data.read"))
        val payloadName = "private-body-$suffix"
        try {
            val blocker = pool.rxGetConnection().blockingGet()
            val commands = mutableListOf<java.util.concurrent.CompletableFuture<com.literp.test.HttpResult>>()
            try {
                val transaction = blocker.rxBegin().blockingGet()
                try {
                    val pid = blocker.query("SELECT pg_backend_pid() AS pid").rxExecute().blockingGet().first().getInteger("pid")
                    blocker.query("LOCK TABLE location IN ACCESS EXCLUSIVE MODE").rxExecute().blockingGet()
                    codes.forEachIndexed { index, code -> commands += java.util.concurrent.CompletableFuture.supplyAsync {
                        http.expect("POST", "/api/v1/locations", 201,
                            JsonObject().put("code", code).put("name", payloadName).put("locationType", "WAREHOUSE"),
                            headers + ("X-Request-ID" to ids[index]))
                    } }
                    val deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(10)
                    var blocked = 0L
                    while (blocked < 2 && System.nanoTime() < deadline) {
                        blocked = pool.preparedQuery("""
                            WITH RECURSIVE blocked(pid) AS (
                                SELECT pid FROM pg_stat_activity WHERE $1::integer = ANY(pg_blocking_pids(pid))
                                UNION SELECT a.pid FROM pg_stat_activity a JOIN blocked b ON b.pid = ANY(pg_blocking_pids(a.pid))
                            ) SELECT count(*) AS cnt FROM blocked
                        """.trimIndent()).rxExecute(Tuple.of(pid)).blockingGet().first().getLong("cnt")
                        if (blocked < 2) Thread.sleep(10)
                    }
                    assertEquals(2L, blocked, "Both requests must overlap in repository execution")
                } finally { transaction.rxRollback().blockingAwait() }
            } finally {
                blocker.rxClose().blockingAwait()
                commands.forEach { it.get(10, java.util.concurrent.TimeUnit.SECONDS) }
            }
            val responses = commands.map { it.get() }
            ids.forEachIndexed { index, id ->
                assertEquals(id, responses[index].header("X-Request-ID"))
                listOf("checkCodeExists", "createLocation").forEach { operation ->
                    val matching = events.filter { it.getString("requestId") == id && it.getString("operation") == operation }
                    assertEquals(listOf("started", "succeeded"), matching.map { it.getString("outcome") })
                    assertTrue(matching.all { it.getString("repository") == "LocationRepository" })
                }
            }
            val locationId = requireNotNull(responses.first().json).getJsonObject("data").getString("locationId")
            http.expect("GET", "/api/v1/locations/$locationId", 200, headers = headers + ("X-Request-ID" to "read-$suffix"))
            val scopeHeaders = securityFixture.authorization(capabilities = setOf("order.read"), locationIds = setOf(securityFixture.locationId))
            http.expect("GET", "/api/v1/orders", 200, headers = scopeHeaders + ("X-Request-ID" to "scope-$suffix"))
            http.expect("GET", "/api/v1/orders/${UUID.randomUUID()}", 404, headers = scopeHeaders + ("X-Request-ID" to "missing-$suffix"))
            val missingLocation = UUID.randomUUID().toString()
            http.expect("POST", "/api/v1/orders", 500,
                JsonObject().put("locationId", missingLocation).put("salesChannel", "POS").put("currency", "USD"),
                securityFixture.authorization(capabilities = setOf("order.write"), locationIds = setOf(missingLocation)) + ("X-Request-ID" to "failed-$suffix"))
            listOf("read-$suffix" to "getLocation", "scope-$suffix" to "listAuthorizedOrders", "missing-$suffix" to "findOrderLocation", "failed-$suffix" to "createSalesOrderDraft").forEach { (id, operation) ->
                val matching = events.filter { it.getString("requestId") == id && it.getString("operation") == operation }
                assertEquals(listOf("started", if (id.startsWith("failed-")) "failed" else "succeeded"), matching.map { it.getString("outcome") })
            }
            val invalidId = "X".repeat(129)
            val replaced = http.expect("GET", "/api/v1/locations", 200, headers = headers + ("X-Request-ID" to invalidId))
            val generated = requireNotNull(replaced.header("X-Request-ID"))
            assertEquals(generated, UUID.fromString(generated).toString())
            assertTrue(events.any { it.getString("requestId") == generated && it.getString("operation") == "listLocations" })
            assertTrue(events.none { it.encode().contains(payloadName) || it.encode().contains(invalidId) || it.encode().contains("Bearer ") })
        } finally {
            root.removeHandler(capture)
            codes.forEach { code -> pool.preparedQuery("DELETE FROM location WHERE code = $1").rxExecute(Tuple.of(code)).blockingGet() }
        }
    }

    @Test
    fun databaseFailuresDoNotDiscloseInternalDetails() {
        val missingLocation = UUID.randomUUID().toString()
        val response = http.request(
            "POST", "/api/v1/orders",
            JsonObject().put("salesChannel", "POS").put("locationId", missingLocation).put("currency", "USD"),
            securityFixture.authorization(capabilities = setOf("order.write"), locationIds = setOf(missingLocation))
        )
        assertEquals(500, response.status)
        val body = requireNotNull(response.json)
        HttpTestSupport.assertErrorEnvelope(body, 500, ErrorCodes.INTERNAL_ERROR)
        assertEquals("Failed to create sales order draft", body.getString("error"))
    }

    @Test
    fun authenticatedTerminalAdministrationScopesMutationsAndReplaysCreation() {
        val suffix = UUID.randomUUID().toString().replace("-", "").take(8).uppercase()
        val terminalCode = "HTTP-$suffix"
        val updatedTerminalCode = "HTTP-U-$suffix"
        val actorSubject = "terminal-admin-$suffix"
        val idempotencyKey = "terminal-create-$suffix"
        val location = locationRepository.createLocation(
            "POS-$suffix",
            "POS terminal test $suffix",
            "WAREHOUSE",
            true,
            JsonObject().put("testRun", suffix)
        ).blockingGet()
        val locationId = location.getString("locationId")
        var terminalId: String? = null
        val headers = securityFixture.authorization(
            capabilities = setOf("pos.terminal.write"),
            locationIds = setOf(locationId),
            operator = false,
            principalKind = "service",
            subject = actorSubject
        )
        val createBody = JsonObject()
            .put("locationId", locationId)
            .put("terminalCode", terminalCode)
            .put("deviceName", "HTTP terminal $suffix")

        try {
            val created = http.expect(
                "POST",
                "/api/v1/pos/terminals",
                201,
                createBody,
                headers + ("Idempotency-Key" to idempotencyKey)
            )
            val createdData = requireNotNull(created.json).getJsonObject("data")
            terminalId = requireNotNull(createdData.getString("terminalId"))
            val terminalId = requireNotNull(terminalId)
            assertEquals(locationId, createdData.getString("locationId"))
            assertTrue(createdData.getBoolean("isActive"))

            val replay = http.expect(
                "POST",
                "/api/v1/pos/terminals",
                201,
                createBody,
                headers + ("Idempotency-Key" to idempotencyKey)
            )
            assertEquals(terminalId, requireNotNull(replay.json).getJsonObject("data").getString("terminalId"))

            val changedReplay = http.request(
                "POST",
                "/api/v1/pos/terminals",
                createBody.copy().put("terminalCode", "HTTP-C-$suffix"),
                headers + ("Idempotency-Key" to idempotencyKey)
            )
            assertEquals(409, changedReplay.status)
            HttpTestSupport.assertErrorEnvelope(requireNotNull(changedReplay.json), 409, ErrorCodes.CONFLICT)

            val missingKey = http.request("POST", "/api/v1/pos/terminals", createBody, headers)
            assertEquals(400, missingKey.status)
            HttpTestSupport.assertErrorEnvelope(requireNotNull(missingKey.json), 400, ErrorCodes.VALIDATION_ERROR)

            val updated = http.expect(
                "PATCH",
                "/api/v1/pos/terminals/$terminalId",
                200,
                JsonObject().put("terminalCode", updatedTerminalCode).put("deviceName", "Updated terminal $suffix"),
                headers
            )
            val updatedData = requireNotNull(updated.json).getJsonObject("data")
            assertEquals(updatedTerminalCode, updatedData.getString("terminalCode"))
            assertEquals("Updated terminal $suffix", updatedData.getString("deviceName"))

            val hiddenUpdate = http.request(
                "PATCH",
                "/api/v1/pos/terminals/$terminalId",
                JsonObject().put("deviceName", "Hidden update"),
                securityFixture.authorization(
                    capabilities = setOf("pos.terminal.write"),
                    locationIds = setOf(UUID.randomUUID().toString()),
                    operator = false,
                    principalKind = "service",
                    subject = "other-admin-$suffix"
                )
            )
            assertEquals(404, hiddenUpdate.status)
            HttpTestSupport.assertErrorEnvelope(requireNotNull(hiddenUpdate.json), 404, ErrorCodes.RESOURCE_NOT_FOUND)

            val deactivated = http.expect(
                "POST",
                "/api/v1/pos/terminals/$terminalId/deactivate",
                200,
                headers = headers
            )
            assertFalse(requireNotNull(deactivated.json).getJsonObject("data").getBoolean("isActive"))

            val repeatedDeactivation = http.expect(
                "POST",
                "/api/v1/pos/terminals/$terminalId/deactivate",
                200,
                headers = headers
            )
            assertFalse(requireNotNull(repeatedDeactivation.json).getJsonObject("data").getBoolean("isActive"))
        } finally {
            pool.preparedQuery(
                """
                DELETE FROM pos_command_ledger
                WHERE organization_id = $1 AND actor_subject = $2 AND operation_id = 'createPosTerminal'
                  AND target_id = $3 AND idempotency_key = $4
                """.trimIndent()
            ).rxExecute(Tuple.of(securityFixture.organizationId, actorSubject, locationId, idempotencyKey)).blockingGet()
            terminalId?.let {
                pool.preparedQuery("DELETE FROM pos_terminal WHERE terminal_id = $1")
                    .rxExecute(Tuple.of(it)).blockingGet()
            }
            locationRepository.deleteLocation(locationId).blockingGet()
        }
    }

    @Test
    fun authenticatedHumanCanOpenAndReadCurrentShiftWithScopedReplay() {
        val suffix = UUID.randomUUID().toString().replace("-", "").take(8).uppercase()
        val location = locationRepository.createLocation(
            "PSS-$suffix",
            "POS shift test $suffix",
            "WAREHOUSE",
            true,
            JsonObject().put("testRun", suffix)
        ).blockingGet()
        val locationId = location.getString("locationId")
        val terminalId = createPosTerminal(locationId, "PSS-1-$suffix")
        val actorSubject = "http-shift-owner-$suffix"
        val idempotencyKey = "http-open-shift-$suffix"
        val closeIdempotencyKey = "http-close-shift-$suffix"
        val openingBody = JsonObject()
            .put("openingBalance", BigDecimal("250.00"))
            .put("currency", "USD")
        val openHeaders = securityFixture.authorization(
            capabilities = setOf("pos.shift.open"),
            locationIds = setOf(locationId),
            operator = false,
            principalKind = "human",
            subject = actorSubject
        ) + ("Idempotency-Key" to idempotencyKey)
        var shiftId: String? = null

        try {
            val opened = http.expect(
                "POST",
                "/api/v1/pos/terminals/$terminalId/shifts",
                201,
                openingBody,
                openHeaders
            )
            val openedData = requireNotNull(opened.json).getJsonObject("data")
            shiftId = requireNotNull(openedData.getString("shiftId"))
            assertEquals(terminalId, openedData.getString("terminalId"))
            assertEquals(actorSubject, openedData.getString("operatorId"))
            assertEquals("USD", openedData.getString("currency"))
            assertEquals("OPEN", openedData.getString("status"))
            assertEquals(
                0,
                BigDecimal(openedData.getValue("openingBalance").toString()).compareTo(BigDecimal("250.00"))
            )
            assertEquals(null, openedData.getValue("expectedCash"))

            val replay = http.expect(
                "POST",
                "/api/v1/pos/terminals/$terminalId/shifts",
                201,
                openingBody,
                openHeaders
            )
            assertEquals(shiftId, requireNotNull(replay.json).getJsonObject("data").getString("shiftId"))

            val current = http.expect(
                "GET",
                "/api/v1/pos/terminals/$terminalId/current-shift",
                200,
                headers = securityFixture.authorization(
                    capabilities = setOf("pos.shift.read"),
                    locationIds = setOf(locationId),
                    operator = false,
                    principalKind = "human",
                    subject = actorSubject
                )
            )
            assertEquals(shiftId, requireNotNull(current.json).getJsonObject("data").getString("shiftId"))

            val changedReplay = http.request(
                "POST",
                "/api/v1/pos/terminals/$terminalId/shifts",
                openingBody.copy().put("openingBalance", BigDecimal("251.00")),
                openHeaders
            )
            assertEquals(409, changedReplay.status)
            HttpTestSupport.assertErrorEnvelope(requireNotNull(changedReplay.json), 409, ErrorCodes.CONFLICT)

            val occupiedOpen = http.request(
                "POST", "/api/v1/pos/terminals/$terminalId/shifts", openingBody,
                openHeaders + ("Idempotency-Key" to "occupied-$suffix")
            )
            val occupiedDeactivate = http.request(
                "POST", "/api/v1/pos/terminals/$terminalId/deactivate",
                headers = securityFixture.authorization(
                    capabilities = setOf("pos.terminal.write"), locationIds = setOf(locationId),
                    principalKind = "human", subject = actorSubject
                )
            )
            assertEquals(listOf(409, 409), listOf(occupiedOpen.status, occupiedDeactivate.status))
            listOf(occupiedOpen, occupiedDeactivate).forEach {
                HttpTestSupport.assertErrorEnvelope(requireNotNull(it.json), 409, ErrorCodes.CONFLICT)
            }

            val closingBody = JsonObject().put("closingBalance", BigDecimal("245.00"))
            val closeHeaders = securityFixture.authorization(
                capabilities = setOf("pos.shift.close"),
                locationIds = setOf(locationId),
                operator = false,
                principalKind = "human",
                subject = actorSubject
            ) + ("Idempotency-Key" to closeIdempotencyKey)
            val ownerMismatch = http.request(
                "POST",
                "/api/v1/pos/shifts/$shiftId/close",
                closingBody,
                securityFixture.authorization(
                    capabilities = setOf("pos.shift.close"),
                    locationIds = setOf(locationId),
                    operator = false,
                    principalKind = "human",
                    subject = "different-shift-owner-$suffix"
                ) + ("Idempotency-Key" to "owner-mismatch-close-$suffix")
            )
            assertEquals(403, ownerMismatch.status)
            HttpTestSupport.assertErrorEnvelope(requireNotNull(ownerMismatch.json), 403, ErrorCodes.FORBIDDEN)

            val closed = http.expect(
                "POST",
                "/api/v1/pos/shifts/$shiftId/close",
                200,
                closingBody,
                closeHeaders
            )
            val closedData = requireNotNull(closed.json).getJsonObject("data")
            assertEquals("CLOSED", closedData.getString("status"))
            assertEquals(actorSubject, closedData.getString("closedBy"))
            assertEquals(
                0,
                BigDecimal(closedData.getValue("expectedCash").toString()).compareTo(BigDecimal("250.00"))
            )
            assertEquals(
                0,
                BigDecimal(closedData.getValue("cashVariance").toString()).compareTo(BigDecimal("-5.00"))
            )
            assertNotNull(closedData.getString("closedAt"))

            val closeReplay = http.expect(
                "POST",
                "/api/v1/pos/shifts/$shiftId/close",
                200,
                closingBody,
                closeHeaders
            )
            assertEquals(
                closedData.getString("closedAt"),
                requireNotNull(closeReplay.json).getJsonObject("data").getString("closedAt")
            )

            val changedCloseReplay = http.request(
                "POST",
                "/api/v1/pos/shifts/$shiftId/close",
                closingBody.copy().put("closingBalance", BigDecimal("246.00")),
                closeHeaders
            )
            assertEquals(409, changedCloseReplay.status)
            HttpTestSupport.assertErrorEnvelope(requireNotNull(changedCloseReplay.json), 409, ErrorCodes.CONFLICT)

            val newCloseKey = http.request(
                "POST",
                "/api/v1/pos/shifts/$shiftId/close",
                closingBody,
                closeHeaders + ("Idempotency-Key" to "new-close-key-$suffix")
            )
            assertEquals(409, newCloseKey.status)
            HttpTestSupport.assertErrorEnvelope(requireNotNull(newCloseKey.json), 409, ErrorCodes.CONFLICT)

            val currentAfterClose = http.request(
                "GET",
                "/api/v1/pos/terminals/$terminalId/current-shift",
                headers = securityFixture.authorization(
                    capabilities = setOf("pos.shift.read"),
                    locationIds = setOf(locationId),
                    operator = false,
                    principalKind = "human",
                    subject = actorSubject
                )
            )
            assertEquals(404, currentAfterClose.status)
            HttpTestSupport.assertErrorEnvelope(requireNotNull(currentAfterClose.json), 404, ErrorCodes.RESOURCE_NOT_FOUND)

            val serviceOpen = http.request(
                "POST",
                "/api/v1/pos/terminals/$terminalId/shifts",
                openingBody,
                securityFixture.authorization(
                    capabilities = setOf("pos.shift.open"),
                    locationIds = setOf(locationId),
                    operator = false,
                    principalKind = "service",
                    subject = "service-shift-$suffix"
                ) + ("Idempotency-Key" to "service-open-$suffix")
            )
            assertEquals(403, serviceOpen.status)
            HttpTestSupport.assertErrorEnvelope(requireNotNull(serviceOpen.json), 403, ErrorCodes.FORBIDDEN)

            val hiddenCurrent = http.request(
                "GET",
                "/api/v1/pos/terminals/$terminalId/current-shift",
                headers = securityFixture.authorization(
                    capabilities = setOf("pos.shift.read"),
                    locationIds = setOf(UUID.randomUUID().toString()),
                    operator = false,
                    principalKind = "service",
                    subject = "hidden-shift-reader-$suffix"
                )
            )
            assertEquals(404, hiddenCurrent.status)
            HttpTestSupport.assertErrorEnvelope(requireNotNull(hiddenCurrent.json), 404, ErrorCodes.RESOURCE_NOT_FOUND)
        } finally {
            pool.preparedQuery(
                """
                DELETE FROM pos_command_ledger
                WHERE organization_id = $1 AND actor_subject = $2
                  AND operation_id = 'openPosShift' AND target_id = $3 AND idempotency_key = $4
                """.trimIndent()
            ).rxExecute(Tuple.of(securityFixture.organizationId, actorSubject, terminalId, idempotencyKey)).blockingGet()
            shiftId?.let {
                pool.preparedQuery(
                    """
                    DELETE FROM pos_command_ledger
                    WHERE organization_id = $1 AND actor_subject = $2
                      AND operation_id = 'closePosShift' AND target_id = $3 AND idempotency_key = $4
                    """.trimIndent()
                ).rxExecute(Tuple.of(securityFixture.organizationId, actorSubject, it, closeIdempotencyKey)).blockingGet()
            }
            shiftId?.let {
                pool.preparedQuery("DELETE FROM pos_shift WHERE shift_id = $1")
                    .rxExecute(Tuple.of(it)).blockingGet()
            }
            pool.preparedQuery("DELETE FROM pos_terminal WHERE terminal_id = $1")
                .rxExecute(Tuple.of(terminalId)).blockingGet()
            locationRepository.deleteLocation(locationId).blockingGet()
        }
    }

    @Test
    fun humanCanCreateScopedAttributedDraftWithServerActor() {
        val suffix = UUID.randomUUID().toString().replace("-", "").take(8).uppercase()
        val location = locationRepository.createLocation(
            "POD-$suffix",
            "POS order draft test $suffix",
            "WAREHOUSE",
            true,
            JsonObject().put("testRun", suffix)
        ).blockingGet()
        val locationId = location.getString("locationId")
        val terminalId = createPosTerminal(locationId, "POD-1-$suffix")
        val actorSubject = "http-pos-draft-owner-$suffix"
        val openKey = "http-pos-draft-open-$suffix"
        val openingBody = JsonObject()
            .put("openingBalance", BigDecimal("100.00"))
            .put("currency", "USD")
        var shiftId: String? = null
        var orderId: String? = null

        try {
            val opened = http.expect(
                "POST",
                "/api/v1/pos/terminals/$terminalId/shifts",
                201,
                openingBody,
                securityFixture.authorization(
                    capabilities = setOf("pos.shift.open"),
                    locationIds = setOf(locationId),
                    principalKind = "human",
                    subject = actorSubject
                ) + ("Idempotency-Key" to openKey)
            )
            shiftId = requireNotNull(opened.json).getJsonObject("data").getString("shiftId")

            val draftBody = JsonObject()
                .put("salesChannel", "POS")
                .put("locationId", locationId)
                .put("currency", "USD")
                .put("posContext", JsonObject().put("shiftId", shiftId))
            val attributedHeaders = securityFixture.authorization(
                capabilities = setOf("order.write", "pos.order.use"),
                locationIds = setOf(locationId),
                principalKind = "human",
                subject = actorSubject
            )

            val created = http.expect("POST", "/api/v1/orders", 201, draftBody, attributedHeaders)
            val createdData = requireNotNull(created.json).getJsonObject("data")
            orderId = requireNotNull(createdData.getString("salesOrderId"))
            assertEquals(shiftId, createdData.getJsonObject("posContext").getString("shiftId"))
            assertEquals(actorSubject, createdData.getJsonObject("posContext").getString("draftOperatorId"))

            val readBack = http.expect(
                "GET",
                "/api/v1/orders/$orderId",
                200,
                headers = securityFixture.authorization(
                    capabilities = setOf("order.read"),
                    locationIds = setOf(locationId),
                    principalKind = "human",
                    subject = actorSubject
                )
            )
            assertEquals(shiftId, requireNotNull(readBack.json).getJsonObject("data").getJsonObject("posContext").getString("shiftId"))

            val list = http.expect(
                "GET",
                "/api/v1/orders?locationId=$locationId&sort=createdAt,desc",
                200,
                headers = securityFixture.authorization(
                    capabilities = setOf("order.read"),
                    locationIds = setOf(locationId),
                    principalKind = "human",
                    subject = actorSubject
                )
            )
            val listedContext = requireNotNull(list.json).getJsonArray("data")
                .map { it as JsonObject }
                .first { it.getString("salesOrderId") == orderId }
                .getJsonObject("posContext")
            assertEquals(shiftId, listedContext.getString("shiftId"))

            val missingUseCapability = http.request(
                "POST",
                "/api/v1/orders",
                draftBody,
                securityFixture.authorization(
                    capabilities = setOf("order.write"),
                    locationIds = setOf(locationId),
                    principalKind = "human",
                    subject = "missing-pos-use-$suffix"
                )
            )
            assertEquals(403, missingUseCapability.status)
            HttpTestSupport.assertErrorEnvelope(requireNotNull(missingUseCapability.json), 403, ErrorCodes.FORBIDDEN)

            val servicePrincipal = http.request(
                "POST",
                "/api/v1/orders",
                draftBody,
                securityFixture.authorization(
                    capabilities = setOf("order.write", "pos.order.use"),
                    locationIds = setOf(locationId),
                    principalKind = "service",
                    subject = "service-pos-draft-$suffix"
                )
            )
            assertEquals(403, servicePrincipal.status)
            HttpTestSupport.assertErrorEnvelope(requireNotNull(servicePrincipal.json), 403, ErrorCodes.FORBIDDEN)
        } finally {
            orderId?.let {
                pool.preparedQuery("DELETE FROM pos_order_context WHERE sales_order_id = $1")
                    .rxExecute(Tuple.of(it)).blockingGet()
                pool.preparedQuery("DELETE FROM sales_order WHERE sales_order_id = $1")
                    .rxExecute(Tuple.of(it)).blockingGet()
            }
            pool.preparedQuery(
                """
                DELETE FROM pos_command_ledger
                WHERE organization_id = $1 AND actor_subject = $2
                  AND operation_id = 'openPosShift' AND target_id = $3 AND idempotency_key = $4
                """.trimIndent()
            ).rxExecute(Tuple.of(securityFixture.organizationId, actorSubject, terminalId, openKey)).blockingGet()
            shiftId?.let {
                pool.preparedQuery("DELETE FROM pos_shift WHERE shift_id = $1")
                    .rxExecute(Tuple.of(it)).blockingGet()
            }
            pool.preparedQuery("DELETE FROM pos_terminal WHERE terminal_id = $1")
                .rxExecute(Tuple.of(terminalId)).blockingGet()
            locationRepository.deleteLocation(locationId).blockingGet()
        }
    }

    @Test
    fun authenticatedPosLifecycleReconcilesCashAndAllowsFulfillmentAfterClose() {
        val suffix = UUID.randomUUID().toString().replace("-", "").take(8).uppercase()
        val location = locationRepository.createLocation(
            "POC-$suffix",
            "POS command location $suffix",
            "WAREHOUSE",
            true,
            JsonObject().put("testRun", suffix)
        ).blockingGet()
        val locationId = location.getString("locationId")
        val terminalCode = "POC-$suffix"
        val terminalCreateKey = "POC-TERMINAL-$suffix"
        val terminalAdminSubject = "http-pos-terminal-admin-$suffix"
        var createdTerminalId: String? = null
        val sku = "POC-$suffix"
        val stockReference = "POC-STOCK-$suffix"
        var createdProductId: String? = null
        val actorSubject = "http-pos-command-owner-$suffix"
        val openKey = "POC-OPEN-$suffix"
        val closeKey = "POC-CLOSE-$suffix"
        var shiftId: String? = null
        var orderId: String? = null

        try {
            val product = productRepository.createProduct(
                sku,
                "POS command product $suffix",
                "STOCK",
                TestDatabase.SEED_UOM_UNIT,
                true,
                JsonObject().put("testRun", suffix)
            ).blockingGet()
            val productId = product.getString("productId")
            createdProductId = productId
            insertPosStock(productId, sku, locationId, stockReference)

            val createdTerminal = http.expect(
                "POST",
                "/api/v1/pos/terminals",
                201,
                JsonObject()
                    .put("locationId", locationId)
                    .put("terminalCode", terminalCode)
                    .put("deviceName", "POS command terminal $suffix"),
                securityFixture.authorization(
                    capabilities = setOf("pos.terminal.write"),
                    locationIds = setOf(locationId),
                    operator = false,
                    principalKind = "service",
                    subject = terminalAdminSubject
                ) + ("Idempotency-Key" to terminalCreateKey)
            )
            val terminalData = requireNotNull(createdTerminal.json).getJsonObject("data")
            val terminalId = requireNotNull(terminalData.getString("terminalId"))
            createdTerminalId = terminalId
            assertEquals(locationId, terminalData.getString("locationId"))
            assertTrue(terminalData.getBoolean("isActive"))

            val opened = http.expect(
                "POST",
                "/api/v1/pos/terminals/$terminalId/shifts",
                201,
                JsonObject().put("openingBalance", 0).put("currency", "USD"),
                securityFixture.authorization(
                    capabilities = setOf("pos.shift.open"),
                    locationIds = setOf(locationId),
                    principalKind = "human",
                    subject = actorSubject
                ) + ("Idempotency-Key" to openKey)
            )
            shiftId = requireNotNull(opened.json).getJsonObject("data").getString("shiftId")

            val attributedHeaders = securityFixture.authorization(
                capabilities = setOf("order.write", "pos.order.use"),
                locationIds = setOf(locationId),
                principalKind = "human",
                subject = actorSubject
            )
            val draft = http.expect(
                "POST",
                "/api/v1/orders",
                201,
                JsonObject()
                    .put("salesChannel", "POS")
                    .put("locationId", locationId)
                    .put("currency", "USD")
                    .put("posContext", JsonObject().put("shiftId", shiftId)),
                attributedHeaders
            )
            val draftData = requireNotNull(draft.json).getJsonObject("data")
            orderId = requireNotNull(draftData.getString("salesOrderId"))
            assertEquals(shiftId, draftData.getJsonObject("posContext").getString("shiftId"))
            assertEquals(actorSubject, draftData.getJsonObject("posContext").getString("draftOperatorId"))

            val missingPosUse = http.request(
                "POST",
                "/api/v1/orders/$orderId/lines",
                JsonObject().put("productId", productId).put("quantityOrdered", 1).put("unitPrice", 10),
                securityFixture.authorization(
                    capabilities = setOf("order.write"),
                    locationIds = setOf(locationId),
                    principalKind = "human",
                    subject = actorSubject
                )
            )
            assertEquals(403, missingPosUse.status)
            HttpTestSupport.assertErrorEnvelope(requireNotNull(missingPosUse.json), 403, ErrorCodes.FORBIDDEN)

            http.expect(
                "POST",
                "/api/v1/orders/$orderId/lines",
                201,
                JsonObject().put("productId", productId).put("quantityOrdered", 1).put("unitPrice", 10),
                attributedHeaders
            )
            http.expect(
                "POST",
                "/api/v1/orders/$orderId/confirm",
                200,
                headers = securityFixture.authorization(
                    capabilities = setOf("order.confirm", "pos.order.use"),
                    locationIds = setOf(locationId),
                    principalKind = "human",
                    subject = actorSubject
                ) + ("Idempotency-Key" to "POC-CONFIRM-$suffix")
            )

            val paymentHeaders = securityFixture.authorization(
                capabilities = setOf("payment.capture", "pos.order.use"),
                locationIds = setOf(locationId),
                principalKind = "human",
                subject = actorSubject
            ) + ("Idempotency-Key" to "POC-PAY-$suffix")
            val paymentBody = JsonObject()
                .put("paymentMethod", "CASH")
                .put("amount", 10)
                .put("transactionRef", "POC-CASH-$suffix")
            listOf("CASH" to "0.004", "CARD" to "1.999", "CARD" to "1000000000000.00").forEachIndexed { index, (method, amount) ->
                val invalid = http.request(
                    "POST", "/api/v1/orders/$orderId/payments",
                    paymentBody.copy().put("paymentMethod", method).put("amount", BigDecimal(amount)),
                    paymentHeaders + ("Idempotency-Key" to "POC-INVALID-$suffix-$index")
                )
                assertEquals(400, invalid.status, "Invalid capture $method $amount must be rejected")
                HttpTestSupport.assertErrorEnvelope(requireNotNull(invalid.json), 400, ErrorCodes.VALIDATION_ERROR)
            }
            assertEquals(0L, pool.preparedQuery("SELECT COUNT(*) AS cnt FROM payment WHERE sales_order_id = $1")
                .rxExecute(Tuple.of(orderId)).blockingGet().first().getLong("cnt"))
            assertEquals(0L, pool.preparedQuery("SELECT COUNT(*) AS cnt FROM order_command_idempotency WHERE sales_order_id = $1 AND command_name = 'capturePayment'")
                .rxExecute(Tuple.of(orderId)).blockingGet().first().getLong("cnt"))
            val payment = http.expect("POST", "/api/v1/orders/$orderId/payments", 201, paymentBody, paymentHeaders)
            val replay = http.expect("POST", "/api/v1/orders/$orderId/payments", 201, paymentBody, paymentHeaders)
            val paymentId = requireNotNull(payment.json).getJsonObject("data").getJsonObject("payment").getString("paymentId")
            assertEquals(
                paymentId,
                requireNotNull(replay.json).getJsonObject("data").getJsonObject("payment").getString("paymentId")
            )
            assertEquals(
                1,
                pool.preparedQuery("SELECT COUNT(*) AS cnt FROM pos_payment_context WHERE payment_id = $1")
                    .rxExecute(Tuple.of(paymentId)).blockingGet().first().getInteger("cnt")
            )
            assertEquals(
                actorSubject,
                pool.preparedQuery("SELECT capture_operator_id FROM pos_payment_context WHERE payment_id = $1")
                    .rxExecute(Tuple.of(paymentId)).blockingGet().first().getString("capture_operator_id")
            )
            val closeHeaders = securityFixture.authorization(
                capabilities = setOf("pos.shift.close"),
                locationIds = setOf(locationId),
                principalKind = "human",
                subject = actorSubject
            ) + ("Idempotency-Key" to closeKey)
            val closed = http.expect(
                "POST",
                "/api/v1/pos/shifts/$shiftId/close",
                200,
                JsonObject().put("closingBalance", BigDecimal("9.50")),
                closeHeaders
            )
            val closedData = requireNotNull(closed.json).getJsonObject("data")
            assertEquals("CLOSED", closedData.getString("status"))
            assertEquals(actorSubject, closedData.getString("closedBy"))
            assertEquals(
                0,
                BigDecimal(closedData.getValue("expectedCash").toString()).compareTo(BigDecimal("10.00"))
            )
            assertEquals(
                0,
                BigDecimal(closedData.getValue("cashVariance").toString()).compareTo(BigDecimal("-0.50"))
            )
            assertNotNull(closedData.getString("closedAt"))

            val fulfillmentSubject = "http-pos-fulfillment-$suffix"
            val fulfillment = http.expect(
                "POST",
                "/api/v1/orders/$orderId/fulfill",
                200,
                JsonObject().put("createdBy", "untrusted-body-actor").put("notes", "POS pickup $suffix"),
                securityFixture.authorization(
                    capabilities = setOf("order.fulfill"),
                    locationIds = setOf(locationId),
                    principalKind = "human",
                    subject = fulfillmentSubject
                ) + ("Idempotency-Key" to "POC-FULFILL-$suffix")
            )
            assertEquals("FULFILLED", requireNotNull(fulfillment.json).getJsonObject("data").getString("status"))
            assertEquals(1, movementCount(requireNotNull(orderId)))
            assertEquals(fulfillmentSubject, movementActor(requireNotNull(orderId)))

            val fulfilledOrder = http.expect(
                "GET",
                "/api/v1/orders/$orderId",
                200,
                headers = securityFixture.authorization(
                    capabilities = setOf("order.read"),
                    locationIds = setOf(locationId),
                    principalKind = "human",
                    subject = fulfillmentSubject
                )
            )
            val fulfilledOrderData = requireNotNull(fulfilledOrder.json).getJsonObject("data")
            assertEquals("FULFILLED", fulfilledOrderData.getString("status"))
            assertEquals(shiftId, fulfilledOrderData.getJsonObject("posContext").getString("shiftId"))
            assertEquals(
                shiftId,
                pool.preparedQuery("SELECT shift_id FROM pos_payment_context WHERE payment_id = $1")
                    .rxExecute(Tuple.of(paymentId)).blockingGet().first().getString("shift_id")
            )
            val receiptHeaders = securityFixture.authorization(
                capabilities = setOf("pos.receipt.write", "pos.receipt.read"), locationIds = setOf(locationId),
                principalKind = "human", subject = fulfillmentSubject
            ) + ("Idempotency-Key" to "POC-RECEIPT-$suffix") + ("X-Request-ID" to "receipt-$suffix")
            val issued = http.expect("POST", "/api/v1/pos/orders/$orderId/receipts", 201, headers = receiptHeaders)
            assertEquals("receipt-$suffix", issued.header("X-Request-ID"))
            val receipt = requireNotNull(issued.json).getJsonObject("data")
            assertEquals(orderId, receipt.getString("salesOrderId"))
            assertEquals(fulfillmentSubject, receipt.getJsonObject("receiptData").getString("issuerSubject"))
            val issuedReplay = http.expect("POST", "/api/v1/pos/orders/$orderId/receipts", 201, headers = receiptHeaders)
            assertEquals(receipt, requireNotNull(issuedReplay.json).getJsonObject("data"))
            val readReceipt = http.expect("GET", "/api/v1/pos/receipts/by-number/${receipt.getString("receiptNumber")}", 200, headers = receiptHeaders)
            assertEquals(receipt, requireNotNull(readReceipt.json).getJsonObject("data"))
            val secondIssue = http.request("POST", "/api/v1/pos/orders/$orderId/receipts", headers = receiptHeaders + ("Idempotency-Key" to "second-$suffix"))
            assertEquals(409, secondIssue.status)
            val missingKey = http.request("POST", "/api/v1/pos/orders/$orderId/receipts", headers = receiptHeaders - "Idempotency-Key")
            assertEquals(400, missingKey.status)
            val spoofedIssuer = http.request("POST", "/api/v1/pos/orders/$orderId/receipts", JsonObject().put("issuerSubject", "spoofed"), receiptHeaders)
            assertEquals(400, spoofedIssuer.status)
            val serviceIssue = http.request("POST", "/api/v1/pos/orders/$orderId/receipts", headers = securityFixture.authorization(
                capabilities = setOf("pos.receipt.write"), locationIds = setOf(locationId), principalKind = "service"
            ) + ("Idempotency-Key" to "service-$suffix"))
            assertEquals(403, serviceIssue.status)
            val hiddenReplay = http.request("POST", "/api/v1/pos/orders/$orderId/receipts", headers = securityFixture.authorization(
                capabilities = setOf("pos.receipt.write"), locationIds = setOf(UUID.randomUUID().toString()), principalKind = "human", subject = fulfillmentSubject
            ) + ("Idempotency-Key" to "POC-RECEIPT-$suffix"))
            assertEquals(404, hiddenReplay.status)

            val refundHeaders = securityFixture.authorization(
                capabilities = setOf("pos.shift.open", "pos.shift.close", "pos.refund.create", "pos.receipt.read"),
                locationIds = setOf(locationId), principalKind = "human", subject = actorSubject
            )
            val refundShift = http.expect("POST", "/api/v1/pos/terminals/$terminalId/shifts", 201,
                JsonObject().put("openingBalance", 10).put("currency", "USD"), refundHeaders + ("Idempotency-Key" to "refund-open-$suffix"))
            val refundShiftId = requireNotNull(refundShift.json).getJsonObject("data").getString("shiftId")
            val refundBody = JsonObject().put("paymentId", paymentId).put("amount", 4).put("shiftId", refundShiftId).put("reason", "customer return")
            val refundPath = "/api/v1/pos/receipts/${receipt.getString("receiptId")}/refunds"
            val firstRefund = http.expect("POST", refundPath, 201, refundBody, refundHeaders + ("Idempotency-Key" to "refund-first-$suffix"))
            assertEquals(actorSubject, requireNotNull(firstRefund.json).getJsonObject("data").getJsonObject("refund").getString("actorSubject"))
            val serviceRefund = securityFixture.authorization(capabilities = setOf("pos.refund.create"), locationIds = setOf(locationId), principalKind = "service")
            assertEquals(403, http.request("POST", refundPath, refundBody, serviceRefund + ("Idempotency-Key" to "refund-service-$suffix")).status)
            val otherRefundOwner = securityFixture.authorization(capabilities = setOf("pos.refund.create"), locationIds = setOf(locationId), principalKind = "human", subject = "other-$suffix")
            assertEquals(403, http.request("POST", refundPath, refundBody, otherRefundOwner + ("Idempotency-Key" to "refund-first-$suffix")).status)
            val hiddenRefund = securityFixture.authorization(capabilities = setOf("pos.refund.create"), locationIds = setOf(UUID.randomUUID().toString()), principalKind = "human", subject = actorSubject)
            assertEquals(404, http.request("POST", refundPath, refundBody, hiddenRefund + ("Idempotency-Key" to "refund-first-$suffix")).status)
            assertEquals(400, http.request("POST", refundPath, refundBody.copy().put("actorSubject", "spoofed"), refundHeaders + ("Idempotency-Key" to "refund-spoof-$suffix")).status)
            assertEquals(400, http.request("POST", refundPath, refundBody.copy().put("amount", BigDecimal("0.001")), refundHeaders + ("Idempotency-Key" to "refund-precision-$suffix")).status)
            assertEquals(409, http.request("POST", refundPath, refundBody.copy().put("amount", 7), refundHeaders + ("Idempotency-Key" to "refund-excess-$suffix")).status)
            val fullRefund = http.expect("POST", refundPath, 201, refundBody.copy().put("amount", 6), refundHeaders + ("Idempotency-Key" to "refund-rest-$suffix"))
            assertEquals("REFUNDED", requireNotNull(fullRefund.json).getJsonObject("data").getJsonObject("receiptAdjustment").getString("adjustmentStatus"))
            val closedRefundShift = http.expect("POST", "/api/v1/pos/shifts/$refundShiftId/close", 200,
                JsonObject().put("closingBalance", 0), refundHeaders + ("Idempotency-Key" to "refund-close-$suffix"))
            assertEquals(0, requireNotNull(closedRefundShift.json).getJsonObject("data").getValue("expectedCash").toString().toBigDecimal().signum())
            val refundReplay = http.expect("POST", refundPath, 201, refundBody, refundHeaders + ("Idempotency-Key" to "refund-first-$suffix"))
            assertEquals(firstRefund.json, refundReplay.json)
            assertEquals(409, http.request("POST", refundPath, refundBody.copy().put("reason", "changed"), refundHeaders + ("Idempotency-Key" to "refund-first-$suffix")).status)
            assertEquals(1, movementCount(requireNotNull(orderId)))

            val persistedClose = pool.preparedQuery(
                "SELECT status, closing_balance, expected_cash, cash_variance, closed_by FROM pos_shift WHERE shift_id = $1"
            ).rxExecute(Tuple.of(shiftId)).blockingGet().first()
            assertEquals("CLOSED", persistedClose.getString("status"))
            assertEquals(actorSubject, persistedClose.getString("closed_by"))
            assertEquals(0, persistedClose.getBigDecimal("closing_balance").compareTo(BigDecimal("9.50")))
            assertEquals(0, persistedClose.getBigDecimal("expected_cash").compareTo(BigDecimal("10.00")))
            assertEquals(0, persistedClose.getBigDecimal("cash_variance").compareTo(BigDecimal("-0.50")))
        } finally {
            orderId?.let { id ->
                TestDatabase.deleteRefundFixtures(pool, id)
                pool.preparedQuery("DELETE FROM pos_command_ledger WHERE target_id IN (SELECT receipt_id FROM receipt WHERE sales_order_id = $1)").rxExecute(Tuple.of(id)).blockingGet()
                runCatching { pool.preparedQuery("DELETE FROM pos_command_ledger WHERE target_id = $1 AND operation_id = 'generatePosReceipt'").rxExecute(Tuple.of(id)).blockingGet() }
                runCatching { pool.preparedQuery("DELETE FROM receipt WHERE sales_order_id = $1").rxExecute(Tuple.of(id)).blockingGet() }
                runCatching {
                    pool.preparedQuery("DELETE FROM inventory_movement WHERE reference_id = $1")
                        .rxExecute(Tuple.of(id)).blockingGet()
                }
                runCatching {
                    pool.preparedQuery("DELETE FROM pos_payment_context WHERE payment_id IN (SELECT payment_id FROM payment WHERE sales_order_id = $1)")
                        .rxExecute(Tuple.of(id)).blockingGet()
                }
                runCatching { pool.preparedQuery("DELETE FROM pos_order_context WHERE sales_order_id = $1").rxExecute(Tuple.of(id)).blockingGet() }
                runCatching { pool.preparedQuery("DELETE FROM payment WHERE sales_order_id = $1").rxExecute(Tuple.of(id)).blockingGet() }
                runCatching { pool.preparedQuery("DELETE FROM sales_order WHERE sales_order_id = $1").rxExecute(Tuple.of(id)).blockingGet() }
            }
            runCatching { pool.preparedQuery("DELETE FROM inventory_movement WHERE reference_id = $1").rxExecute(Tuple.of(stockReference)).blockingGet() }
            createdProductId?.let { productId ->
                runCatching { productRepository.deleteProduct(productId).blockingGet() }
            }
            createdTerminalId?.let { terminalId ->
                runCatching {
                    pool.preparedQuery(
                        """
                        DELETE FROM pos_command_ledger
                        WHERE organization_id = $1 AND actor_subject = $2
                          AND operation_id = 'openPosShift' AND target_id = $3 AND idempotency_key = $4
                        """.trimIndent()
                    ).rxExecute(Tuple.of(securityFixture.organizationId, actorSubject, terminalId, openKey)).blockingGet()
                }
            }
            shiftId?.let { shift ->
                runCatching {
                    pool.preparedQuery(
                        """
                        DELETE FROM pos_command_ledger
                        WHERE organization_id = $1 AND actor_subject = $2
                          AND operation_id = 'closePosShift' AND target_id = $3 AND idempotency_key = $4
                        """.trimIndent()
                    ).rxExecute(Tuple.of(securityFixture.organizationId, actorSubject, shift, closeKey)).blockingGet()
                }
                runCatching {
                    pool.preparedQuery("DELETE FROM pos_command_ledger WHERE actor_subject = $1 AND organization_id = $2 AND operation_id IN ('openPosShift', 'closePosShift') AND (target_id = $3 OR target_id IN (SELECT shift_id FROM pos_shift WHERE terminal_id = $3))").rxExecute(Tuple.of(actorSubject, securityFixture.organizationId, createdTerminalId)).blockingGet()
                    pool.preparedQuery("DELETE FROM pos_shift WHERE terminal_id = $1")
                        .rxExecute(Tuple.of(createdTerminalId)).blockingGet()
                }
            }
            runCatching {
                pool.preparedQuery(
                    """
                    DELETE FROM pos_command_ledger
                    WHERE organization_id = $1 AND actor_subject = $2 AND operation_id = 'createPosTerminal'
                      AND target_id = $3 AND idempotency_key = $4
                    """.trimIndent()
                ).rxExecute(Tuple.of(securityFixture.organizationId, terminalAdminSubject, locationId, terminalCreateKey)).blockingGet()
            }
            createdTerminalId?.let { terminalId ->
                runCatching {
                    pool.preparedQuery("DELETE FROM pos_terminal WHERE terminal_id = $1")
                        .rxExecute(Tuple.of(terminalId)).blockingGet()
                }
            }
            runCatching { locationRepository.deleteLocation(locationId).blockingGet() }
        }
    }

    @Test
    fun authenticatedUnknownPathsRemainNotFoundAndKnownOperationsApplyCapabilities() {
        val unknown = http.request(
            "GET",
            "/api/v1/does-not-exist",
            headers = securityFixture.authorization()
        )
        assertEquals(404, unknown.status)
        HttpTestSupport.assertErrorEnvelope(requireNotNull(unknown.json), 404, ErrorCodes.RESOURCE_NOT_FOUND)

        val missingCapability = http.request(
            "GET",
            "/api/v1/uom/${UUID.randomUUID()}",
            headers = securityFixture.authorization(capabilities = setOf("master-data.write"))
        )
        assertEquals(403, missingCapability.status)
        HttpTestSupport.assertErrorEnvelope(requireNotNull(missingCapability.json), 403, ErrorCodes.FORBIDDEN)

        val wrongOrganization = http.request(
            "GET",
            "/metrics",
            headers = securityFixture.authorization(organizationId = "other-org")
        )
        assertEquals(403, wrongOrganization.status)
        HttpTestSupport.assertErrorEnvelope(requireNotNull(wrongOrganization.json), 403, ErrorCodes.FORBIDDEN)
    }

    @Test
    fun manufacturingBomPlaceholdersAuthenticateAuthorizeAndNeverReturnData() {
        val bomId = UUID.randomUUID().toString()
        val bomLineId = UUID.randomUUID().toString()
        val productId = UUID.randomUUID().toString()
        val componentProductId = UUID.randomUUID().toString()
        val idempotency = mapOf("Idempotency-Key" to "bom-placeholder-key-0001")
        val requests = listOf(
            BomPlaceholderRequest(
                "createBillOfMaterial",
                "POST",
                "/api/v1/manufacturing/boms",
                write = true,
                body = JsonObject().put("productId", productId).put("bomVersion", 1),
                headers = idempotency
            ),
            BomPlaceholderRequest(
                "updateBillOfMaterial",
                "PUT",
                "/api/v1/manufacturing/boms/$bomId",
                write = true,
                body = JsonObject().put("productId", productId).put("bomVersion", 2)
            ),
            BomPlaceholderRequest(
                "activateBillOfMaterial",
                "POST",
                "/api/v1/manufacturing/boms/$bomId/activate",
                write = true
            ),
            BomPlaceholderRequest(
                "deprecateBillOfMaterial",
                "POST",
                "/api/v1/manufacturing/boms/$bomId/deprecate",
                write = true
            ),
            BomPlaceholderRequest(
                "addBillOfMaterialLine",
                "POST",
                "/api/v1/manufacturing/boms/$bomId/lines",
                write = true,
                body = JsonObject()
                    .put("componentProductId", componentProductId)
                    .put("quantityPerUnit", 1.5)
                    .put("scrapPercentage", 2.5)
                    .put("sequence", 1),
                headers = idempotency
            ),
            BomPlaceholderRequest(
                "updateBillOfMaterialLine",
                "PUT",
                "/api/v1/manufacturing/boms/$bomId/lines/$bomLineId",
                write = true,
                body = JsonObject()
                    .put("quantityPerUnit", 2.25)
                    .put("scrapPercentage", 0)
                    .put("sequence", 2)
            ),
            BomPlaceholderRequest(
                "removeBillOfMaterialLine",
                "DELETE",
                "/api/v1/manufacturing/boms/$bomId/lines/$bomLineId",
                write = true
            )
        )

        requests.forEach { request ->
            val response = http.request(request.method, request.path, request.body, request.headers)
            assertEquals(401, response.status, "Expected anonymous ${request.operationId} to be rejected")
            HttpTestSupport.assertErrorEnvelope(requireNotNull(response.json), 401, ErrorCodes.UNAUTHENTICATED)
            assertEquals("Bearer", response.header("WWW-Authenticate"))
        }

        val posOnly = securityFixture.authorization(
            capabilities = setOf(
                "pos.terminal.read",
                "pos.terminal.write",
                "pos.shift.open",
                "pos.shift.read",
                "pos.shift.close",
                "pos.receipt.read"
            )
        )
        requests.forEach { request ->
            assertForbidden(http.request(request.method, request.path, request.body, request.headers + posOnly), request.operationId)
        }

        val readOnly = securityFixture.authorization(capabilities = setOf("manufacturing.bom.read"))
        requests.forEach { request ->
            val response = http.request(request.method, request.path, request.body, request.headers + readOnly)
            if (request.write) {
                assertForbidden(response, request.operationId)
            } else {
                assertBomPlaceholder(response, request.operationId)
            }
        }

        val humanWriter = securityFixture.authorization(capabilities = setOf("manufacturing.bom.write"))
        requests.forEach { request ->
            val requestId = "bom-${request.operationId}"
            val response = http.request(
                request.method,
                request.path,
                request.body,
                request.headers + humanWriter + mapOf("X-Request-ID" to requestId)
            )
            if (request.write) {
                assertBomPlaceholder(response, request.operationId)
                assertEquals(requestId, response.header("X-Request-ID"), "Request ID not echoed for ${request.operationId}")
            } else {
                assertForbidden(response, request.operationId)
            }
        }

        val serviceWriter = securityFixture.authorization(
            capabilities = setOf("manufacturing.bom.write"),
            operator = false,
            principalKind = "service"
        )
        requests.filter { it.write }.forEach { request ->
            assertForbidden(http.request(request.method, request.path, request.body, request.headers + serviceWriter), request.operationId)
        }

        val unknown = http.request(
            "GET",
            "/api/v1/manufacturing/unknown",
            headers = securityFixture.authorization()
        )
        assertEquals(404, unknown.status)
        HttpTestSupport.assertErrorEnvelope(requireNotNull(unknown.json), 404, ErrorCodes.RESOURCE_NOT_FOUND)
    }

    private fun assertBomPlaceholder(response: HttpResult, operationId: String) {
        assertEquals(501, response.status, "Expected $operationId to return the placeholder")
        val json = requireNotNull(response.json)
        HttpTestSupport.assertErrorEnvelope(json, 501, "NOT_IMPLEMENTED")
        assertFalse(json.containsKey("data"), "Placeholder $operationId reported success data")
    }

    private fun assertForbidden(response: HttpResult, operationId: String) {
        assertEquals(403, response.status, "Expected $operationId to be forbidden")
        val json = requireNotNull(response.json)
        HttpTestSupport.assertErrorEnvelope(json, 403, ErrorCodes.FORBIDDEN)
        assertFalse(json.containsKey("data"), "Denied $operationId reported success data")
    }

    private data class BomPlaceholderRequest(
        val operationId: String,
        val method: String,
        val path: String,
        val write: Boolean,
        val body: JsonObject? = null,
        val headers: Map<String, String> = emptyMap()
    )

    private data class Request(val method: String, val path: String)

    private data class PosPlaceholderRequest(
        val method: String,
        val path: String,
        val capability: String,
        val body: JsonObject? = null,
        val headers: Map<String, String> = emptyMap(),
        val principalKind: String = "service"
    )

    @Test
    fun productionOrderScopesReauthorizeReplaysAndIgnoreSpoofedFulfillmentActors() {
        val seed = createScopedOrderSeed()
        val orderIds = mutableListOf<String>()

        try {
            val writeAllowed = securityFixture.authorization(
                capabilities = setOf("order.write"),
                locationIds = setOf(seed.locationId)
            )
            val draftBody = JsonObject()
                .put("salesChannel", "POS")
                .put("locationId", seed.locationId)
                .put("currency", "USD")
                .put("notes", "authentication regression ${seed.suffix}")

            val beforeAllowedLocation = orderCount(seed.locationId)
            val noCapability = http.request(
                "POST",
                "/api/v1/orders",
                draftBody,
                securityFixture.authorization(capabilities = setOf("order.read"), locationIds = setOf(seed.locationId))
            )
            assertEquals(403, noCapability.status)
            HttpTestSupport.assertErrorEnvelope(requireNotNull(noCapability.json), 403, ErrorCodes.FORBIDDEN)
            assertEquals(beforeAllowedLocation, orderCount(seed.locationId))

            val beforeForbiddenLocation = orderCount(seed.otherLocationId)
            val outOfScopeCreate = http.request(
                "POST",
                "/api/v1/orders",
                draftBody.copy().put("locationId", seed.otherLocationId),
                writeAllowed
            )
            assertEquals(403, outOfScopeCreate.status)
            HttpTestSupport.assertErrorEnvelope(requireNotNull(outOfScopeCreate.json), 403, ErrorCodes.FORBIDDEN)
            assertEquals(beforeForbiddenLocation, orderCount(seed.otherLocationId))

            val orderId = http.expect("POST", "/api/v1/orders", 201, draftBody, writeAllowed)
                .json!!.getJsonObject("data").getString("salesOrderId")
            orderIds += orderId

            val otherOrderId = http.expect(
                "POST",
                "/api/v1/orders",
                201,
                draftBody.copy().put("locationId", seed.otherLocationId),
                securityFixture.authorization(
                    capabilities = setOf("order.write"),
                    locationIds = setOf(seed.locationId, seed.otherLocationId)
                )
            ).json!!.getJsonObject("data").getString("salesOrderId")
            orderIds += otherOrderId

            http.expect(
                "GET",
                "/api/v1/orders/$orderId",
                200,
                headers = securityFixture.authorization(
                    capabilities = setOf("order.read"),
                    locationIds = setOf(seed.locationId)
                )
            )
            http.expect(
                "GET",
                "/api/v1/stock/current?productId=${seed.productId}&locationId=${seed.locationId}",
                200,
                headers = securityFixture.authorization(
                    capabilities = setOf("inventory.read"),
                    locationIds = setOf(seed.locationId)
                )
            )
            http.expect(
                "GET",
                "/api/v1/stock/available?productId=${seed.productId}&locationId=${seed.locationId}",
                200,
                headers = securityFixture.authorization(
                    capabilities = setOf("inventory.read"),
                    locationIds = setOf(seed.locationId)
                )
            )

            val scopedPage = http.expect(
                "GET",
                "/api/v1/orders?page=0&size=1&sort=orderNumber,asc",
                200,
                headers = securityFixture.authorization(
                    capabilities = setOf("order.read"),
                    locationIds = setOf(seed.locationId)
                )
            ).json!!
            assertEquals(1, scopedPage.getJsonObject("pagination").getInteger("totalElements"))
            assertEquals(seed.locationId, scopedPage.getJsonArray("data").getJsonObject(0).getString("locationId"))

            val forbiddenFilter = http.request(
                "GET",
                "/api/v1/orders?locationId=${seed.otherLocationId}",
                headers = securityFixture.authorization(
                    capabilities = setOf("order.read"),
                    locationIds = setOf(seed.locationId)
                )
            )
            assertEquals(403, forbiddenFilter.status)
            HttpTestSupport.assertErrorEnvelope(requireNotNull(forbiddenFilter.json), 403, ErrorCodes.FORBIDDEN)

            val outOfScopeGet = http.request(
                "GET",
                "/api/v1/orders/$orderId",
                headers = securityFixture.authorization(
                    capabilities = setOf("order.read"),
                    locationIds = setOf(seed.otherLocationId)
                )
            )
            assertEquals(404, outOfScopeGet.status)
            HttpTestSupport.assertErrorEnvelope(requireNotNull(outOfScopeGet.json), 404, ErrorCodes.RESOURCE_NOT_FOUND)

            http.expect(
                "POST",
                "/api/v1/orders/$orderId/lines",
                201,
                JsonObject().put("productId", seed.productId).put("quantityOrdered", 2).put("unitPrice", 15),
                writeAllowed
            )
            http.expect(
                "POST",
                "/api/v1/orders/$orderId/confirm",
                200,
                headers = securityFixture.authorization(
                    capabilities = setOf("order.confirm"),
                    locationIds = setOf(seed.locationId)
                ) + ("Idempotency-Key" to "AUTH-CONFIRM-${seed.suffix}")
            )
            http.expect(
                "POST",
                "/api/v1/orders/$orderId/payments",
                201,
                JsonObject().put("paymentMethod", "CARD").put("amount", 30).put("transactionRef", "AUTH-${seed.suffix}"),
                securityFixture.authorization(
                    capabilities = setOf("payment.capture"),
                    locationIds = setOf(seed.locationId)
                ) + ("Idempotency-Key" to "AUTH-PAY-${seed.suffix}")
            )

            http.expect(
                "POST",
                "/api/v1/orders/$otherOrderId/lines",
                201,
                JsonObject().put("productId", seed.productId).put("quantityOrdered", 1).put("unitPrice", 10),
                securityFixture.authorization(
                    capabilities = setOf("order.write"),
                    locationIds = setOf(seed.otherLocationId)
                )
            )
            http.expect(
                "POST",
                "/api/v1/orders/$otherOrderId/confirm",
                200,
                headers = securityFixture.authorization(
                    capabilities = setOf("order.confirm"),
                    locationIds = setOf(seed.otherLocationId)
                ) + ("Idempotency-Key" to "AUTH-OTHER-CONFIRM-${seed.suffix}")
            )
            http.expect(
                "POST",
                "/api/v1/orders/$otherOrderId/cancel",
                200,
                JsonObject().put("reason", "authorization regression cancellation"),
                securityFixture.authorization(
                    capabilities = setOf("order.cancel"),
                    locationIds = setOf(seed.otherLocationId)
                ) + ("Idempotency-Key" to "AUTH-CANCEL-${seed.suffix}")
            )

            val verifiedActor = "verified-${seed.suffix}"
            val fulfillmentKey = "AUTH-FULFILL-${seed.suffix}"
            val fulfillmentHeaders = securityFixture.authorization(
                capabilities = setOf("order.fulfill"),
                locationIds = setOf(seed.locationId),
                subject = verifiedActor
            ) + ("Idempotency-Key" to fulfillmentKey)
            val fulfillmentBody = JsonObject().put("createdBy", "spoofed-body-actor").put("notes", "ship it")
            val fulfilled = http.expect(
                "POST",
                "/api/v1/orders/$orderId/fulfill",
                200,
                fulfillmentBody,
                fulfillmentHeaders
            ).json!!.getJsonObject("data")
            assertEquals("FULFILLED", fulfilled.getString("status"))
            assertEquals(1, movementCount(orderId))
            assertEquals(verifiedActor, movementActor(orderId))
            assertEquals(1, fulfillIdempotencyCount(orderId))

            val replay = http.expect(
                "POST",
                "/api/v1/orders/$orderId/fulfill",
                200,
                fulfillmentBody,
                fulfillmentHeaders
            ).json!!.getJsonObject("data")
            assertEquals(fulfilled, replay)
            assertEquals(1, movementCount(orderId))

            val differentActorReplay = http.request(
                "POST",
                "/api/v1/orders/$orderId/fulfill",
                fulfillmentBody,
                securityFixture.authorization(
                    capabilities = setOf("order.fulfill"),
                    locationIds = setOf(seed.locationId),
                    subject = "different-${seed.suffix}"
                ) + ("Idempotency-Key" to fulfillmentKey)
            )
            assertEquals(409, differentActorReplay.status)
            assertEquals(1, movementCount(orderId))
            assertEquals(1, fulfillIdempotencyCount(orderId))

            val expiredReplay = http.request(
                "POST",
                "/api/v1/orders/$orderId/fulfill",
                fulfillmentBody,
                mapOf(
                    "Authorization" to "Bearer ${securityFixture.token(
                        capabilities = setOf("order.fulfill"),
                        locationIds = setOf(seed.locationId),
                        subject = verifiedActor,
                        expiresAt = Instant.now().epochSecond - 1
                    )}",
                    "Idempotency-Key" to fulfillmentKey
                )
            )
            assertEquals(401, expiredReplay.status)
            HttpTestSupport.assertErrorEnvelope(requireNotNull(expiredReplay.json), 401, ErrorCodes.UNAUTHENTICATED)

            val scopeLostReplay = http.request(
                "POST",
                "/api/v1/orders/$orderId/fulfill",
                fulfillmentBody,
                securityFixture.authorization(
                    capabilities = setOf("order.fulfill"),
                    locationIds = setOf(seed.otherLocationId),
                    subject = verifiedActor
                ) + ("Idempotency-Key" to fulfillmentKey)
            )
            assertEquals(404, scopeLostReplay.status)
            HttpTestSupport.assertErrorEnvelope(requireNotNull(scopeLostReplay.json), 404, ErrorCodes.RESOURCE_NOT_FOUND)
            assertEquals(1, movementCount(orderId))
            assertEquals(1, fulfillIdempotencyCount(orderId))
        } finally {
            cleanupScopedOrderSeed(seed, orderIds)
        }
    }

    private fun createPosTerminal(locationId: String, terminalCode: String): String {
        val terminalId = UUID.randomUUID().toString()
        pool.preparedQuery(
            """
            INSERT INTO pos_terminal (
                terminal_id, location_id, terminal_code, device_name, is_active, created_at, updated_at
            )
            VALUES ($1, $2, $3, $4, true, NOW(), NOW())
            """.trimIndent()
        ).rxExecute(
            Tuple.of(terminalId, locationId, terminalCode, "HTTP shift terminal $terminalCode")
        ).blockingGet()
        return terminalId
    }

    private fun createScopedOrderSeed(): ScopedOrderSeed {
        val suffix = UUID.randomUUID().toString().replace("-", "").take(8).uppercase()
        val location = locationRepository.createLocation(
            "AUTH-$suffix",
            "Authentication Location $suffix",
            "WAREHOUSE",
            true,
            JsonObject().put("testRun", suffix)
        ).blockingGet()
        val otherLocation = locationRepository.createLocation(
            "AUTH-OTHER-$suffix",
            "Authentication Other Location $suffix",
            "WAREHOUSE",
            true,
            JsonObject().put("testRun", suffix)
        ).blockingGet()
        val sku = "AUTH-$suffix"
        val product = productRepository.createProduct(
            sku,
            "Authentication Product $suffix",
            "STOCK",
            TestDatabase.SEED_UOM_UNIT,
            true,
            JsonObject().put("testRun", suffix)
        ).blockingGet()
        val seed = ScopedOrderSeed(
            suffix,
            location.getString("locationId"),
            otherLocation.getString("locationId"),
            product.getString("productId"),
            sku,
            "AUTH-STOCK-$suffix"
        )
        insertInventoryMovement(seed, seed.locationId, BigDecimal("10"))
        insertInventoryMovement(seed, seed.otherLocationId, BigDecimal("10"))
        return seed
    }

    private fun insertPosStock(productId: String, sku: String, locationId: String, referenceId: String) {
        pool.preparedQuery(
            """
            INSERT INTO inventory_movement (movement_id, product_id, sku, movement_type, from_location_id, to_location_id, quantity, reference_type, reference_id, notes, created_by, created_at)
            VALUES ($1, $2, $3, 'IN', NULL, $4, 10, 'ADJUSTMENT', $5, 'POS command stock', 'test', NOW())
            """.trimIndent()
        ).rxExecute(
            Tuple.tuple()
                .addString(UUID.randomUUID().toString())
                .addString(productId)
                .addString(sku)
                .addString(locationId)
                .addString(referenceId)
        ).blockingGet()
    }

    private fun insertInventoryMovement(seed: ScopedOrderSeed, locationId: String, quantity: BigDecimal) {
        pool.preparedQuery(
            """
            INSERT INTO inventory_movement (movement_id, product_id, sku, movement_type, from_location_id, to_location_id, quantity, reference_type, reference_id, notes, created_by, created_at)
            VALUES ($1, $2, $3, 'IN', NULL, $4, $5, 'ADJUSTMENT', $6, 'authentication scope seed', 'test', NOW())
            """.trimIndent()
        ).rxExecute(
            Tuple.tuple()
                .addString(UUID.randomUUID().toString())
                .addString(seed.productId)
                .addString(seed.sku)
                .addString(locationId)
                .addValue(quantity)
                .addString(seed.stockReference)
        ).blockingGet()
    }

    private fun cleanupScopedOrderSeed(seed: ScopedOrderSeed, orderIds: Collection<String>) {
        orderIds.forEach { orderId ->
            runCatching {
                pool.preparedQuery("DELETE FROM pos_payment_context WHERE payment_id IN (SELECT payment_id FROM payment WHERE sales_order_id = $1)")
                    .rxExecute(Tuple.of(orderId)).blockingGet()
            }
            runCatching { pool.preparedQuery("DELETE FROM pos_order_context WHERE sales_order_id = $1").rxExecute(Tuple.of(orderId)).blockingGet() }
            runCatching { pool.preparedQuery("DELETE FROM payment WHERE sales_order_id = $1").rxExecute(Tuple.of(orderId)).blockingGet() }
            runCatching { pool.preparedQuery("DELETE FROM inventory_movement WHERE reference_id = $1").rxExecute(Tuple.of(orderId)).blockingGet() }
            runCatching { pool.preparedQuery("DELETE FROM sales_order WHERE sales_order_id = $1").rxExecute(Tuple.of(orderId)).blockingGet() }
        }
        runCatching { pool.preparedQuery("DELETE FROM inventory_movement WHERE reference_id = $1").rxExecute(Tuple.of(seed.stockReference)).blockingGet() }
        runCatching { productRepository.deleteProduct(seed.productId).blockingGet() }
        runCatching { locationRepository.deleteLocation(seed.locationId).blockingGet() }
        runCatching { locationRepository.deleteLocation(seed.otherLocationId).blockingGet() }
    }

    private fun orderCount(locationId: String): Long = pool.preparedQuery(
        "SELECT COUNT(*) AS cnt FROM sales_order WHERE location_id = $1"
    ).rxExecute(Tuple.of(locationId)).blockingGet().first().getInteger("cnt").toLong()

    private fun movementCount(orderId: String): Long = pool.preparedQuery(
        "SELECT COUNT(*) AS cnt FROM inventory_movement WHERE reference_id = $1 AND movement_type = 'OUT'"
    ).rxExecute(Tuple.of(orderId)).blockingGet().first().getInteger("cnt").toLong()

    private fun movementActor(orderId: String): String = pool.preparedQuery(
        "SELECT created_by FROM inventory_movement WHERE reference_id = $1 AND movement_type = 'OUT'"
    ).rxExecute(Tuple.of(orderId)).blockingGet().first().getString("created_by")

    private fun fulfillIdempotencyCount(orderId: String): Long = pool.preparedQuery(
        "SELECT COUNT(*) AS cnt FROM order_command_idempotency WHERE sales_order_id = $1 AND command_name = 'fulfillSalesOrder'"
    ).rxExecute(Tuple.of(orderId)).blockingGet().first().getInteger("cnt").toLong()

    private data class ScopedOrderSeed(
        val suffix: String,
        val locationId: String,
        val otherLocationId: String,
        val productId: String,
        val sku: String,
        val stockReference: String
    )
}
