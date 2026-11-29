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
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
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
            productRepository.deleteProduct(product).blockingGet()
        }
    }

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
        pool.preparedQuery("DELETE FROM bill_of_material WHERE bom_id = $1").rxExecute(Tuple.of(bomId)).blockingGet()
    }

    private fun suffix(): String = UUID.randomUUID().toString().take(8)

    private companion object {
        const val SEED_BOM_ID = "937bc40a-8a8b-48fd-ac1a-27f5afedfb6d"
        const val SEED_PRODUCT_ID = "ec848de5-e34f-4819-a345-0541f47a1230"
        val DISPOSABLE_DATABASE_NAME = Regex("""literp_chunk3_\d{14}""")
        const val FIXTURE_SKIP_REASON =
            "Fixture-writing HTTP test needs LITERP_PG_DATABASE and LITERP_TEST_PG_DATABASE set to the same literp_chunk3_<UTC14> (G2=i); skipped so literp_test is not written"

        fun disposableFixtureDatabase(): Boolean {
            val application = System.getenv("LITERP_PG_DATABASE")
            val tests = System.getenv("LITERP_TEST_PG_DATABASE")
            return application != null && application == tests && DISPOSABLE_DATABASE_NAME.matches(application)
        }
    }
}
