package com.literp.repository

import io.reactivex.rxjava3.core.Single
import io.vertx.core.json.JsonArray
import io.vertx.core.json.JsonObject
import io.vertx.rxjava3.sqlclient.Pool
import io.vertx.rxjava3.sqlclient.Row
import io.vertx.rxjava3.sqlclient.SqlConnection
import io.vertx.rxjava3.sqlclient.Tuple
import java.math.BigDecimal
import java.math.RoundingMode
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.time.Instant
import java.time.LocalDateTime
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.time.format.DateTimeParseException
import java.util.HexFormat
import java.util.UUID

class ManufacturingWorkOrderNotFound(message: String) : RuntimeException(message)

class ManufacturingWorkOrderValidation(message: String) : IllegalArgumentException(message)

class ManufacturingWorkOrderNotImplemented(message: String) : UnsupportedOperationException(message)

class ManufacturingWorkOrderForbidden(message: String) : RuntimeException(message)

class ManufacturingWorkOrderConflict(message: String) : IllegalStateException(message)

/**
 * Task 05.5 Chunk 4 repository. The four reads are scoped in SQL by the work-order location.
 * `planWorkOrder` is the only command implemented here; the other five commands are explicit
 * failures and never report success. Client values are bound as parameters; sort columns come
 * only from allowlist constants.
 */
class ManufacturingWorkOrderRepository(pool: Pool) : BaseRepository(pool, ManufacturingWorkOrderRepository::class.java) {

    fun listWorkOrders(
        page: Int,
        size: Int,
        sort: String,
        authorizedLocationIds: Set<String>,
        locationId: String?,
        productId: String?,
        status: String?
    ): Single<JsonObject> = Single.defer {
        validatePage(page, size)
        val (sortColumn, sortDirection) = parseSort(sort, WORK_ORDER_SORT_COLUMNS)
        validateStatus(status, WORK_ORDER_STATUSES, WORK_ORDER_STATUS_MESSAGE)
        val normalizedLocationId = locationId?.let { requiredUuid(it, "locationId") }
        val normalizedProductId = productId?.let { requiredUuid(it, "productId") }

        val params = mutableListOf<Any?>()
        val predicates = mutableListOf(scopePredicate(params, "w.location_id", authorizedLocationIds))
        if (normalizedLocationId != null) {
            params.add(normalizedLocationId)
            predicates.add("w.location_id = $${params.size}")
        }
        if (normalizedProductId != null) {
            params.add(normalizedProductId)
            predicates.add("w.product_id = $${params.size}")
        }
        if (status != null) {
            params.add(status)
            predicates.add("w.status = $${params.size}::work_order_status")
        }
        val whereClause = "WHERE ${predicates.joinToString(" AND ")}"

        val countQuery = "SELECT COUNT(*) AS total FROM work_order w $whereClause"
        val dataQuery = """
            $WORK_ORDER_SELECT
            $whereClause
            GROUP BY w.work_order_id
            ORDER BY $sortColumn $sortDirection, w.work_order_id ASC
            LIMIT $${params.size + 1} OFFSET $${params.size + 2}
        """.trimIndent()
        val dataParams = params + listOf(size.toLong(), page.toLong() * size)

        pool.preparedQuery(countQuery)
            .rxExecute(Tuple.from(params.toList()))
            .flatMap { countRows ->
                val total = countRows.first().getLong("total")
                pool.preparedQuery(dataQuery)
                    .rxExecute(Tuple.from(dataParams))
                    .map { rows -> listResponse(rows, page, size, total) { workOrderJson(it) } }
            }
    }

    fun getWorkOrder(workOrderId: String, authorizedLocationIds: Set<String>): Single<JsonObject> = Single.defer {
        val normalizedWorkOrderId = requiredUuid(workOrderId, "workOrderId")
        val params = mutableListOf<Any?>(normalizedWorkOrderId)
        val scope = scopePredicate(params, "w.location_id", authorizedLocationIds)

        pool.preparedQuery("$WORK_ORDER_SELECT WHERE w.work_order_id = $1 AND $scope GROUP BY w.work_order_id")
            .rxExecute(Tuple.from(params))
            .map { rows ->
                val row = rows.firstOrNull() ?: throw ManufacturingWorkOrderNotFound(WORK_ORDER_NOT_FOUND_MESSAGE)
                workOrderJson(row)
            }
    }

    fun listProductionRuns(
        workOrderId: String,
        page: Int,
        size: Int,
        sort: String,
        status: String?,
        authorizedLocationIds: Set<String>
    ): Single<JsonObject> = Single.defer {
        validatePage(page, size)
        val (sortColumn, sortDirection) = parseSort(sort, RUN_SORT_COLUMNS)
        validateStatus(status, RUN_STATUSES, RUN_STATUS_MESSAGE)
        val parentId = requiredUuid(workOrderId, "workOrderId")

        val parentParams = mutableListOf<Any?>(parentId)
        val parentScope = scopePredicate(parentParams, "w.location_id", authorizedLocationIds)
        // The parent is checked in SQL first, so a missing or out-of-scope work order is a 404
        // rather than an empty list that could reveal its existence.
        pool.preparedQuery("SELECT w.work_order_id FROM work_order w WHERE w.work_order_id = $1 AND $parentScope")
            .rxExecute(Tuple.from(parentParams))
            .flatMap { parentRows ->
                if (parentRows.firstOrNull() == null) {
                    Single.error<JsonObject>(ManufacturingWorkOrderNotFound(WORK_ORDER_NOT_FOUND_MESSAGE))
                } else {
                    listRuns(parentId, page, size, sortColumn, sortDirection, status)
                }
            }
    }

