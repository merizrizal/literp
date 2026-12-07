package com.literp.repository

import com.literp.test.ManufacturingWorkOrderReadFixtures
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
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import io.vertx.rxjava3.core.Vertx as RxVertx

/**
 * Task 05.5 Chunk 3 read tests and Chunk 4 planWorkOrder tests. They run only against the confirmed
 * literp_task055_<UTC14> database (G3-B/G3-C/G4-B). Without it the class is skipped with a reason;
 * a skip is not acceptance.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class ManufacturingWorkOrderRepositoryTest {
    private var coreVertx: Vertx? = null
    private var rxVertx: RxVertx? = null
    private var pool: Pool? = null
    private var fixtures: ManufacturingWorkOrderReadFixtures.ApiFixtures? = null
    private lateinit var repository: ManufacturingWorkOrderRepository
    private lateinit var seed: ManufacturingWorkOrderReadFixtures.Seed
    private lateinit var fixtureSet: ManufacturingWorkOrderReadFixtures.ApiFixtures

    private val activePool: Pool
        get() = requireNotNull(pool)

    private companion object {
        const val PLAN_ORG = "task055-plan-org"
        const val PLAN_ACTOR = "task055-plan-actor"
        const val PLAN_START = "2027-02-01T08:00:00Z"
        const val PLAN_END = "2027-02-02T08:00:00Z"
    }

    @BeforeAll
    fun setUp() {
        val databaseName = ManufacturingWorkOrderReadFixtures.requireDisposableDatabase()
        coreVertx = Vertx.vertx()
        rxVertx = RxVertx.newInstance(coreVertx)
        val activePool = TestDatabase.createPool(rxVertx!!)
        pool = activePool
        TestDatabase.assumeAvailable(activePool)
        ManufacturingWorkOrderReadFixtures.assertCurrentDatabase(activePool, databaseName)

        repository = ManufacturingWorkOrderRepository(activePool)
        seed = ManufacturingWorkOrderReadFixtures.loadSeed(activePool)
        fixtureSet = ManufacturingWorkOrderReadFixtures.createApiFixtures(activePool, seed)
        fixtures = fixtureSet
    }

    @AfterAll
    fun tearDown() {
        pool?.let { activePool ->
            ManufacturingWorkOrderReadFixtures.deleteApiFixtures(activePool, fixtures)
            activePool.rxClose().blockingAwait()
        }
        coreVertx?.close()?.toCompletionStage()?.toCompletableFuture()?.get()
    }

    @Test
    fun listCountsOnlyAuthorizedLocationRowsAndMatchesTheSqlOracle() {
        val expected = scalarLong("SELECT COUNT(*) FROM work_order WHERE location_id = $1", seed.locationId)
        val result = repository.listWorkOrders(0, 100, "workOrderNumber,asc", setOf(seed.locationId), null, null, null).blockingGet()

        assertEquals(expected, result.getJsonObject("pagination").getLong("totalElements"))
        val data = result.getJsonArray("data")
        assertEquals(expected.toInt(), data.size())
        data.forEach { item ->
            assertEquals(seed.locationId, (item as JsonObject).getString("locationId"))
        }
    }

    @Test
    fun legacyWorkOrderIsReadableWithLegacyOriginAndNullProvenanceAndNoWrites() {
        val before = scalarLong("SELECT COUNT(*) FROM work_order WHERE api_contract_version IS NULL")
        val json = repository.getWorkOrder(seed.legacyWorkOrderId, setOf(seed.locationId)).blockingGet()

        assertEquals("LEGACY", json.getString("recordOrigin"))
        assertNull(json.getValue("executionSnapshot"))
        assertNull(json.getString("plannedBySubject"))
        assertNull(json.getString("startedBySubject"))
        assertNull(json.getString("cancelledAt"))
        val (good, scrap) = completedSums(seed.legacyWorkOrderId)
        assertDecimal(good, json.getJsonObject("summary").getBigDecimal("goodOutput"))
        assertDecimal(scrap, json.getJsonObject("summary").getBigDecimal("scrapOutput"))
        assertEquals(before, scalarLong("SELECT COUNT(*) FROM work_order WHERE api_contract_version IS NULL"))
    }

    @Test
    fun apiWorkOrderSummaryIsWeightedFromCompletedRunsOnly() {
        val json = repository.getWorkOrder(fixtureSet.inProgressWorkOrderId, setOf(seed.locationId)).blockingGet()
        val summary = json.getJsonObject("summary")

        assertEquals("API", json.getString("recordOrigin"))
        assertEquals("IN_PROGRESS", json.getString("status"))
        assertNull(json.getValue("actualQuantity"))
        assertDecimal(BigDecimal("11.000"), summary.getBigDecimal("goodOutput"))
        assertDecimal(BigDecimal("2.000"), summary.getBigDecimal("scrapOutput"))
        assertDecimal(BigDecimal("13.000"), summary.getBigDecimal("attemptedOutput"))
        // Weighted: 11 / 13 = 84.615..., rounded HALF_UP to 84.62. An average of run yields would be 90.00.
        assertDecimal(BigDecimal("84.62"), summary.getBigDecimal("yieldPercentage"))
        assertDecimal(BigDecimal("1.000"), summary.getBigDecimal("planVariance"))
        assertEquals("fixture-operator", json.getString("startedBySubject"))
        // The ADS returns the execution snapshot as stored; schema validation of it is a later chunk.
        assertEquals("task055-chunk3", (json.getValue("executionSnapshot") as JsonObject).getString("fixture"))
    }

    @Test
    fun allScrapCompletionGivesZeroYieldAndNegativeVariance() {
        val json = repository.getWorkOrder(fixtureSet.allScrapWorkOrderId, setOf(seed.locationId)).blockingGet()
        val summary = json.getJsonObject("summary")

        assertDecimal(BigDecimal("0.000"), summary.getBigDecimal("goodOutput"))
        assertDecimal(BigDecimal("5.000"), summary.getBigDecimal("attemptedOutput"))
        assertDecimal(BigDecimal("0.00"), summary.getBigDecimal("yieldPercentage"))
        assertDecimal(BigDecimal("-5.000"), summary.getBigDecimal("planVariance"))
    }

    @Test
    fun zeroAttemptedOutputGivesNullYieldAtOrderAndRunLevel() {
        val json = repository.getWorkOrder(fixtureSet.zeroAttemptedWorkOrderId, setOf(seed.locationId)).blockingGet()
        val summary = json.getJsonObject("summary")
        assertDecimal(BigDecimal("0.000"), summary.getBigDecimal("attemptedOutput"))
        assertNull(summary.getValue("yieldPercentage"))

        val run = repository.getProductionRun(fixtureSet.zeroAttemptedWorkOrderId, fixtureSet.zeroAttemptedRunId, setOf(seed.locationId))
            .blockingGet()
        assertEquals("IN_PROGRESS", run.getString("status"))
        assertNull(run.getValue("yieldPercentage"))
        assertDecimal(BigDecimal("0.000"), run.getBigDecimal("outputQuantity"))
    }

    @Test
    fun runYieldsUseTheSameFormulaAndInProgressRunsStayNull() {
        val completed = repository.getProductionRun(fixtureSet.inProgressWorkOrderId, fixtureSet.firstRunId, setOf(seed.locationId))
            .blockingGet()
        assertEquals("COMPLETED", completed.getString("status"))
        assertDecimal(BigDecimal("80.00"), completed.getBigDecimal("yieldPercentage"))

        val open = repository.getProductionRun(fixtureSet.inProgressWorkOrderId, fixtureSet.inProgressRunId, setOf(seed.locationId))
            .blockingGet()
        assertEquals("IN_PROGRESS", open.getString("status"))
        assertNull(open.getValue("yieldPercentage"))
        assertNull(open.getValue("completedAt"))
    }

    @Test
    fun runListIsScopedThroughItsParentAndFiltersByStatus() {
        val all = repository.listProductionRuns(
            fixtureSet.inProgressWorkOrderId, 0, 20, "runDate,asc", null, setOf(seed.locationId)
        ).blockingGet()
        assertEquals(3L, all.getJsonObject("pagination").getLong("totalElements"))

        val completed = repository.listProductionRuns(
            fixtureSet.inProgressWorkOrderId, 0, 20, "runDate,asc", "COMPLETED", setOf(seed.locationId)
        ).blockingGet()
        assertEquals(2L, completed.getJsonObject("pagination").getLong("totalElements"))
    }

    @Test
    fun pagesAreBoundedAndCountMatchesRows() {
        val page = repository.listWorkOrders(0, 1, "workOrderNumber,asc", setOf(seed.locationId), null, null, null).blockingGet()
        assertEquals(1, page.getJsonArray("data").size())
        val total = page.getJsonObject("pagination").getLong("totalElements")
        assertTrue(total >= 3L)
        assertEquals(total, page.getJsonObject("pagination").getLong("totalPages"))
    }

    @Test
    fun locationIsolationReturnsNothingAndNotFoundOutsideTheGrant() {
        val otherLocation = setOf(seed.otherLocationId)
        val list = repository.listWorkOrders(0, 100, "workOrderNumber,asc", otherLocation, null, null, null).blockingGet()
        val expectedOther = scalarLong("SELECT COUNT(*) FROM work_order WHERE location_id = $1", seed.otherLocationId)
        assertEquals(expectedOther, list.getJsonObject("pagination").getLong("totalElements"))
        assertTrue(list.getJsonArray("data").none { (it as JsonObject).getString("locationId") == seed.locationId })

        assertFailsWith<ManufacturingWorkOrderNotFound> {
            repository.getWorkOrder(fixtureSet.inProgressWorkOrderId, otherLocation).blockingGet()
        }
        assertFailsWith<ManufacturingWorkOrderNotFound> {
            repository.listProductionRuns(fixtureSet.inProgressWorkOrderId, 0, 20, "runDate,asc", null, otherLocation).blockingGet()
        }
        assertFailsWith<ManufacturingWorkOrderNotFound> {
            repository.getProductionRun(fixtureSet.inProgressWorkOrderId, fixtureSet.firstRunId, otherLocation).blockingGet()
        }
    }

    @Test
    fun emptyGrantAndWrongParentRunPairReturnNotFoundWithoutForeignMetadata() {
        assertFailsWith<ManufacturingWorkOrderNotFound> {
            repository.getWorkOrder(fixtureSet.inProgressWorkOrderId, emptySet()).blockingGet()
        }
        assertFailsWith<ManufacturingWorkOrderNotFound> {
            repository.getProductionRun(fixtureSet.allScrapWorkOrderId, fixtureSet.firstRunId, setOf(seed.locationId)).blockingGet()
        }
        val emptyList = repository.listWorkOrders(0, 20, "workOrderNumber,asc", emptySet(), null, null, null).blockingGet()
        assertEquals(0L, emptyList.getJsonObject("pagination").getLong("totalElements"))
    }

    @Test
    fun invalidInputIsRejectedBeforeAnyQuery() {
        val grant = setOf(seed.locationId)
        assertFailsWith<ManufacturingWorkOrderValidation> { repository.listWorkOrders(-1, 20, "workOrderNumber,asc", grant, null, null, null).blockingGet() }
        assertFailsWith<ManufacturingWorkOrderValidation> { repository.listWorkOrders(0, 0, "workOrderNumber,asc", grant, null, null, null).blockingGet() }
        assertFailsWith<ManufacturingWorkOrderValidation> { repository.listWorkOrders(0, 101, "workOrderNumber,asc", grant, null, null, null).blockingGet() }
        assertFailsWith<ManufacturingWorkOrderValidation> { repository.listWorkOrders(0, 20, "bogus,asc", grant, null, null, null).blockingGet() }
        assertFailsWith<ManufacturingWorkOrderValidation> { repository.listWorkOrders(0, 20, "workOrderNumber,sideways", grant, null, null, null).blockingGet() }
        assertFailsWith<ManufacturingWorkOrderValidation> { repository.listWorkOrders(0, 20, "workOrderNumber,asc", grant, null, null, "BOGUS").blockingGet() }
        assertFailsWith<ManufacturingWorkOrderValidation> { repository.listWorkOrders(0, 20, "workOrderNumber,asc", grant, "not-a-uuid", null, null).blockingGet() }
        assertFailsWith<ManufacturingWorkOrderValidation> { repository.getWorkOrder("not-a-uuid", grant).blockingGet() }
        assertFailsWith<ManufacturingWorkOrderValidation> { repository.listProductionRuns(fixtureSet.inProgressWorkOrderId, 0, 20, "runDate,asc", "DONE", grant).blockingGet() }
    }

    @Test
    fun commandStubsFailExplicitlyAndNeverReturnSuccess() {
        val grant = setOf(seed.locationId)
        val payload = JsonObject()
        assertFailsWith<ManufacturingWorkOrderNotImplemented> { repository.startWorkOrder(fixtureSet.inProgressWorkOrderId, "key", "subject", "org", grant).blockingGet() }
        assertFailsWith<ManufacturingWorkOrderNotImplemented> { repository.completeWorkOrder(fixtureSet.inProgressWorkOrderId, "key", "subject", "org", grant).blockingGet() }
        assertFailsWith<ManufacturingWorkOrderNotImplemented> { repository.cancelWorkOrder(fixtureSet.inProgressWorkOrderId, payload, "key", "subject", "org", grant).blockingGet() }
        assertFailsWith<ManufacturingWorkOrderNotImplemented> { repository.startProductionRun(fixtureSet.inProgressWorkOrderId, "key", "subject", "org", grant).blockingGet() }
        assertFailsWith<ManufacturingWorkOrderNotImplemented> {
            repository.completeProductionRun(fixtureSet.inProgressWorkOrderId, fixtureSet.firstRunId, payload, "key", "subject", "org", grant).blockingGet()
        }
    }

    // Task 05.5 Chunk 4 planWorkOrder. Every test writes only into the confirmed literp_task055_<UTC14> database.

    @Test
    fun planCreatesOneOrderOneEventAndOneLedgerRowWithAPinnedSnapshot() {
        val suffix = planSuffix()
        val subject = "plan-subject-$suffix"
        val issuer = "plan-issuer-$suffix"
        val key = "plan-key-$suffix"
        val ordersBefore = scalarLong("SELECT COUNT(*) FROM work_order")

        val response = planResponse(seed.bomId, seed.locationId, "10.000", PLAN_START, PLAN_END, key, subject, issuer)

        assertEquals("PLANNED", response.getString("status"))
        assertTrue(Regex("^WO-[0-9]+$").matches(response.getString("workOrderNumber")))
        assertEquals(seed.productId, response.getString("productId"))
        assertEquals(seed.bomId, response.getString("bomId"))
        assertEquals(seed.locationId, response.getString("locationId"))
        assertDecimal(BigDecimal("10.000"), response.getBigDecimal("plannedQuantity"))
        assertEquals("2027-02-01T08:00:00Z", response.getString("plannedStart"))
        assertEquals("2027-02-02T08:00:00Z", response.getString("plannedEnd"))
        assertEquals("API", response.getString("recordOrigin"))
        assertEquals(subject, response.getString("plannedBySubject"))
        assertEquals(issuer, response.getString("plannedByIssuer"))
        assertNull(response.getValue("actualQuantity"))
        assertNull(response.getValue("actualStart"))
        assertNull(response.getValue("actualEnd"))

        val snapshot = response.getJsonObject("executionSnapshot")
        assertEquals(seed.bomId, snapshot.getString("bomId"))
        assertEquals(componentCount(seed.bomId), snapshot.getJsonArray("components").size().toLong())

        // A new PLANNED order has no completed output. Yield is null, and planVariance is goodOutput - planned.
        val summary = response.getJsonObject("summary")
        assertDecimal(BigDecimal("0.000"), summary.getBigDecimal("goodOutput"))
        assertNull(summary.getValue("yieldPercentage"))
        assertDecimal(BigDecimal("-10.000"), summary.getBigDecimal("planVariance"))

        assertEquals(1L, eventCountFor(response.getString("workOrderId"), subject, issuer))
        assertEquals(1L, ledgerCountFor(key, subject, issuer))
        assertEquals(ordersBefore + 1, scalarLong("SELECT COUNT(*) FROM work_order"))
    }

    @Test
    fun planReplayWithSameKeyAndPayloadReturnsTheSavedBodyAndWritesNothingNew() {
        val suffix = planSuffix()
        val subject = "plan-replay-$suffix"
        val issuer = "plan-replay-issuer-$suffix"
        val key = "plan-replay-key-$suffix"

        val first = planResponse(seed.bomId, seed.locationId, "10.000", PLAN_START, PLAN_END, key, subject, issuer)
        val ordersAfterFirst = scalarLong("SELECT COUNT(*) FROM work_order")
        val second = planResponse(seed.bomId, seed.locationId, "10.000", PLAN_START, PLAN_END, key, subject, issuer)

        assertEquals(first.getString("workOrderId"), second.getString("workOrderId"))
        assertEquals(first.getString("workOrderNumber"), second.getString("workOrderNumber"))
        assertEquals(ordersAfterFirst, scalarLong("SELECT COUNT(*) FROM work_order"))
        assertEquals(1L, eventCountFor(first.getString("workOrderId"), subject, issuer))
        assertEquals(1L, ledgerCountFor(key, subject, issuer))
    }

    @Test
    fun planChangedPayloadWithSameKeyIsConflictAndChangesNothing() {
        val suffix = planSuffix()
        val subject = "plan-conflict-$suffix"
        val issuer = "plan-conflict-issuer-$suffix"
        val key = "plan-conflict-key-$suffix"
        val first = planResponse(seed.bomId, seed.locationId, "10.000", PLAN_START, PLAN_END, key, subject, issuer)
        val ordersBefore = scalarLong("SELECT COUNT(*) FROM work_order")

        assertFailsWith<ManufacturingWorkOrderConflict> {
            planResponse(seed.bomId, seed.locationId, "11.000", PLAN_START, PLAN_END, key, subject, issuer)
        }
        assertFailsWith<ManufacturingWorkOrderConflict> {
            planResponse(seed.bomId, seed.locationId, "10.000", PLAN_START, PLAN_END, key, subject, issuer, notes = "changed")
        }

        assertEquals(ordersBefore, scalarLong("SELECT COUNT(*) FROM work_order"))
        assertEquals(1L, ledgerCountFor(key, subject, issuer))
        assertEquals(1L, eventCountFor(first.getString("workOrderId"), subject, issuer))
    }

    @Test
    fun planSameKeyFromAnotherSubjectOrAnotherIssuerIsASeparateScope() {
        val suffix = planSuffix()
        val key = "plan-scope-key-$suffix"
        val subjectA = "plan-scope-a-$suffix"
        val subjectB = "plan-scope-b-$suffix"
        val issuerA = "plan-scope-issuer-a-$suffix"
        val issuerB = "plan-scope-issuer-b-$suffix"

        val original = planResponse(seed.bomId, seed.locationId, "10.000", PLAN_START, PLAN_END, key, subjectA, issuerA)
        val otherSubject = planResponse(seed.bomId, seed.locationId, "10.000", PLAN_START, PLAN_END, key, subjectB, issuerA)
        val otherIssuer = planResponse(seed.bomId, seed.locationId, "10.000", PLAN_START, PLAN_END, key, subjectA, issuerB)

        val ids = setOf(original, otherSubject, otherIssuer).map { it.getString("workOrderId") }.toSet()
        assertEquals(3, ids.size, "The same key in another scope must create its own order")
        assertEquals(3L, ledgerCountForKey(key))
    }

    @Test
    fun planRejectsInvalidInputWithoutWritingAnything() {
        val suffix = planSuffix()
        val subject = "plan-invalid-$suffix"
        val issuer = "plan-invalid-issuer-$suffix"
        val ordersBefore = scalarLong("SELECT COUNT(*) FROM work_order")
        val ledgerBefore = scalarLong("SELECT COUNT(*) FROM manufacturing_command_ledger")
        val grant = setOf(seed.locationId)
        val key = "plan-invalid-key-$suffix"

        fun refuse(payload: JsonObject, refusedKey: String = key) {
            assertFailsWith<ManufacturingWorkOrderValidation> {
                repository.planWorkOrder(payload, refusedKey, subject, issuer, PLAN_ORG, grant).blockingGet()
            }
        }

        refuse(planPayload(seed.bomId, seed.locationId, "10.000", PLAN_START, PLAN_END).put("productId", seed.productId))
        refuse(planPayload(seed.bomId, seed.locationId, "10.000", PLAN_START, PLAN_END).put("status", "COMPLETED"))
        refuse(planPayload(seed.bomId, seed.locationId, "0", PLAN_START, PLAN_END))
        refuse(planPayload(seed.bomId, seed.locationId, "0.000", PLAN_START, PLAN_END))
        refuse(planPayload(seed.bomId, seed.locationId, "1.0005", PLAN_START, PLAN_END))
        refuse(planPayload(seed.bomId, seed.locationId, "1000000000", PLAN_START, PLAN_END))
        refuse(planPayload(seed.bomId, seed.locationId, "abc", PLAN_START, PLAN_END))
        refuse(planPayload(seed.bomId, seed.locationId, "10.000", PLAN_START, PLAN_END).put("plannedQuantity", 10))
        refuse(planPayload(seed.bomId, seed.locationId, "10.000", PLAN_START, PLAN_START))
        refuse(planPayload(seed.bomId, seed.locationId, "10.000", PLAN_END, PLAN_START))
        refuse(planPayload(seed.bomId, seed.locationId, "10.000", "2027-02-01T08:00:00", PLAN_END))
        refuse(planPayload(seed.bomId, seed.locationId, "10.000", PLAN_START, PLAN_END, "n".repeat(2001)))
        refuse(planPayload(seed.bomId, seed.locationId, "10.000", PLAN_START, PLAN_END), "   ")
        refuse(planPayload(seed.bomId, seed.locationId, "10.000", PLAN_START, PLAN_END), "k".repeat(129))
        refuse(planPayload("not-a-uuid", seed.locationId, "10.000", PLAN_START, PLAN_END))
        refuse(JsonObject().put("bomId", seed.bomId).put("locationId", seed.locationId))

        assertEquals(ordersBefore, scalarLong("SELECT COUNT(*) FROM work_order"))
        assertEquals(ledgerBefore, scalarLong("SELECT COUNT(*) FROM manufacturing_command_ledger"))
    }

    @Test
    fun planStoresTimesInUtcAndAcceptsTheBoundaryQuantity() {
        val suffix = planSuffix()
        val response = planResponse(
            seed.bomId, seed.locationId, "999999999.999", "2027-03-07T10:00:00+07:00", "2027-03-08T00:00:00Z",
            "plan-boundary-key-$suffix", "plan-boundary-$suffix", "plan-boundary-issuer-$suffix"
        )

        assertEquals("2027-03-07T03:00:00Z", response.getString("plannedStart"))
        assertDecimal(BigDecimal("999999999.999"), response.getBigDecimal("plannedQuantity"))
    }

    @Test
    fun planRefusesIneligibleReferencesAndLeavesNoPartialState() {
        val suffix = planSuffix()
        val subject = "plan-refusal-$suffix"
        val issuer = "plan-refusal-issuer-$suffix"
        val ordersBefore = scalarLong("SELECT COUNT(*) FROM work_order")
        val bomRepository = ManufacturingBomRepository(activePool)

        val draftProduct = createStockProduct("PL-DRAFT-P-$suffix", "Plan Draft Product $suffix")
        val draftBom = bomRepository.createBillOfMaterial(draftProduct, 1, "pl-draft-$suffix", PLAN_ACTOR, PLAN_ORG)
            .blockingGet()
            .getString("bomId")
        val (_, deprecatedBom) = createActiveBom(suffix, "dep")
        bomRepository.deprecateBillOfMaterial(deprecatedBom, "pl-dep-retire-$suffix", PLAN_ACTOR, PLAN_ORG).blockingGet()
        val (inactiveProduct, inactiveProductBom) = createActiveBom(suffix, "inact")
        activePool.preparedQuery("UPDATE product SET active = false WHERE product_id = $1")
            .rxExecute(Tuple.of(inactiveProduct))
            .blockingGet()
        // Activation refuses a BOM with no lines, so its ACTIVE state is set directly here (test-only, disposable database).
        val noLineProduct = createStockProduct("PL-NL-P-$suffix", "Plan no-line Product $suffix")
        val noLineBom = bomRepository.createBillOfMaterial(noLineProduct, 1, "pl-noline-bom-$suffix", PLAN_ACTOR, PLAN_ORG)
            .blockingGet()
            .getString("bomId")
        activePool.preparedQuery("UPDATE bill_of_material SET status = 'ACTIVE' WHERE bom_id = $1")
            .rxExecute(Tuple.of(noLineBom))
            .blockingGet()
        // Activation requires a STOCK product, so a SERVICE type is set on an already active BOM (test-only).
        val (serviceProduct, serviceBom) = createActiveBom(suffix, "svc")
        activePool.preparedQuery("UPDATE product SET product_type = 'SERVICE' WHERE product_id = $1")
            .rxExecute(Tuple.of(serviceProduct))
            .blockingGet()
        val warehouse = createLocation("PL-WH-$suffix", "WAREHOUSE", true)
        val inactiveProduction = createLocation("PL-IP-$suffix", "PRODUCTION", false)
        val missingBom = UUID.randomUUID().toString()
        val missingLocation = UUID.randomUUID().toString()

        // Plan keys use their own prefix: the BOM setup above already wrote createBillOfMaterial ledger rows.
        val keys = listOf("draft", "deprecated", "inactive-product", "missing-bom", "missing-location",
            "warehouse", "inactive-production", "outside-grant", "no-lines", "service").associateWith { "refuse-plan-$it-$suffix" }

        assertFailsWith<ManufacturingWorkOrderConflict> {
            planResponse(draftBom, seed.locationId, "1.000", PLAN_START, PLAN_END, keys.getValue("draft"), subject, issuer)
        }
        assertFailsWith<ManufacturingWorkOrderConflict> {
            planResponse(noLineBom, seed.locationId, "1.000", PLAN_START, PLAN_END, keys.getValue("no-lines"), subject, issuer)
        }
        assertFailsWith<ManufacturingWorkOrderConflict> {
            planResponse(serviceBom, seed.locationId, "1.000", PLAN_START, PLAN_END, keys.getValue("service"), subject, issuer)
        }
        assertFailsWith<ManufacturingWorkOrderConflict> {
            planResponse(deprecatedBom, seed.locationId, "1.000", PLAN_START, PLAN_END, keys.getValue("deprecated"), subject, issuer)
        }
        assertFailsWith<ManufacturingWorkOrderConflict> {
            planResponse(inactiveProductBom, seed.locationId, "1.000", PLAN_START, PLAN_END, keys.getValue("inactive-product"), subject, issuer)
        }
        assertFailsWith<ManufacturingWorkOrderNotFound> {
            planResponse(missingBom, seed.locationId, "1.000", PLAN_START, PLAN_END, keys.getValue("missing-bom"), subject, issuer)
        }
        assertFailsWith<ManufacturingWorkOrderNotFound> {
            planResponse(seed.bomId, missingLocation, "1.000", PLAN_START, PLAN_END, keys.getValue("missing-location"), subject, issuer)
        }
        assertFailsWith<ManufacturingWorkOrderConflict> {
            planResponse(seed.bomId, warehouse, "1.000", PLAN_START, PLAN_END, keys.getValue("warehouse"), subject, issuer)
        }
        assertFailsWith<ManufacturingWorkOrderConflict> {
            planResponse(seed.bomId, inactiveProduction, "1.000", PLAN_START, PLAN_END, keys.getValue("inactive-production"), subject, issuer)
        }
        assertFailsWith<ManufacturingWorkOrderForbidden> {
            repository.planWorkOrder(
                planPayload(seed.bomId, seed.locationId, "1.000", PLAN_START, PLAN_END),
                keys.getValue("outside-grant"), subject, issuer, PLAN_ORG, setOf(seed.otherLocationId)
            ).blockingGet()
        }

        // Each refusal rolled back its claimed command key. No order was written.
        keys.values.forEach { key -> assertEquals(0L, ledgerCountForKey(key), "No command key may survive $key") }
        assertEquals(ordersBefore, scalarLong("SELECT COUNT(*) FROM work_order"))

        // Revert the test-only states so the disposable database keeps no active BOM without lines.
        activePool.preparedQuery("UPDATE bill_of_material SET status = 'DRAFT' WHERE bom_id = $1")
            .rxExecute(Tuple.of(noLineBom))
            .blockingGet()
        activePool.preparedQuery("UPDATE product SET product_type = 'STOCK' WHERE product_id = $1")
            .rxExecute(Tuple.of(serviceProduct))
            .blockingGet()
    }

    @Test
    fun planSnapshotComponentsMatchTheBillOfMaterialLinesFieldByField() {
        val suffix = planSuffix()
        val plan = planResponse(
            seed.bomId, seed.locationId, "1.000", PLAN_START, PLAN_END,
            "pl-fields-$suffix", "plan-fields-$suffix", "plan-fields-issuer-$suffix"
        )
        val snapshot = plan.getJsonObject("executionSnapshot")
        val components = snapshot.getJsonArray("components")
        val lines = activePool.preparedQuery(
            "SELECT bom_line_id, component_product_id, quantity_per_unit, scrap_percentage, sequence " +
                "FROM bom_line WHERE bom_id = $1 ORDER BY sequence ASC, bom_line_id ASC"
        ).rxExecute(Tuple.of(seed.bomId)).blockingGet().toList()

        assertEquals(seed.bomId, snapshot.getString("bomId"))
        assertEquals(lines.size, components.size())
        lines.forEachIndexed { index, line ->
            val component = components.getJsonObject(index)
            assertEquals(line.getString("bom_line_id"), component.getString("bomLineId"))
            assertEquals(line.getString("component_product_id"), component.getString("componentProductId"))
            assertEquals(0, line.getBigDecimal("quantity_per_unit").compareTo(BigDecimal(component.getString("quantityPerUnit"))))
            assertEquals(0, line.getBigDecimal("scrap_percentage").compareTo(BigDecimal(component.getString("scrapPercentage"))))
            assertEquals(line.getInteger("sequence"), component.getInteger("sequence"))
        }
    }

    @Test
    fun planSnapshotDoesNotChangeWhenItsBomIsLaterDeprecated() {
        val suffix = planSuffix()
        val subject = "plan-snapshot-$suffix"
        val issuer = "plan-snapshot-issuer-$suffix"
        val (_, bomId) = createActiveBom(suffix, "snap")
        val plan = planResponse(bomId, seed.locationId, "3.000", PLAN_START, PLAN_END, "pl-snap-$suffix", subject, issuer)

        ManufacturingBomRepository(activePool).deprecateBillOfMaterial(bomId, "pl-snap-retire-$suffix", PLAN_ACTOR, PLAN_ORG)
            .blockingGet()
        val later = repository.getWorkOrder(plan.getString("workOrderId"), setOf(seed.locationId)).blockingGet()

        assertEquals("DEPRECATED", bomStatus(bomId))
        assertEquals(
            plan.getJsonObject("executionSnapshot").encode(),
            later.getJsonObject("executionSnapshot").encode(),
            "A plan must keep the snapshot it pinned, even after its BOM is deprecated"
        )
        assertEquals(1, later.getJsonObject("executionSnapshot").getJsonArray("components").size())
    }

    @Test
    fun planFailureAfterTheOrderInsertRollsBackTheOrderEventAndLedger() {
        val suffix = planSuffix()
        val injectedSubject = "task055-inject-failure"
        val issuer = "plan-injected-issuer-$suffix"
        val key = "plan-injected-key-$suffix"
        val ordersBefore = scalarLong("SELECT COUNT(*) FROM work_order")

        // Test-only failure injection: a BEFORE INSERT trigger on work_order_event, created and dropped in this
        // disposable database. It fails the event write after the order row is inserted, which is the rollback case.
        activePool.query(
            """
            CREATE OR REPLACE FUNCTION task055_plan_inject_failure() RETURNS trigger LANGUAGE plpgsql AS ${'$'}${'$'}
            BEGIN
                IF NEW.actor_subject = 'task055-inject-failure' THEN
                    RAISE EXCEPTION 'task055 injected plan failure';
                END IF;
                RETURN NEW;
            END;
            ${'$'}${'$'}
            """.trimIndent()
        ).rxExecute().blockingGet()
        activePool.query(
            "CREATE TRIGGER task055_plan_inject_failure BEFORE INSERT ON work_order_event " +
                "FOR EACH ROW EXECUTE FUNCTION task055_plan_inject_failure()"
        ).rxExecute().blockingGet()
        try {
            val error = assertFailsWith<Throwable> {
                planResponse(seed.bomId, seed.locationId, "10.000", PLAN_START, PLAN_END, key, injectedSubject, issuer)
            }
            assertFalse(error is ManufacturingWorkOrderConflict, "An internal failure must not be reported as a conflict")
            assertTrue(
                generateSequence(error) { it.cause }.any { it.message?.contains("task055 injected plan failure") == true },
                "The injected failure must be the cause: ${error.message}"
            )
            assertEquals(0L, ledgerCountFor(key, injectedSubject, issuer))
            assertEquals(0L, scalarLong("SELECT COUNT(*) FROM work_order_event WHERE actor_subject = $1", injectedSubject))
            assertEquals(ordersBefore, scalarLong("SELECT COUNT(*) FROM work_order"))
        } finally {
            activePool.query("DROP TRIGGER IF EXISTS task055_plan_inject_failure ON work_order_event").rxExecute().blockingGet()
            activePool.query("DROP FUNCTION IF EXISTS task055_plan_inject_failure()").rxExecute().blockingGet()
        }
    }

    @Test
    fun planWritesNoStockReservationOrPaymentRows() {
        // Tables from the migration set that hold stock movement, reservation, receipt, or payment state.
        val tables = listOf(
            "inventory_movement", "inventory_reservation", "payment", "receipt",
            "pos_payment_context", "pos_receipt_refund"
        )
        val before = tables.associateWith { scalarLong("SELECT COUNT(*) FROM $it") }

        planResponse(seed.bomId, seed.locationId, "10.000", PLAN_START, PLAN_END, "pl-nostock-${planSuffix()}", "plan-nostock", "plan-nostock-issuer")

        val after = tables.associateWith { scalarLong("SELECT COUNT(*) FROM $it") }
        assertEquals(before, after, "Planning must not write any stock, reservation, or payment row")
    }

    private fun planSuffix(): String = UUID.randomUUID().toString().replace("-", "").take(8).uppercase()

    private fun planPayload(
        bomId: String,
        locationId: String,
        quantity: String,
        start: String,
        end: String,
        notes: String? = null
    ): JsonObject {
        val payload = JsonObject()
            .put("bomId", bomId)
            .put("locationId", locationId)
            .put("plannedQuantity", quantity)
            .put("plannedStart", start)
            .put("plannedEnd", end)
        if (notes != null) {
            payload.put("notes", notes)
        }
        return payload
    }

    private fun planResponse(
        bomId: String,
        locationId: String,
        quantity: String,
        start: String,
        end: String,
        key: String,
        subject: String,
        issuer: String,
        notes: String? = null
    ): JsonObject = repository.planWorkOrder(
        planPayload(bomId, locationId, quantity, start, end, notes),
        key,
        subject,
        issuer,
        PLAN_ORG,
        setOf(locationId)
    ).blockingGet()

    private fun ledgerCountFor(key: String, subject: String, issuer: String): Long = scalarLong(
        "SELECT COUNT(*) FROM manufacturing_command_ledger WHERE organization_id = $1 " +
            "AND operation_id = 'planWorkOrder' AND target_id = 'work_order_collection' " +
            "AND idempotency_key = $2 AND actor_subject = $3 AND issuer = $4",
        PLAN_ORG,
        key,
        subject,
        issuer
    )

    private fun ledgerCountForKey(key: String): Long = scalarLong(
        "SELECT COUNT(*) FROM manufacturing_command_ledger WHERE operation_id = 'planWorkOrder' AND idempotency_key = $1",
        key
    )

    private fun eventCountFor(workOrderId: String, subject: String, issuer: String): Long = scalarLong(
        "SELECT COUNT(*) FROM work_order_event WHERE work_order_id = $1 AND event_type = 'PLANNED' " +
            "AND actor_subject = $2 AND actor_issuer = $3",
        workOrderId,
        subject,
        issuer
    )

    private fun componentCount(bomId: String): Long = scalarLong("SELECT COUNT(*) FROM bom_line WHERE bom_id = $1", bomId)

    private fun bomStatus(bomId: String): String =
        activePool.preparedQuery("SELECT status::text AS status FROM bill_of_material WHERE bom_id = $1")
            .rxExecute(Tuple.of(bomId))
            .blockingGet()
            .first()
            .getString("status")

    private fun createStockProduct(sku: String, name: String): String =
        ProductRepository(activePool)
            .createProduct(sku, name, "STOCK", TestDatabase.SEED_UOM_UNIT, true, JsonObject())
            .blockingGet()
            .getString("productId")

    private fun createLocation(code: String, locationType: String, isActive: Boolean): String =
        LocationRepository(activePool)
            .createLocation(code, "Plan $locationType $code", locationType, isActive, JsonObject())
            .blockingGet()
            .getString("locationId")

    /** Creates a STOCK product, a component, and an ACTIVE BOM with one line. Returns the product and BOM IDs. */
    private fun createActiveBom(suffix: String, label: String): Pair<String, String> {
        val bomRepository = ManufacturingBomRepository(activePool)
        val productId = createStockProduct("PL-$label-P-$suffix", "Plan $label Product $suffix")
        val componentId = createStockProduct("PL-$label-C-$suffix", "Plan $label Component $suffix")
        val bomId = bomRepository.createBillOfMaterial(productId, 1, "pl-$label-bom-$suffix", PLAN_ACTOR, PLAN_ORG)
            .blockingGet()
            .getString("bomId")
        bomRepository.addBillOfMaterialLine(bomId, componentId, "2.000", "1.50", 1, "pl-$label-line-$suffix", PLAN_ACTOR, PLAN_ORG)
            .blockingGet()
        bomRepository.activateBillOfMaterial(bomId, "pl-$label-activate-$suffix", PLAN_ACTOR, PLAN_ORG).blockingGet()
        return productId to bomId
    }

    /** In-process repository output keeps decimals as BigDecimal; JsonObject has no typed getter for them. */
    private fun JsonObject.getBigDecimal(key: String): BigDecimal? = getValue(key) as BigDecimal?

    private fun scalarLong(sql: String, vararg params: Any?): Long {
        val activePool = requireNotNull(pool)
        return activePool.preparedQuery(sql).rxExecute(Tuple.from(params.toList())).blockingGet().first().getLong(0)
    }

    private fun completedSums(workOrderId: String): Pair<BigDecimal, BigDecimal> {
        val activePool = requireNotNull(pool)
        val row = activePool.preparedQuery(
            "SELECT COALESCE(SUM(output_quantity), 0) AS good, COALESCE(SUM(scrap_quantity), 0) AS scrap " +
                "FROM production_run WHERE work_order_id = $1 AND status = 'COMPLETED'"
        ).rxExecute(Tuple.of(workOrderId)).blockingGet().first()
        return row.getBigDecimal("good").setScale(3) to row.getBigDecimal("scrap").setScale(3)
    }

    private fun assertDecimal(expected: BigDecimal, actual: BigDecimal?) {
        assertTrue(actual != null, "Expected $expected but was null")
        assertEquals(0, expected.compareTo(actual), "Expected $expected but was $actual")
    }

}
