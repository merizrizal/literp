package com.literp.verticle

import com.literp.common.ErrorCodes
import com.literp.test.HttpResult
import com.literp.test.HttpTestSupport
import com.literp.test.SecurityTestFixture
import io.vertx.core.Vertx
import io.vertx.core.json.JsonObject
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import io.vertx.rxjava3.core.Vertx as RxVertx

/**
 * Task 05.5 Chunk 1 placeholder coverage. This class deliberately does not use [com.literp.test.TestDatabase]:
 * the placeholders issue no SQL, so the test runs without touching any database.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class ManufacturingWorkOrderHttpIntegrationTest {
    private lateinit var coreVertx: Vertx
    private lateinit var rxVertx: RxVertx
    private lateinit var deploymentId: String
    private lateinit var securityFixture: SecurityTestFixture
    private lateinit var http: HttpTestSupport

    @BeforeAll
    fun setUp() {
        coreVertx = Vertx.vertx()
        rxVertx = RxVertx.newInstance(coreVertx)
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
        if (::coreVertx.isInitialized) {
            coreVertx.close().toCompletionStage().toCompletableFuture().get()
        }
    }

    @Test
    fun everyPlaceholderRejectsAnonymousRequestsWithChallengeAndEnvelope() {
        endpoints().forEach { endpoint ->
            val response = http.request(endpoint.method, endpoint.path, endpoint.body, endpoint.headers(emptyMap()))

            assertEquals(401, response.status, "Expected anonymous ${endpoint.operationId} to be rejected")
            HttpTestSupport.assertErrorEnvelope(requireNotNull(response.json), 401, ErrorCodes.UNAUTHENTICATED)
            assertEquals("Bearer", response.header("WWW-Authenticate"))
        }
    }

    @Test
    fun everyPlaceholderRefusesPrincipalsWithoutTheExactCapability() {
        endpoints().forEach { endpoint ->
            val withoutCapability = SecurityTestFixture.ALL_CAPABILITIES - endpoint.capability
            val auth = securityFixture.authorization(capabilities = withoutCapability)

            val response = http.request(endpoint.method, endpoint.path, endpoint.body, endpoint.headers(auth))

            assertEquals(403, response.status, "Expected ${endpoint.operationId} without ${endpoint.capability} to be refused")
            HttpTestSupport.assertErrorEnvelope(requireNotNull(response.json), 403, ErrorCodes.FORBIDDEN)
        }
    }

    @Test
    fun authorizedPrincipalsReceiveTheNotImplementedPlaceholderWithoutEchoingIdentifiers() {
        endpoints().forEach { endpoint ->
            val response = http.request(endpoint.method, endpoint.path, endpoint.body, endpoint.headers(authorized(endpoint)))

            assertNotImplemented(endpoint, response)
        }
    }

    @Test
    fun resourceScopedPlaceholdersRefusePrincipalsWithoutLocationGrants() {
        endpoints().forEach { endpoint ->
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
    fun runPlaceholdersRequireAHumanOperatorPrincipal() {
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

            val operatorResponse = http.request(endpoint.method, endpoint.path, endpoint.body, endpoint.headers(authorized(endpoint)))
            assertNotImplemented(endpoint, operatorResponse)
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

    private fun assertNotImplemented(endpoint: Endpoint, response: HttpResult) {
        assertEquals(501, response.status, "Expected placeholder 501 for ${endpoint.operationId}: ${response.rawBody}")
        val json = requireNotNull(response.json)
        HttpTestSupport.assertErrorEnvelope(json, 501, NOT_IMPLEMENTED)
        assertFalse(json.containsKey("data"), "Placeholder ${endpoint.operationId} must not return success data")
        endpoint.pathIds.forEach { identifier ->
            assertFalse(response.rawBody.contains(identifier), "Placeholder ${endpoint.operationId} must not echo $identifier")
        }
    }

    private fun authorized(endpoint: Endpoint): Map<String, String> = securityFixture.authorization(
        capabilities = setOf(endpoint.capability),
        locationIds = setOf(securityFixture.locationId),
        operator = true,
        principalKind = "human"
    )

    private fun planBody(): JsonObject = JsonObject()
        .put("bomId", UUID.randomUUID().toString())
        .put("locationId", securityFixture.locationId)
        .put("plannedQuantity", "10.000")
        .put("plannedStart", "2027-01-15T08:00:00Z")
        .put("plannedEnd", "2027-01-16T08:00:00Z")
        .put("notes", "Sample planning note")

    private fun endpoints(): List<Endpoint> {
        val workOrderId = UUID.randomUUID().toString()
        val runId = UUID.randomUUID().toString()
        val workOrders = "/api/v1/manufacturing/work-orders"
        val workOrder = "$workOrders/$workOrderId"
        val run = "$workOrder/runs/$runId"

        return listOf(
            Endpoint("listWorkOrders", "GET", "$workOrders?page=0&size=20", "manufacturing.work-order.read", emptyList(), false, null, false),
            Endpoint("planWorkOrder", "POST", workOrders, "manufacturing.work-order.plan", emptyList(), true, planBody(), false),
            Endpoint("getWorkOrder", "GET", workOrder, "manufacturing.work-order.read", listOf(workOrderId), false, null, false),
            Endpoint("startWorkOrder", "POST", "$workOrder/start", "manufacturing.work-order.start", listOf(workOrderId), true, null, false),
            Endpoint("completeWorkOrder", "POST", "$workOrder/complete", "manufacturing.work-order.complete", listOf(workOrderId), true, null, false),
            Endpoint("cancelWorkOrder", "POST", "$workOrder/cancel", "manufacturing.work-order.cancel", listOf(workOrderId), true, JsonObject().put("reason", "Sample cancellation reason"), false),
            Endpoint("listProductionRuns", "GET", "$workOrder/runs?page=0&size=20", "manufacturing.production-run.read", listOf(workOrderId), false, null, false),
            Endpoint("getProductionRun", "GET", run, "manufacturing.production-run.read", listOf(workOrderId, runId), false, null, false),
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
        const val NOT_IMPLEMENTED = "NOT_IMPLEMENTED"
        const val IDEMPOTENCY_KEY_HEADER = "Idempotency-Key"
        const val IDEMPOTENCY_KEY_VALUE = "work-order-test-key-0001"
    }
}