    fun getProductionRun(workOrderId: String, runId: String, authorizedLocationIds: Set<String>): Single<JsonObject> = Single.defer {
        val parentId = requiredUuid(workOrderId, "workOrderId")
        val normalizedRunId = requiredUuid(runId, "runId")
        val params = mutableListOf<Any?>(normalizedRunId, parentId)
        val scope = scopePredicate(params, "w.location_id", authorizedLocationIds)

        pool.preparedQuery(
            "$RUN_SELECT JOIN work_order w ON w.work_order_id = r.work_order_id " +
                "WHERE r.run_id = $1 AND r.work_order_id = $2 AND $scope"
        )
            .rxExecute(Tuple.from(params))
            .map { rows ->
                val row = rows.firstOrNull() ?: throw ManufacturingWorkOrderNotFound(RUN_NOT_FOUND_MESSAGE)
                runJson(row)
            }
    }

    /**
     * Plans one work order. Validation runs before any SQL. Lock order: graph advisory lock, then the BOM row
     * (the same order as the BOM add-line writer), then the command claim, then the finished-product row and
     * the location row. A replay of a saved key returns the saved body without rechecking mutable ACTIVE
     * preconditions. The order, its ledger row, its PLANNED event and the ledger response commit together.
     */
    fun planWorkOrder(
        payload: JsonObject,
        idempotencyKey: String,
        actorSubject: String,
        actorIssuer: String,
        organizationId: String,
        authorizedLocationIds: Set<String>
    ): Single<JsonObject> = Single.defer {
        val request = parsePlanRequest(payload)
        val normalizedKey = requiredIdempotencyKey(idempotencyKey)
        val subject = requiredTrustedValue(actorSubject, "actorSubject")
        val issuer = requiredTrustedValue(actorIssuer, "actorIssuer")
        val organization = requiredTrustedValue(organizationId, "organizationId")
        // The grant is checked again here; the gate checks it too, and this check does not depend on the gate.
        if (request.locationId !in authorizedLocationIds) {
            throw ManufacturingWorkOrderForbidden(FORBIDDEN_MESSAGE)
        }
        val fingerprint = planFingerprint(request)

        inTransaction { connection ->
            takeGraphLock(connection)
                .flatMap { lockPlanBillOfMaterial(connection, request.bomId) }
                .flatMap { bom ->
                    claimPlanCommand(connection, organization, subject, issuer, normalizedKey, fingerprint)
                        .flatMap { command ->
                            val storedResponse = command.responsePayload
                            if (storedResponse != null) {
                                Single.just(storedResponse)
                            } else {
                                requireActiveBillOfMaterial(bom)
                                    .flatMap { loadBillOfMaterialComponents(connection, request.bomId) }
                                    .flatMap { components ->
                                        lockFinishedProduct(connection, bom.getString("product_id"))
                                            .flatMap { product ->
                                                requireProductionLocation(connection, request.locationId)
                                                    .flatMap {
                                                        insertPlannedWorkOrder(
                                                            connection = connection,
                                                            request = request,
                                                            subject = subject,
                                                            issuer = issuer,
                                                            organization = organization,
                                                            commandId = command.commandId,
                                                            productId = product.getString("product_id"),
                                                            snapshot = buildExecutionSnapshot(bom, product, components)
                                                        )
                                                    }
                                            }
                                    }
                                    .flatMap { response -> storeCommandResponse(connection, command.commandId, 201, response) }
                            }
                        }
                }
        }.onErrorResumeNext { error -> Single.error<JsonObject>(error.toPlanFailure()) }
    }

    private data class PlanRequest(
        val bomId: String,
        val locationId: String,
        val plannedQuantity: BigDecimal,
        val plannedStart: Instant,
        val plannedEnd: Instant,
        val notes: String?
    )

    private data class PlanCommandState(val commandId: String, val responsePayload: JsonObject?)

    private fun parsePlanRequest(payload: JsonObject): PlanRequest {
        if (payload.fieldNames().any { it !in PLAN_REQUEST_FIELDS }) {
            throw ManufacturingWorkOrderValidation("Unsupported work-order field")
        }
        val plannedStart = requiredInstant(payload, "plannedStart")
        val plannedEnd = requiredInstant(payload, "plannedEnd")
        // Equal times are refused (G4-E option A): the database check is strict, planned_start < planned_end.
        if (!plannedStart.isBefore(plannedEnd)) {
            throw ManufacturingWorkOrderValidation("plannedEnd must be after plannedStart")
        }
        return PlanRequest(
            bomId = requiredUuidField(payload, "bomId"),
            locationId = requiredUuidField(payload, "locationId"),
            plannedQuantity = requiredPlannedQuantity(payload),
            plannedStart = plannedStart,
            plannedEnd = plannedEnd,
            notes = optionalNotes(payload)
        )
    }

    private fun requiredUuidField(payload: JsonObject, field: String): String {
        val value = payload.getValue(field) ?: throw ManufacturingWorkOrderValidation("$field is required")
        val text = value as? String ?: throw ManufacturingWorkOrderValidation("$field must be a UUID string")
        return requiredUuid(text, field).lowercase()
    }

