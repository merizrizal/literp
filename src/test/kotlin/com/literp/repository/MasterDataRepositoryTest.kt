package com.literp.repository

import com.literp.common.ErrorCodes
import com.literp.test.ManufacturingWorkOrderReadFixtures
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
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.test.fail
import io.vertx.rxjava3.core.Vertx as RxVertx

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class MasterDataRepositoryTest {
    private lateinit var coreVertx: Vertx
    private lateinit var rxVertx: RxVertx
    private lateinit var pool: Pool
    private lateinit var uomRepository: UnitOfMeasureRepository
    private lateinit var productRepository: ProductRepository
    private lateinit var variantRepository: ProductVariantRepository
    private lateinit var locationRepository: LocationRepository

    @BeforeAll
    fun setUp() {
        coreVertx = Vertx.vertx()
        rxVertx = RxVertx.newInstance(coreVertx)
        pool = TestDatabase.createPool(rxVertx)
        TestDatabase.assumeAvailable(pool)

        uomRepository = UnitOfMeasureRepository(pool)
        productRepository = ProductRepository(pool)
        variantRepository = ProductVariantRepository(pool)
        locationRepository = LocationRepository(pool)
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
    fun duplicateChecksReflectCreatedMasterData() {
        val suffix = suffix()
        val uomCode = "T$suffix"
        val productSku = "P-$suffix"
        val variantSku = "V-$suffix"
        val locationCode = "L-$suffix"

        assertFalse(uomRepository.checkCodeExists(uomCode).blockingGet())
        val uom = uomRepository.createUnitOfMeasure(uomCode, "Test UOM $suffix", null).blockingGet()
        assertTrue(uomRepository.checkCodeExists(uomCode).blockingGet())
        uomRepository.deleteUnitOfMeasure(uom.getString("uomId")).blockingGet()

        assertFalse(productRepository.checkSkuExists(productSku).blockingGet())
        val product = productRepository
            .createProduct(productSku, "Test Product $suffix", "STOCK", TestDatabase.SEED_UOM_UNIT, true, JsonObject())
            .blockingGet()
        assertTrue(productRepository.checkSkuExists(productSku).blockingGet())

        assertFalse(variantRepository.checkSkuExists(variantSku).blockingGet())
        val variant = variantRepository
            .createProductVariant(product.getString("productId"), variantSku, "Test Variant $suffix", true, JsonObject())
            .blockingGet()
        assertTrue(variantRepository.checkSkuExists(variantSku).blockingGet())
        variantRepository.deleteProductVariant(product.getString("productId"), variant.getString("variantId")).blockingGet()
        productRepository.deleteProduct(product.getString("productId")).blockingGet()

        assertFalse(locationRepository.checkCodeExists(locationCode).blockingGet())
        val location = locationRepository
            .createLocation(locationCode, "Test Location $suffix", "WAREHOUSE", true, JsonObject())
            .blockingGet()
        assertTrue(locationRepository.checkCodeExists(locationCode).blockingGet())
        locationRepository.deleteLocation(location.getString("locationId")).blockingGet()
    }

    @Test
    fun deleteAndNotFoundBehaviorIsStable() {
        val suffix = suffix()

        val uom = uomRepository.createUnitOfMeasure("D$suffix", "Delete UOM $suffix", null).blockingGet()
        val uomId = uom.getString("uomId")
        uomRepository.deleteUnitOfMeasure(uomId).blockingGet()
        assertStatusError(404) { uomRepository.getUnitOfMeasure(uomId).blockingGet() }
        assertStatusError(404) { uomRepository.deleteUnitOfMeasure(uomId).blockingGet() }

        val product = productRepository
            .createProduct("DP-$suffix", "Delete Product $suffix", "STOCK", TestDatabase.SEED_UOM_UNIT, true, JsonObject())
            .blockingGet()
        val productId = product.getString("productId")
        productRepository.deleteProduct(productId).blockingGet()
        assertStatusError(404) { productRepository.getProduct(productId, false).blockingGet() }
        assertStatusError(404) { productRepository.deleteProduct(productId).blockingGet() }

        val variantProduct = productRepository
            .createProduct("DVP-$suffix", "Delete Variant Product $suffix", "STOCK", TestDatabase.SEED_UOM_UNIT, true, JsonObject())
            .blockingGet()
        val variantProductId = variantProduct.getString("productId")
        val variant = variantRepository
            .createProductVariant(variantProductId, "DV-$suffix", "Delete Variant $suffix", true, JsonObject())
            .blockingGet()
        val variantId = variant.getString("variantId")
        variantRepository.deleteProductVariant(variantProductId, variantId).blockingGet()
        assertStatusError(404) { variantRepository.getProductVariant(variantProductId, variantId).blockingGet() }
        assertStatusError(404) { variantRepository.deleteProductVariant(variantProductId, variantId).blockingGet() }
        productRepository.deleteProduct(variantProductId).blockingGet()

        val location = locationRepository
            .createLocation("DL-$suffix", "Delete Location $suffix", "WAREHOUSE", true, JsonObject())
            .blockingGet()
        val locationId = location.getString("locationId")
        locationRepository.deleteLocation(locationId).blockingGet()
        assertStatusError(404) { locationRepository.getLocation(locationId).blockingGet() }
        assertStatusError(404) { locationRepository.deleteLocation(locationId).blockingGet() }
    }

    @Test
    fun nullableJsonColumnsMapToEmptyObjects() {
        val suffix = suffix()

        val product = productRepository
            .createProduct("NPJ-$suffix", "Null Product JSON $suffix", "STOCK", TestDatabase.SEED_UOM_UNIT, true, null)
            .blockingGet()
        val productId = product.getString("productId")
        val fetchedProduct = productRepository.getProduct(productId, false).blockingGet()
        assertEquals(JsonObject(), fetchedProduct.getJsonObject("metadata"))

        val variant = variantRepository
            .createProductVariant(productId, "NVJ-$suffix", "Null Variant JSON $suffix", true, null)
            .blockingGet()
        val fetchedVariant = variantRepository.getProductVariant(productId, variant.getString("variantId")).blockingGet()
        assertEquals(JsonObject(), fetchedVariant.getJsonObject("attributes"))

        val location = locationRepository
            .createLocation("NL-$suffix", "Null Location JSON $suffix", "WAREHOUSE", true, null)
            .blockingGet()
        val fetchedLocation = locationRepository.getLocation(location.getString("locationId")).blockingGet()
        assertEquals(JsonObject(), fetchedLocation.getJsonObject("address"))

        variantRepository.deleteProductVariant(productId, variant.getString("variantId")).blockingGet()
        productRepository.deleteProduct(productId).blockingGet()
        locationRepository.deleteLocation(location.getString("locationId")).blockingGet()
    }

    @Test
    fun listQueriesApplyFiltersFallbackSortAndPagination() {
        val suffix = suffix()
        val productIds = mutableListOf<String>()
        val variantIds = mutableListOf<Pair<String, String>>()
        val locationIds = mutableListOf<String>()

        try {
            val productA = productRepository
                .createProduct("LQP-$suffix-A", "List Product A $suffix", "STOCK", TestDatabase.SEED_UOM_UNIT, true, JsonObject())
                .blockingGet()
            val productB = productRepository
                .createProduct("LQP-$suffix-B", "List Product B $suffix", "STOCK", TestDatabase.SEED_UOM_UNIT, true, JsonObject())
                .blockingGet()
            productIds += productA.getString("productId")
            productIds += productB.getString("productId")

            val variantA = variantRepository
                .createProductVariant(productA.getString("productId"), "LQV-$suffix-A", "List Variant A $suffix", true, JsonObject())
                .blockingGet()
            val variantB = variantRepository
                .createProductVariant(productA.getString("productId"), "LQV-$suffix-B", "List Variant B $suffix", true, JsonObject())
                .blockingGet()
            variantIds += productA.getString("productId") to variantA.getString("variantId")
            variantIds += productA.getString("productId") to variantB.getString("variantId")

            val activeLocation = locationRepository
                .createLocation("LQL-$suffix-A", "List Location A $suffix", "WAREHOUSE", true, JsonObject())
                .blockingGet()
            val inactiveLocation = locationRepository
                .createLocation("LQL-$suffix-B", "List Location B $suffix", "WAREHOUSE", false, JsonObject())
                .blockingGet()
            locationIds += activeLocation.getString("locationId")
            locationIds += inactiveLocation.getString("locationId")

            val productsPage = productRepository
                .listProducts(0, 1, "sku,desc", "LQP-$suffix", "STOCK", true)
                .blockingGet()
            assertPagination(productsPage, page = 0, size = 1, totalElements = 2, totalPages = 2)
            assertEquals(1, fieldValues(productsPage, "sku").size)

            val productsWithFallbackSort = productRepository
                .listProducts(0, 10, "unknown,sideways", "LQP-$suffix", "STOCK", true)
                .blockingGet()
            assertEquals(listOf("LQP-$suffix-A", "LQP-$suffix-B"), fieldValues(productsWithFallbackSort, "sku").sorted())

            val variantsPage = variantRepository
                .listProductVariants(productA.getString("productId"), 0, 1, "sku,desc", true)
                .blockingGet()
            assertPagination(variantsPage, page = 0, size = 1, totalElements = 2, totalPages = 2)

            val activeLocations = locationRepository
                .listLocations(0, 10, "unknown,sideways", "LQL-$suffix", null, "WAREHOUSE", true)
                .blockingGet()
            assertEquals(listOf("LQL-$suffix-A"), fieldValues(activeLocations, "code"))

            val allLocations = locationRepository
                .listLocations(0, 10, "code,asc", "LQL-$suffix", null, "WAREHOUSE", false)
                .blockingGet()
            assertEquals(listOf("LQL-$suffix-A", "LQL-$suffix-B"), fieldValues(allLocations, "code").sorted())
        } finally {
            variantIds.forEach { (productId, variantId) -> deleteProductVariantIfPresent(productId, variantId) }
            productIds.forEach { productId -> deleteProductIfPresent(productId) }
            locationIds.forEach { locationId -> deleteLocationIfPresent(locationId) }
        }
    }

    @Test
    fun baseUnitChangeIsRefusedWhileUomIsReferencedByBomOrWorkOrder() {
        requireDisposableDatabaseName()
        val suffix = suffix()
        val actor = "w9-actor-$suffix"
        val org = "w9-org-$suffix"
        val bomRepository = ManufacturingBomRepository(pool)

        // Finished product of a bill of material.
        val finishedUom = createUom("F", suffix, "W9 Finished")
        val finishedProduct = createStockProduct("W9F-$suffix", finishedUom, "W9 Finished Product $suffix")
        bomRepository.createBillOfMaterial(finishedProduct, 1, "w9-finished-$suffix", actor, org).blockingGet()
        assertBaseUnitRefused(finishedUom, "W9 Finished $suffix", "KG", "W9 Finished $suffix", null)
        // Name-only changes on the same referenced UOM are not guarded.
        val renamed = uomRepository.updateUnitOfMeasure(finishedUom, "W9 Finished Renamed $suffix", null).blockingGet()
        assertEquals("W9 Finished Renamed $suffix", renamed.getString("name"))
        assertEquals(null, renamed.getString("baseUnit"))

        // Component line of a bill of material.
        val componentUom = createUom("C", suffix, "W9 Component")
        val componentProduct = createStockProduct("W9C-$suffix", componentUom, "W9 Component Product $suffix")
        val parentProduct = createStockProduct("W9P-$suffix", TestDatabase.SEED_UOM_UNIT, "W9 Parent Product $suffix")
        val parentBomId = bomRepository.createBillOfMaterial(parentProduct, 1, "w9-parent-$suffix", actor, org)
            .blockingGet()
            .getString("bomId")
        bomRepository.addBillOfMaterialLine(parentBomId, componentProduct, "1.000", "0.00", 1, "w9-line-$suffix", actor, org)
            .blockingGet()
        assertBaseUnitRefused(componentUom, "W9 Component $suffix", "KG", "W9 Component $suffix", null)

        // Product of a work order.
        val workOrderUom = createUom("W", suffix, "W9 Work Order")
        val workOrderProduct = createStockProduct("W9W-$suffix", workOrderUom, "W9 Work Order Product $suffix")
        val workOrderBomId = bomRepository.createBillOfMaterial(workOrderProduct, 1, "w9-wo-bom-$suffix", actor, org)
            .blockingGet()
            .getString("bomId")
        insertWorkOrder(UUID.randomUUID().toString(), "WO-W9-$suffix", workOrderProduct, workOrderBomId, firstLocationId())
        assertBaseUnitRefused(workOrderUom, "W9 Work Order $suffix", "KG", "W9 Work Order $suffix", null)
    }

    @Test
    fun baseUnitChangeIsAllowedWithoutBomOrWorkOrderReference() {
        requireDisposableDatabaseName()
        val suffix = suffix()

        // A UOM with no product is unreferenced.
        val freeUom = createUom("U", suffix, "W9 Free")
        val updated = uomRepository.updateUnitOfMeasure(freeUom, "W9 Free Renamed $suffix", "KG").blockingGet()
        assertEquals("KG", updated.getString("baseUnit"))
        assertEquals("KG", uomRepository.getUnitOfMeasure(freeUom).blockingGet().getString("baseUnit"))

        // A product that is in no bill of material or work order does not block the change.
        val productOnlyUom = createUom("P", suffix, "W9 Product Only")
        createStockProduct("W9PO-$suffix", productOnlyUom, "W9 Product Only Product $suffix")
        val changed = uomRepository.updateUnitOfMeasure(productOnlyUom, "W9 Product Only $suffix", "L").blockingGet()
        assertEquals("L", changed.getString("baseUnit"))
        val sameBaseUnit = uomRepository.updateUnitOfMeasure(productOnlyUom, "W9 Product Only Again $suffix", "L").blockingGet()
        assertEquals("W9 Product Only Again $suffix", sameBaseUnit.getString("name"))

        // A missing UOM is still reported as not found, not as a guard decision.
        assertStatusError(404) {
            uomRepository.updateUnitOfMeasure(UUID.randomUUID().toString(), "Missing $suffix", "KG").blockingGet()
        }
    }

    private fun requireDisposableDatabaseName(): String {
        val name = ManufacturingWorkOrderReadFixtures.disposableDatabaseName()
        assumeTrue(
            name != null,
            "W-9 guard fixtures write bill-of-material and work-order rows; they run only against a confirmed disposable database"
        )
        ManufacturingWorkOrderReadFixtures.assertCurrentDatabase(pool, requireNotNull(name))
        return requireNotNull(name)
    }

    private fun createUom(kind: String, suffix: String, label: String): String =
        uomRepository.createUnitOfMeasure("$kind$suffix", "$label $suffix", null).blockingGet().getString("uomId")

    private fun createStockProduct(sku: String, uomId: String, name: String): String =
        productRepository.createProduct(sku, name, "STOCK", uomId, true, JsonObject()).blockingGet().getString("productId")

    private fun firstLocationId(): String =
        pool.preparedQuery("SELECT location_id FROM location ORDER BY location_id LIMIT 1")
            .rxExecute()
            .blockingGet()
            .first()
            .getString("location_id")

    private fun insertWorkOrder(workOrderId: String, workOrderNumber: String, productId: String, bomId: String, locationId: String) {
        pool.preparedQuery(
            "INSERT INTO work_order (work_order_id, work_order_number, product_id, bom_id, location_id, planned_quantity, status, " +
                "planned_start, planned_end) VALUES ($1, $2, $3, $4, $5, $6::numeric, 'PLANNED'::work_order_status, NOW(), NOW() + INTERVAL '1 day')"
        ).rxExecute(
            Tuple.from(listOf(workOrderId, workOrderNumber, productId, bomId, locationId, BigDecimal("1.000")))
        ).blockingGet()
    }

    // The service wraps the refusal in a RuntimeException from blockingGet, so match the cause chain, then check the
    // UOM is unchanged.
    private fun assertBaseUnitRefused(
        uomId: String,
        name: String,
        baseUnit: String?,
        expectedName: String,
        expectedBaseUnit: String?
    ) {
        val error = assertFailsWith<Throwable> { uomRepository.updateUnitOfMeasure(uomId, name, baseUnit).blockingGet() }
        val messages = generateSequence(error) { it.cause }.mapNotNull { it.message }.toList()
        assertTrue(messages.any { it.contains("referenced") }, "Expected a referenced refusal but was: $messages")
        val after = uomRepository.getUnitOfMeasure(uomId).blockingGet()
        assertEquals(expectedName, after.getString("name"))
        assertEquals(expectedBaseUnit, after.getString("baseUnit"))
    }

    private fun assertPagination(response: JsonObject, page: Int, size: Int, totalElements: Int, totalPages: Int) {
        val pagination = response.getJsonObject("pagination")
        assertEquals(page, pagination.getInteger("page"))
        assertEquals(size, pagination.getInteger("size"))
        assertEquals(totalElements, pagination.getInteger("totalElements"))
        assertEquals(totalPages, pagination.getInteger("totalPages"))
    }

    private fun fieldValues(response: JsonObject, fieldName: String): List<String> {
        return response.getJsonArray("data")
            .filterIsInstance<JsonObject>()
            .map { it.getString(fieldName) }
    }

    private fun deleteProductVariantIfPresent(productId: String, variantId: String) {
        try {
            variantRepository.deleteProductVariant(productId, variantId).blockingGet()
        } catch (_: Throwable) {
        }
    }

    private fun deleteProductIfPresent(productId: String) {
        try {
            productRepository.deleteProduct(productId).blockingGet()
        } catch (_: Throwable) {
        }
    }

    private fun deleteLocationIfPresent(locationId: String) {
        try {
            locationRepository.deleteLocation(locationId).blockingGet()
        } catch (_: Throwable) {
        }
    }

    private fun assertStatusError(status: Int, action: () -> Unit) {
        try {
            action()
            fail("Expected status $status error")
        } catch (error: Throwable) {
            val expected = ErrorCodes.fromStatus(status)
            val message = generateSequence(error) { it.cause }
                .mapNotNull { it.message }
                .joinToString(" | ")
            assertTrue(message.contains(expected), "Expected error message to contain $expected but was: $message")
        }
    }

    private fun suffix(): String = UUID.randomUUID().toString().replace("-", "").take(8).uppercase()
}
