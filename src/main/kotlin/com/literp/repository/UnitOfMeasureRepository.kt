package com.literp.repository

import com.literp.common.ErrorCodes
import io.reactivex.rxjava3.core.Single
import io.vertx.core.json.JsonObject
import io.vertx.rxjava3.sqlclient.Pool
import io.vertx.rxjava3.sqlclient.Row
import io.vertx.rxjava3.sqlclient.SqlConnection
import io.vertx.rxjava3.sqlclient.Tuple
import java.util.UUID

class UnitOfMeasureRepository(pool: Pool) : BaseRepository(pool, UnitOfMeasureRepository::class.java) {

    fun listUnitOfMeasures(page: Int, size: Int, sort: String): Single<JsonObject> {
        val offset = page * size
        val parts = sort.split(",")
        val rawField = parts.getOrNull(0)?.trim() ?: "code"
        val rawOrder = parts.getOrNull(1)?.trim()?.uppercase() ?: "ASC"

        val sortField = when (rawField.lowercase()) {
            "code" -> "code"
            "name" -> "name"
            "createdat", "created_at" -> "created_at"
            "updatedat", "updated_at" -> "updated_at"
            else -> "code"
        }

        val sortOrder = if (rawOrder == "ASC" || rawOrder == "DESC") rawOrder else "ASC"

        val query = "SELECT COUNT(*) as total FROM unit_of_measure WHERE true"
        val dataQuery = """
            SELECT uom_id, code, name, base_unit, created_at, updated_at
            FROM unit_of_measure
            ORDER BY $sortField $sortOrder
            LIMIT $size OFFSET $offset
        """.trimIndent()

        var total = 0

        return pool.preparedQuery(query)
            .rxExecute()
            .flatMap { countResult ->
                total = countResult.first().getInteger("total")
                pool.preparedQuery(dataQuery)
                    .rxExecute()
            }
            .map { result ->
                val data = result.map { row ->
                    JsonObject()
                        .put("uomId", row.getString("uom_id"))
                        .put("code", row.getString("code"))
                        .put("name", row.getString("name"))
                        .put("baseUnit", row.getString("base_unit"))
                        .put("createdAt", row.getLocalDateTime("created_at").toString())
                        .put("updatedAt", row.getLocalDateTime("updated_at").toString())
                }

                JsonObject()
                    .put("data", data)
                    .put("pagination", JsonObject()
                        .put("page", page)
                        .put("size", size)
                        .put("totalElements", total)
                        .put("totalPages", (total + size - 1) / size)
                    )
            }
    }

    fun createUnitOfMeasure(code: String, name: String, baseUnit: String?): Single<JsonObject> {
        val uomId = UUID.randomUUID().toString()
        val query = """
            INSERT INTO unit_of_measure (uom_id, code, name, base_unit, created_at, updated_at)
            VALUES ($1, $2, $3, $4, NOW(), NOW())
        """.trimIndent()

        return pool.preparedQuery(query)
            .rxExecute(Tuple.of(uomId, code, name, baseUnit))
            .map {
                JsonObject()
                    .put("uomId", uomId)
                    .put("code", code)
                    .put("name", name)
                    .put("baseUnit", baseUnit)
            }
    }

    fun getUnitOfMeasure(uomId: String): Single<JsonObject> {
        val query = """
            SELECT uom_id, code, name, base_unit, created_at, updated_at
            FROM unit_of_measure
            WHERE uom_id = $1
        """.trimIndent()

        return pool.preparedQuery(query)
            .rxExecute(Tuple.of(uomId))
            .flatMap { result ->
                if (result.size() == 0) {
                    Single.error(Exception(ErrorCodes.fromStatus(404)))
                } else {
                    val row = result.first()
                    Single.just(JsonObject()
                        .put("uomId", row.getString("uom_id"))
                        .put("code", row.getString("code"))
                        .put("name", row.getString("name"))
                        .put("baseUnit", row.getString("base_unit"))
                        .put("createdAt", row.getLocalDateTime("created_at").toString())
                        .put("updatedAt", row.getLocalDateTime("updated_at").toString())
                    )
                }
            }
    }

    /**
     * W-9 guard: a change to base_unit is refused (409) while any product whose base UOM is this unit
     * is referenced by a bill of material (finished or component) or a work order. Name-only updates and
     * unchanged base_unit values are not guarded. The graph advisory lock is taken first, the UOM row is
     * locked, and then (only on a base_unit change) the referencing products are locked so that a
     * concurrent reference cannot be committed between the check and the update.
     */
    fun updateUnitOfMeasure(uomId: String, name: String, baseUnit: String?): Single<JsonObject> = inTransaction { connection ->
        takeGraphLockForUnitOfMeasure(connection)
            .flatMap { lockUnitOfMeasure(connection, uomId) }
            .flatMap { current ->
                if (current.getString("base_unit") == baseUnit) {
                    Single.just(Unit)
                } else {
                    lockProductsWithBaseUom(connection, uomId)
                        .flatMap { requireNoBomOrWorkOrderReference(connection, uomId) }
                }
            }
            .flatMap {
                connection.preparedQuery(UPDATE_UNIT_OF_MEASURE_QUERY)
                    .rxExecute(Tuple.of(name, baseUnit, uomId))
            }
            .flatMap { result ->
                if (result.size() == 0) {
                    Single.error(Exception(ErrorCodes.fromStatus(404)))
                } else {
                    val row = result.first()
                    Single.just(JsonObject()
                        .put("uomId", row.getString("uom_id"))
                        .put("code", row.getString("code"))
                        .put("name", row.getString("name"))
                        .put("baseUnit", row.getString("base_unit"))
                        .put("createdAt", row.getLocalDateTime("created_at").toString())
                        .put("updatedAt", row.getLocalDateTime("updated_at").toString())
                    )
                }
            }
    }