    private fun requiredPlannedQuantity(payload: JsonObject): BigDecimal {
        val raw = payload.getValue("plannedQuantity") ?: throw ManufacturingWorkOrderValidation("plannedQuantity is required")
        val text = raw as? String ?: throw ManufacturingWorkOrderValidation("plannedQuantity must be a JSON string")
        if (!PLANNED_QUANTITY_PATTERN.matches(text)) {
            throw ManufacturingWorkOrderValidation(
                "plannedQuantity must have at most 9 whole digits and at most 3 fractional digits"
            )
        }
        val quantity = BigDecimal(text)
        if (quantity.signum() <= 0) {
            throw ManufacturingWorkOrderValidation("plannedQuantity must be greater than zero")
        }
        return quantity
    }

    private fun requiredInstant(payload: JsonObject, field: String): Instant {
        val text = payload.getValue(field) as? String ?: throw ManufacturingWorkOrderValidation("$field is required")
        return try {
            OffsetDateTime.parse(text).toInstant()
        } catch (error: DateTimeParseException) {
            throw ManufacturingWorkOrderValidation("$field must be an RFC 3339 timestamp with an explicit offset")
        }
    }

    private fun optionalNotes(payload: JsonObject): String? {
        val raw = payload.getValue("notes") ?: return null
        val text = raw as? String ?: throw ManufacturingWorkOrderValidation("notes must be a string")
        if (text.length > MAX_NOTES_LENGTH) {
            throw ManufacturingWorkOrderValidation("notes must be at most $MAX_NOTES_LENGTH characters")
        }
        return text
    }

    private fun requiredIdempotencyKey(value: String): String {
        val normalized = value.trim()
        if (normalized.isEmpty() || normalized.length > MAX_IDEMPOTENCY_KEY_LENGTH) {
            throw ManufacturingWorkOrderValidation("Idempotency-Key must be 1 to $MAX_IDEMPOTENCY_KEY_LENGTH characters")
        }
        return normalized
    }

    private fun requiredTrustedValue(value: String, field: String): String {
        val normalized = value.trim()
        // Trusted values come from the authenticated principal, never from the request body. A blank value is a
        // server fault, so it is not reported as a client validation error.
        check(normalized.isNotEmpty() && normalized.length <= MAX_TRUSTED_VALUE_LENGTH) { "Trusted $field is missing" }
        return normalized
    }

    private fun planFingerprint(request: PlanRequest): String {
        val canonical = listOf(
            PLAN_OPERATION_ID,
            request.bomId,
            request.locationId,
            request.plannedQuantity.setScale(3).toPlainString(),
            request.plannedStart.toString(),
            request.plannedEnd.toString(),
            request.notes?.let { "1$it" } ?: "0"
        ).joinToString(FIELD_SEPARATOR)
        val digest = MessageDigest.getInstance("SHA-256").digest(canonical.toByteArray(StandardCharsets.UTF_8))
        return HexFormat.of().formatHex(digest)
    }

    private fun takeGraphLock(connection: SqlConnection): Single<Unit> =
        connection.preparedQuery(GRAPH_LOCK_QUERY)
            .rxExecute(Tuple.tuple())
            .map { }

    private fun lockPlanBillOfMaterial(connection: SqlConnection, bomId: String): Single<Row> =
        connection.preparedQuery(LOCK_PLAN_BILL_OF_MATERIAL_QUERY)
            .rxExecute(Tuple.of(bomId))
            .flatMap { rows ->
                if (rows.size() == 0) {
                    Single.error<Row>(ManufacturingWorkOrderNotFound(BILL_OF_MATERIAL_NOT_FOUND_MESSAGE))
                } else {
                    Single.just(rows.first())
                }
            }

    private fun claimPlanCommand(
        connection: SqlConnection,
        organizationId: String,
        actorSubject: String,
        actorIssuer: String,
        idempotencyKey: String,
        requestFingerprint: String
    ): Single<PlanCommandState> {
        val scope = Tuple.from(listOf(organizationId, actorSubject, PLAN_OPERATION_ID, PLAN_TARGET_ID, idempotencyKey, actorIssuer))
        val candidateCommandId = UUID.randomUUID().toString()
        return connection.preparedQuery(SELECT_PLAN_COMMAND_LEDGER_QUERY)
            .rxExecute(scope)
            .flatMap { existing ->
                if (existing.size() > 0) {
                    Single.just(readPlanCommandState(existing.first(), requestFingerprint))
                } else {
                    connection.preparedQuery(INSERT_PLAN_COMMAND_LEDGER_QUERY)
                        .rxExecute(
                            Tuple.from(
                                listOf(
                                    candidateCommandId,
                                    organizationId,
                                    actorSubject,
                                    PLAN_OPERATION_ID,
                                    PLAN_TARGET_ID,
                                    idempotencyKey,
                                    requestFingerprint,
                                    actorIssuer
                                )
                            )
                        )
                        .flatMap { inserted ->
                            if (inserted.size() > 0) {
                                Single.just(PlanCommandState(candidateCommandId, null))
                            } else {
                                // Another transaction won the same key. Its row is committed by now, so re-read it.
                                connection.preparedQuery(SELECT_PLAN_COMMAND_LEDGER_QUERY)
                                    .rxExecute(scope)
                                    .flatMap { retry ->
                                        if (retry.size() == 0) {
                                            Single.error<PlanCommandState>(IllegalStateException("Failed to claim work-order command key"))
                                        } else {
                                            Single.just(readPlanCommandState(retry.first(), requestFingerprint))
                                        }
                                    }
                            }
                        }
                }
            }
    }

