package com.literp.test

import io.vertx.rxjava3.sqlclient.Pool
import io.vertx.rxjava3.sqlclient.Tuple
import org.junit.jupiter.api.Assumptions.assumeTrue
import java.math.BigDecimal
import java.time.LocalDate
import java.time.LocalDateTime
import java.util.UUID

/**
 * Task 05.5 Chunk 3 read-test fixtures, authorized for the disposable literp_task055_<UTC14> database only
 * (G3-C). Seed IDs are re-queried at test time. API-shaped rows are inserted only after the exact
 * database name is confirmed, and the owning test class removes them.
 */
object ManufacturingWorkOrderReadFixtures {
    const val SKIP_REASON =
        "Work-order read tests need LITERP_TEST_PG_DATABASE and LITERP_PG_DATABASE set to the same literp_task055_<UTC14> database (G3-B); skipped so literp_test is not used"

    private val DISPOSABLE_NAME = Regex("""literp_task055_\d{14}""")

    data class Seed(
        val locationId: String,
        val otherLocationId: String,
        val productId: String,
        val bomId: String,
        val legacyWorkOrderId: String,
        val legacyRunId: String,
        val legacyLocationWorkOrderCount: Long
    )

    data class ApiFixtures(
        val inProgressWorkOrderId: String,
        val firstRunId: String,
        val inProgressRunId: String,
        val allScrapWorkOrderId: String,
        val allScrapRunId: String,
        val zeroAttemptedWorkOrderId: String,
        val zeroAttemptedRunId: String,
        val workOrderIds: List<String>,
        val runIds: List<String>
    )

    /** Returns the disposable name only when both application and test variables name the same confirmed database. */
    fun disposableDatabaseName(): String? {
        val testName = System.getenv("LITERP_TEST_PG_DATABASE")
        val appName = System.getenv("LITERP_PG_DATABASE")
        return testName?.takeIf { DISPOSABLE_NAME.matches(it) && it == appName }
    }

    fun requireDisposableDatabase(): String {
        val name = disposableDatabaseName()
        assumeTrue(name != null, SKIP_REASON)
        return requireNotNull(name)
    }

    fun assertCurrentDatabase(pool: Pool, expected: String) {
        val actual = pool.preparedQuery("SELECT current_database() AS name").rxExecute().blockingGet()
            .first().getString("name")
        check(actual == expected) { "Connected database is not the confirmed disposable database" }
    }

    fun loadSeed(pool: Pool): Seed {
        val legacy = pool.preparedQuery(
            "SELECT work_order_id, location_id, product_id, bom_id FROM work_order " +
                "WHERE api_contract_version IS NULL ORDER BY work_order_number LIMIT 1"
        ).rxExecute().blockingGet().first()
        val locationId = legacy.getString("location_id")
        val workOrderId = legacy.getString("work_order_id")
        val run = pool.preparedQuery("SELECT run_id FROM production_run WHERE work_order_id = $1 ORDER BY run_id LIMIT 1")
            .rxExecute(Tuple.of(workOrderId)).blockingGet().first()
        val other = pool.preparedQuery("SELECT location_id FROM location WHERE location_id <> $1 ORDER BY location_id LIMIT 1")
            .rxExecute(Tuple.of(locationId)).blockingGet().first()
        val count = pool.preparedQuery("SELECT COUNT(*) AS total FROM work_order WHERE location_id = $1")
            .rxExecute(Tuple.of(locationId)).blockingGet().first().getLong("total")
        return Seed(
            locationId = locationId,
            otherLocationId = other.getString("location_id"),
            productId = legacy.getString("product_id"),
            bomId = legacy.getString("bom_id"),
            legacyWorkOrderId = workOrderId,
            legacyRunId = run.getString("run_id"),
            legacyLocationWorkOrderCount = count
        )
    }