    private fun takeGraphLockForUnitOfMeasure(connection: SqlConnection): Single<Unit> =
        connection.preparedQuery(BILL_OF_MATERIAL_GRAPH_LOCK_QUERY)
            .rxExecute(Tuple.tuple())
            .map { }

    private fun lockUnitOfMeasure(connection: SqlConnection, uomId: String): Single<Row> =
        connection.preparedQuery(LOCK_UNIT_OF_MEASURE_QUERY)
            .rxExecute(Tuple.of(uomId))
            .flatMap { rows ->
                if (rows.size() == 0) {
                    Single.error<Row>(Exception(ErrorCodes.fromStatus(404)))
                } else {
                    Single.just(rows.first())
                }
            }

    private fun lockProductsWithBaseUom(connection: SqlConnection, uomId: String): Single<Unit> =
        connection.preparedQuery(LOCK_PRODUCTS_BY_BASE_UOM_QUERY)
            .rxExecute(Tuple.of(uomId))
            .map { }

    private fun requireNoBomOrWorkOrderReference(connection: SqlConnection, uomId: String): Single<Unit> =
        connection.preparedQuery(BASE_UOM_REFERENCE_QUERY)
            .rxExecute(Tuple.of(uomId))
            .flatMap { rows ->
                if (rows.size() > 0) {
                    Single.error<Unit>(Exception(BASE_UNIT_REFERENCED_MESSAGE))
                } else {
                    Single.just(Unit)
                }
            }

    private companion object {
        const val BASE_UNIT_REFERENCED_MESSAGE =
            "Unit of measure base unit is referenced by a bill of material or work order and cannot change"

        // Same literal as ProductRepository and ManufacturingBomRepository.GRAPH_LOCK_QUERY. The graph lock is
        // taken before any row lock, as approved for Task 05.4 B1, so this writer serializes with BOM graph writers.
        val BILL_OF_MATERIAL_GRAPH_LOCK_QUERY = """
            SELECT pg_advisory_xact_lock(hashtextextended('literp.bill_of_material.graph', 0))::text AS graph_lock
        """.trimIndent()

        val LOCK_UNIT_OF_MEASURE_QUERY = """
            SELECT uom_id, base_unit
            FROM unit_of_measure
            WHERE uom_id = $1
            FOR UPDATE
        """.trimIndent()

        val LOCK_PRODUCTS_BY_BASE_UOM_QUERY = """
            SELECT product_id
            FROM product
            WHERE base_uom = $1
            ORDER BY product_id
            FOR UPDATE
        """.trimIndent()

        val BASE_UOM_REFERENCE_QUERY = """
            SELECT 1
            FROM product p
            WHERE p.base_uom = $1
              AND (
                EXISTS (SELECT 1 FROM bill_of_material b WHERE b.product_id = p.product_id)
                OR EXISTS (SELECT 1 FROM bom_line l WHERE l.component_product_id = p.product_id)
                OR EXISTS (SELECT 1 FROM work_order w WHERE w.product_id = p.product_id)
              )
            LIMIT 1
        """.trimIndent()

        val UPDATE_UNIT_OF_MEASURE_QUERY = """
            UPDATE unit_of_measure
            SET name = $1, base_unit = $2, updated_at = NOW()
            WHERE uom_id = $3
            RETURNING uom_id, code, name, base_unit, created_at, updated_at
        """.trimIndent()
    }

    fun deleteUnitOfMeasure(uomId: String): Single<Unit> {
        val query = "DELETE FROM unit_of_measure WHERE uom_id = $1"

        return pool.preparedQuery(query)
            .rxExecute(Tuple.of(uomId))
            .flatMap { result ->
                if (result.rowCount() == 0) {
                    Single.error(Exception(ErrorCodes.fromStatus(404)))
                } else {
                    Single.just(Unit)
                }
            }
            .onErrorResumeNext { error ->
                if (isForeignKeyViolation(error)) {
                    Single.error(Exception("Unit of measure is referenced and cannot be deleted"))
                } else {
                    Single.error(error)
                }
            }
    }

    fun checkCodeExists(code: String): Single<Boolean> {
        val query = "SELECT COUNT(*) as cnt FROM unit_of_measure WHERE code = $1"

        return pool.preparedQuery(query)
            .rxExecute(Tuple.of(code))
            .map { result ->
                result.first().getInteger("cnt") > 0
            }
    }
}