    private fun readPlanCommandState(row: Row, expectedFingerprint: String): PlanCommandState {
        if (row.getString("request_fingerprint") != expectedFingerprint) {
            throw ManufacturingWorkOrderConflict(IDEMPOTENCY_CONFLICT_MESSAGE)
        }
        val payload = row.getJsonObject("response_payload")
            ?: throw ManufacturingWorkOrderConflict(IDEMPOTENCY_CONFLICT_MESSAGE)
        return PlanCommandState(row.getString("command_id"), payload)
    }

    private fun requireActiveBillOfMaterial(bom: Row): Single<Unit> =
        if (bom.getString("bom_status_text") != ACTIVE_BOM_STATUS) {
            Single.error<Unit>(ManufacturingWorkOrderConflict(BILL_OF_MATERIAL_NOT_ACTIVE_MESSAGE))
        } else {
            Single.just(Unit)
        }

    private fun loadBillOfMaterialComponents(connection: SqlConnection, bomId: String): Single<List<Row>> =
        connection.preparedQuery(BILL_OF_MATERIAL_COMPONENTS_QUERY)
            .rxExecute(Tuple.of(bomId))
            .flatMap { rows ->
                val components = rows.toList()
                if (components.isEmpty()) {
                    Single.error<List<Row>>(ManufacturingWorkOrderConflict(BILL_OF_MATERIAL_NO_LINES_MESSAGE))
                } else {
                    Single.just(components)
                }
            }

    private fun lockFinishedProduct(connection: SqlConnection, productId: String): Single<Row> =
        connection.preparedQuery(LOCK_FINISHED_PRODUCT_QUERY)
            .rxExecute(Tuple.of(productId))
            .flatMap { rows ->
                if (rows.size() == 0) {
                    Single.error<Row>(ManufacturingWorkOrderNotFound(FINISHED_PRODUCT_NOT_FOUND_MESSAGE))
                } else {
                    val product = rows.first()
                    if (product.getString("product_type") != STOCK_PRODUCT_TYPE || !product.getBoolean("active")) {
                        Single.error<Row>(ManufacturingWorkOrderConflict(FINISHED_PRODUCT_MESSAGE))
                    } else {
                        Single.just(product)
                    }
                }
            }

    private fun requireProductionLocation(connection: SqlConnection, locationId: String): Single<Unit> =
        connection.preparedQuery(LOCK_LOCATION_QUERY)
            .rxExecute(Tuple.of(locationId))
            .flatMap { rows ->
                if (rows.size() == 0) {
                    Single.error<Unit>(ManufacturingWorkOrderNotFound(LOCATION_NOT_FOUND_MESSAGE))
                } else {
                    val location = rows.first()
                    if (location.getString("location_type") != PRODUCTION_LOCATION_TYPE || !location.getBoolean("is_active")) {
                        Single.error<Unit>(ManufacturingWorkOrderConflict(LOCATION_MESSAGE))
                    } else {
                        Single.just(Unit)
                    }
                }
            }

    /**
     * Pins the BOM identity and the direct component identities with their base UOM identities and recipe
     * quantities. It records the base UOM identity only; base_unit text is not pinned. This is an execution
     * snapshot, not an exploded requirement or consumption record.
     */
    private fun buildExecutionSnapshot(bom: Row, product: Row, components: List<Row>): JsonObject {
        val snapshot = JsonObject()
            .put("bomId", bom.getString("bom_id"))
            .put("bomVersion", bom.getInteger("bom_version"))
            .put("finishedProductId", product.getString("product_id"))
            .put("finishedProductBaseUom", product.getString("base_uom"))
            .put(
                "components",
                JsonArray(
                    components.map { component ->
                        JsonObject()
                            .put("bomLineId", component.getString("bom_line_id"))
                            .put("componentProductId", component.getString("component_product_id"))
                            .put("componentSku", component.getString("component_sku"))
                            .put("componentBaseUom", component.getString("component_base_uom"))
                            .put("quantityPerUnit", component.getBigDecimal("quantity_per_unit").toPlainString())
                            .put("scrapPercentage", component.getBigDecimal("scrap_percentage").toPlainString())
                            .put("sequence", component.getInteger("sequence"))
                    }
                )
            )
        validateExecutionSnapshot(snapshot)
        return snapshot
    }

    private fun validateExecutionSnapshot(snapshot: JsonObject) {
        val components = snapshot.getJsonArray("components")
        val componentsValid = components != null && components.size() > 0 &&
            (0 until components.size()).all { index ->
                val component = components.getJsonObject(index)
                component != null &&
                    listOf("bomLineId", "componentProductId", "componentSku", "componentBaseUom")
                        .all { !component.getString(it).isNullOrBlank() } &&
                    isDecimalText(component.getString("quantityPerUnit")) &&
                    isDecimalText(component.getString("scrapPercentage")) &&
                    component.getInteger("sequence") != null
            }
        val valid = !snapshot.getString("bomId").isNullOrBlank() &&
            (snapshot.getInteger("bomVersion") ?: 0) >= 1 &&
            !snapshot.getString("finishedProductId").isNullOrBlank() &&
            !snapshot.getString("finishedProductBaseUom").isNullOrBlank() &&
            componentsValid
        check(valid) { "Execution snapshot failed schema validation" }
    }

    private fun isDecimalText(value: String?): Boolean = value != null && runCatching { BigDecimal(value) }.isSuccess

