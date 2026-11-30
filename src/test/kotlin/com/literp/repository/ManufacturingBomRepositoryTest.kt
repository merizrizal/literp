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
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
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

    @Test
    fun createPersistsDraftWithActorAndCreatedEvent() {
        assumeTrue(disposableChunk4Database(), CHUNK4_SKIP_REASON)
        val suffix = suffix()
        val product = createProduct("CH4-C-$suffix")
        val actor = "repo-actor-$suffix"
        try {
            val created = createDraft(product, 1, actor, "repo-org-$suffix", "create-$suffix")
            val bomId = created.getString("bomId")

            assertEquals("DRAFT", created.getString("status"))
            assertEquals(0, created.getJsonArray("lines").size())
            assertEquals(actor, scalar("SELECT created_by AS value FROM bill_of_material WHERE bom_id = $1", bomId))
            assertEquals(actor, scalar("SELECT updated_by AS value FROM bill_of_material WHERE bom_id = $1", bomId))
            assertEquals(1L, eventCount(bomId, "CREATED"))
            assertEquals(0, repository.getBillOfMaterial(bomId).blockingGet().getJsonArray("lines").size())
        } finally {
            deleteProduct(product)
        }
    }

    @Test
    fun createSameKeySamePayloadReplaysStoredResponse() {
        assumeTrue(disposableChunk4Database(), CHUNK4_SKIP_REASON)
        val suffix = suffix()
        val product = createProduct("CH4-R-$suffix")
        val org = "repo-org-$suffix"
        val actor = "repo-actor-$suffix"
        val key = "replay-$suffix"
        try {
            val first = createDraft(product, 1, actor, org, key)
            val second = repository.createBillOfMaterial(product, 1, key, actor, org).blockingGet()

            assertEquals(first, second)
            assertEquals(1L, ledgerCount(org, actor, key))
            assertEquals(1L, bomCount(product, 1))
        } finally {
            deleteProduct(product)
        }
    }

    @Test
    fun createSameKeyChangedPayloadConflictsWithoutTouchingStoredResponse() {
        assumeTrue(disposableChunk4Database(), CHUNK4_SKIP_REASON)
        val suffix = suffix()
        val product = createProduct("CH4-X-$suffix")
        val org = "repo-org-$suffix"
        val actor = "repo-actor-$suffix"
        val key = "changed-$suffix"
        try {
            val first = createDraft(product, 1, actor, org, key)
            val error = assertFailsWith<ManufacturingBomConflict> {
                repository.createBillOfMaterial(product, 2, key, actor, org).blockingGet()
            }

            assertEquals("Idempotency key conflict", error.message)
            assertEquals(1L, ledgerCount(org, actor, key))
            assertEquals(0L, bomCount(product, 2))
            assertEquals(first, repository.createBillOfMaterial(product, 1, key, actor, org).blockingGet())
        } finally {
            deleteProduct(product)
        }
    }

    @Test
    fun createSameKeyChangedProductConflictsWithoutSecondDraft() {
        assumeTrue(disposableChunk4Database(), CHUNK4_SKIP_REASON)
        val suffix = suffix()
        val productA = createProduct("CH4-PA-$suffix")
        val productB = createProduct("CH4-PB-$suffix")
        val org = "repo-org-$suffix"
        val actor = "repo-actor-$suffix"
        val key = "changed-product-$suffix"
        try {
            val first = createDraft(productA, 1, actor, org, key)
            val error = assertFailsWith<ManufacturingBomConflict> {
                repository.createBillOfMaterial(productB, 1, key, actor, org).blockingGet()
            }

            assertEquals("Idempotency key conflict", error.message)
            assertEquals(0L, bomCount(productB, 1))
            assertEquals(1L, ledgerCount(org, actor, key))
            assertEquals(first, repository.createBillOfMaterial(productA, 1, key, actor, org).blockingGet())
        } finally {
            deleteProduct(productA)
            deleteProduct(productB)
        }
    }

    @Test
    fun concurrentCreateSameKeyProducesOneBom() {
        assumeTrue(disposableChunk4Database(), CHUNK4_SKIP_REASON)
        val suffix = suffix()
        val product = createProduct("CH4-K-$suffix")
        val org = "repo-org-$suffix"
        val actor = "repo-actor-$suffix"
        val key = "concurrent-$suffix"
        try {
            val first = CompletableFuture.supplyAsync { attemptCreate(product, 1, key, actor, org) }
            val second = CompletableFuture.supplyAsync { attemptCreate(product, 1, key, actor, org) }
            val responses = listOf(first.get(), second.get()).map { it.getOrThrow() }

            assertEquals(1, responses.map { it.getString("bomId") }.toSet().size)
            assertEquals(1L, ledgerCount(org, actor, key))
            assertEquals(1L, bomCount(product, 1))
        } finally {
            deleteProduct(product)
        }
    }

    @Test
    fun concurrentCreateDifferentKeysSameVersionProducesOneBom() {
        assumeTrue(disposableChunk4Database(), CHUNK4_SKIP_REASON)
        val suffix = suffix()
        val product = createProduct("CH4-D-$suffix")
        val org = "repo-org-$suffix"
        val actor = "repo-actor-$suffix"
        val keyA = "race-a-$suffix"
        val keyB = "race-b-$suffix"
        try {
            val first = CompletableFuture.supplyAsync { attemptCreate(product, 1, keyA, actor, org) }
            val second = CompletableFuture.supplyAsync { attemptCreate(product, 1, keyB, actor, org) }
            val outcomes = listOf(first.get(), second.get())

            assertEquals(1, outcomes.count { it.isSuccess })
            val failure = assertIs<ManufacturingBomConflict>(outcomes.single { it.isFailure }.exceptionOrNull())
            assertEquals("Bill of material version already exists for this product", failure.message)
            val failedKey = if (outcomes[0].isFailure) keyA else keyB
            assertEquals(0L, ledgerCount(org, actor, failedKey))
            assertEquals(1L, bomCount(product, 1))
        } finally {
            deleteProduct(product)
        }
    }

    @Test
    fun createRejectsMissingServiceAndInactiveProductsWithoutLedgerRows() {
        assumeTrue(disposableChunk4Database(), CHUNK4_SKIP_REASON)
        val suffix = suffix()
        val org = "repo-org-$suffix"
        val actor = "repo-actor-$suffix"
        val serviceProduct = createProductOfType("CH4-S-$suffix", "SERVICE")
        val inactiveProduct = createProduct("CH4-I-$suffix")
        deleteProduct(inactiveProduct)
        val serviceKey = "service-$suffix"
        val inactiveKey = "inactive-$suffix"
        try {
            assertFailsWith<ManufacturingBomNotFound> {
                repository.createBillOfMaterial(UUID.randomUUID().toString(), 1, "missing-$suffix", actor, org).blockingGet()
            }
            assertFailsWith<ManufacturingBomConflict> {
                repository.createBillOfMaterial(serviceProduct, 1, serviceKey, actor, org).blockingGet()
            }
            assertFailsWith<ManufacturingBomConflict> {
                repository.createBillOfMaterial(inactiveProduct, 1, inactiveKey, actor, org).blockingGet()
            }

            assertEquals(0L, bomCount(serviceProduct, 1))
            assertEquals(0L, bomCount(inactiveProduct, 1))
            assertEquals(0L, ledgerCount(org, actor, serviceKey))
            assertEquals(0L, ledgerCount(org, actor, inactiveKey))
        } finally {
            deleteProduct(serviceProduct)
        }
    }

    @Test
    fun updateDraftChangesIdentityAndWritesUpdatedEvent() {
        assumeTrue(disposableChunk4Database(), CHUNK4_SKIP_REASON)
        val suffix = suffix()
        val productA = createProduct("CH4-UA-$suffix")
        val productB = createProduct("CH4-UB-$suffix")
        val org = "repo-org-$suffix"
        val editor = "repo-editor-$suffix"
        try {
            val bomId = createDraft(productA, 1, "repo-creator-$suffix", org, "update-$suffix").getString("bomId")

            val updated = repository.updateBillOfMaterial(bomId, productB, 2, editor, org).blockingGet()

            assertEquals(productB, updated.getString("productId"))
            assertEquals(2, updated.getInteger("bomVersion"))
            assertEquals("DRAFT", updated.getString("status"))
            assertEquals(1L, eventCount(bomId, "UPDATED"))
            assertEquals(editor, scalar("SELECT updated_by AS value FROM bill_of_material WHERE bom_id = $1", bomId))
            assertEquals("repo-creator-$suffix", scalar("SELECT created_by AS value FROM bill_of_material WHERE bom_id = $1", bomId))
        } finally {
            deleteProduct(productA)
            deleteProduct(productB)
        }
    }

    @Test
    fun updateUnchangedIdentityWritesNothing() {
        assumeTrue(disposableChunk4Database(), CHUNK4_SKIP_REASON)
        val suffix = suffix()
        val product = createProduct("CH4-N-$suffix")
        val actor = "repo-actor-$suffix"
        try {
            val bomId = createDraft(product, 1, actor, "repo-org-$suffix", "noop-$suffix").getString("bomId")
            val before = repository.getBillOfMaterial(bomId).blockingGet()

            val result = repository.updateBillOfMaterial(bomId, product, 1, "other-$suffix", "repo-org-$suffix").blockingGet()
            val after = repository.getBillOfMaterial(bomId).blockingGet()

            assertEquals(before.getString("updatedAt"), after.getString("updatedAt"))
            assertEquals(before.getString("updatedAt"), result.getString("updatedAt"))
            assertEquals(0L, eventCount(bomId, "UPDATED"))
            assertEquals(actor, scalar("SELECT updated_by AS value FROM bill_of_material WHERE bom_id = $1", bomId))
        } finally {
            deleteProduct(product)
        }
    }

    @Test
    fun updateRejectsActiveSeedBomWithoutAddingEvents() {
        assumeTrue(disposableChunk4Database(), CHUNK4_SKIP_REASON)
        val suffix = suffix()
        val eventsBefore = eventCountForBom(SEED_BOM_ID)

        val error = assertFailsWith<ManufacturingBomConflict> {
            repository.updateBillOfMaterial(SEED_BOM_ID, SEED_PRODUCT_ID, 9, "repo-actor-$suffix", "repo-org-$suffix").blockingGet()
        }

        assertEquals("Bill of material is not in DRAFT state", error.message)
        assertEquals(eventsBefore, eventCountForBom(SEED_BOM_ID))
        val seed = repository.getBillOfMaterial(SEED_BOM_ID).blockingGet()
        assertEquals("ACTIVE", seed.getString("status"))
        assertEquals(1, seed.getInteger("bomVersion"))
    }

    @Test
    fun updateRejectsReferencedDraft() {
        assumeTrue(disposableChunk4Database(), CHUNK4_SKIP_REASON)
        val suffix = suffix()
        val product = createProduct("CH4-W-$suffix")
        val actor = "repo-actor-$suffix"
        val org = "repo-org-$suffix"
        val bomId = createDraft(product, 1, actor, org, "referenced-$suffix").getString("bomId")
        val workOrderId = UUID.randomUUID().toString()
        insertWorkOrder(workOrderId, "WO-CH4-$suffix", product, bomId, firstLocationId())
        try {
            val error = assertFailsWith<ManufacturingBomConflict> {
                repository.updateBillOfMaterial(bomId, product, 2, actor, org).blockingGet()
            }

            assertEquals("Bill of material is referenced by a work order", error.message)
            assertEquals(1, repository.getBillOfMaterial(bomId).blockingGet().getInteger("bomVersion"))
        } finally {
            pool.preparedQuery("DELETE FROM work_order WHERE work_order_id = $1").rxExecute(Tuple.of(workOrderId)).blockingGet()
            deleteProduct(product)
        }
    }

    @Test
    fun updateRejectsSelfReference() {
        assumeTrue(disposableChunk4Database(), CHUNK4_SKIP_REASON)
        val suffix = suffix()
        val productA = createProduct("CH4-SA-$suffix")
        val productB = createProduct("CH4-SB-$suffix")
        val actor = "repo-actor-$suffix"
        val org = "repo-org-$suffix"
        try {
            val bomId = createDraft(productA, 1, actor, org, "self-$suffix").getString("bomId")
            insertBomLine(bomId, productB, "CH4-COMPONENT-$suffix", "1.000", "0.00", 1)

            val error = assertFailsWith<ManufacturingBomConflict> {
                repository.updateBillOfMaterial(bomId, productB, 2, actor, org).blockingGet()
            }

            assertEquals("Finished product cannot be a component of its own bill of material", error.message)
            val unchanged = repository.getBillOfMaterial(bomId).blockingGet()
            assertEquals(productA, unchanged.getString("productId"))
            assertEquals(1, unchanged.getInteger("bomVersion"))
        } finally {
            deleteProduct(productA)
            deleteProduct(productB)
        }
    }

    @Test
    fun updateConflictRollsBackIdentity() {
        assumeTrue(disposableChunk4Database(), CHUNK4_SKIP_REASON)
        val suffix = suffix()
        val product = createProduct("CH4-V-$suffix")
        val actor = "repo-actor-$suffix"
        val org = "repo-org-$suffix"
        try {
            createDraft(product, 1, actor, org, "version-one-$suffix")
            val bomId = createDraft(product, 2, actor, org, "version-two-$suffix").getString("bomId")

            val error = assertFailsWith<ManufacturingBomConflict> {
                repository.updateBillOfMaterial(bomId, product, 1, actor, org).blockingGet()
            }

            assertEquals("Bill of material version already exists for this product", error.message)
            assertEquals(2, repository.getBillOfMaterial(bomId).blockingGet().getInteger("bomVersion"))
            assertEquals(0L, eventCount(bomId, "UPDATED"))
        } finally {
            deleteProduct(product)
        }
    }

    @Test
    fun addLinePersistsServerSkuExactNumericsAndLineEvent() {
        assumeTrue(disposableChunk5Database(), CHUNK5_SKIP_REASON)
        val suffix = suffix()
        val product = createProduct("CH5-L1-$suffix")
        val component = createProduct("CH5-L1C-$suffix")
        val actor = "repo-actor-$suffix"
        val org = "repo-org-$suffix"
        try {
            val bomId = createDraft(product, 1, actor, org, "l1-draft-$suffix").getString("bomId")

            val line = addLine(bomId, component, "1.5", "2.5", 1, "l1-line-$suffix", actor, org)
            val bomLineId = line.getString("bomLineId")

            assertEquals(component, line.getString("componentProductId"))
            assertEquals("CH5-L1C-$suffix", line.getString("componentSku"))
            assertEquals(1, line.getInteger("sequence"))
            assertEquals("CH5-L1C-$suffix", scalar("SELECT component_sku AS value FROM bom_line WHERE bom_line_id = $1", bomLineId))
            assertEquals("1.500", scalar("SELECT quantity_per_unit::text AS value FROM bom_line WHERE bom_line_id = $1", bomLineId))
            assertEquals("2.50", scalar("SELECT scrap_percentage::text AS value FROM bom_line WHERE bom_line_id = $1", bomLineId))
            assertEquals(1L, eventCount(bomId, "LINE_ADDED"))
            assertEquals(actor, scalar("SELECT updated_by AS value FROM bill_of_material WHERE bom_id = $1", bomId))
        } finally {
            deleteProduct(product)
            deleteProduct(component)
        }
    }

    @Test
    fun addSameKeySamePayloadReplaysStoredLine() {
        assumeTrue(disposableChunk5Database(), CHUNK5_SKIP_REASON)
        val suffix = suffix()
        val product = createProduct("CH5-L2-$suffix")
        val component = createProduct("CH5-L2C-$suffix")
        val actor = "repo-actor-$suffix"
        val org = "repo-org-$suffix"
        val key = "l2-replay-$suffix"
        try {
            val bomId = createDraft(product, 1, actor, org, "l2-draft-$suffix").getString("bomId")

            val first = addLine(bomId, component, "1.5", "2.5", 1, key, actor, org)
            val second = addLine(bomId, component, "1.5", "2.5", 1, key, actor, org)

            assertEquals(first.getString("bomLineId"), second.getString("bomLineId"))
            assertEquals(first.getString("componentSku"), second.getString("componentSku"))
            assertEquals(1, second.getInteger("sequence"))
            assertEquals(0, decimal(first, "quantityPerUnit").compareTo(decimal(second, "quantityPerUnit")))
            assertEquals(0, decimal(first, "scrapPercentage").compareTo(decimal(second, "scrapPercentage")))
            assertEquals(1L, ledgerCountFor(ADD_LINE_OPERATION, ADD_LINE_TARGET, org, actor, key))
            assertEquals(1L, eventCount(bomId, "LINE_ADDED"))
            assertEquals(1L, lineCount(bomId))
        } finally {
            deleteProduct(product)
            deleteProduct(component)
        }
    }

    @Test
    fun addSameKeyChangedBomConflictsWithoutSecondLine() {
        assumeTrue(disposableChunk5Database(), CHUNK5_SKIP_REASON)
        val suffix = suffix()
        val productA = createProduct("CH5-L3A-$suffix")
        val productB = createProduct("CH5-L3B-$suffix")
        val component = createProduct("CH5-L3C-$suffix")
        val actor = "repo-actor-$suffix"
        val org = "repo-org-$suffix"
        val key = "l3-changed-bom-$suffix"
        try {
            val bomA = createDraft(productA, 1, actor, org, "l3-a-$suffix").getString("bomId")
            val bomB = createDraft(productB, 1, actor, org, "l3-b-$suffix").getString("bomId")
            addLine(bomA, component, "1.5", "2.5", 1, key, actor, org)

            val error = assertFailsWith<ManufacturingBomConflict> {
                addLine(bomB, component, "1.5", "2.5", 1, key, actor, org)
            }

            assertEquals("Idempotency key conflict", error.message)
            assertEquals(1L, lineCount(bomA))
            assertEquals(0L, lineCount(bomB))
            assertEquals(1L, ledgerCountFor(ADD_LINE_OPERATION, ADD_LINE_TARGET, org, actor, key))
        } finally {
            deleteProduct(productA)
            deleteProduct(productB)
            deleteProduct(component)
        }
    }

    @Test
    fun addSameKeyChangedComponentConflicts() {
        assumeTrue(disposableChunk5Database(), CHUNK5_SKIP_REASON)
        val suffix = suffix()
        val product = createProduct("CH5-L4-$suffix")
        val componentA = createProduct("CH5-L4A-$suffix")
        val componentB = createProduct("CH5-L4B-$suffix")
        val actor = "repo-actor-$suffix"
        val org = "repo-org-$suffix"
        val key = "l4-changed-component-$suffix"
        try {
            val bomId = createDraft(product, 1, actor, org, "l4-draft-$suffix").getString("bomId")
            addLine(bomId, componentA, "1.5", "2.5", 1, key, actor, org)

            val error = assertFailsWith<ManufacturingBomConflict> {
                addLine(bomId, componentB, "1.5", "2.5", 1, key, actor, org)
            }

            assertEquals("Idempotency key conflict", error.message)
            assertEquals(1L, lineCount(bomId))
            assertEquals(1L, ledgerCountFor(ADD_LINE_OPERATION, ADD_LINE_TARGET, org, actor, key))
        } finally {
            deleteProduct(product)
            deleteProduct(componentA)
            deleteProduct(componentB)
        }
    }

    @Test
    fun addRejectsDuplicateComponentAndSequence() {
        assumeTrue(disposableChunk5Database(), CHUNK5_SKIP_REASON)
        val suffix = suffix()
        val product = createProduct("CH5-L5-$suffix")
        val component = createProduct("CH5-L5C-$suffix")
        val otherComponent = createProduct("CH5-L5O-$suffix")
        val actor = "repo-actor-$suffix"
        val org = "repo-org-$suffix"
        try {
            val bomId = createDraft(product, 1, actor, org, "l5-draft-$suffix").getString("bomId")
            addLine(bomId, component, "1.5", "2.5", 1, "l5-first-$suffix", actor, org)

            val duplicateComponent = assertFailsWith<ManufacturingBomConflict> {
                addLine(bomId, component, "1.0", "0", 2, "l5-dup-component-$suffix", actor, org)
            }
            assertEquals("Component already exists in this bill of material", duplicateComponent.message)

            val duplicateSequence = assertFailsWith<ManufacturingBomConflict> {
                addLine(bomId, otherComponent, "1.0", "0", 1, "l5-dup-sequence-$suffix", actor, org)
            }
            assertEquals("Line sequence already exists in this bill of material", duplicateSequence.message)

            assertEquals(1L, lineCount(bomId))
            assertEquals(0L, ledgerCountFor(ADD_LINE_OPERATION, ADD_LINE_TARGET, org, actor, "l5-dup-component-$suffix"))
            assertEquals(0L, ledgerCountFor(ADD_LINE_OPERATION, ADD_LINE_TARGET, org, actor, "l5-dup-sequence-$suffix"))
        } finally {
            deleteProduct(product)
            deleteProduct(component)
            deleteProduct(otherComponent)
        }
    }

    @Test
    fun addRejectsMissingServiceInactiveAndSelfComponents() {
        assumeTrue(disposableChunk5Database(), CHUNK5_SKIP_REASON)
        val suffix = suffix()
        val product = createProduct("CH5-L6-$suffix")
        val serviceComponent = createProductOfType("CH5-L6S-$suffix", "SERVICE")
        val inactiveComponent = createProduct("CH5-L6I-$suffix")
        deleteProduct(inactiveComponent)
        val actor = "repo-actor-$suffix"
        val org = "repo-org-$suffix"
        try {
            val bomId = createDraft(product, 1, actor, org, "l6-draft-$suffix").getString("bomId")

            val missing = assertFailsWith<ManufacturingBomNotFound> {
                addLine(bomId, UUID.randomUUID().toString(), "1.0", "0", 1, "l6-missing-$suffix", actor, org)
            }
            assertEquals("Component product not found", missing.message)

            val service = assertFailsWith<ManufacturingBomConflict> {
                addLine(bomId, serviceComponent, "1.0", "0", 1, "l6-service-$suffix", actor, org)
            }
            assertEquals("Component product must be an active STOCK product", service.message)

            val inactive = assertFailsWith<ManufacturingBomConflict> {
                addLine(bomId, inactiveComponent, "1.0", "0", 1, "l6-inactive-$suffix", actor, org)
            }
            assertEquals("Component product must be an active STOCK product", inactive.message)

            val self = assertFailsWith<ManufacturingBomConflict> {
                addLine(bomId, product, "1.0", "0", 1, "l6-self-$suffix", actor, org)
            }
            assertEquals("Finished product cannot be a component of its own bill of material", self.message)

            listOf("l6-missing", "l6-service", "l6-inactive", "l6-self").forEach { prefix ->
                assertEquals(0L, ledgerCountFor(ADD_LINE_OPERATION, ADD_LINE_TARGET, org, actor, "$prefix-$suffix"))
            }
            assertEquals(0L, lineCount(bomId))
        } finally {
            deleteProduct(product)
            deleteProduct(serviceComponent)
        }
    }

    @Test
    fun addRejectsActiveSeedAndReferencedDraft() {
        assumeTrue(disposableChunk5Database(), CHUNK5_SKIP_REASON)
        val suffix = suffix()
        val component = createProduct("CH5-L7C-$suffix")
        val actor = "repo-actor-$suffix"
        val org = "repo-org-$suffix"

        val seedError = assertFailsWith<ManufacturingBomConflict> {
            addLine(SEED_BOM_ID, component, "1.0", "0", 9, "l7-seed-$suffix", actor, org)
        }
        assertEquals("Bill of material is not in DRAFT state", seedError.message)
        assertEquals(4L, lineCount(SEED_BOM_ID))
        assertEquals(0L, ledgerCountFor(ADD_LINE_OPERATION, ADD_LINE_TARGET, org, actor, "l7-seed-$suffix"))

        val product = createProduct("CH5-L7P-$suffix")
        val bomId = createDraft(product, 1, actor, org, "l7-draft-$suffix").getString("bomId")
        val workOrderId = UUID.randomUUID().toString()
        insertWorkOrder(workOrderId, "WO-CH5-L7-$suffix", product, bomId, firstLocationId())
        try {
            val referencedError = assertFailsWith<ManufacturingBomConflict> {
                addLine(bomId, component, "1.0", "0", 1, "l7-referenced-$suffix", actor, org)
            }
            assertEquals("Bill of material is referenced by a work order", referencedError.message)
            assertEquals(0L, lineCount(bomId))
            assertEquals(0L, ledgerCountFor(ADD_LINE_OPERATION, ADD_LINE_TARGET, org, actor, "l7-referenced-$suffix"))
        } finally {
            deleteWorkOrder(workOrderId)
            deleteProduct(product)
            deleteProduct(component)
        }
    }

    @Test
    fun concurrentAddDifferentKeysSameComponentProducesOneLine() {
        assumeTrue(disposableChunk5Database(), CHUNK5_SKIP_REASON)
        val suffix = suffix()
        val product = createProduct("CH5-L8-$suffix")
        val component = createProduct("CH5-L8C-$suffix")
        val actor = "repo-actor-$suffix"
        val org = "repo-org-$suffix"
        val keyA = "l8-a-$suffix"
        val keyB = "l8-b-$suffix"
        try {
            val bomId = createDraft(product, 1, actor, org, "l8-draft-$suffix").getString("bomId")

            val first = CompletableFuture.supplyAsync { attemptAddLine(bomId, component, "1.0", "0", 1, keyA, actor, org) }
            val second = CompletableFuture.supplyAsync { attemptAddLine(bomId, component, "1.0", "0", 2, keyB, actor, org) }
            val outcomes = listOf(first.get(), second.get())

            assertEquals(1, outcomes.count { it.isSuccess })
            val failure = assertIs<ManufacturingBomConflict>(outcomes.single { it.isFailure }.exceptionOrNull())
            assertEquals("Component already exists in this bill of material", failure.message)
            val failedKey = if (outcomes[0].isFailure) keyA else keyB
            assertEquals(0L, ledgerCountFor(ADD_LINE_OPERATION, ADD_LINE_TARGET, org, actor, failedKey))
            assertEquals(1L, lineCount(bomId))
        } finally {
            deleteProduct(product)
            deleteProduct(component)
        }
    }

    @Test
    fun concurrentAddSameKeyProducesOneLine() {
        assumeTrue(disposableChunk5Database(), CHUNK5_SKIP_REASON)
        val suffix = suffix()
        val product = createProduct("CH5-L9-$suffix")
        val component = createProduct("CH5-L9C-$suffix")
        val actor = "repo-actor-$suffix"
        val org = "repo-org-$suffix"
        val key = "l9-same-key-$suffix"
        try {
            val bomId = createDraft(product, 1, actor, org, "l9-draft-$suffix").getString("bomId")

            val first = CompletableFuture.supplyAsync { attemptAddLine(bomId, component, "1.0", "0", 1, key, actor, org) }
            val second = CompletableFuture.supplyAsync { attemptAddLine(bomId, component, "1.0", "0", 1, key, actor, org) }
            val responses = listOf(first.get(), second.get()).map { it.getOrThrow() }

            assertEquals(1, responses.map { it.getString("bomLineId") }.toSet().size)
            assertEquals(1L, ledgerCountFor(ADD_LINE_OPERATION, ADD_LINE_TARGET, org, actor, key))
            assertEquals(1L, lineCount(bomId))
        } finally {
            deleteProduct(product)
            deleteProduct(component)
        }
    }

    @Test
    fun concurrentAddSameSequenceDifferentComponentsProducesOneLine() {
        assumeTrue(disposableChunk5Database(), CHUNK5_SKIP_REASON)
        val suffix = suffix()
        val product = createProduct("CH5-L10-$suffix")
        val componentA = createProduct("CH5-L10A-$suffix")
        val componentB = createProduct("CH5-L10B-$suffix")
        val actor = "repo-actor-$suffix"
        val org = "repo-org-$suffix"
        try {
            val bomId = createDraft(product, 1, actor, org, "l10-draft-$suffix").getString("bomId")

            val first = CompletableFuture.supplyAsync { attemptAddLine(bomId, componentA, "1.0", "0", 1, "l10-a-$suffix", actor, org) }
            val second = CompletableFuture.supplyAsync { attemptAddLine(bomId, componentB, "1.0", "0", 1, "l10-b-$suffix", actor, org) }
            val outcomes = listOf(first.get(), second.get())

            assertEquals(1, outcomes.count { it.isSuccess })
            val failure = assertIs<ManufacturingBomConflict>(outcomes.single { it.isFailure }.exceptionOrNull())
            assertEquals("Line sequence already exists in this bill of material", failure.message)
            assertEquals(1L, lineCount(bomId))
        } finally {
            deleteProduct(product)
            deleteProduct(componentA)
            deleteProduct(componentB)
        }
    }

    @Test
    fun updateLineChangesQuantityScrapSequenceAndWritesEvent() {
        assumeTrue(disposableChunk5Database(), CHUNK5_SKIP_REASON)
        val suffix = suffix()
        val product = createProduct("CH5-U1-$suffix")
        val component = createProduct("CH5-U1C-$suffix")
        val creator = "repo-creator-$suffix"
        val editor = "repo-editor-$suffix"
        val org = "repo-org-$suffix"
        try {
            val bomId = createDraft(product, 1, creator, org, "u1-draft-$suffix").getString("bomId")
            val bomLineId = addLine(bomId, component, "1.5", "2.5", 1, "u1-line-$suffix", creator, org).getString("bomLineId")

            val updated = repository.updateBillOfMaterialLine(bomId, bomLineId, "2.250", "0", 2, editor, org).blockingGet()

            assertEquals(bomLineId, updated.getString("bomLineId"))
            assertEquals(component, updated.getString("componentProductId"))
            assertEquals("CH5-U1C-$suffix", updated.getString("componentSku"))
            assertEquals(0, decimal(updated, "quantityPerUnit").compareTo(BigDecimal("2.25")))
            assertEquals(0, decimal(updated, "scrapPercentage").compareTo(BigDecimal.ZERO))
            assertEquals(2, updated.getInteger("sequence"))
            assertEquals(1L, eventCount(bomId, "LINE_UPDATED"))
            assertEquals(editor, scalar("SELECT updated_by AS value FROM bill_of_material WHERE bom_id = $1", bomId))
        } finally {
            deleteProduct(product)
            deleteProduct(component)
        }
    }

    @Test
    fun updateUnchangedLineWritesNothing() {
        assumeTrue(disposableChunk5Database(), CHUNK5_SKIP_REASON)
        val suffix = suffix()
        val product = createProduct("CH5-U2-$suffix")
        val component = createProduct("CH5-U2C-$suffix")
        val creator = "repo-creator-$suffix"
        val org = "repo-org-$suffix"
        try {
            val bomId = createDraft(product, 1, creator, org, "u2-draft-$suffix").getString("bomId")
            val line = addLine(bomId, component, "1.5", "2.5", 1, "u2-line-$suffix", creator, org)

            val result = repository.updateBillOfMaterialLine(
                bomId, line.getString("bomLineId"), "1.500", "2.50", 1, "other-$suffix", org
            ).blockingGet()

            assertEquals(line.getString("updatedAt"), result.getString("updatedAt"))
            assertEquals(0L, eventCount(bomId, "LINE_UPDATED"))
            assertEquals(creator, scalar("SELECT updated_by AS value FROM bill_of_material WHERE bom_id = $1", bomId))
        } finally {
            deleteProduct(product)
            deleteProduct(component)
        }
    }

    @Test
    fun updateLineRejectsSequenceCollision() {
        assumeTrue(disposableChunk5Database(), CHUNK5_SKIP_REASON)
        val suffix = suffix()
        val product = createProduct("CH5-U3-$suffix")
        val componentA = createProduct("CH5-U3A-$suffix")
        val componentB = createProduct("CH5-U3B-$suffix")
        val actor = "repo-actor-$suffix"
        val org = "repo-org-$suffix"
        try {
            val bomId = createDraft(product, 1, actor, org, "u3-draft-$suffix").getString("bomId")
            addLine(bomId, componentA, "1.0", "0", 1, "u3-a-$suffix", actor, org)
            val secondLineId = addLine(bomId, componentB, "1.0", "0", 2, "u3-b-$suffix", actor, org).getString("bomLineId")

            val error = assertFailsWith<ManufacturingBomConflict> {
                repository.updateBillOfMaterialLine(bomId, secondLineId, "1.0", "0", 1, actor, org).blockingGet()
            }

            assertEquals("Line sequence already exists in this bill of material", error.message)
            assertEquals("2", scalar("SELECT sequence::text AS value FROM bom_line WHERE bom_line_id = $1", secondLineId))
            assertEquals(0L, eventCount(bomId, "LINE_UPDATED"))
        } finally {
            deleteProduct(product)
            deleteProduct(componentA)
            deleteProduct(componentB)
        }
    }

    @Test
    fun updateLineRejectsSeedAndReferencedBom() {
        assumeTrue(disposableChunk5Database(), CHUNK5_SKIP_REASON)
        val suffix = suffix()
        val actor = "repo-actor-$suffix"
        val org = "repo-org-$suffix"
        val seedLineId = SEED_LINES.first().bomLineId

        val seedError = assertFailsWith<ManufacturingBomConflict> {
            repository.updateBillOfMaterialLine(SEED_BOM_ID, seedLineId, "1.0", "0", 9, actor, org).blockingGet()
        }
        assertEquals("Bill of material is not in DRAFT state", seedError.message)
        assertEquals("0.018", scalar("SELECT quantity_per_unit::text AS value FROM bom_line WHERE bom_line_id = $1", seedLineId))
        assertEquals(0L, eventCount(SEED_BOM_ID, "LINE_UPDATED"))

        val product = createProduct("CH5-U4-$suffix")
        val component = createProduct("CH5-U4C-$suffix")
        val bomId = createDraft(product, 1, actor, org, "u4-draft-$suffix").getString("bomId")
        val bomLineId = addLine(bomId, component, "1.0", "0", 1, "u4-line-$suffix", actor, org).getString("bomLineId")
        val workOrderId = UUID.randomUUID().toString()
        insertWorkOrder(workOrderId, "WO-CH5-U4-$suffix", product, bomId, firstLocationId())
        try {
            val referencedError = assertFailsWith<ManufacturingBomConflict> {
                repository.updateBillOfMaterialLine(bomId, bomLineId, "2.0", "0", 1, actor, org).blockingGet()
            }
            assertEquals("Bill of material is referenced by a work order", referencedError.message)
            assertEquals(0L, eventCount(bomId, "LINE_UPDATED"))
        } finally {
            deleteWorkOrder(workOrderId)
            deleteProduct(product)
            deleteProduct(component)
        }
    }

    @Test
    fun updateLineRechecksComponentStillActiveStock() {
        assumeTrue(disposableChunk5Database(), CHUNK5_SKIP_REASON)
        val suffix = suffix()
        val product = createProduct("CH5-U5-$suffix")
        val component = createProduct("CH5-U5C-$suffix")
        val actor = "repo-actor-$suffix"
        val org = "repo-org-$suffix"
        try {
            val bomId = createDraft(product, 1, actor, org, "u5-draft-$suffix").getString("bomId")
            val bomLineId = addLine(bomId, component, "1.5", "2.5", 1, "u5-line-$suffix", actor, org).getString("bomLineId")
            deleteProduct(component)

            val error = assertFailsWith<ManufacturingBomConflict> {
                repository.updateBillOfMaterialLine(bomId, bomLineId, "3.0", "0", 2, actor, org).blockingGet()
            }

            assertEquals("Component product must be an active STOCK product", error.message)
            assertEquals("1.500", scalar("SELECT quantity_per_unit::text AS value FROM bom_line WHERE bom_line_id = $1", bomLineId))
            assertEquals(0L, eventCount(bomId, "LINE_UPDATED"))
        } finally {
            deleteProduct(product)
        }
    }

    @Test
    fun updateMissingLineIsNotFound() {
        assumeTrue(disposableChunk5Database(), CHUNK5_SKIP_REASON)
        val suffix = suffix()
        val product = createProduct("CH5-U6-$suffix")
        val actor = "repo-actor-$suffix"
        val org = "repo-org-$suffix"
        try {
            val bomId = createDraft(product, 1, actor, org, "u6-draft-$suffix").getString("bomId")

            val error = assertFailsWith<ManufacturingBomNotFound> {
                repository.updateBillOfMaterialLine(bomId, UUID.randomUUID().toString(), "1.0", "0", 1, actor, org).blockingGet()
            }

            assertEquals("Bill of material line not found", error.message)
        } finally {
            deleteProduct(product)
        }
    }

    @Test
    fun removeLineDeletesLineAndAppendsEvent() {
        assumeTrue(disposableChunk5Database(), CHUNK5_SKIP_REASON)
        val suffix = suffix()
        val product = createProduct("CH5-R1-$suffix")
        val component = createProduct("CH5-R1C-$suffix")
        val creator = "repo-creator-$suffix"
        val remover = "repo-remover-$suffix"
        val org = "repo-org-$suffix"
        try {
            val bomId = createDraft(product, 1, creator, org, "r1-draft-$suffix").getString("bomId")
            val bomLineId = addLine(bomId, component, "1.5", "2.5", 1, "r1-line-$suffix", creator, org).getString("bomLineId")

            repository.removeBillOfMaterialLine(bomId, bomLineId, remover, org).blockingGet()

            assertEquals(0L, lineCount(bomId))
            assertEquals(1L, eventCount(bomId, "LINE_REMOVED"))
            assertEquals(remover, scalar("SELECT updated_by AS value FROM bill_of_material WHERE bom_id = $1", bomId))
        } finally {
            deleteProduct(product)
            deleteProduct(component)
        }
    }

    @Test
    fun removeMissingLineIsRepeatableSuccessOnDraft() {
        assumeTrue(disposableChunk5Database(), CHUNK5_SKIP_REASON)
        val suffix = suffix()
        val product = createProduct("CH5-R2-$suffix")
        val component = createProduct("CH5-R2C-$suffix")
        val actor = "repo-actor-$suffix"
        val org = "repo-org-$suffix"
        try {
            val bomId = createDraft(product, 1, actor, org, "r2-draft-$suffix").getString("bomId")
            val bomLineId = addLine(bomId, component, "1.5", "2.5", 1, "r2-line-$suffix", actor, org).getString("bomLineId")

            repository.removeBillOfMaterialLine(bomId, bomLineId, actor, org).blockingGet()
            repository.removeBillOfMaterialLine(bomId, bomLineId, actor, org).blockingGet()
            repository.removeBillOfMaterialLine(bomId, UUID.randomUUID().toString(), actor, org).blockingGet()

            assertEquals(0L, lineCount(bomId))
            assertEquals(1L, eventCount(bomId, "LINE_REMOVED"))
        } finally {
            deleteProduct(product)
            deleteProduct(component)
        }
    }

    @Test
    fun removeRejectsSeedAndReferencedBom() {
        assumeTrue(disposableChunk5Database(), CHUNK5_SKIP_REASON)
        val suffix = suffix()
        val actor = "repo-actor-$suffix"
        val org = "repo-org-$suffix"

        val seedError = assertFailsWith<ManufacturingBomConflict> {
            repository.removeBillOfMaterialLine(SEED_BOM_ID, SEED_LINES.first().bomLineId, actor, org).blockingGet()
        }
        assertEquals("Bill of material is not in DRAFT state", seedError.message)
        assertEquals(4L, lineCount(SEED_BOM_ID))

        val product = createProduct("CH5-R3-$suffix")
        val component = createProduct("CH5-R3C-$suffix")
        val bomId = createDraft(product, 1, actor, org, "r3-draft-$suffix").getString("bomId")
        val bomLineId = addLine(bomId, component, "1.5", "2.5", 1, "r3-line-$suffix", actor, org).getString("bomLineId")
        val workOrderId = UUID.randomUUID().toString()
        insertWorkOrder(workOrderId, "WO-CH5-R3-$suffix", product, bomId, firstLocationId())
        try {
            val referencedError = assertFailsWith<ManufacturingBomConflict> {
                repository.removeBillOfMaterialLine(bomId, bomLineId, actor, org).blockingGet()
            }
            assertEquals("Bill of material is referenced by a work order", referencedError.message)
            assertEquals(1L, lineCount(bomId))
            assertEquals(0L, eventCount(bomId, "LINE_REMOVED"))
        } finally {
            deleteWorkOrder(workOrderId)
            deleteProduct(product)
            deleteProduct(component)
        }
    }

    @Test
    fun graphLockBlocksLineWrites() {
        assumeTrue(disposableChunk5Database(), CHUNK5_SKIP_REASON)
        val suffix = suffix()
        val product = createProduct("CH5-G1-$suffix")
        val component = createProduct("CH5-G1C-$suffix")
        val actor = "repo-actor-$suffix"
        val org = "repo-org-$suffix"
        val bomId = createDraft(product, 1, actor, org, "g1-draft-$suffix").getString("bomId")
        val holder = pool.rxGetConnection().blockingGet()
        val transaction = holder.rxBegin().blockingGet()
        var committed = false
        try {
            holder.preparedQuery(GRAPH_LOCK_SQL).rxExecute(Tuple.tuple()).blockingGet()
            val pending = CompletableFuture.supplyAsync {
                attemptAddLine(bomId, component, "1.0", "0", 1, "g1-line-$suffix", actor, org)
            }
            Thread.sleep(500)
            assertFalse(pending.isDone, "Line write must wait for the graph lock held by another transaction")

            transaction.rxCommit().blockingAwait()
            committed = true
            val outcome = pending.get(30, TimeUnit.SECONDS)

            assertTrue(outcome.isSuccess, "Line write must complete after the graph lock is released")
            assertEquals(1L, lineCount(bomId))
        } finally {
            if (!committed) {
                transaction.rxRollback().blockingAwait()
            }
            holder.close()
            deleteProduct(product)
            deleteProduct(component)
        }
    }

    @Test
    fun headerUpdateWaitsForGraphLock() {
        assumeTrue(disposableChunk5Database(), CHUNK5_SKIP_REASON)
        val suffix = suffix()
        val productA = createProduct("CH5-G2A-$suffix")
        val productB = createProduct("CH5-G2B-$suffix")
        val actor = "repo-actor-$suffix"
        val org = "repo-org-$suffix"
        val bomId = createDraft(productA, 1, actor, org, "g2-draft-$suffix").getString("bomId")
        val holder = pool.rxGetConnection().blockingGet()
        val transaction = holder.rxBegin().blockingGet()
        var committed = false
        try {
            holder.preparedQuery(GRAPH_LOCK_SQL).rxExecute(Tuple.tuple()).blockingGet()
            val pending = CompletableFuture.supplyAsync {
                runCatching { repository.updateBillOfMaterial(bomId, productB, 2, actor, org).blockingGet() }
            }
            Thread.sleep(500)
            assertFalse(pending.isDone, "Header update must wait for the graph lock held by another transaction")

            transaction.rxCommit().blockingAwait()
            committed = true
            val outcome = pending.get(30, TimeUnit.SECONDS)

            assertTrue(outcome.isSuccess, "Header update must complete after the graph lock is released")
            assertEquals(productB, outcome.getOrThrow().getString("productId"))
        } finally {
            if (!committed) {
                transaction.rxRollback().blockingAwait()
            }
            holder.close()
            deleteProduct(productA)
            deleteProduct(productB)
        }
    }

    @Test
    fun numericBoundariesRejectBeforeDatabase() {
        val actor = "repo-actor-validation"
        val org = "repo-org-validation"
        listOf("0", "-1", "1000000000", "1.0001", "abc").forEach { quantity ->
            val error = assertFailsWith<ManufacturingBomValidation> {
                repository.addBillOfMaterialLine(SEED_BOM_ID, SEED_COMPONENT_BEAN, quantity, "0", 1, "v1-quantity-$quantity", actor, org).blockingGet()
            }
            assertEquals(QUANTITY_VALIDATION_MESSAGE, error.message, "quantity $quantity")
        }
        listOf("-0.01", "100.01", "2.001", "x").forEach { scrap ->
            val error = assertFailsWith<ManufacturingBomValidation> {
                repository.addBillOfMaterialLine(SEED_BOM_ID, SEED_COMPONENT_BEAN, "1.0", scrap, 1, "v1-scrap-$scrap", actor, org).blockingGet()
            }
            assertEquals(SCRAP_VALIDATION_MESSAGE, error.message, "scrap $scrap")
        }
        val sequenceError = assertFailsWith<ManufacturingBomValidation> {
            repository.addBillOfMaterialLine(SEED_BOM_ID, SEED_COMPONENT_BEAN, "1.0", "0", 0, "v1-sequence", actor, org).blockingGet()
        }
        assertEquals(SEQUENCE_VALIDATION_MESSAGE, sequenceError.message)
        val updateError = assertFailsWith<ManufacturingBomValidation> {
            repository.updateBillOfMaterialLine(SEED_BOM_ID, SEED_LINES.first().bomLineId, "0", "0", 1, actor, org).blockingGet()
        }
        assertEquals(QUANTITY_VALIDATION_MESSAGE, updateError.message)
    }

    private fun addLine(
        bomId: String,
        componentProductId: String,
        quantity: String,
        scrap: String,
        sequence: Int,
        key: String,
        actor: String,
        org: String
    ): JsonObject = repository.addBillOfMaterialLine(bomId, componentProductId, quantity, scrap, sequence, key, actor, org).blockingGet()

    private fun attemptAddLine(
        bomId: String,
        componentProductId: String,
        quantity: String,
        scrap: String,
        sequence: Int,
        key: String,
        actor: String,
        org: String
    ): Result<JsonObject> = runCatching { addLine(bomId, componentProductId, quantity, scrap, sequence, key, actor, org) }

    private fun ledgerCountFor(operationId: String, targetId: String, organizationId: String, actorSubject: String, key: String): Long =
        scalarLong(
            "SELECT COUNT(*) AS value FROM manufacturing_command_ledger WHERE organization_id = $1 AND actor_subject = $2 " +
                "AND operation_id = $3 AND target_id = $4 AND idempotency_key = $5",
            organizationId,
            actorSubject,
            operationId,
            targetId,
            key
        )

    private fun lineCount(bomId: String): Long = scalarLong("SELECT COUNT(*) AS value FROM bom_line WHERE bom_id = $1", bomId)

    private fun deleteWorkOrder(workOrderId: String) {
        pool.preparedQuery("DELETE FROM work_order WHERE work_order_id = $1").rxExecute(Tuple.of(workOrderId)).blockingGet()
    }

    private fun createDraft(productId: String, version: Int, actor: String, org: String, key: String): JsonObject =
        repository.createBillOfMaterial(productId, version, key, actor, org).blockingGet()

    private fun attemptCreate(productId: String, version: Int, key: String, actor: String, org: String): Result<JsonObject> =
        runCatching { repository.createBillOfMaterial(productId, version, key, actor, org).blockingGet() }

    private fun createProductOfType(sku: String, productType: String): String =
        productRepository.createProduct(sku, "Chunk 4 Test Product $sku", productType, TestDatabase.SEED_UOM_UNIT, true, JsonObject())
            .blockingGet()
            .getString("productId")

    private fun scalar(sql: String, vararg params: Any): Any? =
        pool.preparedQuery(sql).rxExecute(Tuple.from(params.toList())).blockingGet().first().getValue("value")

    private fun scalarLong(sql: String, vararg params: Any): Long = (scalar(sql, *params) as Number).toLong()

    private fun ledgerCount(organizationId: String, actorSubject: String, key: String): Long =
        scalarLong(
            "SELECT COUNT(*) AS value FROM manufacturing_command_ledger WHERE organization_id = $1 AND actor_subject = $2 " +
                "AND operation_id = 'createBillOfMaterial' AND target_id = 'bill_of_material' AND idempotency_key = $3",
            organizationId,
            actorSubject,
            key
        )

    private fun bomCount(productId: String, version: Int): Long =
        scalarLong("SELECT COUNT(*) AS value FROM bill_of_material WHERE product_id = $1 AND bom_version = $2", productId, version)

    private fun eventCount(bomId: String, eventType: String): Long =
        scalarLong(
            "SELECT COUNT(*) AS value FROM bill_of_material_event WHERE bom_id = $1 AND event_type = $2",
            bomId,
            eventType
        )

    private fun eventCountForBom(bomId: String): Long =
        scalarLong("SELECT COUNT(*) AS value FROM bill_of_material_event WHERE bom_id = $1", bomId)

    private fun firstLocationId(): String =
        scalar("SELECT location_id AS value FROM location ORDER BY location_id LIMIT 1") as String

    private fun insertWorkOrder(workOrderId: String, workOrderNumber: String, productId: String, bomId: String, locationId: String) {
        pool.preparedQuery(
            "INSERT INTO work_order (work_order_id, work_order_number, product_id, bom_id, location_id, planned_quantity, status, " +
                "planned_start, planned_end) VALUES ($1, $2, $3, $4, $5, $6::numeric, 'PLANNED'::work_order_status, NOW(), NOW() + INTERVAL '1 day')"
        ).rxExecute(
            Tuple.from(listOf(workOrderId, workOrderNumber, productId, bomId, locationId, BigDecimal("1.000")))
        ).blockingGet()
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

        val DISPOSABLE_CHUNK4_DATABASE_NAME = Regex("""literp_chunk4_\d{14}""")
        const val CHUNK4_SKIP_REASON =
            "Chunk 4 write-path test needs LITERP_TEST_PG_DATABASE=literp_chunk4_<UTC14> (G4-B=i); skipped so literp_test is not written"

        fun disposableChunk4Database(): Boolean =
            System.getenv("LITERP_TEST_PG_DATABASE")?.let { DISPOSABLE_CHUNK4_DATABASE_NAME.matches(it) } ?: false

        const val ADD_LINE_OPERATION = "addBillOfMaterialLine"
        const val ADD_LINE_TARGET = "bill_of_material_line"
        const val GRAPH_LOCK_SQL =
            "SELECT pg_advisory_xact_lock(hashtextextended('literp.bill_of_material.graph', 0))::text AS graph_lock"
        const val QUANTITY_VALIDATION_MESSAGE =
            "quantityPerUnit must be greater than 0 with at most 3 decimal places and at most 999999999.999"
        const val SCRAP_VALIDATION_MESSAGE = "scrapPercentage must be from 0 through 100 with at most 2 decimal places"
        const val SEQUENCE_VALIDATION_MESSAGE = "sequence must be a positive integer"

        val DISPOSABLE_CHUNK5_DATABASE_NAME = Regex("""literp_chunk5_\d{14}""")
        const val CHUNK5_SKIP_REASON =
            "Chunk 5 write-path test needs LITERP_TEST_PG_DATABASE=literp_chunk5_<UTC14> (G5-B=i); skipped so literp_test is not written"

        fun disposableChunk5Database(): Boolean =
            System.getenv("LITERP_TEST_PG_DATABASE")?.let { DISPOSABLE_CHUNK5_DATABASE_NAME.matches(it) } ?: false
    }
}
