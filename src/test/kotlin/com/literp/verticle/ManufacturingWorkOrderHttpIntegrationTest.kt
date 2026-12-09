package com.literp.verticle

import com.literp.common.ErrorCodes
import com.literp.test.HttpResult
import com.literp.test.HttpTestSupport
import com.literp.test.ManufacturingWorkOrderReadFixtures
import com.literp.test.SecurityTestFixture
import com.literp.test.TestDatabase
import io.vertx.core.Vertx
import io.vertx.core.json.JsonObject
import io.vertx.rxjava3.sqlclient.Pool
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import java.math.BigDecimal
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import io.vertx.rxjava3.core.Vertx as RxVertx

/**
 * Task 05.5 HTTP coverage. planWorkOrder (Chunk 4), startWorkOrder and cancelWorkOrder (Chunk 5), startProductionRun
 * (Chunk 6), and completeProductionRun and completeWorkOrder (Chunk 7) are the six implemented commands. No write
 * returns 501 for an authorized request. The four reads run through the production router and service proxy.
 * Database-backed read tests need the confirmed literp_task055_<UTC14> database in both
 * LITERP_TEST_PG_DATABASE and LITERP_PG_DATABASE (G3-B/G3-C). Without it they skip with a reason.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class ManufacturingWorkOrderHttpIntegrationTest {
    private lateinit var coreVertx: Vertx
    private lateinit var rxVertx: RxVertx
    private lateinit var deploymentId: String
    private lateinit var securityFixture: SecurityTestFixture
    private lateinit var http: HttpTestSupport
    private var readPool: Pool? = null
    private var readSeed: ManufacturingWorkOrderReadFixtures.Seed? = null
    private var readApiFixtures: ManufacturingWorkOrderReadFixtures.ApiFixtures? = null

    @BeforeAll
    fun setUp() {
        coreVertx = Vertx.vertx()
        rxVertx = RxVertx.newInstance(coreVertx)
        // HttpServerVerticle reads Config() on start, which fails without LITERP_PG_* or cfg.properties (the CI
        // Build job has neither and no database). Skip like the sibling HTTP classes when no database is reachable.
        val availabilityProbe = TestDatabase.createPool(rxVertx)
        try {
            TestDatabase.assumeAvailable(availabilityProbe)
        } finally {
            availabilityProbe.rxClose().blockingAwait()
        }
        securityFixture = SecurityTestFixture(coreVertx)
        deploymentId = coreVertx.deployVerticle(HttpServerVerticle(rxVertx, securityFixture.securityHandler))
            .toCompletionStage()
            .toCompletableFuture()
            .get()
        http = HttpTestSupport("http://127.0.0.1:8010")
    }

    @AfterAll
    fun tearDown() {
        readPool?.let { pool ->
            ManufacturingWorkOrderReadFixtures.deleteApiFixtures(pool, readApiFixtures)
            pool.rxClose().blockingAwait()
        }
        if (::deploymentId.isInitialized && ::coreVertx.isInitialized) {
            coreVertx.undeploy(deploymentId)
                .toCompletionStage()
                .toCompletableFuture()
                .get()
        }
        if (::securityFixture.isInitialized) {
            securityFixture.close()
        }
        if (::coreVertx.isInitialized) {
            coreVertx.close().toCompletionStage().toCompletableFuture().get()
        }
    }

    @Test
    fun everyWorkOrderOperationRejectsAnonymousRequestsWithChallengeAndEnvelope() {
        allEndpoints().forEach { endpoint ->
            val response = http.request(endpoint.method, endpoint.path, endpoint.body, endpoint.headers(emptyMap()))

            assertEquals(401, response.status, "Expected anonymous ${endpoint.operationId} to be rejected")
            HttpTestSupport.assertErrorEnvelope(requireNotNull(response.json), 401, ErrorCodes.UNAUTHENTICATED)
            assertEquals("Bearer", response.header("WWW-Authenticate"))
        }
    }

    @Test
    fun everyWorkOrderOperationRefusesPrincipalsWithoutTheExactCapability() {
        allEndpoints().forEach { endpoint ->
            val withoutCapability = SecurityTestFixture.ALL_CAPABILITIES - endpoint.capability
            val auth = securityFixture.authorization(capabilities = withoutCapability)

            val response = http.request(endpoint.method, endpoint.path, endpoint.body, endpoint.headers(auth))

            assertEquals(403, response.status, "Expected ${endpoint.operationId} without ${endpoint.capability} to be refused")
            HttpTestSupport.assertErrorEnvelope(requireNotNull(response.json), 403, ErrorCodes.FORBIDDEN)
        }
    }

    @Test
    fun everyWriteIsImplementedAndNoAuthorizedWriteReturnsNotImplemented() {
        assertEquals(endpoints().map { it.operationId }.toSet(), IMPLEMENTED_COMMANDS, "All six writes must be implemented")
        endpoints().forEach { endpoint ->
            val response = http.request(endpoint.method, endpoint.path, endpoint.body, endpoint.headers(authorized(endpoint)))

            assertFalse(response.status == 501, "Authorized ${endpoint.operationId} must not return 501: ${response.rawBody}")
        }
    }

    @Test
    fun resourceScopedOperationsRefusePrincipalsWithoutLocationGrants() {
        allEndpoints().forEach { endpoint ->
            val auth = securityFixture.authorization(
                capabilities = setOf(endpoint.capability),
                locationIds = emptySet(),
                operator = true
            )

            val response = http.request(endpoint.method, endpoint.path, endpoint.body, endpoint.headers(auth))

            assertEquals(403, response.status, "Expected ${endpoint.operationId} without location grants to be refused")
            HttpTestSupport.assertErrorEnvelope(requireNotNull(response.json), 403, ErrorCodes.FORBIDDEN)
        }
    }

    @Test
    fun runCommandsRequireAHumanOperatorPrincipal() {
        endpoints().filter { it.operatorOnly }.forEach { endpoint ->
            val serviceOperator = securityFixture.authorization(
                capabilities = setOf(endpoint.capability),
                operator = true,
                principalKind = "service"
            )
            val service = securityFixture.authorization(
                capabilities = setOf(endpoint.capability),
                operator = false,
                principalKind = "service"
            )
            val nonOperatorHuman = securityFixture.authorization(
                capabilities = setOf(endpoint.capability),
                operator = false,
                principalKind = "human"
            )

            listOf("service with operator flag" to serviceOperator, "service" to service, "non-operator human" to nonOperatorHuman)
                .forEach { (label, auth) ->
                    val response = http.request(endpoint.method, endpoint.path, endpoint.body, endpoint.headers(auth))
                    assertEquals(403, response.status, "Expected ${endpoint.operationId} to refuse $label")
                    HttpTestSupport.assertErrorEnvelope(requireNotNull(response.json), 403, ErrorCodes.FORBIDDEN)
                }

        }
    }

    @Test
    fun writesWithoutIdempotencyKeyAreRejectedByTheRouter() {
        endpoints().filter { it.idempotent }.forEach { endpoint ->
            val response = http.request(endpoint.method, endpoint.path, endpoint.body, authorized(endpoint))

            assertEquals(400, response.status, "Expected ${endpoint.operationId} without Idempotency-Key to be rejected")
            HttpTestSupport.assertErrorEnvelope(requireNotNull(response.json), 400, ErrorCodes.VALIDATION_ERROR)
        }
    }

    @Test
    fun planRejectsClientSuppliedProductIdentityAndCancelRejectsBlankReason() {
        val plan = endpoints().first { it.operationId == "planWorkOrder" }
        val withProductId = planBody().put("productId", UUID.randomUUID().toString())
        val productIdResponse = http.request(plan.method, plan.path, withProductId, plan.headers(authorized(plan)))
        assertEquals(400, productIdResponse.status, "planWorkOrder must reject a client-supplied productId")
        HttpTestSupport.assertErrorEnvelope(requireNotNull(productIdResponse.json), 400, ErrorCodes.VALIDATION_ERROR)

        val cancel = endpoints().first { it.operationId == "cancelWorkOrder" }
        val blankReason = JsonObject().put("reason", "   ")
        val blankResponse = http.request(cancel.method, cancel.path, blankReason, cancel.headers(authorized(cancel)))
        assertEquals(400, blankResponse.status, "cancelWorkOrder must reject a blank reason")
        HttpTestSupport.assertErrorEnvelope(requireNotNull(blankResponse.json), 400, ErrorCodes.VALIDATION_ERROR)
    }

    @Test
    fun planCreatesAPlannedOrderAndTheSameKeyReplaysItOrConflictsOnAChangedPayload() {
        val fixtures = readFixtures()
        val key = "plan-http-${UUID.randomUUID()}"
        val auth = planAuth(setOf(fixtures.seed.locationId)) + (IDEMPOTENCY_KEY_HEADER to key)
        val body = planRequestBody(fixtures.seed.bomId, fixtures.seed.locationId)

        val created = http.request("POST", WORK_ORDERS, body, auth)

        assertEquals(201, created.status, created.rawBody)
        val data = requireNotNull(created.json).getJsonObject("data")
        assertEquals("PLANNED", data.getString("status"))
        assertEquals("API", data.getString("recordOrigin"))
        assertEquals(fixtures.seed.locationId, data.getString("locationId"))
        assertEquals(fixtures.seed.bomId, data.getString("bomId"))
        assertTrue(Regex("^WO-[0-9]+$").matches(data.getString("workOrderNumber")))

        // The replay carries its own request ID: the saved body is returned, and the response echoes the current ID.
        val replayRequestId = UUID.randomUUID().toString()
        val replay = http.request("POST", WORK_ORDERS, body, auth + ("X-Request-ID" to replayRequestId))
        assertEquals(201, replay.status, replay.rawBody)
        assertEquals(data.getString("workOrderId"), requireNotNull(replay.json).getJsonObject("data").getString("workOrderId"))
        assertEquals(replayRequestId, replay.header("X-Request-ID"))

        val changed = http.request("POST", WORK_ORDERS, planRequestBody(fixtures.seed.bomId, fixtures.seed.locationId, "11.000"), auth)
        assertEquals(409, changed.status, changed.rawBody)
        HttpTestSupport.assertErrorEnvelope(requireNotNull(changed.json), 409, ErrorCodes.CONFLICT)
    }

    @Test
    fun planRefusesALocationOutsideTheGrantAndAMissingLocation() {
        val fixtures = readFixtures()
        val auth = planAuth(setOf(fixtures.seed.locationId)) + (IDEMPOTENCY_KEY_HEADER to "plan-http-${UUID.randomUUID()}")

        val outside = http.request("POST", WORK_ORDERS, planRequestBody(fixtures.seed.bomId, fixtures.seed.otherLocationId), auth)
        assertEquals(403, outside.status, outside.rawBody)
        HttpTestSupport.assertErrorEnvelope(requireNotNull(outside.json), 403, ErrorCodes.FORBIDDEN)

        val withoutLocation = planRequestBody(fixtures.seed.bomId, fixtures.seed.locationId).also { it.remove("locationId") }
        val missing = http.request("POST", WORK_ORDERS, withoutLocation, auth)
        assertEquals(400, missing.status, missing.rawBody)
        HttpTestSupport.assertErrorEnvelope(requireNotNull(missing.json), 400, ErrorCodes.VALIDATION_ERROR)
    }

    @Test
    fun planWithAnUnknownBillOfMaterialIsNotFoundWithoutEchoingTheIdentifier() {
        val fixtures = readFixtures()
        val auth = planAuth(setOf(fixtures.seed.locationId)) + (IDEMPOTENCY_KEY_HEADER to "plan-http-${UUID.randomUUID()}")
        val missing = UUID.randomUUID().toString()

        val response = http.request("POST", WORK_ORDERS, planRequestBody(missing, fixtures.seed.locationId), auth)

        assertEquals(404, response.status, response.rawBody)
        HttpTestSupport.assertErrorEnvelope(requireNotNull(response.json), 404, ErrorCodes.RESOURCE_NOT_FOUND)
        assertFalse(response.rawBody.contains(missing), "Not-found must not echo the identifier")
    }

    @Test
    fun planRejectsAnOverlongIdempotencyKeyWith400() {
        val fixtures = readFixtures()
        val auth = planAuth(setOf(fixtures.seed.locationId)) + (IDEMPOTENCY_KEY_HEADER to "k".repeat(129))

        val response = http.request("POST", WORK_ORDERS, planRequestBody(fixtures.seed.bomId, fixtures.seed.locationId), auth)

        assertEquals(400, response.status, response.rawBody)
        HttpTestSupport.assertErrorEnvelope(requireNotNull(response.json), 400, ErrorCodes.VALIDATION_ERROR)
    }

    @Test
    fun listWorkOrdersReturnsAuthorizedRowsInThePaginationEnvelope() {
        val fixtures = readFixtures()
        val auth = readerAuth(setOf(fixtures.seed.locationId))

        val response = http.request("GET", "$WORK_ORDERS?page=0&size=2", null, auth)

        assertEquals(200, response.status, response.rawBody)
        val json = requireNotNull(response.json)
        val data = json.getJsonArray("data")
        assertEquals(2, data.size())
        assertEquals(2, json.getJsonObject("pagination").getInteger("size"))
        assertTrue(json.getJsonObject("pagination").getLong("totalElements") >= 3L)
        data.forEach { item -> assertEquals(fixtures.seed.locationId, (item as JsonObject).getString("locationId")) }
    }

    @Test
    fun getWorkOrderReturnsSummaryAndRecordOriginForApiAndLegacyRows() {
        val fixtures = readFixtures()
        val auth = readerAuth(setOf(fixtures.seed.locationId))

        val api = http.request("GET", "$WORK_ORDERS/${fixtures.api.inProgressWorkOrderId}", null, auth)
        assertEquals(200, api.status, api.rawBody)
        val apiData = requireNotNull(api.json).getJsonObject("data")
        assertEquals("API", apiData.getString("recordOrigin"))
        assertEquals("IN_PROGRESS", apiData.getString("status"))
        val summary = apiData.getJsonObject("summary")
        assertDecimal("11.000", summary.number("goodOutput"))
        assertDecimal("13.000", summary.number("attemptedOutput"))
        assertDecimal("84.62", summary.number("yieldPercentage"))
        assertDecimal("1.000", summary.number("planVariance"))

        val legacy = http.request("GET", "$WORK_ORDERS/${fixtures.seed.legacyWorkOrderId}", null, auth)
        assertEquals(200, legacy.status, legacy.rawBody)
        val legacyData = requireNotNull(legacy.json).getJsonObject("data")
        assertEquals("LEGACY", legacyData.getString("recordOrigin"))
        assertNull(legacyData.getValue("executionSnapshot"))
        assertNull(legacyData.getValue("startedBySubject"))
    }

    @Test
    fun locationFilterOutsideTheGrantIsForbiddenAndInsideTheGrantIsAccepted() {
        val fixtures = readFixtures()
        val auth = readerAuth(setOf(fixtures.seed.locationId))

        val outside = http.request("GET", "$WORK_ORDERS?locationId=${fixtures.seed.otherLocationId}", null, auth)
        assertEquals(403, outside.status, outside.rawBody)
        HttpTestSupport.assertErrorEnvelope(requireNotNull(outside.json), 403, ErrorCodes.FORBIDDEN)

        val inside = http.request("GET", "$WORK_ORDERS?locationId=${fixtures.seed.locationId}", null, auth)
        assertEquals(200, inside.status, inside.rawBody)
    }

    @Test
    fun crossLocationPrincipalSeesNothingAndGetsNotFoundForWorkOrdersAndRuns() {
        val fixtures = readFixtures()
        val auth = readerAuth(setOf(fixtures.seed.otherLocationId))

        val list = http.request("GET", WORK_ORDERS, null, auth)
        assertEquals(200, list.status, list.rawBody)
        val rows = requireNotNull(list.json).getJsonArray("data")
        assertTrue(rows.none { (it as JsonObject).getString("locationId") == fixtures.seed.locationId })

        val workOrder = "$WORK_ORDERS/${fixtures.api.inProgressWorkOrderId}"
        listOf(
            "GET $workOrder",
            "GET $workOrder/runs",
            "GET $workOrder/runs/${fixtures.api.firstRunId}"
        ).forEach { request ->
            val (method, path) = request.split(" ", limit = 2)
            val response = http.request(method, path, null, auth)
            assertEquals(404, response.status, "Expected $request to be not found outside the grant: ${response.rawBody}")
            HttpTestSupport.assertErrorEnvelope(requireNotNull(response.json), 404, ErrorCodes.RESOURCE_NOT_FOUND)
            assertFalse(response.rawBody.contains(fixtures.api.inProgressWorkOrderId), "Not-found must not echo the identifier")
        }
    }

    @Test
    fun runReadsEnforceTheParentRunPairAndYieldShape() {
        val fixtures = readFixtures()
        val auth = readerAuth(setOf(fixtures.seed.locationId))
        val parent = "$WORK_ORDERS/${fixtures.api.inProgressWorkOrderId}"

        val runs = http.request("GET", "$parent/runs?page=0&size=20", null, auth)
        assertEquals(200, runs.status, runs.rawBody)
        assertEquals(3, requireNotNull(runs.json).getJsonArray("data").size())

        val completed = http.request("GET", "$parent/runs/${fixtures.api.firstRunId}", null, auth)
        assertEquals(200, completed.status, completed.rawBody)
        assertDecimal("80.00", requireNotNull(completed.json).getJsonObject("data").number("yieldPercentage"))

        val wrongParent = "$WORK_ORDERS/${fixtures.api.allScrapWorkOrderId}/runs/${fixtures.api.firstRunId}"
        val mismatch = http.request("GET", wrongParent, null, auth)
        assertEquals(404, mismatch.status, mismatch.rawBody)
        HttpTestSupport.assertErrorEnvelope(requireNotNull(mismatch.json), 404, ErrorCodes.RESOURCE_NOT_FOUND)
    }

    @Test
    fun unknownWorkOrderIsNotFoundWithoutEchoingTheIdentifier() {
        val fixtures = readFixtures()
        val auth = readerAuth(setOf(fixtures.seed.locationId))
        val missing = UUID.randomUUID().toString()

        val response = http.request("GET", "$WORK_ORDERS/$missing", null, auth)

        assertEquals(404, response.status, response.rawBody)
        HttpTestSupport.assertErrorEnvelope(requireNotNull(response.json), 404, ErrorCodes.RESOURCE_NOT_FOUND)
        assertFalse(response.rawBody.contains(missing))
    }

    @Test
    fun invalidPaginationSortAndStatusAreRejectedWith400() {
        val fixtures = readFixtures()
        val auth = readerAuth(setOf(fixtures.seed.locationId))
        listOf(
            "$WORK_ORDERS?size=0",
            "$WORK_ORDERS?size=101",
            "$WORK_ORDERS?page=-1",
            "$WORK_ORDERS?sort=bogus,asc",
            "$WORK_ORDERS?status=BOGUS",
            "$WORK_ORDERS/${fixtures.api.inProgressWorkOrderId}/runs?status=DONE"
        ).forEach { path ->
            val response = http.request("GET", path, null, auth)
            assertEquals(400, response.status, "Expected 400 for $path: ${response.rawBody}")
            HttpTestSupport.assertErrorEnvelope(requireNotNull(response.json), 400, ErrorCodes.VALIDATION_ERROR)
        }
    }

    @Test
    fun startAndCancelRunThroughTheRouterWithReplayAndConflictRules() {
        val fixtures = readFixtures()
        val planned = http.request(
            "POST",
            WORK_ORDERS,
            planRequestBody(fixtures.seed.bomId, fixtures.seed.locationId),
            planAuth(setOf(fixtures.seed.locationId)) + (IDEMPOTENCY_KEY_HEADER to "lifecycle-plan-${UUID.randomUUID()}")
        )
        assertEquals(201, planned.status, planned.rawBody)
        val path = "$WORK_ORDERS/${requireNotNull(planned.json).getJsonObject("data").getString("workOrderId")}"

        val startAuth = commandAuth(START_CAPABILITY, fixtures.seed.locationId) +
            (IDEMPOTENCY_KEY_HEADER to "lifecycle-start-${UUID.randomUUID()}")
        val started = http.request("POST", "$path/start", null, startAuth)
        assertEquals(200, started.status, started.rawBody)
        val startedData = requireNotNull(started.json).getJsonObject("data")
        assertEquals("IN_PROGRESS", startedData.getString("status"))
        assertTrue(startedData.getString("actualStart") != null, "actualStart must be set by the start")

        // A replay carries the current request ID and returns the saved state.
        val replayRequestId = UUID.randomUUID().toString()
        val replay = http.request("POST", "$path/start", null, startAuth + ("X-Request-ID" to replayRequestId))
        assertEquals(200, replay.status, replay.rawBody)
        assertEquals(
            startedData.getString("actualStart"),
            requireNotNull(replay.json).getJsonObject("data").getString("actualStart")
        )
        assertEquals(replayRequestId, replay.header("X-Request-ID"))

        val cancelAuth = commandAuth(CANCEL_CAPABILITY, fixtures.seed.locationId) +
            (IDEMPOTENCY_KEY_HEADER to "lifecycle-cancel-${UUID.randomUUID()}")
        val cancelled = http.request("POST", "$path/cancel", JsonObject().put("reason", "Line down"), cancelAuth)
        assertEquals(200, cancelled.status, cancelled.rawBody)
        val cancelledData = requireNotNull(cancelled.json).getJsonObject("data")
        assertEquals("CANCELLED", cancelledData.getString("status"))
        assertEquals(startedData.getString("actualStart"), cancelledData.getString("actualStart"))

        val restart = http.request(
            "POST",
            "$path/start",
            null,
            commandAuth(START_CAPABILITY, fixtures.seed.locationId) + (IDEMPOTENCY_KEY_HEADER to "lifecycle-restart-${UUID.randomUUID()}")
        )
        assertEquals(409, restart.status, restart.rawBody)
        HttpTestSupport.assertErrorEnvelope(requireNotNull(restart.json), 409, ErrorCodes.CONFLICT)
    }

    @Test
    fun startAndCancelOutsideTheGrantAreNotFoundAndTheBodyRulesAreEnforced() {
        val fixtures = readFixtures()
        val planned = http.request(
            "POST",
            WORK_ORDERS,
            planRequestBody(fixtures.seed.bomId, fixtures.seed.locationId),
            planAuth(setOf(fixtures.seed.locationId)) + (IDEMPOTENCY_KEY_HEADER to "lifecycle-scope-${UUID.randomUUID()}")
        )
        assertEquals(201, planned.status, planned.rawBody)
        val workOrderId = requireNotNull(planned.json).getJsonObject("data").getString("workOrderId")
        val path = "$WORK_ORDERS/$workOrderId"

        val outside = commandAuth(START_CAPABILITY, fixtures.seed.otherLocationId) +
            (IDEMPOTENCY_KEY_HEADER to "lifecycle-outside-${UUID.randomUUID()}")
        val notFound = http.request("POST", "$path/start", null, outside)
        assertEquals(404, notFound.status, notFound.rawBody)
        HttpTestSupport.assertErrorEnvelope(requireNotNull(notFound.json), 404, ErrorCodes.RESOURCE_NOT_FOUND)
        assertFalse(notFound.rawBody.contains(workOrderId), "Not-found must not echo the identifier")

        val startWithFields = http.request(
            "POST",
            "$path/start",
            JsonObject().put("note", "not accepted"),
            commandAuth(START_CAPABILITY, fixtures.seed.locationId) + (IDEMPOTENCY_KEY_HEADER to "lifecycle-fields-${UUID.randomUUID()}")
        )
        assertEquals(400, startWithFields.status, startWithFields.rawBody)
        HttpTestSupport.assertErrorEnvelope(requireNotNull(startWithFields.json), 400, ErrorCodes.VALIDATION_ERROR)

        val longReason = http.request(
            "POST",
            "$path/cancel",
            JsonObject().put("reason", "r".repeat(501)),
            commandAuth(CANCEL_CAPABILITY, fixtures.seed.locationId) + (IDEMPOTENCY_KEY_HEADER to "lifecycle-long-${UUID.randomUUID()}")
        )
        assertEquals(400, longReason.status, longReason.rawBody)
        HttpTestSupport.assertErrorEnvelope(requireNotNull(longReason.json), 400, ErrorCodes.VALIDATION_ERROR)
    }

    @Test
    fun startProductionRunThroughTheRouterReplaysAndRefusesASecondOpenRun() {
        val fixtures = readFixtures()
        val planned = http.request(
            "POST",
            WORK_ORDERS,
            planRequestBody(fixtures.seed.bomId, fixtures.seed.locationId),
            planAuth(setOf(fixtures.seed.locationId)) + (IDEMPOTENCY_KEY_HEADER to "run-plan-${UUID.randomUUID()}")
        )
        assertEquals(201, planned.status, planned.rawBody)
        val path = "$WORK_ORDERS/${requireNotNull(planned.json).getJsonObject("data").getString("workOrderId")}"

        val started = http.request(
            "POST",
            "$path/start",
            null,
            commandAuth(START_CAPABILITY, fixtures.seed.locationId) + (IDEMPOTENCY_KEY_HEADER to "run-start-${UUID.randomUUID()}")
        )
        assertEquals(200, started.status, started.rawBody)
        val actualStart = requireNotNull(started.json).getJsonObject("data").getString("actualStart")

        val runKey = "run-http-${UUID.randomUUID()}"
        val runHeaders = runAuth(fixtures.seed.locationId) + (IDEMPOTENCY_KEY_HEADER to runKey)
        val run = http.request("POST", "$path/runs", null, runHeaders)
        assertEquals(201, run.status, run.rawBody)
        val runData = requireNotNull(run.json).getJsonObject("data")
        assertEquals("IN_PROGRESS", runData.getString("status"))
        assertEquals("API", runData.getString("recordOrigin"))
        assertNull(runData.getValue("operatorId"))
        assertDecimal("0.000", runData.number("outputQuantity"))
        assertDecimal("0.000", runData.number("scrapQuantity"))
        assertNull(runData.getValue("yieldPercentage"))

        // A replay carries the current request ID and returns the saved run.
        val replayRequestId = UUID.randomUUID().toString()
        val replay = http.request("POST", "$path/runs", null, runHeaders + ("X-Request-ID" to replayRequestId))
        assertEquals(201, replay.status, replay.rawBody)
        assertEquals(runData.getString("runId"), requireNotNull(replay.json).getJsonObject("data").getString("runId"))
        assertEquals(replayRequestId, replay.header("X-Request-ID"))

        // A new key while the run is open is refused: one open run maximum.
        val second = http.request(
            "POST",
            "$path/runs",
            null,
            runAuth(fixtures.seed.locationId) + (IDEMPOTENCY_KEY_HEADER to "run-second-${UUID.randomUUID()}")
        )
        assertEquals(409, second.status, second.rawBody)
        HttpTestSupport.assertErrorEnvelope(requireNotNull(second.json), 409, ErrorCodes.CONFLICT)

        // Cancellation is refused once a run exists, and the parent keeps its state and actual start.
        val cancel = http.request(
            "POST",
            "$path/cancel",
            JsonObject().put("reason", "Run is open"),
            commandAuth(CANCEL_CAPABILITY, fixtures.seed.locationId) + (IDEMPOTENCY_KEY_HEADER to "run-cancel-${UUID.randomUUID()}")
        )
        assertEquals(409, cancel.status, cancel.rawBody)
        HttpTestSupport.assertErrorEnvelope(requireNotNull(cancel.json), 409, ErrorCodes.CONFLICT)

        val parent = requireNotNull(http.request("GET", path, null, readerAuth(setOf(fixtures.seed.locationId))).json)
            .getJsonObject("data")
        assertEquals("IN_PROGRESS", parent.getString("status"))
        assertEquals(actualStart, parent.getString("actualStart"))
    }

    @Test
    fun startProductionRunOutsideTheGrantIsNotFoundAndBodyFieldsAreRefused() {
        val fixtures = readFixtures()
        val planned = http.request(
            "POST",
            WORK_ORDERS,
            planRequestBody(fixtures.seed.bomId, fixtures.seed.locationId),
            planAuth(setOf(fixtures.seed.locationId)) + (IDEMPOTENCY_KEY_HEADER to "run-scope-plan-${UUID.randomUUID()}")
        )
        assertEquals(201, planned.status, planned.rawBody)
        val workOrderId = requireNotNull(planned.json).getJsonObject("data").getString("workOrderId")
        val path = "$WORK_ORDERS/$workOrderId"

        val outside = http.request(
            "POST",
            "$path/runs",
            null,
            runAuth(fixtures.seed.otherLocationId) + (IDEMPOTENCY_KEY_HEADER to "run-outside-${UUID.randomUUID()}")
        )
        assertEquals(404, outside.status, outside.rawBody)
        HttpTestSupport.assertErrorEnvelope(requireNotNull(outside.json), 404, ErrorCodes.RESOURCE_NOT_FOUND)
        assertFalse(outside.rawBody.contains(workOrderId), "Not-found must not echo the identifier")

        val withFields = http.request(
            "POST",
            "$path/runs",
            JsonObject().put("operatorId", "someone-else"),
            runAuth(fixtures.seed.locationId) + (IDEMPOTENCY_KEY_HEADER to "run-fields-${UUID.randomUUID()}")
        )
        assertEquals(400, withFields.status, withFields.rawBody)
        HttpTestSupport.assertErrorEnvelope(requireNotNull(withFields.json), 400, ErrorCodes.VALIDATION_ERROR)
    }

    @Test
    fun completeRunAndCompleteOrderThroughTheRouterCloseTheOrderAndReplayTheSavedResponses() {
        val fixtures = readFixtures()
        val location = fixtures.seed.locationId
        val path = startedOrderPath("router-close", fixtures.seed.bomId, location)
        val runId = startedRunId(path, "router-close", location)
        val runKey = "router-close-run-${UUID.randomUUID()}"
        val runBody = JsonObject().put("outputQuantity", "8.000").put("scrapQuantity", "2.000")

        val run = completeRun(path, runId, runKey, runBody, location)
        assertEquals(200, run.status, run.rawBody)
        val runData = requireNotNull(run.json).getJsonObject("data")
        assertEquals("COMPLETED", runData.getString("status"))
        assertEquals("API", runData.getString("recordOrigin"))
        assertDecimal("8.000", runData.number("outputQuantity"))
        assertDecimal("2.000", runData.number("scrapQuantity"))
        assertDecimal("80.00", runData.number("yieldPercentage"))

        val runReplay = completeRun(path, runId, runKey, runBody, location)
        assertEquals(200, runReplay.status, runReplay.rawBody)
        assertEquals(runData, requireNotNull(runReplay.json).getJsonObject("data"), "A replay returns the saved run")

        val orderKey = "router-close-order-${UUID.randomUUID()}"
        val order = completeOrder(path, orderKey, null, location)
        assertEquals(200, order.status, order.rawBody)
        val orderData = requireNotNull(order.json).getJsonObject("data")
        assertEquals("COMPLETED", orderData.getString("status"))
        assertDecimal("8.000", orderData.number("actualQuantity"))
        assertTrue(orderData.getString("actualEnd") != null, "actualEnd is the completion time")

        val orderReplay = completeOrder(path, orderKey, null, location)
        assertEquals(200, orderReplay.status, orderReplay.rawBody)
        assertEquals(orderData, requireNotNull(orderReplay.json).getJsonObject("data"))

        // A closed order takes no new run.
        val lateRun = http.request(
            "POST",
            "$path/runs",
            null,
            runAuth(location) + (IDEMPOTENCY_KEY_HEADER to "router-close-late-${UUID.randomUUID()}")
        )
        assertEquals(409, lateRun.status, lateRun.rawBody)
        HttpTestSupport.assertErrorEnvelope(requireNotNull(lateRun.json), 409, ErrorCodes.CONFLICT)
    }

    @Test
    fun twoRunsCompleteOverHttpWithOwnResultsWeightedTotalsAndNoMovementEffects() {
        val fixtures = readFixtures()
        val location = fixtures.seed.locationId
        val path = startedOrderPath("two-run", fixtures.seed.bomId, location)
        val before = movementRowCounts()

        val firstRunId = startedRunId(path, "two-run-first", location)
        val first = completeRun(
            path,
            firstRunId,
            "two-run-first-result-${UUID.randomUUID()}",
            JsonObject().put("outputQuantity", "8.000").put("scrapQuantity", "2.000"),
            location
        )
        assertEquals(200, first.status, first.rawBody)
        assertDecimal("80.00", requireNotNull(first.json).getJsonObject("data").number("yieldPercentage"))

        // A different result on the completed first run conflicts and changes nothing.
        val changed = completeRun(
            path,
            firstRunId,
            "two-run-first-changed-${UUID.randomUUID()}",
            JsonObject().put("outputQuantity", "9.000").put("scrapQuantity", "1.000"),
            location
        )
        assertEquals(409, changed.status, changed.rawBody)
        HttpTestSupport.assertErrorEnvelope(requireNotNull(changed.json), 409, ErrorCodes.CONFLICT)

        val secondRunId = startedRunId(path, "two-run-second", location)
        val second = completeRun(
            path,
            secondRunId,
            "two-run-second-result-${UUID.randomUUID()}",
            JsonObject().put("outputQuantity", "3.000").put("scrapQuantity", "3.000"),
            location
        )
        assertEquals(200, second.status, second.rawBody)
        assertDecimal("50.00", requireNotNull(second.json).getJsonObject("data").number("yieldPercentage"))

        val orderKey = "two-run-order-${UUID.randomUUID()}"
        val order = completeOrder(path, orderKey, null, location)
        assertEquals(200, order.status, order.rawBody)
        val orderData = requireNotNull(order.json).getJsonObject("data")
        assertEquals("COMPLETED", orderData.getString("status"))
        assertDecimal("11.000", orderData.number("actualQuantity"))
        // The summary is weighted from totals (11 of 16), not the mean of the run yields (80 and 50).
        val summary = orderData.getJsonObject("summary")
        assertDecimal("11.000", summary.number("goodOutput"))
        assertDecimal("5.000", summary.number("scrapOutput"))
        assertDecimal("16.000", summary.number("attemptedOutput"))
        assertDecimal("68.75", summary.number("yieldPercentage"))

        val orderReplay = completeOrder(path, orderKey, null, location)
        assertEquals(200, orderReplay.status, orderReplay.rawBody)
        assertEquals(orderData, requireNotNull(orderReplay.json).getJsonObject("data"), "A replay returns the saved order")

        // Each run keeps its own immutable result after the order closes.
        val readAuth = readerAuth(setOf(location))
        val firstRead = http.request("GET", "$path/runs/$firstRunId", null, readAuth)
        assertEquals(200, firstRead.status, firstRead.rawBody)
        val firstData = requireNotNull(firstRead.json).getJsonObject("data")
        assertDecimal("8.000", firstData.number("outputQuantity"))
        assertDecimal("2.000", firstData.number("scrapQuantity"))
        assertDecimal("80.00", firstData.number("yieldPercentage"))
        val secondRead = http.request("GET", "$path/runs/$secondRunId", null, readAuth)
        assertEquals(200, secondRead.status, secondRead.rawBody)
        val secondData = requireNotNull(secondRead.json).getJsonObject("data")
        assertDecimal("3.000", secondData.number("outputQuantity"))
        assertDecimal("3.000", secondData.number("scrapQuantity"))
        assertDecimal("50.00", secondData.number("yieldPercentage"))

        assertEquals(
            before,
            movementRowCounts(),
            "Two runs and the closure must not write any stock, reservation, or payment row"
        )
    }

    @Test
    fun cancelBeforeAnyRunRefusesRunStartAndOrderCompletionOverHttp() {
        val fixtures = readFixtures()
        val location = fixtures.seed.locationId
        val planned = http.request(
            "POST",
            WORK_ORDERS,
            planRequestBody(fixtures.seed.bomId, location),
            planAuth(setOf(location)) + (IDEMPOTENCY_KEY_HEADER to "cancel-first-plan-${UUID.randomUUID()}")
        )
        assertEquals(201, planned.status, planned.rawBody)
        val path = "$WORK_ORDERS/${requireNotNull(planned.json).getJsonObject("data").getString("workOrderId")}"

        val cancelled = http.request(
            "POST",
            "$path/cancel",
            JsonObject().put("reason", "Cancelled before any run"),
            commandAuth(CANCEL_CAPABILITY, location) + (IDEMPOTENCY_KEY_HEADER to "cancel-first-cancel-${UUID.randomUUID()}")
        )
        assertEquals(200, cancelled.status, cancelled.rawBody)
        val cancelledData = requireNotNull(cancelled.json).getJsonObject("data")
        assertEquals("CANCELLED", cancelledData.getString("status"))
        assertNull(cancelledData.getValue("actualStart"), "A cancelled planned order never started")

        val lateRun = http.request(
            "POST",
            "$path/runs",
            null,
            runAuth(location) + (IDEMPOTENCY_KEY_HEADER to "cancel-first-run-${UUID.randomUUID()}")
        )
        assertEquals(409, lateRun.status, lateRun.rawBody)
        HttpTestSupport.assertErrorEnvelope(requireNotNull(lateRun.json), 409, ErrorCodes.CONFLICT)

        val lateOrder = completeOrder(path, "cancel-first-complete-${UUID.randomUUID()}", null, location)
        assertEquals(409, lateOrder.status, lateOrder.rawBody)
        HttpTestSupport.assertErrorEnvelope(requireNotNull(lateOrder.json), 409, ErrorCodes.CONFLICT)
    }

    @Test
    fun quantitiesAreReturnedAsJsonNumberTokensNotQuotedStrings() {
        val fixtures = readFixtures()
        val location = fixtures.seed.locationId
        val path = startedOrderPath("wire-shape", fixtures.seed.bomId, location)
        val runId = startedRunId(path, "wire-shape", location)
        val completed = completeRun(
            path,
            runId,
            "wire-shape-result-${UUID.randomUUID()}",
            JsonObject().put("outputQuantity", "8.000").put("scrapQuantity", "2.000"),
            location
        )
        assertEquals(200, completed.status, completed.rawBody)
        val readAuth = readerAuth(setOf(location))

        // The raw text is inspected, so a quoted string cannot be hidden by JSON parsing. The scale is not asserted.
        fun assertNumberToken(raw: String, field: String, expected: String) {
            assertFalse(Regex("\"$field\"\\s*:\\s*\"").containsMatchIn(raw), "$field must not be a quoted string: $raw")
            val token = Regex("\"$field\"\\s*:\\s*(-?[0-9][0-9.eE+-]*)").find(raw)?.groupValues?.get(1)
            assertTrue(token != null, "$field must be a JSON number token: $raw")
            assertDecimal(expected, BigDecimal(token))
        }

        val order = http.request("GET", path, null, readAuth)
        assertEquals(200, order.status, order.rawBody)
        assertNumberToken(order.rawBody, "plannedQuantity", "10")
        assertNumberToken(order.rawBody, "goodOutput", "8")
        assertNumberToken(order.rawBody, "scrapOutput", "2")
        assertNumberToken(order.rawBody, "attemptedOutput", "10")

        val run = http.request("GET", "$path/runs/$runId", null, readAuth)
        assertEquals(200, run.status, run.rawBody)
        assertNumberToken(run.rawBody, "outputQuantity", "8")
        assertNumberToken(run.rawBody, "scrapQuantity", "2")
    }

    @Test
    fun completionRouterRefusesBodyFieldsForeignPairsAndOutOfGrantRequestsAndLeavesTheRunOpen() {
        val fixtures = readFixtures()
        val location = fixtures.seed.locationId
        val path = startedOrderPath("router-refuse", fixtures.seed.bomId, location)
        val runId = startedRunId(path, "router-refuse", location)
        val otherPath = startedOrderPath("router-refuse-other", fixtures.seed.bomId, location)
        val validBody = JsonObject().put("outputQuantity", "8.000").put("scrapQuantity", "2.000")

        val orderFields = completeOrder(path, "refuse-order-${UUID.randomUUID()}", JsonObject().put("operatorId", "someone"), location)
        assertEquals(400, orderFields.status, orderFields.rawBody)
        HttpTestSupport.assertErrorEnvelope(requireNotNull(orderFields.json), 400, ErrorCodes.VALIDATION_ERROR)

        val numeric = completeRun(
            path, runId, "refuse-number-${UUID.randomUUID()}",
            JsonObject().put("outputQuantity", 8).put("scrapQuantity", "2"), location
        )
        assertEquals(400, numeric.status, numeric.rawBody)
        HttpTestSupport.assertErrorEnvelope(requireNotNull(numeric.json), 400, ErrorCodes.VALIDATION_ERROR)

        val extra = completeRun(
            path, runId, "refuse-extra-${UUID.randomUUID()}",
            validBody.copy().put("completedBySubject", "someone"), location
        )
        assertEquals(400, extra.status, extra.rawBody)
        HttpTestSupport.assertErrorEnvelope(requireNotNull(extra.json), 400, ErrorCodes.VALIDATION_ERROR)

        // A run of one order, addressed through another order, is not found, and the run identifier is not echoed.
        val foreign = completeRun(otherPath, runId, "refuse-pair-${UUID.randomUUID()}", validBody, location)
        assertEquals(404, foreign.status, foreign.rawBody)
        HttpTestSupport.assertErrorEnvelope(requireNotNull(foreign.json), 404, ErrorCodes.RESOURCE_NOT_FOUND)
        assertFalse(foreign.rawBody.contains(runId), "Not-found must not echo the run identifier")

        // A principal that holds only another location cannot see or complete the order.
        val outside = completeRun(path, runId, "refuse-grant-${UUID.randomUUID()}", validBody, fixtures.seed.otherLocationId)
        assertEquals(404, outside.status, outside.rawBody)
        HttpTestSupport.assertErrorEnvelope(requireNotNull(outside.json), 404, ErrorCodes.RESOURCE_NOT_FOUND)

        val run = http.request("GET", "$path/runs/$runId", null, readerAuth(setOf(location)))
        assertEquals(200, run.status, run.rawBody)
        assertEquals("IN_PROGRESS", requireNotNull(run.json).getJsonObject("data").getString("status"), "Every refusal leaves the run open")
    }

    /** Row counts of every table a stock, reservation, or payment write would touch. */
    private fun movementRowCounts(): Map<String, Long> {
        val pool = requireNotNull(readPool) { "readFixtures() must open the database pool first" }
        return MOVEMENT_TABLES.associateWith { table ->
            pool.preparedQuery("SELECT COUNT(*) FROM $table").rxExecute().blockingGet().first().getLong(0)
        }
    }

    /** Plans one order at the given location and starts it through the router. Returns the order path. */
    private fun startedOrderPath(label: String, bomId: String, locationId: String): String {
        val planned = http.request(
            "POST",
            WORK_ORDERS,
            planRequestBody(bomId, locationId),
            planAuth(setOf(locationId)) + (IDEMPOTENCY_KEY_HEADER to "$label-plan-${UUID.randomUUID()}")
        )
        assertEquals(201, planned.status, planned.rawBody)
        val path = "$WORK_ORDERS/${requireNotNull(planned.json).getJsonObject("data").getString("workOrderId")}"
        val started = http.request(
            "POST",
            "$path/start",
            null,
            commandAuth(START_CAPABILITY, locationId) + (IDEMPOTENCY_KEY_HEADER to "$label-start-${UUID.randomUUID()}")
        )
        assertEquals(200, started.status, started.rawBody)
        return path
    }

    /** Opens one run on a started order through the router and returns its identifier. */
    private fun startedRunId(path: String, label: String, locationId: String): String {
        val run = http.request(
            "POST",
            "$path/runs",
            null,
            runAuth(locationId) + (IDEMPOTENCY_KEY_HEADER to "$label-run-${UUID.randomUUID()}")
        )
        assertEquals(201, run.status, run.rawBody)
        return requireNotNull(run.json).getJsonObject("data").getString("runId")
    }

    private fun completeRun(path: String, runId: String, key: String, body: JsonObject?, locationId: String): HttpResult =
        http.request(
            "POST",
            "$path/runs/$runId/complete",
            body,
            completeRunAuth(locationId) + (IDEMPOTENCY_KEY_HEADER to key)
        )

    private fun completeOrder(path: String, key: String, body: JsonObject?, locationId: String): HttpResult =
        http.request(
            "POST",
            "$path/complete",
            body,
            completeOrderAuth(locationId) + (IDEMPOTENCY_KEY_HEADER to key)
        )

    private fun completeRunAuth(locationId: String): Map<String, String> = securityFixture.authorization(
        capabilities = setOf(RUN_COMPLETE_CAPABILITY),
        locationIds = setOf(locationId),
        operator = true,
        principalKind = "human"
    )

    private fun completeOrderAuth(locationId: String): Map<String, String> = securityFixture.authorization(
        capabilities = setOf(WORK_ORDER_COMPLETE_CAPABILITY),
        locationIds = setOf(locationId),
        operator = false,
        principalKind = "human"
    )

    private fun runAuth(locationId: String): Map<String, String> = securityFixture.authorization(
        capabilities = setOf(RUN_START_CAPABILITY),
        locationIds = setOf(locationId),
        operator = true,
        principalKind = "human"
    )

    private fun commandAuth(capability: String, locationId: String): Map<String, String> = securityFixture.authorization(
        capabilities = setOf(capability),
        locationIds = setOf(locationId),
        operator = false,
        principalKind = "human"
    )

    private fun authorized(endpoint: Endpoint): Map<String, String> = securityFixture.authorization(
        capabilities = setOf(endpoint.capability),
        locationIds = setOf(securityFixture.locationId),
        operator = true,
        principalKind = "human"
    )

    private fun planAuth(locationIds: Set<String>): Map<String, String> = securityFixture.authorization(
        capabilities = setOf(PLAN_CAPABILITY),
        locationIds = locationIds,
        operator = false,
        principalKind = "human"
    )

    private fun readerAuth(locationIds: Set<String>): Map<String, String> = securityFixture.authorization(
        capabilities = setOf(WORK_ORDER_READ, RUN_READ),
        locationIds = locationIds,
        operator = true,
        principalKind = "human"
    )

    /** Creates the disposable-database fixtures once, after the exact database name is confirmed (G3-B/G3-C). */
    private fun readFixtures(): ReadFixtureSet {
        val databaseName = ManufacturingWorkOrderReadFixtures.requireDisposableDatabase()
        val existingPool = readPool
        val existingSeed = readSeed
        val existingFixtures = readApiFixtures
        if (existingPool != null && existingSeed != null && existingFixtures != null) {
            return ReadFixtureSet(existingSeed, existingFixtures)
        }
        val pool = TestDatabase.createPool(rxVertx)
        readPool = pool
        TestDatabase.assumeAvailable(pool)
        ManufacturingWorkOrderReadFixtures.assertCurrentDatabase(pool, databaseName)
        val seed = ManufacturingWorkOrderReadFixtures.loadSeed(pool)
        readSeed = seed
        val fixtures = ManufacturingWorkOrderReadFixtures.createApiFixtures(pool, seed)
        readApiFixtures = fixtures
        return ReadFixtureSet(seed, fixtures)
    }

    private data class ReadFixtureSet(
        val seed: ManufacturingWorkOrderReadFixtures.Seed,
        val api: ManufacturingWorkOrderReadFixtures.ApiFixtures
    )

    private fun JsonObject.number(key: String): BigDecimal? = getValue(key)?.let { BigDecimal(it.toString()) }

    private fun assertDecimal(expected: String, actual: BigDecimal?) {
        assertTrue(actual != null, "Expected $expected but was null")
        assertEquals(0, BigDecimal(expected).compareTo(actual), "Expected $expected but was $actual")
    }

    private fun planBody(): JsonObject = JsonObject()
        .put("bomId", UUID.randomUUID().toString())
        .put("locationId", securityFixture.locationId)
        .put("plannedQuantity", "10.000")
        .put("plannedStart", "2027-01-15T08:00:00Z")
        .put("plannedEnd", "2027-01-16T08:00:00Z")
        .put("notes", "Sample planning note")

    private fun planRequestBody(bomId: String, locationId: String, quantity: String = "10.000"): JsonObject = JsonObject()
        .put("bomId", bomId)
        .put("locationId", locationId)
        .put("plannedQuantity", quantity)
        .put("plannedStart", "2027-02-01T08:00:00Z")
        .put("plannedEnd", "2027-02-02T08:00:00Z")

    /** Six write operations. All six are implemented in Task 05.5 Chunk 7. */
    private fun endpoints(): List<Endpoint> {
        val workOrderId = UUID.randomUUID().toString()
        val runId = UUID.randomUUID().toString()
        val workOrder = "$WORK_ORDERS/$workOrderId"
        val run = "$workOrder/runs/$runId"

        return listOf(
            Endpoint("planWorkOrder", "POST", WORK_ORDERS, "manufacturing.work-order.plan", emptyList(), true, planBody(), false),
            Endpoint("startWorkOrder", "POST", "$workOrder/start", "manufacturing.work-order.start", listOf(workOrderId), true, null, false),
            Endpoint("completeWorkOrder", "POST", "$workOrder/complete", "manufacturing.work-order.complete", listOf(workOrderId), true, null, false),
            Endpoint("cancelWorkOrder", "POST", "$workOrder/cancel", "manufacturing.work-order.cancel", listOf(workOrderId), true, JsonObject().put("reason", "Sample cancellation reason"), false),
            Endpoint("startProductionRun", "POST", "$workOrder/runs", "manufacturing.production-run.start", listOf(workOrderId), true, null, true),
            Endpoint(
                "completeProductionRun",
                "POST",
                "$run/complete",
                "manufacturing.production-run.complete",
                listOf(workOrderId, runId),
                true,
                JsonObject().put("outputQuantity", "8.000").put("scrapQuantity", "2.000"),
                true
            )
        )
    }

    /** The four implemented reads. They are still subject to authentication, capability and grant checks. */
    private fun readEndpoints(): List<Endpoint> {
        val workOrderId = UUID.randomUUID().toString()
        val runId = UUID.randomUUID().toString()
        val workOrder = "$WORK_ORDERS/$workOrderId"
        val run = "$workOrder/runs/$runId"

        return listOf(
            Endpoint("listWorkOrders", "GET", "$WORK_ORDERS?page=0&size=20", "manufacturing.work-order.read", emptyList(), false, null, false),
            Endpoint("getWorkOrder", "GET", workOrder, "manufacturing.work-order.read", listOf(workOrderId), false, null, false),
            Endpoint("listProductionRuns", "GET", "$workOrder/runs?page=0&size=20", "manufacturing.production-run.read", listOf(workOrderId), false, null, false),
            Endpoint("getProductionRun", "GET", run, "manufacturing.production-run.read", listOf(workOrderId, runId), false, null, false)
        )
    }

    private fun allEndpoints(): List<Endpoint> = readEndpoints() + endpoints()

    private data class Endpoint(
        val operationId: String,
        val method: String,
        val path: String,
        val capability: String,
        val pathIds: List<String>,
        val idempotent: Boolean,
        val body: JsonObject?,
        val operatorOnly: Boolean
    ) {
        fun headers(auth: Map<String, String>): Map<String, String> =
            if (idempotent) auth + (IDEMPOTENCY_KEY_HEADER to IDEMPOTENCY_KEY_VALUE) else auth
    }

    private companion object {
        const val IDEMPOTENCY_KEY_HEADER = "Idempotency-Key"
        const val IDEMPOTENCY_KEY_VALUE = "work-order-test-key-0001"
        const val WORK_ORDERS = "/api/v1/manufacturing/work-orders"
        const val WORK_ORDER_READ = "manufacturing.work-order.read"
        const val RUN_READ = "manufacturing.production-run.read"
        const val PLAN_CAPABILITY = "manufacturing.work-order.plan"
        const val START_CAPABILITY = "manufacturing.work-order.start"
        const val CANCEL_CAPABILITY = "manufacturing.work-order.cancel"
        const val RUN_START_CAPABILITY = "manufacturing.production-run.start"
        const val WORK_ORDER_COMPLETE_CAPABILITY = "manufacturing.work-order.complete"
        const val RUN_COMPLETE_CAPABILITY = "manufacturing.production-run.complete"
        val MOVEMENT_TABLES = listOf(
            "inventory_movement", "inventory_reservation", "payment", "receipt",
            "pos_payment_context", "pos_receipt_refund"
        )
        val IMPLEMENTED_COMMANDS = setOf(
            "planWorkOrder", "startWorkOrder", "cancelWorkOrder", "startProductionRun",
            "completeWorkOrder", "completeProductionRun"
        )
    }
}
