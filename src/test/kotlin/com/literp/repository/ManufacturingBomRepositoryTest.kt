package com.literp.repository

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
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import io.vertx.rxjava3.core.Vertx as RxVertx

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class ManufacturingBomRepositoryTest {
    private lateinit var coreVertx: Vertx
    private lateinit var rxVertx: RxVertx
    private lateinit var pool: Pool
    private lateinit var productRepository: ProductRepository
    private lateinit var repository: ManufacturingBomRepository

    @BeforeAll
    fun setUp() {
        coreVertx = Vertx.vertx()
        rxVertx = RxVertx.newInstance(coreVertx)
        pool = TestDatabase.createPool(rxVertx)
        TestDatabase.assumeAvailable(pool)
        productRepository = ProductRepository(pool)
        repository = ManufacturingBomRepository(pool)
    }

    @AfterAll
    fun tearDown() {
        if (::pool.isInitialized) {
            pool.rxClose().blockingAwait()
        }
        if (::coreVertx.isInitialized) {
            coreVertx.close().toCompletionStage().toCompletableFuture().get()
        }
    }

    @Test
    fun seedListFindsLatteBillOfMaterialWithoutWrites() {
        val unfiltered = repository.listBillsOfMaterial(0, 20, "productId,asc", null, null).blockingGet()
        assertTrue(unfiltered.getJsonObject("pagination").getLong("totalElements") >= 1L)

        val filtered = repository.listBillsOfMaterial(0, 20, "productId,asc", SEED_PRODUCT_ID, "ACTIVE").blockingGet()
        val data = filtered.getJsonArray("data")
        assertEquals(1, data.size())
        val seed = data.getJsonObject(0)
        assertEquals(SEED_BOM_ID, seed.getString("bomId"))
        assertEquals(SEED_PRODUCT_ID, seed.getString("productId"))
        assertEquals(1, seed.getInteger("bomVersion"))
        assertEquals("ACTIVE", seed.getString("status"))
    }

    @Test
    fun seedDetailReturnsFourLinesInSequenceOrder() {
        val detail = repository.getBillOfMaterial(SEED_BOM_ID).blockingGet()
        assertEquals(SEED_BOM_ID, detail.getString("bomId"))
        assertEquals(SEED_PRODUCT_ID, detail.getString("productId"))
        assertEquals("ACTIVE", detail.getString("status"))

        val lines = detail.getJsonArray("lines")
        assertEquals(SEED_LINES.size, lines.size())
        SEED_LINES.forEachIndexed { index, expected ->
            val line = lines.getJsonObject(index)
            assertEquals(expected.sequence, line.getInteger("sequence"))
            assertEquals(expected.bomLineId, line.getString("bomLineId"))
            assertEquals(expected.componentProductId, line.getString("componentProductId"))
            assertEquals(expected.componentSku, line.getString("componentSku"))
            assertEquals(0, decimal(line, "quantityPerUnit").compareTo(BigDecimal(expected.quantity)))
            assertEquals(0, decimal(line, "scrapPercentage").compareTo(BigDecimal(expected.scrap)))
        }
    }

    @Test
    fun missingBillOfMaterialFailsWithNotFoundNeverSuccess() {
        assertFailsWith<ManufacturingBomNotFound> {
            repository.getBillOfMaterial(UUID.randomUUID().toString()).blockingGet()
        }
    }

    @Test
    fun invalidStatusSortAndPagingFailValidationBeforeAnyQuery() {
        assertFailsWith<ManufacturingBomValidation> {
            repository.listBillsOfMaterial(0, 20, "productId,asc", null, "ARCHIVED").blockingGet()
        }
        assertFailsWith<ManufacturingBomValidation> {
            repository.listBillsOfMaterial(0, 20, "name,asc", null, null).blockingGet()
        }
        assertFailsWith<ManufacturingBomValidation> {
            repository.listBillsOfMaterial(0, 20, "productId,sideways", null, null).blockingGet()
        }
        assertFailsWith<ManufacturingBomValidation> {
            repository.listBillsOfMaterial(0, 20, "productId", null, null).blockingGet()
        }
        assertFailsWith<ManufacturingBomValidation> {
            repository.listBillsOfMaterial(0, 0, "productId,asc", null, null).blockingGet()
        }
        assertFailsWith<ManufacturingBomValidation> {
            repository.listBillsOfMaterial(-1, 20, "productId,asc", null, null).blockingGet()
        }
    }

    @Test
    fun multiRowFiltersSortsTieBreaksAndPagesWithMatchingCounts() {
        assumeTrue(disposableFixtureDatabase(), FIXTURE_SKIP_REASON)
        val suffix = suffix()
        val productA = createProduct("CH3-A-$suffix")
        val productB = createProduct("CH3-B-$suffix")
        val bomIds = mutableListOf<String>()
        try {
            bomIds += insertBillOfMaterial(productA, 1, "DEPRECATED")
            bomIds += insertBillOfMaterial(productA, 2, "ACTIVE")
            bomIds += insertBillOfMaterial(productA, 3, "DRAFT")
            bomIds += insertBillOfMaterial(productB, 1, "DRAFT")
            bomIds += insertBillOfMaterial(productB, 2, "DEPRECATED")

            val byVersionAsc = repository.listBillsOfMaterial(0, 20, "bomVersion,asc", productA, null).blockingGet()
            assertEquals(listOf(1, 2, 3), versions(byVersionAsc))
            assertEquals(3L, totalElements(byVersionAsc))

            val byVersionDesc = repository.listBillsOfMaterial(0, 20, "bomVersion,desc", productA, null).blockingGet()
            assertEquals(listOf(3, 2, 1), versions(byVersionDesc))

            val activeOnly = repository.listBillsOfMaterial(0, 20, "bomVersion,asc", productA, "ACTIVE").blockingGet()
            assertEquals(listOf(2), versions(activeOnly))
            assertEquals(1L, totalElements(activeOnly))

            val byStatus = repository.listBillsOfMaterial(0, 20, "status,asc", productA, null).blockingGet()
            assertEquals(listOf("DRAFT", "ACTIVE", "DEPRECATED"), statuses(byStatus))

            val byProduct = repository.listBillsOfMaterial(0, 20, "productId,asc", productA, null).blockingGet()
            assertEquals(bomIdsInDatabaseOrder(productA), bomIdsOf(byProduct), "Equal productId must tie-break by bom_id")

            val pageZero = repository.listBillsOfMaterial(0, 2, "bomVersion,asc", productA, null).blockingGet()
            assertEquals(listOf(1, 2), versions(pageZero))
            assertPagination(pageZero, page = 0, size = 2, totalElements = 3L, totalPages = 2L)

            val pageOne = repository.listBillsOfMaterial(1, 2, "bomVersion,asc", productA, null).blockingGet()
            assertEquals(listOf(3), versions(pageOne))
            assertPagination(pageOne, page = 1, size = 2, totalElements = 3L, totalPages = 2L)

            val pastEnd = repository.listBillsOfMaterial(2, 2, "bomVersion,asc", productA, null).blockingGet()
            assertEquals(emptyList(), versions(pastEnd))
            assertPagination(pastEnd, page = 2, size = 2, totalElements = 3L, totalPages = 2L)

            val noRows = repository.listBillsOfMaterial(0, 20, "productId,asc", UUID.randomUUID().toString(), null).blockingGet()
            assertEquals(emptyList(), versions(noRows))
            assertPagination(noRows, page = 0, size = 20, totalElements = 0L, totalPages = 0L)

            assertEquals(2, versions(repository.listBillsOfMaterial(0, 20, "bomVersion,asc", productB, null).blockingGet()).size)
        } finally {
            bomIds.forEach { deleteBillOfMaterial(it) }
            deleteProduct(productA)
            deleteProduct(productB)
        }
    }

    @Test
    fun detailLinesAreOrderedBySequenceNotInsertionOrder() {
        assumeTrue(disposableFixtureDatabase(), FIXTURE_SKIP_REASON)
        val product = createProduct("CH3-L-${suffix()}")
        val bomId = insertBillOfMaterial(product, 1, "DRAFT")
        try {
            insertBomLine(bomId, SEED_COMPONENT_BEAN, "RAW-BEAN-ARABICA", "1.000", "0.00", 3)
            insertBomLine(bomId, SEED_COMPONENT_MILK, "RAW-MILK-FRESH", "0.500", "1.25", 1)
            insertBomLine(bomId, SEED_COMPONENT_CUP, "PKG-CUP-16OZ", "1.000", "0.00", 2)

            val lines = repository.getBillOfMaterial(bomId).blockingGet().getJsonArray("lines")
            assertEquals(listOf(1, 2, 3), (0 until lines.size()).map { lines.getJsonObject(it).getInteger("sequence") })
            assertEquals(
                listOf(SEED_COMPONENT_MILK, SEED_COMPONENT_CUP, SEED_COMPONENT_BEAN),
                (0 until lines.size()).map { lines.getJsonObject(it).getString("componentProductId") }
            )
        } finally {
            deleteBillOfMaterial(bomId)
            deleteProduct(product)
        }
    }

    @Test
    fun timestampsUseUtcRfc3339AndNumericsStayDecimal() {
        val detail = repository.getBillOfMaterial(SEED_BOM_ID).blockingGet()
        assertTrue(RFC3339_UTC.matches(detail.getString("createdAt")), "createdAt must be RFC 3339 UTC")
        assertTrue(RFC3339_UTC.matches(detail.getString("updatedAt")), "updatedAt must be RFC 3339 UTC")

        val line = detail.getJsonArray("lines").getJsonObject(0)
        assertTrue(RFC3339_UTC.matches(line.getString("createdAt")), "line createdAt must be RFC 3339 UTC")
        assertTrue(line.getValue("quantityPerUnit") is BigDecimal, "quantityPerUnit must not be converted to Double")
        assertTrue(line.getValue("scrapPercentage") is BigDecimal, "scrapPercentage must not be converted to Double")
    }

    private fun decimal(json: JsonObject, field: String): BigDecimal = BigDecimal(json.getValue(field).toString())

    private fun versions(result: JsonObject): List<Int> =
        (0 until result.getJsonArray("data").size()).map { result.getJsonArray("data").getJsonObject(it).getInteger("bomVersion") }

    private fun statuses(result: JsonObject): List<String> =
        (0 until result.getJsonArray("data").size()).map { result.getJsonArray("data").getJsonObject(it).getString("status") }

    private fun bomIdsOf(result: JsonObject): List<String> =
        (0 until result.getJsonArray("data").size()).map { result.getJsonArray("data").getJsonObject(it).getString("bomId") }

    private fun totalElements(result: JsonObject): Long = result.getJsonObject("pagination").getLong("totalElements")

    private fun assertPagination(result: JsonObject, page: Int, size: Int, totalElements: Long, totalPages: Long) {
        val pagination = result.getJsonObject("pagination")
        assertEquals(page, pagination.getInteger("page"))
        assertEquals(size, pagination.getInteger("size"))
        assertEquals(totalElements, pagination.getLong("totalElements"))
        assertEquals(totalPages, pagination.getLong("totalPages"))
    }

    private fun bomIdsInDatabaseOrder(productId: String): List<String> =
        pool.preparedQuery("SELECT bom_id FROM bill_of_material WHERE product_id = $1 ORDER BY bom_id ASC")
            .rxExecute(Tuple.of(productId))
            .blockingGet()
            .map { it.getString("bom_id") }

    private fun createProduct(sku: String): String =
        productRepository.createProduct(sku, "Chunk 3 Test Product $sku", "STOCK", TestDatabase.SEED_UOM_UNIT, true, JsonObject())
            .blockingGet()
            .getString("productId")

    private fun deleteProduct(productId: String) {
        productRepository.deleteProduct(productId).blockingGet()
    }

    private fun insertBillOfMaterial(productId: String, version: Int, status: String): String {
        val bomId = UUID.randomUUID().toString()
        pool.preparedQuery("INSERT INTO bill_of_material (bom_id, product_id, bom_version, status) VALUES ($1, $2, $3, $4::bom_status)")
            .rxExecute(Tuple.of(bomId, productId, version, status))
            .blockingGet()
        return bomId
    }

    private fun insertBomLine(bomId: String, componentProductId: String, sku: String, quantity: String, scrap: String, sequence: Int) {
        pool.preparedQuery(
            "INSERT INTO bom_line (bom_line_id, bom_id, component_product_id, component_sku, quantity_per_unit, scrap_percentage, sequence) " +
                "VALUES ($1, $2, $3, $4, $5::numeric, $6::numeric, $7)"
        ).rxExecute(
            Tuple.from(
                listOf(UUID.randomUUID().toString(), bomId, componentProductId, sku, BigDecimal(quantity), BigDecimal(scrap), sequence)
            )
        )
            .blockingGet()
    }

    private fun deleteBillOfMaterial(bomId: String) {
        pool.preparedQuery("DELETE FROM bom_line WHERE bom_id = $1").rxExecute(Tuple.of(bomId)).blockingGet()
        pool.preparedQuery("DELETE FROM bill_of_material WHERE bom_id = $1").rxExecute(Tuple.of(bomId)).blockingGet()
    }

    private fun suffix(): String = UUID.randomUUID().toString().take(8)

    private data class SeedLine(
        val sequence: Int,
        val bomLineId: String,
        val componentProductId: String,
        val componentSku: String,
        val quantity: String,
        val scrap: String
    )

    private companion object {
        const val SEED_BOM_ID = "937bc40a-8a8b-48fd-ac1a-27f5afedfb6d"
        const val SEED_PRODUCT_ID = "ec848de5-e34f-4819-a345-0541f47a1230"
        const val SEED_COMPONENT_BEAN = "dd277b84-3590-4079-99a6-daf91e56ec31"
        const val SEED_COMPONENT_MILK = "f9f3f413-f7cb-472c-b271-7d3376059636"
        const val SEED_COMPONENT_CUP = "0b2578e9-b0be-42a8-9ff5-a51fce4d9779"

        val SEED_LINES = listOf(
            SeedLine(1, "38bc8d44-b8f6-4ca9-8d00-b25ea75ef535", SEED_COMPONENT_BEAN, "RAW-BEAN-ARABICA", "0.018", "2.50"),
            SeedLine(2, "6d2fcf34-9f04-4c4f-a2ca-e9cd49484b77", SEED_COMPONENT_MILK, "RAW-MILK-FRESH", "0.220", "1.00"),
            SeedLine(3, "34f46eca-d7db-40e7-a0ef-24e1ebca8cd2", SEED_COMPONENT_CUP, "PKG-CUP-16OZ", "1.000", "0.00"),
            SeedLine(4, "d0141ca8-e0d8-4f5f-a463-16ecf90e7f1d", "c6be66cf-37e2-479c-a4a4-8c78cabf458a", "RAW-FILTER-PAPER", "1.000", "0.50")
        )

        val RFC3339_UTC = Regex("""\d{4}-\d{2}-\d{2}T\d{2}:\d{2}:\d{2}(\.\d{1,9})?Z""")
        val DISPOSABLE_DATABASE_NAME = Regex("""literp_chunk3_\d{14}""")
        const val FIXTURE_SKIP_REASON =
            "Fixture-writing test needs LITERP_TEST_PG_DATABASE=literp_chunk3_<UTC14> (G2=i); skipped so literp_test is not written"

        fun disposableFixtureDatabase(): Boolean =
            System.getenv("LITERP_TEST_PG_DATABASE")?.let { DISPOSABLE_DATABASE_NAME.matches(it) } ?: false
    }
}
