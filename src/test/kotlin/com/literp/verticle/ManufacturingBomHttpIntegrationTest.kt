package com.literp.verticle

import com.literp.common.ErrorCodes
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
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import java.math.BigDecimal
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import io.vertx.rxjava3.core.Vertx as RxVertx

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class ManufacturingBomHttpIntegrationTest {
    private lateinit var coreVertx: Vertx
    private lateinit var rxVertx: RxVertx
    private lateinit var deploymentId: String
    private lateinit var pool: Pool
    private lateinit var productRepository: ProductRepository
    private lateinit var http: HttpTestSupport
    private lateinit var securityFixture: SecurityTestFixture

    @BeforeAll
    fun setUp() {
        coreVertx = Vertx.vertx()
        rxVertx = RxVertx.newInstance(coreVertx)
        pool = TestDatabase.createPool(rxVertx)
        TestDatabase.assumeAvailable(pool)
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
    fun authenticatedReadsReturnListAndOrderedDetailWithRequestCorrelation() {
        val read = securityFixture.authorization(capabilities = setOf("manufacturing.bom.read"))
        val requestId = "bom-list-${UUID.randomUUID()}"

        val list = http.expect("GET", "/api/v1/manufacturing/boms", 200, headers = read + mapOf("X-Request-ID" to requestId))
        assertEquals(requestId, list.header("X-Request-ID"), "List must echo X-Request-ID")
        assertNotNull(list.json?.getJsonArray("data"))

        val seedList = http.expect(
            "GET",
            "/api/v1/manufacturing/boms?productId=$SEED_PRODUCT_ID&status=ACTIVE",
            200,
            headers = read
        )
        val seedRows = requireNotNull(seedList.json).getJsonArray("data")
        assertEquals(1, seedRows.size())
        assertEquals(SEED_BOM_ID, seedRows.getJsonObject(0).getString("bomId"))

        val detail = http.expect("GET", "/api/v1/manufacturing/boms/$SEED_BOM_ID", 200, headers = read)
        val lines = requireNotNull(detail.json).getJsonObject("data").getJsonArray("lines")
        assertEquals(listOf(1, 2, 3, 4), (0 until lines.size()).map { lines.getJsonObject(it).getInteger("sequence") })
    }

    @Test
    fun missingAndMalformedBomIdsFailWithErrorEnvelopesWithoutInternals() {
        val read = securityFixture.authorization(capabilities = setOf("manufacturing.bom.read"))

        val missing = http.expect("GET", "/api/v1/manufacturing/boms/${UUID.randomUUID()}", 404, headers = read)
        HttpTestSupport.assertErrorEnvelope(requireNotNull(missing.json), 404, ErrorCodes.RESOURCE_NOT_FOUND)
        assertFalse(requireNotNull(missing.json).containsKey("data"), "Missing BOM must not report success data")

        val malformed = http.expect("GET", "/api/v1/manufacturing/boms/not-a-uuid", 400, headers = read)
        HttpTestSupport.assertErrorEnvelope(requireNotNull(malformed.json), 400, ErrorCodes.VALIDATION_ERROR)

        listOf(missing, malformed).forEach { response ->
            listOf("SELECT", "FROM bill_of_material", "Exception").forEach { fragment ->
                assertFalse(response.rawBody.contains(fragment), "Error body must not disclose '$fragment'")
            }
        }
    }

    @Test
    fun invalidListFiltersSortsAndPagingAreRejected() {
        val read = securityFixture.authorization(capabilities = setOf("manufacturing.bom.read"))

        http.expect("GET", "/api/v1/manufacturing/boms?status=ARCHIVED", 400, headers = read)
        http.expect("GET", "/api/v1/manufacturing/boms?sort=name,asc", 400, headers = read)
        http.expect("GET", "/api/v1/manufacturing/boms?sort=productId,sideways", 400, headers = read)
        http.expect("GET", "/api/v1/manufacturing/boms?size=101", 400, headers = read)
        http.expect("GET", "/api/v1/manufacturing/boms?page=-1", 400, headers = read)
    }

    @Test
    fun anonymousReadsAreRejectedAndReadCapabilityIsEnforced() {
        val anonymousList = http.request("GET", "/api/v1/manufacturing/boms")
        assertEquals(401, anonymousList.status)
        HttpTestSupport.assertErrorEnvelope(requireNotNull(anonymousList.json), 401, ErrorCodes.UNAUTHENTICATED)
        assertEquals("Bearer", anonymousList.header("WWW-Authenticate"))

        val anonymousGet = http.request("GET", "/api/v1/manufacturing/boms/$SEED_BOM_ID")
        assertEquals(401, anonymousGet.status)
        HttpTestSupport.assertErrorEnvelope(requireNotNull(anonymousGet.json), 401, ErrorCodes.UNAUTHENTICATED)

        val writeOnly = securityFixture.authorization(capabilities = setOf("manufacturing.bom.write"))
        assertForbidden(http.request("GET", "/api/v1/manufacturing/boms", headers = writeOnly))
        assertForbidden(http.request("GET", "/api/v1/manufacturing/boms/$SEED_BOM_ID", headers = writeOnly))

        val posOnly = securityFixture.authorization(
            capabilities = setOf("pos.terminal.read", "pos.shift.read", "pos.receipt.read")
        )
        assertForbidden(http.request("GET", "/api/v1/manufacturing/boms", headers = posOnly))
        assertForbidden(http.request("GET", "/api/v1/manufacturing/boms/$SEED_BOM_ID", headers = posOnly))
    }

    @Test
    fun serviceReadPrincipalIsAllowedToReadBillsOfMaterial() {
        val serviceReader = securityFixture.authorization(
            capabilities = setOf("manufacturing.bom.read"),
            operator = false,
            principalKind = "service"
        )

        http.expect("GET", "/api/v1/manufacturing/boms", 200, headers = serviceReader)
        http.expect("GET", "/api/v1/manufacturing/boms/$SEED_BOM_ID", 200, headers = serviceReader)
    }

    @Test
    fun httpListAppliesFiltersSortAndPagingToFixtureRows() {
        assumeTrue(disposableFixtureDatabase(), FIXTURE_SKIP_REASON)
        val read = securityFixture.authorization(capabilities = setOf("manufacturing.bom.read"))
        val product = createProduct("CH3-H-${suffix()}")
        val bomIds = mutableListOf<String>()
        try {
            bomIds += insertBillOfMaterial(product, 1, "DEPRECATED")
            bomIds += insertBillOfMaterial(product, 2, "ACTIVE")
            bomIds += insertBillOfMaterial(product, 3, "DRAFT")

            val firstPage = http.expect(
                "GET",
                "/api/v1/manufacturing/boms?productId=$product&sort=bomVersion,desc&page=0&size=2",
                200,
                headers = read
            )
            assertEquals(listOf(3, 2), versions(firstPage.json))
            assertPagination(firstPage.json, totalElements = 3L, totalPages = 2L)

            val secondPage = http.expect(
                "GET",
                "/api/v1/manufacturing/boms?productId=$product&sort=bomVersion,desc&page=1&size=2",
                200,
                headers = read
            )
            assertEquals(listOf(1), versions(secondPage.json))

            val activeOnly = http.expect(
                "GET",
                "/api/v1/manufacturing/boms?productId=$product&status=ACTIVE",
                200,
                headers = read
            )
            assertEquals(listOf(2), versions(activeOnly.json))
            assertEquals(1L, requireNotNull(activeOnly.json).getJsonObject("pagination").getLong("totalElements"))
        } finally {
            bomIds.forEach { deleteBillOfMaterial(it) }
            deleteFixtureProduct(product)
        }
    }

    @Test
    fun createReturns201ReplaysAndRejectsChangedPayload() {
        assumeTrue(disposableChunk4Database(), CHUNK4_FIXTURE_SKIP_REASON)
        val write = securityFixture.authorization(capabilities = setOf("manufacturing.bom.write"))
        val product = createProduct("CH4-H9-${suffix()}")
        val key = "http-replay-${suffix()}"
        try {
            val created = http.expect("POST", "/api/v1/manufacturing/boms", 201, body = bomBody(product, 1), headers = write + idempotency(key))
            val data = requireNotNull(created.json).getJsonObject("data")
            assertEquals("DRAFT", data.getString("status"))
            assertEquals(0, data.getJsonArray("lines").size())

            val replay = http.expect("POST", "/api/v1/manufacturing/boms", 201, body = bomBody(product, 1), headers = write + idempotency(key))
            assertEquals(data, requireNotNull(replay.json).getJsonObject("data"))

            val changed = http.request("POST", "/api/v1/manufacturing/boms", bomBody(product, 2), write + idempotency(key))
            assertEquals(409, changed.status)
            HttpTestSupport.assertErrorEnvelope(requireNotNull(changed.json), 409, ErrorCodes.CONFLICT)
        } finally {
            deleteFixtureProduct(product)
        }
    }

    @Test
    fun createValidationAndAuthorizationAreEnforcedBeforeWrites() {
        val write = securityFixture.authorization(capabilities = setOf("manufacturing.bom.write"))
        val body = bomBody(SEED_PRODUCT_ID, 1)

        val missingKey = http.request("POST", "/api/v1/manufacturing/boms", body, write)
        assertEquals(400, missingKey.status)
        HttpTestSupport.assertErrorEnvelope(requireNotNull(missingKey.json), 400, ErrorCodes.VALIDATION_ERROR)

        val extraField = http.request(
            "POST",
            "/api/v1/manufacturing/boms",
            JsonObject(body.encode()).put("status", "ACTIVE"),
            write + idempotency("http-extra-field-0001")
        )
        assertEquals(400, extraField.status)
        HttpTestSupport.assertErrorEnvelope(requireNotNull(extraField.json), 400, ErrorCodes.VALIDATION_ERROR)

        val zeroVersion = http.request("POST", "/api/v1/manufacturing/boms", bomBody(SEED_PRODUCT_ID, 0), write + idempotency("http-zero-0001"))
        assertEquals(400, zeroVersion.status)
        HttpTestSupport.assertErrorEnvelope(requireNotNull(zeroVersion.json), 400, ErrorCodes.VALIDATION_ERROR)

        val anonymous = http.request("POST", "/api/v1/manufacturing/boms", body, idempotency("http-anon-0001"))
        assertEquals(401, anonymous.status)
        HttpTestSupport.assertErrorEnvelope(requireNotNull(anonymous.json), 401, ErrorCodes.UNAUTHENTICATED)
        assertEquals("Bearer", anonymous.header("WWW-Authenticate"))

        val readOnly = securityFixture.authorization(capabilities = setOf("manufacturing.bom.read"))
        assertForbidden(http.request("POST", "/api/v1/manufacturing/boms", body, readOnly + idempotency("http-read-0001")))

        val posOnly = securityFixture.authorization(capabilities = setOf("pos.terminal.read", "pos.shift.read", "pos.receipt.read"))
        assertForbidden(http.request("POST", "/api/v1/manufacturing/boms", body, posOnly + idempotency("http-pos-0001")))

        val serviceWriter = securityFixture.authorization(
            capabilities = setOf("manufacturing.bom.write"),
            operator = false,
            principalKind = "service"
        )
        assertForbidden(http.request("POST", "/api/v1/manufacturing/boms", body, serviceWriter + idempotency("http-svc-0001")))
    }

    @Test
    fun createConflictsNotFoundAndServiceProductsAreMapped() {
        assumeTrue(disposableChunk4Database(), CHUNK4_FIXTURE_SKIP_REASON)
        val write = securityFixture.authorization(capabilities = setOf("manufacturing.bom.write"))
        val product = createProduct("CH4-H11-${suffix()}")
        val serviceProduct = createProductOfType("CH4-H11S-${suffix()}", "SERVICE")
        try {
            http.expect("POST", "/api/v1/manufacturing/boms", 201, body = bomBody(product, 1), headers = write + idempotency("dup-first-${suffix()}"))

            val duplicate = http.request("POST", "/api/v1/manufacturing/boms", bomBody(product, 1), write + idempotency("dup-second-${suffix()}"))
            assertEquals(409, duplicate.status)
            HttpTestSupport.assertErrorEnvelope(requireNotNull(duplicate.json), 409, ErrorCodes.CONFLICT)

            val missing = http.request("POST", "/api/v1/manufacturing/boms", bomBody(UUID.randomUUID().toString(), 1), write + idempotency("missing-${suffix()}"))
            assertEquals(404, missing.status)
            HttpTestSupport.assertErrorEnvelope(requireNotNull(missing.json), 404, ErrorCodes.RESOURCE_NOT_FOUND)

            val service = http.request("POST", "/api/v1/manufacturing/boms", bomBody(serviceProduct, 1), write + idempotency("service-${suffix()}"))
            assertEquals(409, service.status)
            HttpTestSupport.assertErrorEnvelope(requireNotNull(service.json), 409, ErrorCodes.CONFLICT)
        } finally {
            deleteFixtureProduct(product)
            deleteFixtureProduct(serviceProduct)
        }
    }

    @Test
    fun updateSuccessAndDenialsAreEnforced() {
        assumeTrue(disposableChunk4Database(), CHUNK4_FIXTURE_SKIP_REASON)
        val write = securityFixture.authorization(capabilities = setOf("manufacturing.bom.write"))
        val read = securityFixture.authorization(capabilities = setOf("manufacturing.bom.read"))
        val productA = createProduct("CH4-H12A-${suffix()}")
        val productB = createProduct("CH4-H12B-${suffix()}")
        try {
            val bomId = requireNotNull(
                http.expect("POST", "/api/v1/manufacturing/boms", 201, body = bomBody(productA, 1), headers = write + idempotency("update-create-${suffix()}")).json
            ).getJsonObject("data").getString("bomId")

            val updated = http.expect("PUT", "/api/v1/manufacturing/boms/$bomId", 200, body = bomBody(productB, 2), headers = write)
            val data = requireNotNull(updated.json).getJsonObject("data")
            assertEquals(productB, data.getString("productId"))
            assertEquals(2, data.getInteger("bomVersion"))

            val seedConflict = http.request("PUT", "/api/v1/manufacturing/boms/$SEED_BOM_ID", bomBody(SEED_PRODUCT_ID, 9), write)
            assertEquals(409, seedConflict.status)
            HttpTestSupport.assertErrorEnvelope(requireNotNull(seedConflict.json), 409, ErrorCodes.CONFLICT)

            val unknown = http.request("PUT", "/api/v1/manufacturing/boms/${UUID.randomUUID()}", bomBody(productB, 3), write)
            assertEquals(404, unknown.status)
            HttpTestSupport.assertErrorEnvelope(requireNotNull(unknown.json), 404, ErrorCodes.RESOURCE_NOT_FOUND)

            val malformed = http.request("PUT", "/api/v1/manufacturing/boms/not-a-uuid", bomBody(productB, 3), write)
            assertEquals(400, malformed.status)
            HttpTestSupport.assertErrorEnvelope(requireNotNull(malformed.json), 400, ErrorCodes.VALIDATION_ERROR)

            val anonymous = http.request("PUT", "/api/v1/manufacturing/boms/$bomId", bomBody(productB, 4))
            assertEquals(401, anonymous.status)
            HttpTestSupport.assertErrorEnvelope(requireNotNull(anonymous.json), 401, ErrorCodes.UNAUTHENTICATED)

            assertForbidden(http.request("PUT", "/api/v1/manufacturing/boms/$bomId", bomBody(productB, 4), read))
        } finally {
            deleteFixtureProduct(productA)
            deleteFixtureProduct(productB)
        }
    }

    @Test
    fun addLineReturns201ReplaysAndRejectsChangedPayload() {
        assumeTrue(disposableChunk5Database(), CHUNK5_FIXTURE_SKIP_REASON)
        val write = securityFixture.authorization(capabilities = setOf("manufacturing.bom.write"))
        val product = createProduct("CH5-H1-${suffix()}")
        val component = createProduct("CH5-H1C-${suffix()}")
        try {
            val bomId = createDraftBom(product, write, "h1-bom-${suffix()}")
            val path = "/api/v1/manufacturing/boms/$bomId/lines"
            val key = "http-line-${suffix()}"

            val created = http.expect("POST", path, 201, body = lineBody(component, "1.5", "2.5", 1), headers = write + idempotency(key))
            val data = requireNotNull(created.json).getJsonObject("data")
            assertEquals(component, data.getString("componentProductId"))
            assertEquals(1, data.getInteger("sequence"))

            val replay = http.expect("POST", path, 201, body = lineBody(component, "1.5", "2.5", 1), headers = write + idempotency(key))
            assertEquals(data, requireNotNull(replay.json).getJsonObject("data"))

            val changed = http.request("POST", path, lineBody(component, "2.5", "2.5", 1), write + idempotency(key))
            assertEquals(409, changed.status)
            HttpTestSupport.assertErrorEnvelope(requireNotNull(changed.json), 409, ErrorCodes.CONFLICT)
        } finally {
            deleteFixtureProduct(product)
            deleteFixtureProduct(component)
        }
    }

    @Test
    fun addLineValidationAndAuthorizationBeforeWrites() {
        val write = securityFixture.authorization(capabilities = setOf("manufacturing.bom.write"))
        val path = "/api/v1/manufacturing/boms/$SEED_BOM_ID/lines"
        val component = UUID.randomUUID().toString()
        val body = lineBody(component, "1.5", "2.5", 1)

        val missingKey = http.request("POST", path, body, write)
        assertEquals(400, missingKey.status)
        HttpTestSupport.assertErrorEnvelope(requireNotNull(missingKey.json), 400, ErrorCodes.VALIDATION_ERROR)

        val extraField = http.request("POST", path, JsonObject(body.encode()).put("status", "ACTIVE"), write + idempotency("h2-extra-0001"))
        assertEquals(400, extraField.status)
        HttpTestSupport.assertErrorEnvelope(requireNotNull(extraField.json), 400, ErrorCodes.VALIDATION_ERROR)

        val tooPrecise = http.request("POST", path, lineBody(component, "1.2345", "2.5", 1), write + idempotency("h2-precise-0001"))
        assertEquals(400, tooPrecise.status)
        HttpTestSupport.assertErrorEnvelope(requireNotNull(tooPrecise.json), 400, ErrorCodes.VALIDATION_ERROR)

        val scrapTooHigh = http.request("POST", path, lineBody(component, "1.5", "100.01", 1), write + idempotency("h2-scrap-0001"))
        assertEquals(400, scrapTooHigh.status)
        HttpTestSupport.assertErrorEnvelope(requireNotNull(scrapTooHigh.json), 400, ErrorCodes.VALIDATION_ERROR)

        val zeroSequence = http.request("POST", path, lineBody(component, "1.5", "2.5", 0), write + idempotency("h2-sequence-0001"))
        assertEquals(400, zeroSequence.status)
        HttpTestSupport.assertErrorEnvelope(requireNotNull(zeroSequence.json), 400, ErrorCodes.VALIDATION_ERROR)

        val missingComponent = http.request(
            "POST",
            path,
            JsonObject().put("quantityPerUnit", 1.5).put("scrapPercentage", 2.5).put("sequence", 1),
            write + idempotency("h2-no-component-0001")
        )
        assertEquals(400, missingComponent.status)
        HttpTestSupport.assertErrorEnvelope(requireNotNull(missingComponent.json), 400, ErrorCodes.VALIDATION_ERROR)

        val anonymous = http.request("POST", path, body, idempotency("h2-anon-0001"))
        assertEquals(401, anonymous.status)
        HttpTestSupport.assertErrorEnvelope(requireNotNull(anonymous.json), 401, ErrorCodes.UNAUTHENTICATED)
        assertEquals("Bearer", anonymous.header("WWW-Authenticate"))

        val readOnly = securityFixture.authorization(capabilities = setOf("manufacturing.bom.read"))
        assertForbidden(http.request("POST", path, body, readOnly + idempotency("h2-read-0001")))

        val posOnly = securityFixture.authorization(capabilities = setOf("pos.terminal.read", "pos.shift.read", "pos.receipt.read"))
        assertForbidden(http.request("POST", path, body, posOnly + idempotency("h2-pos-0001")))

        val serviceWriter = securityFixture.authorization(
            capabilities = setOf("manufacturing.bom.write"),
            operator = false,
            principalKind = "service"
        )
        assertForbidden(http.request("POST", path, body, serviceWriter + idempotency("h2-svc-0001")))
    }

    @Test
    fun addLineNotFoundConflictAndServiceComponent() {
        assumeTrue(disposableChunk5Database(), CHUNK5_FIXTURE_SKIP_REASON)
        val write = securityFixture.authorization(capabilities = setOf("manufacturing.bom.write"))
        val product = createProduct("CH5-H3-${suffix()}")
        val component = createProduct("CH5-H3C-${suffix()}")
        val serviceComponent = createProductOfType("CH5-H3S-${suffix()}", "SERVICE")
        try {
            val bomId = createDraftBom(product, write, "h3-bom-${suffix()}")
            val path = "/api/v1/manufacturing/boms/$bomId/lines"

            val missingBom = http.request(
                "POST",
                "/api/v1/manufacturing/boms/${UUID.randomUUID()}/lines",
                lineBody(component, "1.5", "2.5", 1),
                write + idempotency("h3-missing-bom-${suffix()}")
            )
            assertEquals(404, missingBom.status)
            HttpTestSupport.assertErrorEnvelope(requireNotNull(missingBom.json), 404, ErrorCodes.RESOURCE_NOT_FOUND)

            val missingComponent = http.request(
                "POST",
                path,
                lineBody(UUID.randomUUID().toString(), "1.5", "2.5", 1),
                write + idempotency("h3-missing-component-${suffix()}")
            )
            assertEquals(404, missingComponent.status)
            HttpTestSupport.assertErrorEnvelope(requireNotNull(missingComponent.json), 404, ErrorCodes.RESOURCE_NOT_FOUND)

            val serviceConflict = http.request(
                "POST",
                path,
                lineBody(serviceComponent, "1.5", "2.5", 1),
                write + idempotency("h3-service-${suffix()}")
            )
            assertEquals(409, serviceConflict.status)
            HttpTestSupport.assertErrorEnvelope(requireNotNull(serviceConflict.json), 409, ErrorCodes.CONFLICT)

            http.expect("POST", path, 201, body = lineBody(component, "1.5", "2.5", 1), headers = write + idempotency("h3-first-${suffix()}"))
            val duplicate = http.request("POST", path, lineBody(component, "1.0", "0", 2), write + idempotency("h3-duplicate-${suffix()}"))
            assertEquals(409, duplicate.status)
            HttpTestSupport.assertErrorEnvelope(requireNotNull(duplicate.json), 409, ErrorCodes.CONFLICT)

            val seedConflict = http.request(
                "POST",
                "/api/v1/manufacturing/boms/$SEED_BOM_ID/lines",
                lineBody(component, "1.5", "2.5", 9),
                write + idempotency("h3-seed-${suffix()}")
            )
            assertEquals(409, seedConflict.status)
            HttpTestSupport.assertErrorEnvelope(requireNotNull(seedConflict.json), 409, ErrorCodes.CONFLICT)
        } finally {
            deleteFixtureProduct(product)
            deleteFixtureProduct(component)
            deleteFixtureProduct(serviceComponent)
        }
    }

    @Test
    fun updateLineReturns200AndDeniesComponentChange() {
        assumeTrue(disposableChunk5Database(), CHUNK5_FIXTURE_SKIP_REASON)
        val write = securityFixture.authorization(capabilities = setOf("manufacturing.bom.write"))
        val read = securityFixture.authorization(capabilities = setOf("manufacturing.bom.read"))
        val product = createProduct("CH5-H4-${suffix()}")
        val component = createProduct("CH5-H4C-${suffix()}")
        val otherComponent = createProduct("CH5-H4O-${suffix()}")
        try {
            val bomId = createDraftBom(product, write, "h4-bom-${suffix()}")
            val lineId = requireNotNull(
                http.expect("POST", "/api/v1/manufacturing/boms/$bomId/lines", 201, body = lineBody(component, "1.5", "2.5", 1), headers = write + idempotency("h4-line-${suffix()}")).json
            ).getJsonObject("data").getString("bomLineId")
            val path = "/api/v1/manufacturing/boms/$bomId/lines/$lineId"

            val updated = http.expect("PUT", path, 200, body = lineUpdateBody("2.25", "0", 2), headers = write)
            val data = requireNotNull(updated.json).getJsonObject("data")
            assertEquals(lineId, data.getString("bomLineId"))
            assertEquals(component, data.getString("componentProductId"))
            assertEquals(2, data.getInteger("sequence"))

            val componentChange = http.request("PUT", path, lineBody(otherComponent, "2.25", "0", 2), write)
            assertEquals(400, componentChange.status)
            HttpTestSupport.assertErrorEnvelope(requireNotNull(componentChange.json), 400, ErrorCodes.VALIDATION_ERROR)

            val unknown = http.request("PUT", "/api/v1/manufacturing/boms/$bomId/lines/${UUID.randomUUID()}", lineUpdateBody("2.25", "0", 3), write)
            assertEquals(404, unknown.status)
            HttpTestSupport.assertErrorEnvelope(requireNotNull(unknown.json), 404, ErrorCodes.RESOURCE_NOT_FOUND)

            val anonymous = http.request("PUT", path, lineUpdateBody("2.25", "0", 2))
            assertEquals(401, anonymous.status)
            HttpTestSupport.assertErrorEnvelope(requireNotNull(anonymous.json), 401, ErrorCodes.UNAUTHENTICATED)

            assertForbidden(http.request("PUT", path, lineUpdateBody("2.25", "0", 2), read))
        } finally {
            deleteFixtureProduct(product)
            deleteFixtureProduct(component)
            deleteFixtureProduct(otherComponent)
        }
    }

    @Test
    fun removeLineReturns204AndIsRepeatable() {
        assumeTrue(disposableChunk5Database(), CHUNK5_FIXTURE_SKIP_REASON)
        val write = securityFixture.authorization(capabilities = setOf("manufacturing.bom.write"))
        val read = securityFixture.authorization(capabilities = setOf("manufacturing.bom.read"))
        val product = createProduct("CH5-H5-${suffix()}")
        val component = createProduct("CH5-H5C-${suffix()}")
        try {
            val bomId = createDraftBom(product, write, "h5-bom-${suffix()}")
            val lineId = requireNotNull(
                http.expect("POST", "/api/v1/manufacturing/boms/$bomId/lines", 201, body = lineBody(component, "1.5", "2.5", 1), headers = write + idempotency("h5-line-${suffix()}")).json
            ).getJsonObject("data").getString("bomLineId")
            val path = "/api/v1/manufacturing/boms/$bomId/lines/$lineId"

            http.expect("DELETE", path, 204, headers = write)
            http.expect("DELETE", path, 204, headers = write)

            val unknownBom = http.request("DELETE", "/api/v1/manufacturing/boms/${UUID.randomUUID()}/lines/$lineId", headers = write)
            assertEquals(404, unknownBom.status)
            HttpTestSupport.assertErrorEnvelope(requireNotNull(unknownBom.json), 404, ErrorCodes.RESOURCE_NOT_FOUND)

            val seed = http.request("DELETE", "/api/v1/manufacturing/boms/$SEED_BOM_ID/lines/$SEED_BOM_LINE_ID", headers = write)
            assertEquals(409, seed.status)
            HttpTestSupport.assertErrorEnvelope(requireNotNull(seed.json), 409, ErrorCodes.CONFLICT)

            val malformed = http.request("DELETE", "/api/v1/manufacturing/boms/$bomId/lines/not-a-uuid", headers = write)
            assertEquals(400, malformed.status)
            HttpTestSupport.assertErrorEnvelope(requireNotNull(malformed.json), 400, ErrorCodes.VALIDATION_ERROR)

            val anonymous = http.request("DELETE", path)
            assertEquals(401, anonymous.status)
            HttpTestSupport.assertErrorEnvelope(requireNotNull(anonymous.json), 401, ErrorCodes.UNAUTHENTICATED)

            assertForbidden(http.request("DELETE", path, headers = read))
        } finally {
            deleteFixtureProduct(product)
            deleteFixtureProduct(component)
        }
    }

    @Test
    fun lineNumericValuesRoundTripExactly() {
        assumeTrue(disposableChunk5Database(), CHUNK5_FIXTURE_SKIP_REASON)
        val write = securityFixture.authorization(capabilities = setOf("manufacturing.bom.write"))
        val read = securityFixture.authorization(capabilities = setOf("manufacturing.bom.read"))
        val product = createProduct("CH5-H6-${suffix()}")
        val components = NUMERIC_CASES.map { createProduct("CH5-H6C-${suffix()}") }
        try {
            val bomId = createDraftBom(product, write, "h6-bom-${suffix()}")
            val path = "/api/v1/manufacturing/boms/$bomId/lines"

            NUMERIC_CASES.forEachIndexed { index, case ->
                val created = http.expect(
                    "POST",
                    path,
                    201,
                    body = lineBody(components[index], case.quantity, case.scrap, case.sequence),
                    headers = write + idempotency("h6-line-$index-${suffix()}")
                )
                val data = requireNotNull(created.json).getJsonObject("data")
                assertEquals(0, BigDecimal(data.getValue("quantityPerUnit").toString()).compareTo(BigDecimal(case.quantity)))
                assertEquals(0, BigDecimal(data.getValue("scrapPercentage").toString()).compareTo(BigDecimal(case.scrap)))

                val stored = pool.preparedQuery(
                    "SELECT quantity_per_unit::text AS quantity, scrap_percentage::text AS scrap FROM bom_line WHERE bom_line_id = $1"
                ).rxExecute(Tuple.of(data.getString("bomLineId"))).blockingGet().first()
                assertEquals(case.storedQuantity, stored.getString("quantity"), "stored quantity for ${case.quantity}")
                assertEquals(case.storedScrap, stored.getString("scrap"), "stored scrap for ${case.scrap}")
            }

            val largest = http.request("GET", "/api/v1/manufacturing/boms/$bomId", headers = read)
            assertEquals(200, largest.status)
            assertTrue(
                requireNotNull(largest.json).getJsonObject("data").getJsonArray("lines").size() == NUMERIC_CASES.size,
                "Every numeric case must persist exactly one line"
            )
        } finally {
            deleteFixtureProduct(product)
            components.forEach { deleteFixtureProduct(it) }
        }
    }

    @Test
    fun activateReturns200AndRepeatsIdempotently() {
        assumeTrue(disposableChunk6Database(), CHUNK6_FIXTURE_SKIP_REASON)
        val write = securityFixture.authorization(capabilities = setOf("manufacturing.bom.write"))
        val product = createProduct("CH6-H1-${suffix()}")
        val component = createProduct("CH6-H1C-${suffix()}")
        try {
            val bomId = createDraftBom(product, write, "h6-1-draft-${suffix()}")
            http.expect(
                "POST",
                "/api/v1/manufacturing/boms/$bomId/lines",
                201,
                body = lineBody(component, "1.5", "2.5", 1),
                headers = write + idempotency("h6-1-line-${suffix()}")
            )
            val key = "h6-1-activate-${suffix()}"

            val first = http.expect("POST", "/api/v1/manufacturing/boms/$bomId/activate", 200, headers = write + idempotency(key))
            val data = requireNotNull(first.json).getJsonObject("data")
            assertEquals("ACTIVE", data.getString("status"))
            assertEquals(1, data.getJsonArray("lines").size())

            val replay = http.expect("POST", "/api/v1/manufacturing/boms/$bomId/activate", 200, headers = write + idempotency(key))
            assertEquals(data, requireNotNull(replay.json).getJsonObject("data"))
            assertEquals(1L, eventCountOf(bomId, "ACTIVATED"))
            assertEquals(key, scalarValue("SELECT idempotency_key AS value FROM bill_of_material_event WHERE bom_id = $1 AND event_type = 'ACTIVATED'", bomId))
        } finally {
            deleteFixtureProduct(product)
            deleteFixtureProduct(component)
        }
    }

    @Test
    fun lifecycleAuthenticationAndAuthorization() {
        val bomId = UUID.randomUUID().toString()
        val readOnly = securityFixture.authorization(capabilities = setOf("manufacturing.bom.read"))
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
        val serviceWriter = securityFixture.authorization(
            capabilities = setOf("manufacturing.bom.write"),
            operator = false,
            principalKind = "service"
        )
        val humanWriter = securityFixture.authorization(capabilities = setOf("manufacturing.bom.write"))
        listOf("activate", "deprecate").forEach { action ->
            val path = "/api/v1/manufacturing/boms/$bomId/$action"
            val anonymous = http.request("POST", path, headers = emptyMap())
            assertEquals(401, anonymous.status, "Anonymous $action must be rejected")
            HttpTestSupport.assertErrorEnvelope(requireNotNull(anonymous.json), 401, ErrorCodes.UNAUTHENTICATED)
            assertEquals("Bearer", anonymous.header("WWW-Authenticate"))

            assertForbidden(http.request("POST", path, headers = readOnly))
            assertForbidden(http.request("POST", path, headers = posOnly))
            assertForbidden(http.request("POST", path, headers = serviceWriter))

            val unknown = http.request("POST", path, headers = humanWriter)
            assertEquals(404, unknown.status, "Unknown bill of material must not succeed for $action")
            HttpTestSupport.assertErrorEnvelope(requireNotNull(unknown.json), 404, ErrorCodes.RESOURCE_NOT_FOUND)
        }

        val malformed = http.request("POST", "/api/v1/manufacturing/boms/not-a-uuid/activate", headers = humanWriter)
        assertEquals(400, malformed.status)
        val blankKey = http.request(
            "POST",
            "/api/v1/manufacturing/boms/$bomId/activate",
            headers = humanWriter + idempotency("   ")
        )
        assertEquals(400, blankKey.status)
    }

    @Test
    fun activateConflictsAreMapped() {
        assumeTrue(disposableChunk6Database(), CHUNK6_FIXTURE_SKIP_REASON)
        val write = securityFixture.authorization(capabilities = setOf("manufacturing.bom.write"))
        val deprecatedProduct = createProduct("CH6-H3D-${suffix()}")
        val emptyProduct = createProduct("CH6-H3E-${suffix()}")
        val referencedProduct = createProduct("CH6-H3R-${suffix()}")
        val cycleX = createProduct("CH6-H3X-${suffix()}")
        val cycleY = createProduct("CH6-H3Y-${suffix()}")
        val fixtureBomIds = mutableListOf<String>()
        val workOrderIds = mutableListOf<String>()
        try {
            val deprecatedBom = createDraftBom(deprecatedProduct, write, "h6-3-d-${suffix()}")
            http.expect("POST", "/api/v1/manufacturing/boms/$deprecatedBom/deprecate", 200, headers = write + idempotency("h6-3-dep-${suffix()}"))
            assertActivationConflict(deprecatedBom, write, expectedStatus = "DEPRECATED")

            val emptyBom = createDraftBom(emptyProduct, write, "h6-3-e-${suffix()}")
            assertActivationConflict(emptyBom, write)

            val referencedBom = createDraftBom(referencedProduct, write, "h6-3-r-${suffix()}")
            val workOrderId = UUID.randomUUID().toString()
            workOrderIds += workOrderId
            insertWorkOrderFixture(workOrderId, "WO-CH6-H3-${suffix()}", referencedProduct, referencedBom)
            assertActivationConflict(referencedBom, write)

            val cycleBomX = insertBillOfMaterial(cycleX, 1, "ACTIVE")
            fixtureBomIds += cycleBomX
            insertBomLineFixture(cycleBomX, cycleY, skuOf(cycleY), "1.0", "0", 1)
            val cycleBomY = createDraftBom(cycleY, write, "h6-3-y-${suffix()}")
            http.expect(
                "POST",
                "/api/v1/manufacturing/boms/$cycleBomY/lines",
                201,
                body = lineBody(cycleX, "1.0", "0", 1),
                headers = write + idempotency("h6-3-line-${suffix()}")
            )
            assertActivationConflict(cycleBomY, write)
        } finally {
            workOrderIds.forEach { deleteWorkOrderFixture(it) }
            fixtureBomIds.forEach { deleteBillOfMaterial(it) }
            listOf(deprecatedProduct, emptyProduct, referencedProduct, cycleX, cycleY).forEach { deleteFixtureProduct(it) }
        }
    }

    @Test
    fun deprecateReturns200AndIsRepeatable() {
        assumeTrue(disposableChunk6Database(), CHUNK6_FIXTURE_SKIP_REASON)
        val write = securityFixture.authorization(capabilities = setOf("manufacturing.bom.write"))
        val product = createProduct("CH6-H4-${suffix()}")
        try {
            val bomId = createDraftBom(product, write, "h6-4-draft-${suffix()}")

            val first = http.expect("POST", "/api/v1/manufacturing/boms/$bomId/deprecate", 200, headers = write + idempotency("h6-4-a-${suffix()}"))
            assertEquals("DEPRECATED", requireNotNull(first.json).getJsonObject("data").getString("status"))
            val repeat = http.expect("POST", "/api/v1/manufacturing/boms/$bomId/deprecate", 200, headers = write + idempotency("h6-4-b-${suffix()}"))
            assertEquals("DEPRECATED", requireNotNull(repeat.json).getJsonObject("data").getString("status"))
            assertEquals(1L, eventCountOf(bomId, "DEPRECATED"))
        } finally {
            deleteFixtureProduct(product)
        }
    }

    @Test
    fun lifecycleResponsesKeepEnvelopeAndRequestId() {
        assumeTrue(disposableChunk6Database(), CHUNK6_FIXTURE_SKIP_REASON)
        val write = securityFixture.authorization(capabilities = setOf("manufacturing.bom.write"))
        val product = createProduct("CH6-H5-${suffix()}")
        val component = createProduct("CH6-H5C-${suffix()}")
        try {
            val bomId = createDraftBom(product, write, "h6-5-draft-${suffix()}")
            http.expect(
                "POST",
                "/api/v1/manufacturing/boms/$bomId/lines",
                201,
                body = lineBody(component, "1.0", "0", 1),
                headers = write + idempotency("h6-5-line-${suffix()}")
            )
            val successId = "h6-5-ok-${suffix()}"
            val activated = http.expect(
                "POST",
                "/api/v1/manufacturing/boms/$bomId/activate",
                200,
                headers = write + idempotency("h6-5-act-${suffix()}") + mapOf("X-Request-ID" to successId)
            )
            assertEquals(successId, activated.header("X-Request-ID"))

            val conflictId = "h6-5-conflict-${suffix()}"
            val deprecatedProduct = createProduct("CH6-H5D-${suffix()}")
            try {
                val deprecatedBom = createDraftBom(deprecatedProduct, write, "h6-5-d-${suffix()}")
                http.expect("POST", "/api/v1/manufacturing/boms/$deprecatedBom/deprecate", 200, headers = write + idempotency("h6-5-dep-${suffix()}"))
                val conflict = http.request(
                    "POST",
                    "/api/v1/manufacturing/boms/$deprecatedBom/activate",
                    headers = write + idempotency("h6-5-conflict-key-${suffix()}") + mapOf("X-Request-ID" to conflictId)
                )
                assertEquals(409, conflict.status)
                assertEquals(conflictId, conflict.header("X-Request-ID"))
                val body = requireNotNull(conflict.json).toString()
                listOf("SELECT", "INSERT", "UPDATE", "Exception", "at com.", "bill_of_material").forEach {
                    assertFalse(body.contains(it), "Error body must not expose internals: $it")
                }
            } finally {
                deleteFixtureProduct(deprecatedProduct)
            }
        } finally {
            deleteFixtureProduct(product)
            deleteFixtureProduct(component)
        }
    }

    @Test
    fun lifecycleWithoutIdempotencyKeyStillSucceeds() {
        assumeTrue(disposableChunk6Database(), CHUNK6_FIXTURE_SKIP_REASON)
        val write = securityFixture.authorization(capabilities = setOf("manufacturing.bom.write"))
        val product = createProduct("CH6-H6-${suffix()}")
        val component = createProduct("CH6-H6C-${suffix()}")
        try {
            val bomId = createDraftBom(product, write, "h6-6-draft-${suffix()}")
            http.expect(
                "POST",
                "/api/v1/manufacturing/boms/$bomId/lines",
                201,
                body = lineBody(component, "1.0", "0", 1),
                headers = write + idempotency("h6-6-line-${suffix()}")
            )

            // The optional key is null in the repository call; this exercises the service-proxy null path.
            val activated = http.expect("POST", "/api/v1/manufacturing/boms/$bomId/activate", 200, headers = write)
            assertEquals("ACTIVE", requireNotNull(activated.json).getJsonObject("data").getString("status"))
            assertEquals(
                null,
                scalarValue("SELECT idempotency_key AS value FROM bill_of_material_event WHERE bom_id = $1 AND event_type = 'ACTIVATED'", bomId)
            )

            val deprecated = http.expect("POST", "/api/v1/manufacturing/boms/$bomId/deprecate", 200, headers = write)
            assertEquals("DEPRECATED", requireNotNull(deprecated.json).getJsonObject("data").getString("status"))
            assertEquals(
                null,
                scalarValue("SELECT idempotency_key AS value FROM bill_of_material_event WHERE bom_id = $1 AND event_type = 'DEPRECATED'", bomId)
            )
        } finally {
            deleteFixtureProduct(product)
            deleteFixtureProduct(component)
        }
    }

    @Test
    fun integratedBomLifecycleAcceptance() {
        assumeTrue(disposableChunk7Database(), CHUNK7_FIXTURE_SKIP_REASON)
        val write = securityFixture.authorization(capabilities = setOf("manufacturing.bom.write"))
        val read = securityFixture.authorization(capabilities = setOf("manufacturing.bom.read"))
        val finished = createProduct("CH7-P1-${suffix()}")
        val componentOne = createProduct("CH7-C1-${suffix()}")
        val componentTwo = createProduct("CH7-C2-${suffix()}")
        val componentThree = createProduct("CH7-C3-${suffix()}")
        try {
            assertEquals("ACTIVE", statusOfBom(SEED_BOM_ID), "Seed BOM must be ACTIVE before acceptance")
            val seedReferences = countWorkOrdersOf(SEED_BOM_ID)
            assertTrue(seedReferences > 0, "Seed work orders must reference the seed BOM before acceptance")

            // Steps 1-2: draft version 1 with two component lines.
            val v1 = createDraftBom(finished, write, "acc-v1-${suffix()}")
            assertEquals("DRAFT", statusOfBom(v1))
            val lineOne = addLine(v1, componentOne, "1.5", "2.5", 1, write)
            val lineTwo = addLine(v1, componentTwo, "2.0", "0", 2, write)

            // Step 3: reorder with serial updates through a temporary free sequence (C1 to 3, then C2 to 1).
            http.expect(
                "PUT",
                "/api/v1/manufacturing/boms/$v1/lines/$lineOne",
                200,
                body = lineUpdateBody("1.5", "2.5", 3),
                headers = write
            )
            http.expect(
                "PUT",
                "/api/v1/manufacturing/boms/$v1/lines/$lineTwo",
                200,
                body = lineUpdateBody("2.0", "0", 1),
                headers = write
            )
            assertEquals(listOf(componentTwo, componentOne), linesInOrder(getBomData(v1, read)))

            // Step 4: activate version 1.
            val activatedV1 = http.expect(
                "POST",
                "/api/v1/manufacturing/boms/$v1/activate",
                200,
                headers = write + idempotency("acc-act1-${suffix()}")
            )
            assertEquals("ACTIVE", requireNotNull(activatedV1.json).getJsonObject("data").getString("status"))
            val detailV1 = getBomData(v1, read)
            assertEquals("ACTIVE", detailV1.getString("status"))
            assertEquals(listOf(componentTwo, componentOne), linesInOrder(detailV1))

            // Step 5: create and activate version 2; the prior ACTIVE version is deprecated in the same transaction.
            val v2 = requireNotNull(
                http.expect(
                    "POST",
                    "/api/v1/manufacturing/boms",
                    201,
                    body = bomBody(finished, 2),
                    headers = write + idempotency("acc-v2-${suffix()}")
                ).json
            ).getJsonObject("data").getString("bomId")
            val lineThree = addLine(v2, componentThree, "1.0", "0", 1, write)
            http.expect("POST", "/api/v1/manufacturing/boms/$v2/activate", 200, headers = write + idempotency("acc-act2-${suffix()}"))
            assertEquals("DEPRECATED", getBomData(v1, read).getString("status"))
            assertEquals("DEPRECATED", statusOfBom(v1))
            assertEquals("ACTIVE", getBomData(v2, read).getString("status"))
            assertEquals("ACTIVE", statusOfBom(v2))
            assertEquals(1L, activeCountOf(finished), "Exactly one ACTIVE version must remain for the finished product")

            // Step 6: immutability. Each rejected write must leave the stored row unchanged.
            val v1Snapshot = bomSnapshot(v1)
            assertConflictEnvelope(http.request("PUT", "/api/v1/manufacturing/boms/$v1", bomBody(finished, 7), write))
            assertConflictEnvelope(
                http.request(
                    "POST",
                    "/api/v1/manufacturing/boms/$v1/lines",
                    lineBody(componentThree, "1.0", "0", 9),
                    write + idempotency("acc-v1-line-${suffix()}")
                )
            )
            assertEquals(v1Snapshot, bomSnapshot(v1))

            val lineThreeSnapshot = lineSnapshot(lineThree)
            assertConflictEnvelope(
                http.request("PUT", "/api/v1/manufacturing/boms/$v2/lines/$lineThree", lineUpdateBody("2.0", "0", 2), write)
            )
            assertConflictEnvelope(http.request("DELETE", "/api/v1/manufacturing/boms/$v2/lines/$lineThree", headers = write))
            assertEquals(lineThreeSnapshot, lineSnapshot(lineThree))
            assertEquals("ACTIVE", statusOfBom(v2))

            // Step 7: cycle. C3 -> P1 closes P1 -> C3 through the ACTIVE version 2, so the candidate must stay DRAFT.
            val cycleBom = createDraftBom(componentThree, write, "acc-cycle-${suffix()}")
            addLine(cycleBom, finished, "1.0", "0", 1, write)
            assertActivationConflict(cycleBom, write)

            // Step 8: deprecate version 2, repeat the deprecation, then reject reactivation of the deprecated target.
            http.expect("POST", "/api/v1/manufacturing/boms/$v2/deprecate", 200, headers = write + idempotency("acc-dep2-${suffix()}"))
            assertEquals("DEPRECATED", statusOfBom(v2))
            val repeat = http.expect(
                "POST",
                "/api/v1/manufacturing/boms/$v2/deprecate",
                200,
                headers = write + idempotency("acc-dep2b-${suffix()}")
            )
            assertEquals("DEPRECATED", requireNotNull(repeat.json).getJsonObject("data").getString("status"))
            assertEquals(1L, eventCountOf(v2, "DEPRECATED"))
            assertActivationConflict(v2, write, expectedStatus = "DEPRECATED")
            assertEquals(0L, activeCountOf(finished), "No ACTIVE version remains after the final deprecation")

            // Seed regression: the seed BOM and its work-order references are untouched by the acceptance flow.
            assertEquals("ACTIVE", statusOfBom(SEED_BOM_ID))
            assertEquals(seedReferences, countWorkOrdersOf(SEED_BOM_ID))
        } finally {
            listOf(finished, componentOne, componentTwo, componentThree).forEach { deleteFixtureProduct(it) }
        }
    }

    @Test
    fun bomReferencedProductMutationReturnsConflictOverHttp() {
        assumeTrue(disposableChunk6Database(), CHUNK6_FIXTURE_SKIP_REASON)
        val bomWrite = securityFixture.authorization(capabilities = setOf("manufacturing.bom.write"))
        val masterWrite = securityFixture.authorization(capabilities = setOf("master-data.write"))
        val finished = createProduct("CH7-RP-${suffix()}")
        val component = createProduct("CH7-RC-${suffix()}")
        try {
            val bomId = createDraftBom(finished, bomWrite, "ref-conflict-${suffix()}")
            addLine(bomId, component, "1.0", "0", 1, bomWrite)
            val before = productSnapshot(finished)

            // Changing productType of a BOM-referenced product is refused through the production router with the standard 409 envelope.
            val update = http.request(
                "PUT",
                "/api/v1/products/$finished",
                JsonObject().put("name", "Chunk 7 Referenced Update").put("productType", "SERVICE").put("active", true),
                masterWrite
            )
            assertConflictEnvelope(update)
            assertEquals(before, productSnapshot(finished))

            // Deleting a BOM-referenced product is refused the same way and leaves the product active.
            assertConflictEnvelope(http.request("DELETE", "/api/v1/products/$finished", headers = masterWrite))
            assertEquals(before, productSnapshot(finished))
            assertEquals("STOCK|true", productSnapshot(finished))
        } finally {
            deleteFixtureProduct(finished)
            deleteFixtureProduct(component)
        }
    }

    private fun productSnapshot(productId: String): String =
        scalarValue("SELECT product_type::text || '|' || active::text AS value FROM product WHERE product_id = $1", productId) as String

    private fun addLine(
        bomId: String,
        componentProductId: String,
        quantity: String,
        scrap: String,
        sequence: Int,
        write: Map<String, String>
    ): String =
        requireNotNull(
            http.expect(
                "POST",
                "/api/v1/manufacturing/boms/$bomId/lines",
                201,
                body = lineBody(componentProductId, quantity, scrap, sequence),
                headers = write + idempotency("acc-line-${suffix()}")
            ).json
        ).getJsonObject("data").getString("bomLineId")

    private fun getBomData(bomId: String, read: Map<String, String>): JsonObject =
        requireNotNull(http.expect("GET", "/api/v1/manufacturing/boms/$bomId", 200, headers = read).json).getJsonObject("data")

    private fun linesInOrder(data: JsonObject): List<String> {
        val lines = data.getJsonArray("lines")
        return (0 until lines.size()).map { lines.getJsonObject(it).getString("componentProductId") }
    }

    private fun assertConflictEnvelope(response: HttpResult) {
        assertEquals(409, response.status)
        HttpTestSupport.assertErrorEnvelope(requireNotNull(response.json), 409, ErrorCodes.CONFLICT)
    }

    private fun activeCountOf(productId: String): Long =
        (scalarValue("SELECT COUNT(*) AS value FROM bill_of_material WHERE product_id = $1 AND status = 'ACTIVE'", productId) as Number)
            .toLong()

    private fun countWorkOrdersOf(bomId: String): Long =
        (scalarValue("SELECT COUNT(*) AS value FROM work_order WHERE bom_id = $1", bomId) as Number).toLong()

    private fun bomSnapshot(bomId: String): String =
        scalarValue(
            "SELECT b.status::text || '|' || b.bom_version::text || '|' || " +
                "(SELECT COUNT(*)::text FROM bom_line l WHERE l.bom_id = b.bom_id) AS value FROM bill_of_material b WHERE b.bom_id = $1",
            bomId
        ) as String

    private fun lineSnapshot(bomLineId: String): String =
        scalarValue(
            "SELECT quantity_per_unit::text || '|' || scrap_percentage::text || '|' || sequence::text || '|' || " +
                "component_product_id::text AS value FROM bom_line WHERE bom_line_id = $1",
            bomLineId
        ) as String

    private fun assertActivationConflict(bomId: String, write: Map<String, String>, expectedStatus: String = "DRAFT") {
        val response = http.request(
            "POST",
            "/api/v1/manufacturing/boms/$bomId/activate",
            headers = write + idempotency("conflict-${suffix()}")
        )
        assertEquals(409, response.status, "Activation of $bomId must conflict")
        HttpTestSupport.assertErrorEnvelope(requireNotNull(response.json), 409, ErrorCodes.CONFLICT)
        assertEquals(expectedStatus, statusOfBom(bomId), "A conflicting activation must leave the bill of material unchanged")
    }

    // RxJava blockingGet wraps the checked Exception from ProductRepository in a RuntimeException, so match the cause chain.
    private fun isReferencedRefusal(error: Throwable): Boolean =
        generateSequence(error) { it.cause }.any { it.message == PRODUCT_REFERENCED_MESSAGE }

    private fun deleteFixtureProduct(productId: String) {
        try {
            productRepository.deleteProduct(productId).blockingGet()
        } catch (error: Exception) {
            // G6-C (block): referenced fixtures stay active as disposable-database residue.
            if (!isReferencedRefusal(error)) {
                throw error
            }
        }
    }

    private fun scalarValue(sql: String, vararg params: Any): Any? =
        pool.preparedQuery(sql).rxExecute(Tuple.from(params.toList())).blockingGet().first().getValue("value")

    private fun eventCountOf(bomId: String, eventType: String): Long =
        (scalarValue("SELECT COUNT(*) AS value FROM bill_of_material_event WHERE bom_id = $1 AND event_type = $2", bomId, eventType) as Number)
            .toLong()

    private fun statusOfBom(bomId: String): String =
        scalarValue("SELECT status::text AS value FROM bill_of_material WHERE bom_id = $1", bomId) as String

    private fun skuOf(productId: String): String =
        scalarValue("SELECT sku AS value FROM product WHERE product_id = $1", productId) as String

    private fun firstLocationId(): String =
        scalarValue("SELECT location_id AS value FROM location ORDER BY location_id LIMIT 1") as String

    private fun insertWorkOrderFixture(workOrderId: String, workOrderNumber: String, productId: String, bomId: String) {
        pool.preparedQuery(
            "INSERT INTO work_order (work_order_id, work_order_number, product_id, bom_id, location_id, planned_quantity, status, " +
                "planned_start, planned_end) VALUES ($1, $2, $3, $4, $5, $6::numeric, 'PLANNED'::work_order_status, NOW(), NOW() + INTERVAL '1 day')"
        ).rxExecute(
            Tuple.from(listOf(workOrderId, workOrderNumber, productId, bomId, firstLocationId(), BigDecimal("1.000")))
        ).blockingGet()
    }

    private fun deleteWorkOrderFixture(workOrderId: String) {
        pool.preparedQuery("DELETE FROM work_order WHERE work_order_id = $1").rxExecute(Tuple.of(workOrderId)).blockingGet()
    }

    private fun insertBomLineFixture(bomId: String, componentProductId: String, sku: String, quantity: String, scrap: String, sequence: Int) {
        pool.preparedQuery(
            "INSERT INTO bom_line (bom_line_id, bom_id, component_product_id, component_sku, quantity_per_unit, scrap_percentage, sequence) " +
                "VALUES ($1, $2, $3, $4, $5::numeric, $6::numeric, $7)"
        ).rxExecute(
            Tuple.from(listOf(UUID.randomUUID().toString(), bomId, componentProductId, sku, BigDecimal(quantity), BigDecimal(scrap), sequence))
        ).blockingGet()
    }

    private fun createDraftBom(productId: String, write: Map<String, String>, key: String): String =
        requireNotNull(
            http.expect("POST", "/api/v1/manufacturing/boms", 201, body = bomBody(productId, 1), headers = write + idempotency(key)).json
        ).getJsonObject("data").getString("bomId")

    private fun lineBody(componentProductId: String, quantity: String, scrap: String, sequence: Int): JsonObject =
        JsonObject("""{"componentProductId":"$componentProductId","quantityPerUnit":$quantity,"scrapPercentage":$scrap,"sequence":$sequence}""")

    private fun lineUpdateBody(quantity: String, scrap: String, sequence: Int): JsonObject =
        JsonObject("""{"quantityPerUnit":$quantity,"scrapPercentage":$scrap,"sequence":$sequence}""")

    private fun bomBody(productId: String, bomVersion: Int): JsonObject =
        JsonObject().put("productId", productId).put("bomVersion", bomVersion)

    private fun idempotency(key: String): Map<String, String> = mapOf("Idempotency-Key" to key)

    private fun createProductOfType(sku: String, productType: String): String =
        productRepository.createProduct(sku, "Chunk 4 HTTP Product $sku", productType, TestDatabase.SEED_UOM_UNIT, true, JsonObject())
            .blockingGet()
            .getString("productId")

    private fun assertForbidden(response: HttpResult) {
        assertEquals(403, response.status, "Expected read to be forbidden")
        val json = requireNotNull(response.json)
        HttpTestSupport.assertErrorEnvelope(json, 403, ErrorCodes.FORBIDDEN)
        assertFalse(json.containsKey("data"), "Denied read must not report success data")
    }

    private fun versions(json: JsonObject?): List<Int> {
        val data = requireNotNull(json).getJsonArray("data")
        return (0 until data.size()).map { data.getJsonObject(it).getInteger("bomVersion") }
    }

    private fun assertPagination(json: JsonObject?, totalElements: Long, totalPages: Long) {
        val pagination = requireNotNull(json).getJsonObject("pagination")
        assertEquals(totalElements, pagination.getLong("totalElements"))
        assertEquals(totalPages, pagination.getLong("totalPages"))
    }

    private fun createProduct(sku: String): String =
        productRepository.createProduct(sku, "Chunk 3 HTTP Product $sku", "STOCK", TestDatabase.SEED_UOM_UNIT, true, JsonObject())
            .blockingGet()
            .getString("productId")

    private fun insertBillOfMaterial(productId: String, version: Int, status: String): String {
        val bomId = UUID.randomUUID().toString()
        pool.preparedQuery("INSERT INTO bill_of_material (bom_id, product_id, bom_version, status) VALUES ($1, $2, $3, $4::bom_status)")
            .rxExecute(Tuple.of(bomId, productId, version, status))
            .blockingGet()
        return bomId
    }

    private fun deleteBillOfMaterial(bomId: String) {
        pool.preparedQuery("DELETE FROM bom_line WHERE bom_id = $1").rxExecute(Tuple.of(bomId)).blockingGet()
        pool.preparedQuery("DELETE FROM bill_of_material WHERE bom_id = $1").rxExecute(Tuple.of(bomId)).blockingGet()
    }

    private fun suffix(): String = UUID.randomUUID().toString().take(8)

    private companion object {
        const val SEED_BOM_ID = "937bc40a-8a8b-48fd-ac1a-27f5afedfb6d"
        const val SEED_PRODUCT_ID = "ec848de5-e34f-4819-a345-0541f47a1230"
        val DISPOSABLE_DATABASE_NAME = Regex("""literp_chunk[3-7]_\d{14}""")
        const val FIXTURE_SKIP_REASON =
            "Fixture-writing HTTP test needs LITERP_PG_DATABASE and LITERP_TEST_PG_DATABASE set to the same literp_chunk3_<UTC14> (G2=i); skipped so literp_test is not written"

        fun disposableFixtureDatabase(): Boolean {
            val application = System.getenv("LITERP_PG_DATABASE")
            val tests = System.getenv("LITERP_TEST_PG_DATABASE")
            return application != null && application == tests && DISPOSABLE_DATABASE_NAME.matches(application)
        }

        val DISPOSABLE_CHUNK4_DATABASE_NAME = Regex("""literp_chunk[3-7]_\d{14}""")
        const val CHUNK4_FIXTURE_SKIP_REASON =
            "Chunk 4 write-path HTTP test needs LITERP_PG_DATABASE and LITERP_TEST_PG_DATABASE set to the same literp_chunk4_<UTC14> (G4-B=i); skipped so literp_test is not written"

        fun disposableChunk4Database(): Boolean {
            val application = System.getenv("LITERP_PG_DATABASE")
            val tests = System.getenv("LITERP_TEST_PG_DATABASE")
            return application != null && application == tests && DISPOSABLE_CHUNK4_DATABASE_NAME.matches(application)
        }

        const val SEED_BOM_LINE_ID = "38bc8d44-b8f6-4ca9-8d00-b25ea75ef535"
        val DISPOSABLE_CHUNK5_DATABASE_NAME = Regex("""literp_chunk[3-7]_\d{14}""")
        const val CHUNK5_FIXTURE_SKIP_REASON =
            "Chunk 5 write-path HTTP test needs LITERP_PG_DATABASE and LITERP_TEST_PG_DATABASE set to the same literp_chunk5_<UTC14> (G5-B=i); skipped so literp_test is not written"

        fun disposableChunk5Database(): Boolean {
            val application = System.getenv("LITERP_PG_DATABASE")
            val tests = System.getenv("LITERP_TEST_PG_DATABASE")
            return application != null && application == tests && DISPOSABLE_CHUNK5_DATABASE_NAME.matches(application)
        }

        val DISPOSABLE_CHUNK6_DATABASE_NAME = Regex("""literp_chunk[67]_\d{14}""")
        const val CHUNK6_FIXTURE_SKIP_REASON =
            "Chunk 6 lifecycle HTTP test needs LITERP_PG_DATABASE and LITERP_TEST_PG_DATABASE set to the same literp_chunk6_<UTC14> (G6-B=i); skipped so literp_test is not written"
        const val PRODUCT_REFERENCED_MESSAGE = "Product is referenced by a bill of material or work order"

        fun disposableChunk6Database(): Boolean {
            val application = System.getenv("LITERP_PG_DATABASE")
            val tests = System.getenv("LITERP_TEST_PG_DATABASE")
            return application != null && application == tests && DISPOSABLE_CHUNK6_DATABASE_NAME.matches(application)
        }

        val DISPOSABLE_CHUNK7_DATABASE_NAME = Regex("""literp_chunk7_\d{14}""")
        const val CHUNK7_FIXTURE_SKIP_REASON =
            "Chunk 7 integrated acceptance HTTP test needs LITERP_PG_DATABASE and LITERP_TEST_PG_DATABASE set to the same literp_chunk7_<UTC14> (G7-B=i); skipped so literp_test is not written"

        fun disposableChunk7Database(): Boolean {
            val application = System.getenv("LITERP_PG_DATABASE")
            val tests = System.getenv("LITERP_TEST_PG_DATABASE")
            return application != null && application == tests && DISPOSABLE_CHUNK7_DATABASE_NAME.matches(application)
        }

        val NUMERIC_CASES = listOf(
            NumericCase("1.5", "2.5", 1, "1.500", "2.50"),
            NumericCase("2.5", "0", 2, "2.500", "0.00"),
            NumericCase("0.001", "0.01", 3, "0.001", "0.01"),
            NumericCase("999999999.999", "100", 4, "999999999.999", "100.00"),
            NumericCase("2.25", "0", 5, "2.250", "0.00"),
            NumericCase("0.01", "0", 6, "0.010", "0.00")
        )
    }

    private data class NumericCase(
        val quantity: String,
        val scrap: String,
        val sequence: Int,
        val storedQuantity: String,
        val storedScrap: String
    )
}