    private fun insertPlannedWorkOrder(
        connection: SqlConnection,
        request: PlanRequest,
        subject: String,
        issuer: String,
        organization: String,
        commandId: String,
        productId: String,
        snapshot: JsonObject
    ): Single<JsonObject> =
        connection.preparedQuery(NEXT_WORK_ORDER_NUMBER_QUERY)
            .rxExecute()
            .flatMap { sequenceRows ->
                val workOrderId = UUID.randomUUID().toString()
                val workOrderNumber = "WO-${sequenceRows.first().getLong("sequence_value")}"
                connection.preparedQuery(INSERT_PLANNED_WORK_ORDER_QUERY)
                    .rxExecute(
                        Tuple.from(
                            listOf(
                                workOrderId,
                                workOrderNumber,
                                productId,
                                request.bomId,
                                request.locationId,
                                request.plannedQuantity,
                                LocalDateTime.ofInstant(request.plannedStart, ZoneOffset.UTC),
                                LocalDateTime.ofInstant(request.plannedEnd, ZoneOffset.UTC),
                                request.notes,
                                subject,
                                issuer,
                                snapshot.encode()
                            )
                        )
                    )
                    .flatMap {
                        connection.preparedQuery(INSERT_PLANNED_EVENT_QUERY)
                            .rxExecute(
                                Tuple.from(listOf(UUID.randomUUID().toString(), workOrderId, organization, subject, issuer, commandId))
                            )
                    }
                    .flatMap {
                        connection.preparedQuery("$WORK_ORDER_SELECT WHERE w.work_order_id = $1 GROUP BY w.work_order_id")
                            .rxExecute(Tuple.of(workOrderId))
                    }
                    .map { rows -> workOrderJson(rows.first()) }
            }

    private fun storeCommandResponse(
        connection: SqlConnection,
        commandId: String,
        responseStatus: Int,
        responsePayload: JsonObject
    ): Single<JsonObject> =
        connection.preparedQuery(STORE_PLAN_COMMAND_RESPONSE_QUERY)
            .rxExecute(Tuple.tuple().addString(commandId).addInteger(responseStatus).addValue(responsePayload))
            .flatMap { result ->
                if (result.rowCount() == 0) {
                    Single.error<JsonObject>(IllegalStateException("Work-order command ledger row was not claimed"))
                } else {
                    Single.just(responsePayload)
                }
            }

    private fun Throwable.toPlanFailure(): Throwable = when {
        this is ManufacturingWorkOrderNotFound || this is ManufacturingWorkOrderValidation ||
            this is ManufacturingWorkOrderConflict || this is ManufacturingWorkOrderForbidden -> this
        isUniqueViolation(this) -> ManufacturingWorkOrderConflict(NUMBER_COLLISION_MESSAGE)
        else -> this
    }

    fun startWorkOrder(
        workOrderId: String,
        idempotencyKey: String,
        actorSubject: String,
        organizationId: String,
        authorizedLocationIds: Set<String>
    ): Single<JsonObject> = notImplemented("startWorkOrder")

    fun completeWorkOrder(
        workOrderId: String,
        idempotencyKey: String,
        actorSubject: String,
        organizationId: String,
        authorizedLocationIds: Set<String>
    ): Single<JsonObject> = notImplemented("completeWorkOrder")

    fun cancelWorkOrder(
        workOrderId: String,
        payload: JsonObject,
        idempotencyKey: String,
        actorSubject: String,
        organizationId: String,
        authorizedLocationIds: Set<String>
    ): Single<JsonObject> = notImplemented("cancelWorkOrder")

    fun startProductionRun(
        workOrderId: String,
        idempotencyKey: String,
        actorSubject: String,
        organizationId: String,
        authorizedLocationIds: Set<String>
    ): Single<JsonObject> = notImplemented("startProductionRun")

    fun completeProductionRun(
        workOrderId: String,
        runId: String,
        payload: JsonObject,
        idempotencyKey: String,
        actorSubject: String,
        organizationId: String,
        authorizedLocationIds: Set<String>
    ): Single<JsonObject> = notImplemented("completeProductionRun")

    private fun notImplemented(operationId: String): Single<JsonObject> =
        Single.error(ManufacturingWorkOrderNotImplemented("$operationId is not implemented in Task 05.5 Chunk 3"))

    private fun listRuns(
        parentId: String,
        page: Int,
        size: Int,
        sortColumn: String,
        sortDirection: String,
        status: String?
    ): Single<JsonObject> {
        val params = mutableListOf<Any?>(parentId)
        val predicates = mutableListOf("r.work_order_id = $1")
        if (status != null) {
            params.add(status)
            predicates.add("r.status = $${params.size}::run_status")
        }
        val whereClause = "WHERE ${predicates.joinToString(" AND ")}"

        val countQuery = "SELECT COUNT(*) AS total FROM production_run r $whereClause"
        val dataQuery = """
            $RUN_SELECT
            $whereClause
            ORDER BY $sortColumn $sortDirection, r.run_id ASC
            LIMIT $${params.size + 1} OFFSET $${params.size + 2}
        """.trimIndent()
        val dataParams = params + listOf(size.toLong(), page.toLong() * size)

        return pool.preparedQuery(countQuery)
            .rxExecute(Tuple.from(params.toList()))
            .flatMap { countRows ->
                val total = countRows.first().getLong("total")
                pool.preparedQuery(dataQuery)
                    .rxExecute(Tuple.from(dataParams))
                    .map { rows -> listResponse(rows, page, size, total) { runJson(it) } }
            }
    }

