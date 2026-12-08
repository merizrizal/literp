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
import java.time.LocalDate
import java.time.ZoneOffset
import java.util.UUID
import java.util.concurrent.Callable
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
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
        const val START_OP = "startWorkOrder"
        const val CANCEL_OP = "cancelWorkOrder"
        const val STARTED_EVENT = "STARTED"
        const val CANCELLED_EVENT = "CANCELLED"
        const val START_RUN_OP = "startProductionRun"
        const val RUN_START_SUBJECT_INJECTED = "task055-inject-run"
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
        assertFailsWith<ManufacturingWorkOrderNotImplemented> { repository.completeWorkOrder(fixtureSet.inProgressWorkOrderId, "key", "subject", "org", grant).blockingGet() }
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

    // Task 05.5 Chunk 5: startWorkOrder and cancelWorkOrder. Each test plans its own order in the confirmed database.

    @Test
    fun startMovesAPlannedOrderToInProgressWithOneStartedEventAndOneLedgerRow() {
        assertConfirmedDatabase()
        val suffix = planSuffix()
        val subject = "start-subject-$suffix"
        val issuer = "start-issuer-$suffix"
        val key = "start-key-$suffix"
        val workOrderId = plannedOrder(suffix, subject, issuer)

        val started = startResponse(workOrderId, key, subject, issuer)

        assertEquals("IN_PROGRESS", started.getString("status"))
        assertTrue(started.getString("actualStart") != null, "actualStart must be set by the start")
        assertNull(started.getValue("actualEnd"))
        assertEquals(subject, started.getString("startedBySubject"))
        assertEquals(issuer, started.getString("startedByIssuer"))
        assertEquals(1L, eventCount(workOrderId, STARTED_EVENT))
        assertEquals("PLANNED", eventFromStatus(workOrderId, STARTED_EVENT))
        assertEquals(1L, commandRowsForKey(key))
        assertEquals(200, ledgerResponseStatus(START_OP, key))
    }

    @Test
    fun startReplayWithTheSameKeyReturnsTheSavedStateAndWritesNothingNew() {
        assertConfirmedDatabase()
        val suffix = planSuffix()
        val subject = "start-replay-$suffix"
        val issuer = "start-replay-issuer-$suffix"
        val key = "start-replay-key-$suffix"
        val workOrderId = plannedOrder(suffix, subject, issuer)

        val first = startResponse(workOrderId, key, subject, issuer)
        val second = startResponse(workOrderId, key, subject, issuer)

        assertEquals(first.getString("workOrderId"), second.getString("workOrderId"))
        assertEquals("IN_PROGRESS", second.getString("status"))
        assertEquals(first.getString("actualStart"), second.getString("actualStart"))
        assertEquals(1L, eventCount(workOrderId, STARTED_EVENT))
        assertEquals(1L, commandRowsForKey(key))
    }

    @Test
    fun startOnAnInProgressOrderWithANewKeyReturnsTheCurrentStateWithoutANewEvent() {
        assertConfirmedDatabase()
        val suffix = planSuffix()
        val subject = "start-current-$suffix"
        val issuer = "start-current-issuer-$suffix"
        val workOrderId = plannedOrder(suffix, subject, issuer)
        val first = startResponse(workOrderId, "start-current-a-$suffix", subject, issuer)
        val newKey = "start-current-b-$suffix"

        val again = startResponse(workOrderId, newKey, subject, issuer)

        assertEquals("IN_PROGRESS", again.getString("status"))
        assertEquals(first.getString("actualStart"), again.getString("actualStart"))
        assertEquals(1L, eventCount(workOrderId, STARTED_EVENT))
        assertEquals(1L, commandRowsForKey(newKey))
        assertEquals(200, ledgerResponseStatus(START_OP, newKey))
    }

    @Test
    fun startSameKeyFromAnotherSubjectOrIssuerIsASeparateScope() {
        assertConfirmedDatabase()
        val suffix = planSuffix()
        val key = "start-scope-key-$suffix"
        val subjectA = "start-scope-a-$suffix"
        val subjectB = "start-scope-b-$suffix"
        val issuerA = "start-scope-issuer-a-$suffix"
        val issuerB = "start-scope-issuer-b-$suffix"
        val workOrderId = plannedOrder(suffix, subjectA, issuerA)

        val original = startResponse(workOrderId, key, subjectA, issuerA)
        val otherSubject = startResponse(workOrderId, key, subjectB, issuerA)
        val otherIssuer = startResponse(workOrderId, key, subjectA, issuerB)

        assertEquals(original.getString("actualStart"), otherSubject.getString("actualStart"))
        assertEquals(original.getString("actualStart"), otherIssuer.getString("actualStart"))
        assertEquals(3L, commandRowsForKey(key), "The same key in another scope must claim its own ledger row")
        assertEquals(1L, eventCount(workOrderId, STARTED_EVENT))
    }

    @Test
    fun startOnAPinnedDeprecatedBillOfMaterialSucceeds() {
        assertConfirmedDatabase()
        val suffix = planSuffix()
        val subject = "start-dep-$suffix"
        val issuer = "start-dep-issuer-$suffix"
        val (_, bomId) = createActiveBom(suffix, "sdep")
        val workOrderId = plannedOrder(suffix, subject, issuer, bomId)
        ManufacturingBomRepository(activePool)
            .deprecateBillOfMaterial(bomId, "start-dep-retire-$suffix", PLAN_ACTOR, PLAN_ORG)
            .blockingGet()

        val started = startResponse(workOrderId, "start-dep-key-$suffix", subject, issuer)

        assertEquals("DEPRECATED", bomStatus(bomId))
        assertEquals("IN_PROGRESS", started.getString("status"))
        assertEquals(bomId, started.getString("bomId"))
    }

    @Test
    fun startRefusesAnInactiveProductAndLeavesTheOrderUnchanged() {
        assertConfirmedDatabase()
        val suffix = planSuffix()
        val subject = "start-prod-$suffix"
        val issuer = "start-prod-issuer-$suffix"
        val (productId, bomId) = createActiveBom(suffix, "sprod")
        val workOrderId = plannedOrder(suffix, subject, issuer, bomId)
        val key = "start-prod-key-$suffix"
        activePool.preparedQuery("UPDATE product SET active = false WHERE product_id = $1")
            .rxExecute(Tuple.of(productId)).blockingGet()
        val before = workOrderState(workOrderId)

        try {
            assertFailsWith<ManufacturingWorkOrderConflict> { startResponse(workOrderId, key, subject, issuer) }
            assertEquals(before, workOrderState(workOrderId))
            assertEquals(0L, commandRowsForKey(key))
        } finally {
            activePool.preparedQuery("UPDATE product SET active = true WHERE product_id = $1")
                .rxExecute(Tuple.of(productId)).blockingGet()
        }
    }

    @Test
    fun grantedReadOfAnInactiveLocationStillWorksStartIsRefusedAndCancelIsAllowed() {
        assertConfirmedDatabase()
        val suffix = planSuffix()
        val subject = "inactive-loc-$suffix"
        val issuer = "inactive-loc-issuer-$suffix"
        val location = createLocation("SL-$suffix", "PRODUCTION", true)
        val workOrderId = planResponse(
            seed.bomId, location, "2.000", PLAN_START, PLAN_END, "inactive-loc-plan-$suffix", subject, issuer
        ).getString("workOrderId")
        val grant = setOf(location)
        activePool.preparedQuery("UPDATE location SET is_active = false WHERE location_id = $1")
            .rxExecute(Tuple.of(location)).blockingGet()

        try {
            assertEquals("PLANNED", repository.getWorkOrder(workOrderId, grant).blockingGet().getString("status"))
            val before = workOrderState(workOrderId)
            assertFailsWith<ManufacturingWorkOrderConflict> {
                startResponse(workOrderId, "inactive-loc-start-$suffix", subject, issuer, grant)
            }
            assertEquals(before, workOrderState(workOrderId))
            val cancelled = cancelResponse(workOrderId, "Location closed", "inactive-loc-cancel-$suffix", subject, issuer, grant)
            assertEquals("CANCELLED", cancelled.getString("status"))
        } finally {
            activePool.preparedQuery("UPDATE location SET is_active = true WHERE location_id = $1")
                .rxExecute(Tuple.of(location)).blockingGet()
        }
    }

    @Test
    fun startRefusesAPlannedOrderWhosePinnedSnapshotNoLongerMatchesItsBillOfMaterial() {
        assertConfirmedDatabase()
        val suffix = planSuffix()
        val subject = "start-corrupt-$suffix"
        val issuer = "start-corrupt-issuer-$suffix"
        val planned = planResponse(
            seed.bomId, seed.locationId, "10.000", PLAN_START, PLAN_END, "start-corrupt-plan-$suffix", subject, issuer
        )
        val workOrderId = planned.getString("workOrderId")
        // Test-only tamper of one test-created order's pinned snapshot. work_order has no immutability trigger.
        val tampered = planned.getJsonObject("executionSnapshot").copy()
        tampered.getJsonArray("components").getJsonObject(0).put("quantityPerUnit", "99.000")
        activePool.preparedQuery("UPDATE work_order SET execution_snapshot = $1::json WHERE work_order_id = $2")
            .rxExecute(Tuple.from(listOf(tampered.encode(), workOrderId))).blockingGet()
        val before = workOrderState(workOrderId)
        val key = "start-corrupt-key-$suffix"

        assertFailsWith<ManufacturingWorkOrderConflict> { startResponse(workOrderId, key, subject, issuer) }

        assertEquals(before, workOrderState(workOrderId))
        assertEquals(0L, commandRowsForKey(key))
    }

    @Test
    fun cancelMovesAPlannedOrderToCancelledWithTheReasonAndNoActualStart() {
        assertConfirmedDatabase()
        val suffix = planSuffix()
        val subject = "cancel-planned-$suffix"
        val issuer = "cancel-planned-issuer-$suffix"
        val key = "cancel-planned-key-$suffix"
        val workOrderId = plannedOrder(suffix, subject, issuer)

        val cancelled = cancelResponse(workOrderId, "  Customer withdrew the order  ", key, subject, issuer)

        assertEquals("CANCELLED", cancelled.getString("status"))
        assertDecimal(BigDecimal("0.000"), cancelled.getBigDecimal("actualQuantity"))
        assertNull(cancelled.getValue("actualStart"))
        assertTrue(cancelled.getString("actualEnd") != null, "actualEnd must be recorded")
        assertEquals("Customer withdrew the order", cancelled.getString("cancellationReason"))
        assertEquals(subject, cancelled.getString("cancelledBySubject"))
        assertEquals(issuer, cancelled.getString("cancelledByIssuer"))
        assertEquals(1L, eventCount(workOrderId, CANCELLED_EVENT))
        assertEquals("PLANNED", eventFromStatus(workOrderId, CANCELLED_EVENT))
        assertEquals(200, ledgerResponseStatus(CANCEL_OP, key))
    }

    @Test
    fun cancelOfAnInProgressOrderWithoutARunKeepsItsActualStart() {
        assertConfirmedDatabase()
        val suffix = planSuffix()
        val subject = "cancel-progress-$suffix"
        val issuer = "cancel-progress-issuer-$suffix"
        val workOrderId = plannedOrder(suffix, subject, issuer)
        val started = startResponse(workOrderId, "cancel-progress-start-$suffix", subject, issuer)

        val cancelled = cancelResponse(workOrderId, "Line down", "cancel-progress-key-$suffix", subject, issuer)

        assertEquals("CANCELLED", cancelled.getString("status"))
        assertEquals(started.getString("actualStart"), cancelled.getString("actualStart"))
        assertTrue(cancelled.getString("actualEnd") != null, "actualEnd must be recorded")
        assertEquals("IN_PROGRESS", eventFromStatus(workOrderId, CANCELLED_EVENT))
    }

    @Test
    fun cancelReplayWithTheSameKeyReturnsTheSavedStateAndAChangedReasonConflicts() {
        assertConfirmedDatabase()
        val suffix = planSuffix()
        val subject = "cancel-replay-$suffix"
        val issuer = "cancel-replay-issuer-$suffix"
        val key = "cancel-replay-key-$suffix"
        val workOrderId = plannedOrder(suffix, subject, issuer)

        val first = cancelResponse(workOrderId, "Duplicate order", key, subject, issuer)
        val replay = cancelResponse(workOrderId, "Duplicate order", key, subject, issuer)

        assertEquals(first.getString("actualEnd"), replay.getString("actualEnd"))
        assertEquals("CANCELLED", replay.getString("status"))
        assertFailsWith<ManufacturingWorkOrderConflict> { cancelResponse(workOrderId, "Another reason", key, subject, issuer) }
        assertEquals(1L, eventCount(workOrderId, CANCELLED_EVENT))
        assertEquals(1L, commandRowsForKey(key))
    }

    @Test
    fun cancelOnACancelledOrderConflictsWithADifferentReasonAndNoOpsWithTheSameReason() {
        assertConfirmedDatabase()
        val suffix = planSuffix()
        val subject = "cancel-noop-$suffix"
        val issuer = "cancel-noop-issuer-$suffix"
        val workOrderId = plannedOrder(suffix, subject, issuer)
        cancelResponse(workOrderId, "Reason one", "cancel-noop-a-$suffix", subject, issuer)
        val before = workOrderState(workOrderId)

        assertFailsWith<ManufacturingWorkOrderConflict> {
            cancelResponse(workOrderId, "Reason two", "cancel-noop-b-$suffix", subject, issuer)
        }
        assertEquals(before, workOrderState(workOrderId))
        assertEquals(0L, commandRowsForKey("cancel-noop-b-$suffix"))

        val same = cancelResponse(workOrderId, "Reason one", "cancel-noop-c-$suffix", subject, issuer)

        assertEquals("CANCELLED", same.getString("status"))
        assertEquals(before, workOrderState(workOrderId))
        assertEquals(1L, eventCount(workOrderId, CANCELLED_EVENT))
        assertEquals(1L, commandRowsForKey("cancel-noop-c-$suffix"))
        assertEquals(200, ledgerResponseStatus(CANCEL_OP, "cancel-noop-c-$suffix"))
    }

    @Test
    fun startAfterCancelConflictsAndChangesNothing() {
        assertConfirmedDatabase()
        val suffix = planSuffix()
        val subject = "start-after-cancel-$suffix"
        val issuer = "start-after-cancel-issuer-$suffix"
        val workOrderId = plannedOrder(suffix, subject, issuer)
        cancelResponse(workOrderId, "Withdrawn", "start-after-cancel-a-$suffix", subject, issuer)
        val before = workOrderState(workOrderId)

        assertFailsWith<ManufacturingWorkOrderConflict> {
            startResponse(workOrderId, "start-after-cancel-b-$suffix", subject, issuer)
        }

        assertEquals(before, workOrderState(workOrderId))
        assertEquals(0L, commandRowsForKey("start-after-cancel-b-$suffix"))
    }

    @Test
    fun cancelOfAnOrderWithAProductionRunConflictsAndChangesNothing() {
        assertConfirmedDatabase()
        val suffix = planSuffix()
        val subject = "cancel-run-$suffix"
        val issuer = "cancel-run-issuer-$suffix"
        val workOrderId = plannedOrder(suffix, subject, issuer)
        insertTestRun(workOrderId)
        val before = workOrderState(workOrderId)
        val key = "cancel-run-key-$suffix"

        assertFailsWith<ManufacturingWorkOrderConflict> { cancelResponse(workOrderId, "Has a run", key, subject, issuer) }

        assertEquals(before, workOrderState(workOrderId))
        assertEquals(0L, commandRowsForKey(key))
        assertEquals(0L, eventCount(workOrderId, CANCELLED_EVENT))
    }

    @Test
    fun legacyOrdersRefuseStartAndCancelWithoutWritingAnything() {
        assertConfirmedDatabase()
        val suffix = planSuffix()
        val legacy = seed.legacyWorkOrderId
        val before = workOrderState(legacy)
        val startKey = "legacy-start-$suffix"
        val cancelKey = "legacy-cancel-$suffix"

        assertFailsWith<ManufacturingWorkOrderConflict> {
            startResponse(legacy, startKey, "legacy-subject-$suffix", "legacy-issuer-$suffix")
        }
        assertFailsWith<ManufacturingWorkOrderConflict> {
            cancelResponse(legacy, "Legacy cancel", cancelKey, "legacy-subject-$suffix", "legacy-issuer-$suffix")
        }

        assertEquals(before, workOrderState(legacy))
        assertEquals(0L, commandRowsForKey(startKey))
        assertEquals(0L, commandRowsForKey(cancelKey))
    }

    @Test
    fun startAndCancelOutsideTheGrantAreNotFoundAndAnEmptyGrantIsForbidden() {
        assertConfirmedDatabase()
        val suffix = planSuffix()
        val subject = "grant-$suffix"
        val issuer = "grant-issuer-$suffix"
        val workOrderId = plannedOrder(suffix, subject, issuer)
        val outside = setOf(seed.otherLocationId)

        assertFailsWith<ManufacturingWorkOrderNotFound> {
            startResponse(workOrderId, "grant-start-$suffix", subject, issuer, outside)
        }
        assertFailsWith<ManufacturingWorkOrderNotFound> {
            cancelResponse(workOrderId, "Outside", "grant-cancel-$suffix", subject, issuer, outside)
        }
        assertFailsWith<ManufacturingWorkOrderForbidden> {
            startResponse(workOrderId, "grant-start-empty-$suffix", subject, issuer, emptySet())
        }
        assertFailsWith<ManufacturingWorkOrderForbidden> {
            cancelResponse(workOrderId, "Empty grant", "grant-cancel-empty-$suffix", subject, issuer, emptySet())
        }

        assertEquals("PLANNED", workOrderState(workOrderId)["status"])
        assertEquals(0L, commandRowsForKey("grant-start-$suffix"))
        assertEquals(0L, commandRowsForKey("grant-cancel-$suffix"))
    }

    @Test
    fun invalidStartAndCancelInputIsRefusedBeforeAnyWrite() {
        assertConfirmedDatabase()
        val suffix = planSuffix()
        val subject = "invalid-$suffix"
        val issuer = "invalid-issuer-$suffix"
        val workOrderId = plannedOrder(suffix, subject, issuer)
        val grant = setOf(seed.locationId)
        val keys = (1..6).map { "invalid-$it-$suffix" }

        assertFailsWith<ManufacturingWorkOrderValidation> { cancelResponse(workOrderId, "   ", keys[0], subject, issuer) }
        assertFailsWith<ManufacturingWorkOrderValidation> { cancelResponse(workOrderId, "r".repeat(501), keys[1], subject, issuer) }
        assertFailsWith<ManufacturingWorkOrderValidation> {
            repository.cancelWorkOrder(
                workOrderId, JsonObject().put("reason", "ok").put("status", "CANCELLED"), keys[2], subject, issuer, PLAN_ORG, grant
            ).blockingGet()
        }
        assertFailsWith<ManufacturingWorkOrderValidation> {
            repository.cancelWorkOrder(workOrderId, JsonObject(), keys[3], subject, issuer, PLAN_ORG, grant).blockingGet()
        }
        assertFailsWith<ManufacturingWorkOrderValidation> {
            repository.startWorkOrder("not-a-uuid", keys[4], subject, issuer, PLAN_ORG, grant).blockingGet()
        }
        assertFailsWith<ManufacturingWorkOrderValidation> {
            repository.startWorkOrder(workOrderId, "   ", subject, issuer, PLAN_ORG, grant).blockingGet()
        }
        assertFailsWith<ManufacturingWorkOrderValidation> {
            repository.startWorkOrder(workOrderId, "k".repeat(129), subject, issuer, PLAN_ORG, grant).blockingGet()
        }

        assertEquals("PLANNED", workOrderState(workOrderId)["status"])
        keys.forEach { key -> assertEquals(0L, commandRowsForKey(key), "No command key may survive $key") }
    }

    @Test
    fun startFailureAfterTheOrderUpdateRollsBackTheOrderEventAndLedger() {
        assertConfirmedDatabase()
        val suffix = planSuffix()
        val injectedSubject = "task055-inject-start"
        val issuer = "start-injected-issuer-$suffix"
        val key = "start-injected-key-$suffix"
        val workOrderId = plannedOrder(suffix, "start-injected-owner-$suffix", issuer)
        val before = workOrderState(workOrderId)

        // Test-only failure injection: a BEFORE INSERT trigger on work_order_event fails the event write after the
        // order UPDATE. It is created and dropped in this disposable database.
        activePool.query(
            """
            CREATE OR REPLACE FUNCTION task055_transition_inject_failure() RETURNS trigger LANGUAGE plpgsql AS ${'$'}${'$'}
            BEGIN
                IF NEW.actor_subject = 'task055-inject-start' THEN
                    RAISE EXCEPTION 'task055 injected transition failure';
                END IF;
                RETURN NEW;
            END;
            ${'$'}${'$'}
            """.trimIndent()
        ).rxExecute().blockingGet()
        activePool.query(
            "CREATE TRIGGER task055_transition_inject_failure BEFORE INSERT ON work_order_event " +
                "FOR EACH ROW EXECUTE FUNCTION task055_transition_inject_failure()"
        ).rxExecute().blockingGet()
        try {
            val error = assertFailsWith<Throwable> { startResponse(workOrderId, key, injectedSubject, issuer) }
            assertFalse(error is ManufacturingWorkOrderConflict, "An internal failure must not be reported as a conflict")
            assertTrue(
                generateSequence(error) { it.cause }.any { it.message?.contains("task055 injected transition failure") == true },
                "The injected failure must be the cause: ${error.message}"
            )
            assertEquals(before, workOrderState(workOrderId))
            assertEquals(0L, commandRowsForKey(key))
            assertEquals(0L, scalarLong("SELECT COUNT(*) FROM work_order_event WHERE actor_subject = $1", injectedSubject))
        } finally {
            activePool.query("DROP TRIGGER IF EXISTS task055_transition_inject_failure ON work_order_event").rxExecute().blockingGet()
            activePool.query("DROP FUNCTION IF EXISTS task055_transition_inject_failure()").rxExecute().blockingGet()
        }
    }

    @Test
    fun startAndCancelWriteNoStockReservationOrPaymentRows() {
        assertConfirmedDatabase()
        val suffix = planSuffix()
        val subject = "stock-$suffix"
        val issuer = "stock-issuer-$suffix"
        val startedOrder = plannedOrder(suffix, subject, issuer)
        val cancelledOrder = plannedOrder("$suffix-b", subject, issuer)
        val tables = listOf(
            "inventory_movement", "inventory_reservation", "payment", "receipt",
            "pos_payment_context", "pos_receipt_refund"
        )
        val before = tables.associateWith { scalarLong("SELECT COUNT(*) FROM $it") }

        startResponse(startedOrder, "stock-start-$suffix", subject, issuer)
        cancelResponse(cancelledOrder, "No stock", "stock-cancel-$suffix", subject, issuer)

        val after = tables.associateWith { scalarLong("SELECT COUNT(*) FROM $it") }
        assertEquals(before, after, "Start and cancel must not write any stock, reservation, or payment row")
    }

    // Task 05.5 Chunk 6: startProductionRun. Each test plans and starts its own order in the confirmed database.
    // Runs are created only through startProductionRun. Direct SQL below changes only test-created orders and products.

    @Test
    fun startProductionRunOpensOneInProgressRunWithOneStartedEventAndOneLedgerRow() {
        assertConfirmedDatabase()
        val suffix = planSuffix()
        val subject = "run-subject-$suffix"
        val issuer = "run-issuer-$suffix"
        val key = "run-key-$suffix"
        val workOrderId = plannedOrder(suffix, subject, issuer)
        startResponse(workOrderId, "run-parent-start-$suffix", subject, issuer)
        val parentBefore = workOrderState(workOrderId)
        val parentUpdatedBefore = workOrderUpdatedAt(workOrderId)

        val run = runStartResponse(workOrderId, key, subject, issuer)

        val runDate = LocalDate.parse(run.getString("runDate"))
        assertTrue(runDate in setOf(LocalDate.now(ZoneOffset.UTC), LocalDate.now(ZoneOffset.UTC).minusDays(1)), "run date must be the UTC date at start")
        assertEquals("IN_PROGRESS", run.getString("status"))
        assertEquals("API", run.getString("recordOrigin"))
        assertNull(run.getValue("operatorId"), "API run starts must not carry a legacy operator label")
        assertNull(run.getValue("completedAt"))
        assertNull(run.getValue("yieldPercentage"))
        assertEquals(subject, run.getString("startedBySubject"))
        assertEquals(issuer, run.getString("startedByIssuer"))
        assertTrue(run.getString("startedAt") != null, "startedAt must be set by the start")
        assertDecimal(BigDecimal("0.000"), run.getBigDecimal("outputQuantity"))
        assertDecimal(BigDecimal("0.000"), run.getBigDecimal("scrapQuantity"))
        assertEquals(1L, runEventsFor(workOrderId))
        assertEquals(1L, openRunCountFor(workOrderId))
        assertEquals(1L, commandRowsForKey(key))
        assertEquals(201, ledgerResponseStatus(START_RUN_OP, key))
        assertEquals(parentBefore, workOrderState(workOrderId), "A run start must not change the work order")
        assertEquals(parentUpdatedBefore, workOrderUpdatedAt(workOrderId), "A run start must not touch the work order row")
    }

    @Test
    fun startProductionRunReplayWithTheSameKeyReturnsTheSavedRunAndWritesNothingNew() {
        assertConfirmedDatabase()
        val suffix = planSuffix()
        val subject = "run-replay-$suffix"
        val issuer = "run-replay-issuer-$suffix"
        val key = "run-replay-key-$suffix"
        val workOrderId = plannedOrder(suffix, subject, issuer)
        startResponse(workOrderId, "run-replay-start-$suffix", subject, issuer)

        val first = runStartResponse(workOrderId, key, subject, issuer)
        val second = runStartResponse(workOrderId, key, subject, issuer)

        assertEquals(first.getString("runId"), second.getString("runId"))
        assertEquals(first.getString("startedAt"), second.getString("startedAt"))
        assertEquals(1L, runCountFor(workOrderId))
        assertEquals(1L, runEventsFor(workOrderId))
        assertEquals(1L, commandRowsForKey(key))
    }

    @Test
    fun secondStartProductionRunWithANewKeyConflictsWhileARunIsOpen() {
        assertConfirmedDatabase()
        val suffix = planSuffix()
        val subject = "run-second-$suffix"
        val issuer = "run-second-issuer-$suffix"
        val workOrderId = plannedOrder(suffix, subject, issuer)
        startResponse(workOrderId, "run-second-start-$suffix", subject, issuer)
        runStartResponse(workOrderId, "run-second-a-$suffix", subject, issuer)
        val before = workOrderState(workOrderId)
        val newKey = "run-second-b-$suffix"

        assertFailsWith<ManufacturingWorkOrderConflict> { runStartResponse(workOrderId, newKey, subject, issuer) }

        assertEquals(1L, openRunCountFor(workOrderId))
        assertEquals(1L, runCountFor(workOrderId))
        assertEquals(1L, runEventsFor(workOrderId))
        assertEquals(0L, commandRowsForKey(newKey))
        assertEquals(before, workOrderState(workOrderId))
    }

    @Test
    fun startProductionRunSameKeyFromAnotherSubjectIsASeparateScopeAndConflictsWhileOpen() {
        assertConfirmedDatabase()
        val suffix = planSuffix()
        val key = "run-scope-key-$suffix"
        val subjectA = "run-scope-a-$suffix"
        val subjectB = "run-scope-b-$suffix"
        val issuer = "run-scope-issuer-$suffix"
        val workOrderId = plannedOrder(suffix, subjectA, issuer)
        startResponse(workOrderId, "run-scope-start-$suffix", subjectA, issuer)
        runStartResponse(workOrderId, key, subjectA, issuer)

        assertFailsWith<ManufacturingWorkOrderConflict> { runStartResponse(workOrderId, key, subjectB, issuer) }

        assertEquals(1L, runCountFor(workOrderId))
        assertEquals(1L, commandRowsForKey(key), "Only the first subject's ledger row may exist")
        assertEquals(0L, runLedgerRowsFor(key, subjectB), "The refused subject must leave no ledger row")
    }

    @Test
    fun startProductionRunRefusesPlannedCancelledAndCompletedOrdersWithoutWriting() {
        assertConfirmedDatabase()
        val suffix = planSuffix()
        val subject = "run-state-$suffix"
        val issuer = "run-state-issuer-$suffix"
        val planned = plannedOrder(suffix, subject, issuer)
        val cancelled = plannedOrder("$suffix-c", subject, issuer)
        cancelResponse(cancelled, "Not needed", "run-state-cancel-$suffix", subject, issuer)
        val completed = plannedOrder("$suffix-d", subject, issuer)
        startResponse(completed, "run-state-complete-start-$suffix", subject, issuer)
        activePool.preparedQuery(
            "UPDATE work_order SET status = 'COMPLETED'::work_order_status, actual_quantity = 0, " +
                "actual_end = timezone('utc', now()), completed_by_subject = $2, completed_by_issuer = $3 " +
                "WHERE work_order_id = $1"
        ).rxExecute(Tuple.of(completed, subject, issuer)).blockingGet()

        val orders = listOf(planned, cancelled, completed)
        val before = orders.associateWith { workOrderState(it) }
        orders.forEachIndexed { index, workOrderId ->
            val key = "run-state-$index-$suffix"
            assertFailsWith<ManufacturingWorkOrderConflict> { runStartResponse(workOrderId, key, subject, issuer) }
            assertEquals(0L, runCountFor(workOrderId))
            assertEquals(0L, commandRowsForKey(key))
        }
        orders.forEach { assertEquals(before.getValue(it), workOrderState(it)) }
    }

    @Test
    fun startProductionRunRefusesALegacyOrderWithoutWriting() {
        assertConfirmedDatabase()
        val suffix = planSuffix()
        val legacy = seed.legacyWorkOrderId
        val before = workOrderState(legacy)
        val runsBefore = runCountFor(legacy)
        val key = "run-legacy-$suffix"

        assertFailsWith<ManufacturingWorkOrderConflict> {
            runStartResponse(legacy, key, "legacy-run-$suffix", "legacy-run-issuer-$suffix")
        }

        assertEquals(before, workOrderState(legacy))
        assertEquals(runsBefore, runCountFor(legacy))
        assertEquals(0L, commandRowsForKey(key))
    }

    @Test
    fun startProductionRunRefusesAnUnusablePinnedSnapshotWithoutWriting() {
        assertConfirmedDatabase()
        val suffix = planSuffix()
        val subject = "run-snap-$suffix"
        val issuer = "run-snap-issuer-$suffix"
        val workOrderId = plannedOrder(suffix, subject, issuer)
        startResponse(workOrderId, "run-snap-start-$suffix", subject, issuer)
        // A JSON array is valid JSON but is not a snapshot object, so the pinned snapshot cannot be read.
        activePool.preparedQuery("UPDATE work_order SET execution_snapshot = '[]'::json WHERE work_order_id = $1")
            .rxExecute(Tuple.of(workOrderId)).blockingGet()
        val before = workOrderState(workOrderId)
        val key = "run-snap-key-$suffix"

        assertFailsWith<ManufacturingWorkOrderConflict> { runStartResponse(workOrderId, key, subject, issuer) }

        assertEquals(before, workOrderState(workOrderId))
        assertEquals(0L, runCountFor(workOrderId))
        assertEquals(0L, commandRowsForKey(key))
    }

    @Test
    fun startProductionRunRefusesAnInactiveProductOrLocationAndReadsStayAllowed() {
        assertConfirmedDatabase()
        val suffix = planSuffix()
        val subject = "run-inactive-$suffix"
        val issuer = "run-inactive-issuer-$suffix"
        val (productId, bomId) = createActiveBom(suffix, "rinact")
        val productOrder = plannedOrder(suffix, subject, issuer, bomId)
        startResponse(productOrder, "run-inactive-start-$suffix", subject, issuer)
        val productBefore = workOrderState(productOrder)
        val productKey = "run-inactive-product-$suffix"
        activePool.preparedQuery("UPDATE product SET active = false WHERE product_id = $1")
            .rxExecute(Tuple.of(productId)).blockingGet()
        try {
            assertFailsWith<ManufacturingWorkOrderConflict> { runStartResponse(productOrder, productKey, subject, issuer) }
            assertEquals(0L, runCountFor(productOrder))
            assertEquals(0L, commandRowsForKey(productKey))
            assertEquals(productBefore, workOrderState(productOrder))
            assertEquals("IN_PROGRESS", repository.getWorkOrder(productOrder, setOf(seed.locationId)).blockingGet().getString("status"))
        } finally {
            activePool.preparedQuery("UPDATE product SET active = true WHERE product_id = $1")
                .rxExecute(Tuple.of(productId)).blockingGet()
        }

        val location = createLocation("RL-$suffix", "PRODUCTION", true)
        val locationGrant = setOf(location)
        val locationOrder = planResponse(
            seed.bomId, location, "2.000", PLAN_START, PLAN_END, "run-inactive-loc-plan-$suffix", subject, issuer
        ).getString("workOrderId")
        startResponse(locationOrder, "run-inactive-loc-start-$suffix", subject, issuer, locationGrant)
        val locationKey = "run-inactive-loc-$suffix"
        activePool.preparedQuery("UPDATE location SET is_active = false WHERE location_id = $1")
            .rxExecute(Tuple.of(location)).blockingGet()
        try {
            assertFailsWith<ManufacturingWorkOrderConflict> { runStartResponse(locationOrder, locationKey, subject, issuer, locationGrant) }
            assertEquals(0L, runCountFor(locationOrder))
            assertEquals(0L, commandRowsForKey(locationKey))
            assertEquals("IN_PROGRESS", repository.getWorkOrder(locationOrder, locationGrant).blockingGet().getString("status"))
        } finally {
            activePool.preparedQuery("UPDATE location SET is_active = true WHERE location_id = $1")
                .rxExecute(Tuple.of(location)).blockingGet()
        }
    }

    @Test
    fun startProductionRunOutsideTheGrantIsNotFoundAndAnEmptyGrantIsForbidden() {
        assertConfirmedDatabase()
        val suffix = planSuffix()
        val subject = "run-grant-$suffix"
        val issuer = "run-grant-issuer-$suffix"
        val workOrderId = plannedOrder(suffix, subject, issuer)
        startResponse(workOrderId, "run-grant-start-$suffix", subject, issuer)
        val outside = setOf(seed.otherLocationId)
        val outsideKey = "run-grant-out-$suffix"
        val emptyKey = "run-grant-empty-$suffix"

        assertFailsWith<ManufacturingWorkOrderNotFound> { runStartResponse(workOrderId, outsideKey, subject, issuer, outside) }
        assertFailsWith<ManufacturingWorkOrderForbidden> { runStartResponse(workOrderId, emptyKey, subject, issuer, emptySet()) }

        assertEquals(0L, runCountFor(workOrderId))
        assertEquals(0L, commandRowsForKey(outsideKey))
        assertEquals(0L, commandRowsForKey(emptyKey))
    }

    @Test
    fun invalidStartProductionRunInputIsRefusedBeforeAnyWrite() {
        assertConfirmedDatabase()
        val suffix = planSuffix()
        val subject = "run-invalid-$suffix"
        val issuer = "run-invalid-issuer-$suffix"
        val workOrderId = plannedOrder(suffix, subject, issuer)
        startResponse(workOrderId, "run-invalid-start-$suffix", subject, issuer)
        val grant = setOf(seed.locationId)
        val uuidKey = "run-invalid-uuid-$suffix"

        assertFailsWith<ManufacturingWorkOrderValidation> {
            repository.startProductionRun("not-a-uuid", uuidKey, subject, issuer, PLAN_ORG, grant).blockingGet()
        }
        assertFailsWith<ManufacturingWorkOrderValidation> {
            repository.startProductionRun(workOrderId, "   ", subject, issuer, PLAN_ORG, grant).blockingGet()
        }
        assertFailsWith<ManufacturingWorkOrderValidation> {
            repository.startProductionRun(workOrderId, "k".repeat(129), subject, issuer, PLAN_ORG, grant).blockingGet()
        }

        assertEquals(0L, runCountFor(workOrderId))
        assertEquals(0L, commandRowsForKey(uuidKey))
    }

    @Test
    fun startProductionRunFailureAfterTheRunInsertRollsBackTheRunEventAndLedger() {
        assertConfirmedDatabase()
        val suffix = planSuffix()
        val issuer = "run-injected-issuer-$suffix"
        val key = "run-injected-key-$suffix"
        val workOrderId = plannedOrder(suffix, "run-injected-owner-$suffix", issuer)
        startResponse(workOrderId, "run-injected-start-$suffix", "run-injected-owner-$suffix", issuer)
        val before = workOrderState(workOrderId)

        // Test-only failure injection: a BEFORE INSERT trigger on production_run_event fails the event write after the
        // run INSERT. It is created and dropped in this disposable database.
        activePool.query(
            """
            CREATE OR REPLACE FUNCTION task055_run_event_inject_failure() RETURNS trigger LANGUAGE plpgsql AS ${'$'}${'$'}
            BEGIN
                IF NEW.actor_subject = 'task055-inject-run' THEN
                    RAISE EXCEPTION 'task055 injected run failure';
                END IF;
                RETURN NEW;
            END;
            ${'$'}${'$'}
            """.trimIndent()
        ).rxExecute().blockingGet()
        activePool.query(
            "CREATE TRIGGER task055_run_event_inject_failure BEFORE INSERT ON production_run_event " +
                "FOR EACH ROW EXECUTE FUNCTION task055_run_event_inject_failure()"
        ).rxExecute().blockingGet()
        try {
            val error = assertFailsWith<Throwable> { runStartResponse(workOrderId, key, RUN_START_SUBJECT_INJECTED, issuer) }
            assertFalse(error is ManufacturingWorkOrderConflict, "An internal failure must not be reported as a conflict")
            assertTrue(
                generateSequence(error) { it.cause }.any { it.message?.contains("task055 injected run failure") == true },
                "The injected failure must be the cause: ${error.message}"
            )
            assertEquals(0L, runCountFor(workOrderId))
            assertEquals(0L, commandRowsForKey(key))
            assertEquals(0L, scalarLong("SELECT COUNT(*) FROM production_run_event WHERE actor_subject = $1", RUN_START_SUBJECT_INJECTED))
            assertEquals(before, workOrderState(workOrderId))
        } finally {
            activePool.query("DROP TRIGGER IF EXISTS task055_run_event_inject_failure ON production_run_event").rxExecute().blockingGet()
            activePool.query("DROP FUNCTION IF EXISTS task055_run_event_inject_failure()").rxExecute().blockingGet()
        }
    }

    @Test
    fun cancelAfterAStartedRunConflictsAndChangesNothing() {
        assertConfirmedDatabase()
        val suffix = planSuffix()
        val subject = "run-cancel-$suffix"
        val issuer = "run-cancel-issuer-$suffix"
        val workOrderId = plannedOrder(suffix, subject, issuer)
        startResponse(workOrderId, "run-cancel-start-$suffix", subject, issuer)
        runStartResponse(workOrderId, "run-cancel-run-$suffix", subject, issuer)
        val before = workOrderState(workOrderId)
        val cancelKey = "run-cancel-cancel-$suffix"

        assertFailsWith<ManufacturingWorkOrderConflict> { cancelResponse(workOrderId, "After run", cancelKey, subject, issuer) }

        assertEquals(before, workOrderState(workOrderId))
        assertEquals(0L, commandRowsForKey(cancelKey))
        assertEquals(1L, runCountFor(workOrderId))
    }

    @Test
    fun startProductionRunWritesNoStockReservationOrPaymentRows() {
        assertConfirmedDatabase()
        val suffix = planSuffix()
        val subject = "run-stock-$suffix"
        val issuer = "run-stock-issuer-$suffix"
        val workOrderId = plannedOrder(suffix, subject, issuer)
        startResponse(workOrderId, "run-stock-start-$suffix", subject, issuer)
        val tables = listOf(
            "inventory_movement", "inventory_reservation", "payment", "receipt",
            "pos_payment_context", "pos_receipt_refund"
        )
        val before = tables.associateWith { scalarLong("SELECT COUNT(*) FROM $it") }

        runStartResponse(workOrderId, "run-stock-run-$suffix", subject, issuer)

        val after = tables.associateWith { scalarLong("SELECT COUNT(*) FROM $it") }
        assertEquals(before, after, "A run start must not write any stock, reservation, or payment row")
    }

    @Test
    fun openRunIndexViolationIsRecognisedByItsIndexName() {
        assertConfirmedDatabase()
        val suffix = planSuffix()
        val subject = "run-index-$suffix"
        val issuer = "run-index-issuer-$suffix"
        val workOrderId = plannedOrder(suffix, subject, issuer)
        startResponse(workOrderId, "run-index-start-$suffix", subject, issuer)
        runStartResponse(workOrderId, "run-index-run-$suffix", subject, issuer)

        // A second IN_PROGRESS row bypasses the explicit count, so the partial unique index must refuse it.
        val error = assertFailsWith<Throwable> {
            activePool.preparedQuery(
                """
                INSERT INTO production_run (run_id, work_order_id, run_date, operator_id, material_consumed,
                    output_quantity, scrap_quantity, status, created_at, updated_at, api_contract_version,
                    started_at, completed_at, started_by_subject, started_by_issuer, completed_by_subject, completed_by_issuer)
                VALUES ($1, $2, (timezone('utc', now()))::date, NULL, NULL, 0, 0, 'IN_PROGRESS'::run_status,
                    timezone('utc', now()), timezone('utc', now()), 1, timezone('utc', now()), NULL, $3, $4, NULL, NULL)
                """.trimIndent()
            ).rxExecute(Tuple.from(listOf(UUID.randomUUID().toString(), workOrderId, subject, issuer))).blockingGet()
        }

        assertTrue(repository.isOpenRunUniqueViolation(error), "The open-run index violation must be recognised: ${error.message}")
        assertEquals(1L, openRunCountFor(workOrderId))
    }

    @Test
    fun twoConcurrentStartsOnOneOrderCreateExactlyOneRun() {
        assertConfirmedDatabase()
        val suffix = planSuffix()
        val subject = "run-race-$suffix"
        val issuer = "run-race-issuer-$suffix"
        val workOrderId = plannedOrder(suffix, subject, issuer)
        startResponse(workOrderId, "run-race-start-$suffix", subject, issuer)
        val keyA = "run-race-a-$suffix"
        val keyB = "run-race-b-$suffix"

        val (first, second) = raceTwo(
            { runStartResponse(workOrderId, keyA, subject, issuer) },
            { runStartResponse(workOrderId, keyB, subject, issuer) }
        )

        val outcomes = listOf(first, second)
        assertEquals(1, outcomes.count { it.isSuccess }, "Exactly one concurrent start may commit: ${outcomes.map { it.exceptionOrNull() }}")
        val loser = outcomes.single { it.isFailure }.exceptionOrNull()
        assertTrue(loser is ManufacturingWorkOrderConflict, "The loser must receive the run-open conflict: $loser")
        assertEquals(1L, openRunCountFor(workOrderId))
        assertEquals(1L, runCountFor(workOrderId))
        assertEquals(1L, runEventsFor(workOrderId))
        val winnerKey = if (first.isSuccess) keyA else keyB
        val loserKey = if (first.isSuccess) keyB else keyA
        assertEquals(1L, commandRowsForKey(winnerKey))
        assertEquals(0L, commandRowsForKey(loserKey), "The loser's ledger claim must roll back with its transaction")
    }

    @Test
    fun concurrentSameKeyStartsReturnOneSavedRunAndWriteOneLedgerRow() {
        assertConfirmedDatabase()
        val suffix = planSuffix()
        val subject = "run-race-same-$suffix"
        val issuer = "run-race-same-issuer-$suffix"
        val workOrderId = plannedOrder(suffix, subject, issuer)
        startResponse(workOrderId, "run-race-same-start-$suffix", subject, issuer)
        val key = "run-race-same-key-$suffix"

        val (first, second) = raceTwo(
            { runStartResponse(workOrderId, key, subject, issuer) },
            { runStartResponse(workOrderId, key, subject, issuer) }
        )

        assertTrue(
            first.isSuccess && second.isSuccess,
            "Both same-key calls must return the saved run: ${first.exceptionOrNull()} ${second.exceptionOrNull()}"
        )
        assertEquals(first.getOrThrow().getString("runId"), second.getOrThrow().getString("runId"))
        assertEquals(1L, runCountFor(workOrderId))
        assertEquals(1L, runEventsFor(workOrderId))
        assertEquals(1L, commandRowsForKey(key))
    }

    @Test
    fun cancelRacingARunStartCommitsExactlyOneOutcome() {
        assertConfirmedDatabase()
        val suffix = planSuffix()
        val subject = "run-cancel-race-$suffix"
        val issuer = "run-cancel-race-issuer-$suffix"
        val workOrderId = plannedOrder(suffix, subject, issuer)
        startResponse(workOrderId, "run-cancel-race-start-$suffix", subject, issuer)
        val runKey = "run-cancel-race-run-$suffix"
        val cancelKey = "run-cancel-race-cancel-$suffix"

        val (runOutcome, cancelOutcome) = raceTwo(
            { runStartResponse(workOrderId, runKey, subject, issuer) },
            { cancelResponse(workOrderId, "Race reason", cancelKey, subject, issuer) }
        )

        assertEquals(1, listOf(runOutcome, cancelOutcome).count { it.isSuccess }, "Exactly one of run start and cancel may commit")
        if (runOutcome.isSuccess) {
            assertTrue(cancelOutcome.exceptionOrNull() is ManufacturingWorkOrderConflict, "Cancel must lose to an open run: ${cancelOutcome.exceptionOrNull()}")
            assertEquals("IN_PROGRESS", workOrderState(workOrderId)["status"])
            assertEquals(1L, runCountFor(workOrderId))
            assertEquals(1L, commandRowsForKey(runKey))
            assertEquals(0L, commandRowsForKey(cancelKey))
        } else {
            assertTrue(runOutcome.exceptionOrNull() is ManufacturingWorkOrderConflict, "Run start must lose to a cancelled order: ${runOutcome.exceptionOrNull()}")
            assertEquals("CANCELLED", workOrderState(workOrderId)["status"])
            assertEquals(0L, runCountFor(workOrderId))
            assertEquals(0L, commandRowsForKey(runKey))
            assertEquals(1L, commandRowsForKey(cancelKey))
        }
    }

    /** Runs two operations on two pool connections, released together by a barrier. Each outcome is captured, not thrown. */
    private fun <T> raceTwo(first: () -> T, second: () -> T): Pair<Result<T>, Result<T>> {
        val executor = Executors.newFixedThreadPool(2)
        try {
            val barrier = CyclicBarrier(2)
            val a = executor.submit(Callable { barrier.await(30, TimeUnit.SECONDS); runCatching { first() } })
            val b = executor.submit(Callable { barrier.await(30, TimeUnit.SECONDS); runCatching { second() } })
            return a.get(90, TimeUnit.SECONDS) to b.get(90, TimeUnit.SECONDS)
        } finally {
            executor.shutdownNow()
        }
    }

    private fun runStartResponse(
        workOrderId: String,
        key: String,
        subject: String,
        issuer: String,
        grant: Set<String> = setOf(seed.locationId)
    ): JsonObject = repository.startProductionRun(workOrderId, key, subject, issuer, PLAN_ORG, grant).blockingGet()

    private fun runCountFor(workOrderId: String): Long =
        scalarLong("SELECT COUNT(*) FROM production_run WHERE work_order_id = $1", workOrderId)

    private fun openRunCountFor(workOrderId: String): Long =
        scalarLong("SELECT COUNT(*) FROM production_run WHERE work_order_id = $1 AND status = 'IN_PROGRESS'::run_status", workOrderId)

    /** STARTED run events of every run of one order. */
    private fun runEventsFor(workOrderId: String): Long = scalarLong(
        "SELECT COUNT(*) FROM production_run_event e JOIN production_run r ON r.run_id = e.run_id " +
            "WHERE r.work_order_id = $1 AND e.event_type = 'STARTED'",
        workOrderId
    )

    private fun runLedgerRowsFor(key: String, subject: String): Long = scalarLong(
        "SELECT COUNT(*) FROM manufacturing_command_ledger WHERE operation_id = 'startProductionRun' " +
            "AND idempotency_key = $1 AND actor_subject = $2",
        key,
        subject
    )

    private fun workOrderUpdatedAt(workOrderId: String): String? =
        activePool.preparedQuery("SELECT updated_at::text AS updated_at FROM work_order WHERE work_order_id = $1")
            .rxExecute(Tuple.of(workOrderId))
            .blockingGet()
            .first()
            .getString("updated_at")

    /** Plans one order at the seed location with the seed BOM, or with the given BOM. */
    private fun plannedOrder(suffix: String, subject: String, issuer: String, bomId: String = seed.bomId): String =
        planResponse(
            bomId, seed.locationId, "10.000", PLAN_START, PLAN_END, "plan-for-$suffix-${UUID.randomUUID()}", subject, issuer
        ).getString("workOrderId")

    private fun startResponse(
        workOrderId: String,
        key: String,
        subject: String,
        issuer: String,
        grant: Set<String> = setOf(seed.locationId)
    ): JsonObject = repository.startWorkOrder(workOrderId, key, subject, issuer, PLAN_ORG, grant).blockingGet()

    private fun cancelResponse(
        workOrderId: String,
        reason: String,
        key: String,
        subject: String,
        issuer: String,
        grant: Set<String> = setOf(seed.locationId)
    ): JsonObject = repository.cancelWorkOrder(
        workOrderId, JsonObject().put("reason", reason), key, subject, issuer, PLAN_ORG, grant
    ).blockingGet()

    private fun assertConfirmedDatabase() {
        ManufacturingWorkOrderReadFixtures.assertCurrentDatabase(
            activePool,
            requireNotNull(ManufacturingWorkOrderReadFixtures.disposableDatabaseName())
        )
    }

    private fun eventCount(workOrderId: String, eventType: String): Long = scalarLong(
        "SELECT COUNT(*) FROM work_order_event WHERE work_order_id = $1 AND event_type = $2",
        workOrderId,
        eventType
    )

    private fun eventFromStatus(workOrderId: String, eventType: String): String? =
        activePool.preparedQuery(
            "SELECT from_status::text AS from_status FROM work_order_event WHERE work_order_id = $1 AND event_type = $2"
        ).rxExecute(Tuple.from(listOf(workOrderId, eventType))).blockingGet().first().getString("from_status")

    private fun commandRowsForKey(key: String): Long =
        scalarLong("SELECT COUNT(*) FROM manufacturing_command_ledger WHERE idempotency_key = $1", key)

    private fun ledgerResponseStatus(operationId: String, key: String): Int? =
        activePool.preparedQuery(
            "SELECT response_status FROM manufacturing_command_ledger WHERE operation_id = $1 AND idempotency_key = $2"
        ).rxExecute(Tuple.from(listOf(operationId, key))).blockingGet().first().getInteger("response_status")

    /** The columns a start or cancel may change, read as text so that every nullable value compares exactly. */
    private fun workOrderState(workOrderId: String): Map<String, String?> {
        val row = activePool.preparedQuery(
            "SELECT status::text AS status, actual_start::text AS actual_start, actual_end::text AS actual_end, " +
                "actual_quantity::text AS actual_quantity, cancellation_reason, started_by_subject, started_by_issuer, " +
                "cancelled_by_subject, cancelled_by_issuer FROM work_order WHERE work_order_id = $1"
        ).rxExecute(Tuple.of(workOrderId)).blockingGet().first()
        return listOf(
            "status", "actual_start", "actual_end", "actual_quantity", "cancellation_reason",
            "started_by_subject", "started_by_issuer", "cancelled_by_subject", "cancelled_by_issuer"
        ).associateWith { row.getString(it) }
    }

    /** Test-only run row for a test-created order. The Chunk 3 fixture helper is private, so the same columns are written here. */
    private fun insertTestRun(workOrderId: String) {
        activePool.preparedQuery(
            """
            INSERT INTO production_run (run_id, work_order_id, run_date, operator_id, material_consumed,
                output_quantity, scrap_quantity, status, created_at, updated_at, api_contract_version,
                started_at, completed_at, started_by_subject, started_by_issuer, completed_by_subject, completed_by_issuer)
            VALUES ($1, $2, CURRENT_DATE, NULL, NULL, 0, 0, 'IN_PROGRESS'::run_status,
                timezone('utc', now()), timezone('utc', now()), 1,
                timezone('utc', now()), NULL, 'task055-run-starter', 'task055-run-issuer', NULL, NULL)
            """.trimIndent()
        ).rxExecute(Tuple.from(listOf(UUID.randomUUID().toString(), workOrderId))).blockingGet()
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
