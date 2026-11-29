package com.literp.repository

import io.reactivex.rxjava3.core.Single
import io.vertx.core.json.JsonArray
import io.vertx.core.json.JsonObject
import io.vertx.rxjava3.sqlclient.Pool
import io.vertx.rxjava3.sqlclient.Row
import io.vertx.rxjava3.sqlclient.Tuple
import java.time.LocalDateTime
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter

class ManufacturingBomNotFound(message: String) : RuntimeException(message)

class ManufacturingBomValidation(message: String) : IllegalArgumentException(message)

class ManufacturingBomRepository(pool: Pool) : BaseRepository(pool, ManufacturingBomRepository::class.java) {

    fun listBillsOfMaterial(
        page: Int,
        size: Int,
        sort: String,
        productId: String?,
        status: String?
    ): Single<JsonObject> = Single.defer {
        if (page < 0) {
            throw ManufacturingBomValidation("page must be greater than or equal to 0")
        }
        if (size !in 1..MAX_PAGE_SIZE) {
            throw ManufacturingBomValidation("size must be between 1 and $MAX_PAGE_SIZE")
        }
        if (status != null && status !in BILL_OF_MATERIAL_STATUSES) {
            throw ManufacturingBomValidation(INVALID_STATUS_MESSAGE)
        }
        val (sortColumn, sortDirection) = parseSort(sort)

        val params = mutableListOf<Any?>()
        val predicates = mutableListOf<String>()
        if (productId != null) {
            params.add(productId)
            predicates.add("product_id = $${params.size}")
        }
        if (status != null) {
            params.add(status)
            predicates.add("status = $${params.size}::bom_status")
        }
        val whereClause = if (predicates.isEmpty()) "" else "WHERE ${predicates.joinToString(" AND ")}"

        val countParams = params.toList()
        val limitIndex = params.size + 1
        val offsetIndex = params.size + 2
        val dataParams = params + listOf(size.toLong(), page.toLong() * size)

        val countQuery = "SELECT COUNT(*) AS total FROM bill_of_material $whereClause"
        val dataQuery = """
            SELECT bom_id, product_id, bom_version, status::text AS bom_status_text, created_at, updated_at
            FROM bill_of_material
            $whereClause
            ORDER BY $sortColumn $sortDirection, bom_id ASC
            LIMIT $$limitIndex OFFSET $$offsetIndex
        """.trimIndent()

        pool.preparedQuery(countQuery)
            .rxExecute(Tuple.from(countParams))
            .flatMap { countRows ->
                val total = countRows.first().getLong("total")
                pool.preparedQuery(dataQuery)
                    .rxExecute(Tuple.from(dataParams))
                    .map { rows -> listResponse(rows, page, size, total) }
            }
    }

    fun getBillOfMaterial(bomId: String): Single<JsonObject> = Single.defer {
        pool.preparedQuery(BILL_OF_MATERIAL_HEADER_QUERY)
            .rxExecute(Tuple.of(bomId))
            .flatMap { headerRows ->
                val header = headerRows.firstOrNull()
                    ?: return@flatMap Single.error<JsonObject>(ManufacturingBomNotFound(BILL_OF_MATERIAL_NOT_FOUND_MESSAGE))
                pool.preparedQuery(BOM_LINE_QUERY)
                    .rxExecute(Tuple.of(bomId))
                    .map { lineRows ->
                        val lines = JsonArray()
                        lineRows.forEach { lines.add(lineJson(it)) }
                        billOfMaterialJson(header).put("lines", lines)
                    }
            }
    }

    private fun parseSort(sort: String): Pair<String, String> {
        val parts = sort.split(",")
        if (parts.size != 2) {
            throw ManufacturingBomValidation("sort must use the format field,asc or field,desc")
        }
        val column = when (parts[0].trim().lowercase()) {
            "productid" -> "product_id"
            "bomversion" -> "bom_version"
            "status" -> "status"
            else -> throw ManufacturingBomValidation("sort field must be one of: bomVersion, productId, status")
        }
        val direction = when (parts[1].trim().lowercase()) {
            "asc" -> "ASC"
            "desc" -> "DESC"
            else -> throw ManufacturingBomValidation("sort direction must be asc or desc")
        }
        return column to direction
    }

    private fun listResponse(rows: Iterable<Row>, page: Int, size: Int, total: Long): JsonObject {
        val data = JsonArray()
        rows.forEach { data.add(billOfMaterialJson(it)) }
        val totalPages = if (total == 0L) 0L else (total + size - 1) / size
        return JsonObject()
            .put("data", data)
            .put(
                "pagination",
                JsonObject()
                    .put("page", page)
                    .put("size", size)
                    .put("totalElements", total)
                    .put("totalPages", totalPages)
            )
    }

    private fun billOfMaterialJson(row: Row): JsonObject = JsonObject()
        .put("bomId", row.getString("bom_id"))
        .put("productId", row.getString("product_id"))
        .put("bomVersion", row.getInteger("bom_version"))
        .put("status", row.getString("bom_status_text"))
        .put("createdAt", utcTimestamp(row.getLocalDateTime("created_at")))
        .put("updatedAt", utcTimestamp(row.getLocalDateTime("updated_at")))

    private fun lineJson(row: Row): JsonObject = JsonObject()
        .put("bomLineId", row.getString("bom_line_id"))
        .put("componentProductId", row.getString("component_product_id"))
        .put("componentSku", row.getString("component_sku"))
        .put("quantityPerUnit", row.getBigDecimal("quantity_per_unit"))
        .put("scrapPercentage", row.getBigDecimal("scrap_percentage"))
        .put("sequence", row.getInteger("sequence"))
        .put("createdAt", utcTimestamp(row.getLocalDateTime("created_at")))
        .put("updatedAt", utcTimestamp(row.getLocalDateTime("updated_at")))

    private fun utcTimestamp(value: LocalDateTime?): String? =
        value?.let { DateTimeFormatter.ISO_INSTANT.format(it.toInstant(ZoneOffset.UTC)) }

    private companion object {
        const val MAX_PAGE_SIZE = 100
        const val BILL_OF_MATERIAL_NOT_FOUND_MESSAGE = "Bill of material not found"
        const val INVALID_STATUS_MESSAGE = "status must be DRAFT, ACTIVE, or DEPRECATED"
        val BILL_OF_MATERIAL_STATUSES = setOf("DRAFT", "ACTIVE", "DEPRECATED")

        val BILL_OF_MATERIAL_HEADER_QUERY = """
            SELECT bom_id, product_id, bom_version, status::text AS bom_status_text, created_at, updated_at
            FROM bill_of_material
            WHERE bom_id = $1
        """.trimIndent()

        val BOM_LINE_QUERY = """
            SELECT bom_line_id, component_product_id, component_sku, quantity_per_unit, scrap_percentage,
                   sequence, created_at, updated_at
            FROM bom_line
            WHERE bom_id = $1
            ORDER BY sequence ASC, bom_line_id ASC
        """.trimIndent()
    }
}