    /** Adds one placeholder per trusted location and returns the predicate. An empty grant matches nothing. */
    private fun scopePredicate(params: MutableList<Any?>, column: String, authorizedLocationIds: Set<String>): String {
        if (authorizedLocationIds.isEmpty()) {
            return "FALSE"
        }
        val placeholders = authorizedLocationIds.sorted().map { locationId ->
            params.add(locationId)
            "$${params.size}"
        }
        return "$column IN (${placeholders.joinToString(", ")})"
    }

    private fun validatePage(page: Int, size: Int) {
        if (page < 0) {
            throw ManufacturingWorkOrderValidation("page must be greater than or equal to 0")
        }
        if (size !in 1..MAX_PAGE_SIZE) {
            throw ManufacturingWorkOrderValidation("size must be between 1 and $MAX_PAGE_SIZE")
        }
    }

    private fun validateStatus(status: String?, allowed: Set<String>, message: String) {
        if (status != null && status !in allowed) {
            throw ManufacturingWorkOrderValidation(message)
        }
    }

    private fun requiredUuid(value: String, field: String): String {
        val trimmed = value.trim()
        if (!UUID_PATTERN.matches(trimmed)) {
            throw ManufacturingWorkOrderValidation("$field must be a UUID")
        }
        return trimmed
    }

    private fun parseSort(sort: String, columns: Map<String, String>): Pair<String, String> {
        val parts = sort.split(",")
        if (parts.size != 2) {
            throw ManufacturingWorkOrderValidation("sort must use the format field,asc or field,desc")
        }
        val column = columns[parts[0].trim().lowercase()]
            ?: throw ManufacturingWorkOrderValidation("sort field is not supported")
        val direction = when (parts[1].trim().lowercase()) {
            "asc" -> "ASC"
            "desc" -> "DESC"
            else -> throw ManufacturingWorkOrderValidation("sort direction must be asc or desc")
        }
        return column to direction
    }