    fun createApiFixtures(pool: Pool, seed: Seed): ApiFixtures {
        val suffix = UUID.randomUUID().toString().substring(0, 8)
        val inProgressId = UUID.randomUUID().toString()
        val allScrapId = UUID.randomUUID().toString()
        val zeroId = UUID.randomUUID().toString()
        val firstRun = UUID.randomUUID().toString()
        val inProgressRun = UUID.randomUUID().toString()
        val allScrapRun = UUID.randomUUID().toString()
        val zeroRun = UUID.randomUUID().toString()
        val snapshot = """{"fixture":"task055-chunk3"}"""

        // Work order A: two completed runs (8+2, 3+0) and one open run. Weighted yield is 11/13.
        insertWorkOrder(
            pool, inProgressId, "WO-T055-A-$suffix", seed, "10.000", null, "IN_PROGRESS",
            LocalDateTime.of(2027, 1, 15, 8, 0), LocalDateTime.of(2027, 1, 15, 8, 5),
            LocalDateTime.of(2027, 1, 16, 8, 0), null, "fixture-operator", "fixture-issuer", snapshot
        )
        insertRun(pool, firstRun, inProgressId, "8.000", "2.000", "COMPLETED", LocalDate.of(2027, 1, 15),
            LocalDateTime.of(2027, 1, 15, 8, 5), LocalDateTime.of(2027, 1, 15, 10, 0))
        insertRun(pool, UUID.randomUUID().toString(), inProgressId, "3.000", "0.000", "COMPLETED", LocalDate.of(2027, 1, 15),
            LocalDateTime.of(2027, 1, 15, 10, 5), LocalDateTime.of(2027, 1, 15, 11, 0))
        insertRun(pool, inProgressRun, inProgressId, "0.000", "0.000", "IN_PROGRESS", LocalDate.of(2027, 1, 15),
            LocalDateTime.of(2027, 1, 15, 11, 5), null)

        // Work order B: one all-scrap completed run. Yield is 0.00 because something was attempted.
        insertWorkOrder(
            pool, allScrapId, "WO-T055-B-$suffix", seed, "5.000", "0.000", "COMPLETED",
            LocalDateTime.of(2027, 1, 17, 8, 0), LocalDateTime.of(2027, 1, 17, 8, 0),
            LocalDateTime.of(2027, 1, 17, 16, 0), LocalDateTime.of(2027, 1, 17, 12, 0), null, null, null
        )
        insertRun(pool, allScrapRun, allScrapId, "0.000", "5.000", "COMPLETED", LocalDate.of(2027, 1, 17),
            LocalDateTime.of(2027, 1, 17, 8, 0), LocalDateTime.of(2027, 1, 17, 12, 0))

        // Work order C: only an open run with zero quantities. Nothing was attempted, so yield is null.
        insertWorkOrder(
            pool, zeroId, "WO-T055-C-$suffix", seed, "4.000", null, "IN_PROGRESS",
            LocalDateTime.of(2027, 1, 18, 8, 0), LocalDateTime.of(2027, 1, 18, 8, 0),
            LocalDateTime.of(2027, 1, 18, 16, 0), null, null, null, null
        )
        insertRun(pool, zeroRun, zeroId, "0.000", "0.000", "IN_PROGRESS", LocalDate.of(2027, 1, 18),
            LocalDateTime.of(2027, 1, 18, 8, 0), null)

        return ApiFixtures(
            inProgressWorkOrderId = inProgressId,
            firstRunId = firstRun,
            inProgressRunId = inProgressRun,
            allScrapWorkOrderId = allScrapId,
            allScrapRunId = allScrapRun,
            zeroAttemptedWorkOrderId = zeroId,
            zeroAttemptedRunId = zeroRun,
            workOrderIds = listOf(inProgressId, allScrapId, zeroId),
            runIds = listOf(firstRun, inProgressRun, allScrapRun, zeroRun)
        )
    }

    /** Removes only the rows this helper created, runs before their work orders. */
    fun deleteApiFixtures(pool: Pool, fixtures: ApiFixtures?) {
        if (fixtures == null) {
            return
        }
        fixtures.workOrderIds.forEach { workOrderId ->
            pool.preparedQuery("DELETE FROM production_run WHERE work_order_id = $1")
                .rxExecute(Tuple.of(workOrderId)).blockingGet()
            pool.preparedQuery("DELETE FROM work_order WHERE work_order_id = $1")
                .rxExecute(Tuple.of(workOrderId)).blockingGet()
        }
    }

    private fun insertWorkOrder(
        pool: Pool,
        workOrderId: String,
        number: String,
        seed: Seed,
        plannedQuantity: String,
        actualQuantity: String?,
        status: String,
        plannedStart: LocalDateTime,
        actualStart: LocalDateTime?,
        plannedEnd: LocalDateTime,
        actualEnd: LocalDateTime?,
        startedBySubject: String?,
        startedByIssuer: String?,
        executionSnapshot: String?
    ) {
        pool.preparedQuery(
            """
            INSERT INTO work_order (work_order_id, work_order_number, product_id, bom_id, location_id,
                planned_quantity, actual_quantity, status, planned_start, actual_start, planned_end, actual_end,
                notes, created_at, updated_at, api_contract_version, started_by_subject, started_by_issuer,
                execution_snapshot)
            VALUES ($1, $2, $3, $4, $5, $6, $7, $8::work_order_status, $9, $10, $11, $12, NULL,
                timezone('utc', now()), timezone('utc', now()), 1, $13, $14, $15::json)
            """.trimIndent()
        ).rxExecute(
            Tuple.from(
                listOf(
                    workOrderId,
                    number,
                    seed.productId,
                    seed.bomId,
                    seed.locationId,
                    BigDecimal(plannedQuantity),
                    actualQuantity?.let { BigDecimal(it) },
                    status,
                    plannedStart,
                    actualStart,
                    plannedEnd,
                    actualEnd,
                    startedBySubject,
                    startedByIssuer,
                    executionSnapshot
                )
            )
        ).blockingGet()
    }

    private fun insertRun(
        pool: Pool,
        runId: String,
        workOrderId: String,
        outputQuantity: String,
        scrapQuantity: String,
        status: String,
        runDate: LocalDate,
        startedAt: LocalDateTime?,
        completedAt: LocalDateTime?
    ) {
        pool.preparedQuery(
            """
            INSERT INTO production_run (run_id, work_order_id, run_date, operator_id, material_consumed,
                output_quantity, scrap_quantity, status, created_at, updated_at, api_contract_version,
                started_at, completed_at, started_by_subject, started_by_issuer, completed_by_subject, completed_by_issuer)
            VALUES ($1, $2, $3, NULL, NULL, $4, $5, $6::run_status,
                timezone('utc', now()), timezone('utc', now()), 1, $7, $8, $9, $10, $11, $12)
            """.trimIndent()
        ).rxExecute(
            Tuple.from(
                listOf(
                    runId,
                    workOrderId,
                    runDate,
                    BigDecimal(outputQuantity),
                    BigDecimal(scrapQuantity),
                    status,
                    startedAt,
                    completedAt,
                    if (startedAt != null) "fixture-operator" else null,
                    if (startedAt != null) "fixture-issuer" else null,
                    if (completedAt != null) "fixture-operator" else null,
                    if (completedAt != null) "fixture-issuer" else null
                )
            )
        ).blockingGet()
    }
}