    private fun listResponse(
        rows: Iterable<Row>,
        page: Int,
        size: Int,
        total: Long,
        toJson: (Row) -> JsonObject
    ): JsonObject {
        val data = JsonArray()
        rows.forEach { data.add(toJson(it)) }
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

    private fun workOrderJson(row: Row): JsonObject {
        val plannedQuantity = row.getBigDecimal("planned_quantity")
        val goodOutput = row.getBigDecimal("good_output")
        val scrapOutput = row.getBigDecimal("scrap_output")
        return JsonObject()
            .put("workOrderId", row.getString("work_order_id"))
            .put("workOrderNumber", row.getString("work_order_number"))
            .put("productId", row.getString("product_id"))
            .put("bomId", row.getString("bom_id"))
            .put("locationId", row.getString("location_id"))
            .put("plannedQuantity", plannedQuantity.setScale(3))
            .put("actualQuantity", row.getBigDecimal("actual_quantity")?.setScale(3))
            .put("status", row.getString("work_order_status"))
            .put("plannedStart", utcTimestamp(row.getLocalDateTime("planned_start")))
            .put("actualStart", utcTimestamp(row.getLocalDateTime("actual_start")))
            .put("plannedEnd", utcTimestamp(row.getLocalDateTime("planned_end")))
            .put("actualEnd", utcTimestamp(row.getLocalDateTime("actual_end")))
            .put("notes", row.getString("notes"))
            .put("plannedBySubject", row.getString("planned_by_subject"))
            .put("plannedByIssuer", row.getString("planned_by_issuer"))
            .put("startedBySubject", row.getString("started_by_subject"))
            .put("startedByIssuer", row.getString("started_by_issuer"))
            .put("completedBySubject", row.getString("completed_by_subject"))
            .put("completedByIssuer", row.getString("completed_by_issuer"))
            .put("cancelledBySubject", row.getString("cancelled_by_subject"))
            .put("cancelledByIssuer", row.getString("cancelled_by_issuer"))
            .put("cancellationReason", row.getString("cancellation_reason"))
            .put("cancelledAt", utcTimestamp(row.getLocalDateTime("cancelled_at")))
            .put("recordOrigin", recordOrigin(row.getInteger("api_contract_version")))
            .put("executionSnapshot", executionSnapshot(row.getValue("execution_snapshot")))
            .put("summary", summaryJson(goodOutput, scrapOutput, plannedQuantity))
    }

    private fun runJson(row: Row): JsonObject {
        val status = row.getString("run_status")
        val outputQuantity = row.getBigDecimal("output_quantity")
        val scrapQuantity = row.getBigDecimal("scrap_quantity")
        val runYield = if (status == COMPLETED_STATUS) yieldPercentage(outputQuantity, scrapQuantity) else null
        return JsonObject()
            .put("runId", row.getString("run_id"))
            .put("workOrderId", row.getString("work_order_id"))
            .put("status", status)
            .put("runDate", row.getLocalDate("run_date")?.toString())
            .put("operatorId", row.getString("operator_id"))
            .put("startedBySubject", row.getString("started_by_subject"))
            .put("startedByIssuer", row.getString("started_by_issuer"))
            .put("completedBySubject", row.getString("completed_by_subject"))
            .put("completedByIssuer", row.getString("completed_by_issuer"))
            .put("startedAt", utcTimestamp(row.getLocalDateTime("started_at")))
            .put("completedAt", utcTimestamp(row.getLocalDateTime("completed_at")))
            .put("outputQuantity", outputQuantity.setScale(3))
            .put("scrapQuantity", scrapQuantity.setScale(3))
            .put("yieldPercentage", runYield)
            .put("recordOrigin", recordOrigin(row.getInteger("api_contract_version")))
    }

    /**
     * Work-order summary over COMPLETED runs only. The SQL sums already exclude IN_PROGRESS runs.
     * Yield is weighted from totals and is null when nothing was attempted.
     */
    private fun summaryJson(goodOutput: BigDecimal, scrapOutput: BigDecimal, plannedQuantity: BigDecimal): JsonObject {
        val good = goodOutput.setScale(3)
        val scrap = scrapOutput.setScale(3)
        return JsonObject()
            .put("goodOutput", good)
            .put("scrapOutput", scrap)
            .put("attemptedOutput", good.add(scrap).setScale(3))
            .put("yieldPercentage", yieldPercentage(good, scrap))
            .put("planVariance", good.subtract(plannedQuantity.setScale(3)).setScale(3))
    }

    private fun yieldPercentage(goodOutput: BigDecimal, scrapOutput: BigDecimal): BigDecimal? {
        val attempted = goodOutput.add(scrapOutput)
        if (attempted.signum() == 0) {
            return null
        }
        return goodOutput.multiply(HUNDRED).divide(attempted, 2, RoundingMode.HALF_UP)
    }

    /**
     * The pg client returns a json column as its stored text. Return it as the stored JSON value, so the
     * snapshot is an object in the response rather than an escaped string. Null stays null for LEGACY rows.
     */
    private fun executionSnapshot(stored: Any?): Any? {
        val text = stored as? String ?: return stored
        val trimmed = text.trim()
        return when {
            trimmed.startsWith("{") -> JsonObject(trimmed)
            trimmed.startsWith("[") -> JsonArray(trimmed)
            else -> trimmed
        }
    }

    private fun recordOrigin(apiContractVersion: Int?): String = when (apiContractVersion) {
        null -> RECORD_ORIGIN_LEGACY
        API_CONTRACT_VERSION -> RECORD_ORIGIN_API
        else -> throw IllegalStateException("Unsupported manufacturing api_contract_version")
    }

    private fun utcTimestamp(value: LocalDateTime?): String? =
        value?.let { DateTimeFormatter.ISO_INSTANT.format(it.toInstant(ZoneOffset.UTC)) }

    private companion object {
        const val PLAN_OPERATION_ID = "planWorkOrder"
        const val PLAN_TARGET_ID = "work_order_collection"
        const val FIELD_SEPARATOR = "\u001f"
        const val MAX_IDEMPOTENCY_KEY_LENGTH = 128
        const val MAX_NOTES_LENGTH = 2000
        const val MAX_TRUSTED_VALUE_LENGTH = 255
        const val ACTIVE_BOM_STATUS = "ACTIVE"
        const val STOCK_PRODUCT_TYPE = "STOCK"
        const val PRODUCTION_LOCATION_TYPE = "PRODUCTION"
        const val FORBIDDEN_MESSAGE = "Forbidden"
        const val IDEMPOTENCY_CONFLICT_MESSAGE = "Idempotency key conflict"
        const val NUMBER_COLLISION_MESSAGE = "Work-order number collides with an existing work order"
        const val BILL_OF_MATERIAL_NOT_FOUND_MESSAGE = "Bill of material not found"
        const val BILL_OF_MATERIAL_NOT_ACTIVE_MESSAGE = "Bill of material is not ACTIVE"
        const val BILL_OF_MATERIAL_NO_LINES_MESSAGE = "Bill of material has no lines"
        const val FINISHED_PRODUCT_NOT_FOUND_MESSAGE = "Finished product not found"
        const val FINISHED_PRODUCT_MESSAGE = "Finished product must be an active STOCK product"
        const val LOCATION_NOT_FOUND_MESSAGE = "Location not found"
        const val LOCATION_MESSAGE = "Location must be an active PRODUCTION location"
        val PLAN_REQUEST_FIELDS = setOf("bomId", "locationId", "plannedQuantity", "plannedStart", "plannedEnd", "notes")
        val PLANNED_QUANTITY_PATTERN = Regex("^[0-9]{1,9}(\\.[0-9]{1,3})?$")

        const val GRAPH_LOCK_QUERY = """
            SELECT pg_advisory_xact_lock(hashtextextended('literp.bill_of_material.graph', 0))::text AS graph_lock
        """

        const val LOCK_PLAN_BILL_OF_MATERIAL_QUERY = """
            SELECT bom_id, product_id, bom_version, status::text AS bom_status_text
            FROM bill_of_material
            WHERE bom_id = $1
            FOR UPDATE
        """

        const val BILL_OF_MATERIAL_COMPONENTS_QUERY = """
            SELECT line.bom_line_id, line.component_product_id, line.component_sku, line.quantity_per_unit,
                   line.scrap_percentage, line.sequence, component.base_uom AS component_base_uom
            FROM bom_line line
            JOIN product component ON component.product_id = line.component_product_id
            WHERE line.bom_id = $1
            ORDER BY line.sequence ASC, line.bom_line_id ASC
        """

        const val LOCK_FINISHED_PRODUCT_QUERY = """
            SELECT product_id, base_uom, product_type::text AS product_type, active
            FROM product
            WHERE product_id = $1
            FOR UPDATE
        """

        const val LOCK_LOCATION_QUERY = """
            SELECT location_id, location_type::text AS location_type, is_active
            FROM location
            WHERE location_id = $1
            FOR UPDATE
        """

        const val SELECT_PLAN_COMMAND_LEDGER_QUERY = """
            SELECT command_id, request_fingerprint, response_payload
            FROM manufacturing_command_ledger
            WHERE organization_id = $1
              AND actor_subject = $2
              AND operation_id = $3
              AND target_id = $4
              AND idempotency_key = $5
              AND issuer IS NOT DISTINCT FROM $6
            FOR UPDATE
        """

        const val INSERT_PLAN_COMMAND_LEDGER_QUERY = """
            INSERT INTO manufacturing_command_ledger (
                command_id, organization_id, actor_subject, operation_id, target_id,
                idempotency_key, request_fingerprint, issuer
            )
            VALUES ($1, $2, $3, $4, $5, $6, $7, $8)
            ON CONFLICT (organization_id, issuer, actor_subject, operation_id, target_id, idempotency_key)
            DO NOTHING
            RETURNING command_id
        """

        const val STORE_PLAN_COMMAND_RESPONSE_QUERY = """
            UPDATE manufacturing_command_ledger
            SET response_status = $2, response_payload = $3, updated_at = NOW()
            WHERE command_id = $1
              AND response_payload IS NULL
        """

        const val NEXT_WORK_ORDER_NUMBER_QUERY = "SELECT nextval('work_order_number_seq') AS sequence_value"

        const val INSERT_PLANNED_WORK_ORDER_QUERY = """
            INSERT INTO work_order (
                work_order_id, work_order_number, product_id, bom_id, location_id, planned_quantity, actual_quantity,
                status, planned_start, actual_start, planned_end, actual_end, notes, created_at, updated_at,
                api_contract_version, planned_by_subject, planned_by_issuer, execution_snapshot
            )
            VALUES ($1, $2, $3, $4, $5, $6::numeric, NULL,
                    'PLANNED'::work_order_status, $7, NULL, $8, NULL, $9, NOW(), NOW(),
                    1, $10, $11, $12::json)
            RETURNING work_order_id
        """

        const val INSERT_PLANNED_EVENT_QUERY = """
            INSERT INTO work_order_event (
                event_id, work_order_id, event_type, from_status, to_status,
                organization_id, actor_subject, actor_issuer, command_id, cancellation_reason, created_at
            )
            VALUES ($1, $2, 'PLANNED', NULL, 'PLANNED'::work_order_status, $3, $4, $5, $6, NULL, NOW())
        """

        const val MAX_PAGE_SIZE = 100
        const val API_CONTRACT_VERSION = 1
        const val RECORD_ORIGIN_LEGACY = "LEGACY"
        const val RECORD_ORIGIN_API = "API"
        const val COMPLETED_STATUS = "COMPLETED"
        const val WORK_ORDER_NOT_FOUND_MESSAGE = "Work order not found"
        const val RUN_NOT_FOUND_MESSAGE = "Production run not found"
        const val WORK_ORDER_STATUS_MESSAGE = "status must be PLANNED, IN_PROGRESS, COMPLETED, or CANCELLED"
        const val RUN_STATUS_MESSAGE = "status must be IN_PROGRESS or COMPLETED"
        val UUID_PATTERN = Regex("^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$")
        val HUNDRED: BigDecimal = BigDecimal("100")
        val WORK_ORDER_STATUSES = setOf("PLANNED", "IN_PROGRESS", "COMPLETED", "CANCELLED")
        val RUN_STATUSES = setOf("IN_PROGRESS", "COMPLETED")
        val WORK_ORDER_SORT_COLUMNS = mapOf(
            "workordernumber" to "w.work_order_number",
            "plannedstart" to "w.planned_start",
            "status" to "w.status"
        )
        val RUN_SORT_COLUMNS = mapOf(
            "rundate" to "r.run_date",
            "status" to "r.status"
        )

        const val WORK_ORDER_SELECT = """
            SELECT w.work_order_id, w.work_order_number, w.product_id, w.bom_id, w.location_id,
                   w.planned_quantity, w.actual_quantity, w.status::text AS work_order_status,
                   w.planned_start, w.actual_start, w.planned_end, w.actual_end, w.notes,
                   w.api_contract_version, w.planned_by_subject, w.planned_by_issuer,
                   w.started_by_subject, w.started_by_issuer, w.completed_by_subject, w.completed_by_issuer,
                   w.cancelled_by_subject, w.cancelled_by_issuer, w.cancellation_reason, w.cancelled_at,
                   w.execution_snapshot,
                   COALESCE(SUM(CASE WHEN r.status = 'COMPLETED' THEN r.output_quantity END), 0) AS good_output,
                   COALESCE(SUM(CASE WHEN r.status = 'COMPLETED' THEN r.scrap_quantity END), 0) AS scrap_output
            FROM work_order w
            LEFT JOIN production_run r ON r.work_order_id = w.work_order_id
        """

        const val RUN_SELECT = """
            SELECT r.run_id, r.work_order_id, r.run_date, r.operator_id, r.output_quantity, r.scrap_quantity,
                   r.status::text AS run_status, r.api_contract_version, r.started_at, r.completed_at,
                   r.started_by_subject, r.started_by_issuer, r.completed_by_subject, r.completed_by_issuer
            FROM production_run r
        """
    }
}
