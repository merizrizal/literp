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

class ManufacturingWorkOrderForbidden(message: String) : RuntimeException(message)

class ManufacturingWorkOrderConflict(message: String) : IllegalStateException(message)

/**
 * Task 05.5 Chunk 7 repository. The four reads are scoped in SQL by the work-order location. All six commands are
 * implemented here: `planWorkOrder`, `startWorkOrder`, `cancelWorkOrder`, `startProductionRun`,
 * `completeProductionRun` and `completeWorkOrder`. Client values are bound as parameters; sort columns come only
 * from allowlist constants.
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
                    claimCommand(
                        connection, organization, subject, issuer, PLAN_OPERATION_ID, PLAN_TARGET_ID,
                        normalizedKey, fingerprint
                    )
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

    private data class CommandState(val commandId: String, val responsePayload: JsonObject?)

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
                "plannedQuantity must have at most 9 whole digits and at most 3 fractional digits, without leading zeros"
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

    /**
     * Claims one command key in the ledger for a given operation and target. A claim for the same scope
     * returns the stored state; a different fingerprint is a conflict. Plan, start, and cancel share this claim.
     */
    private fun claimCommand(
        connection: SqlConnection,
        organizationId: String,
        actorSubject: String,
        actorIssuer: String,
        operationId: String,
        targetId: String,
        idempotencyKey: String,
        requestFingerprint: String
    ): Single<CommandState> {
        val scope = Tuple.from(listOf(organizationId, actorSubject, operationId, targetId, idempotencyKey, actorIssuer))
        val candidateCommandId = UUID.randomUUID().toString()
        return connection.preparedQuery(SELECT_COMMAND_LEDGER_QUERY)
            .rxExecute(scope)
            .flatMap { existing ->
                if (existing.size() > 0) {
                    Single.just(readCommandState(existing.first(), requestFingerprint))
                } else {
                    connection.preparedQuery(INSERT_COMMAND_LEDGER_QUERY)
                        .rxExecute(
                            Tuple.from(
                                listOf(
                                    candidateCommandId,
                                    organizationId,
                                    actorSubject,
                                    operationId,
                                    targetId,
                                    idempotencyKey,
                                    requestFingerprint,
                                    actorIssuer
                                )
                            )
                        )
                        .flatMap { inserted ->
                            if (inserted.size() > 0) {
                                Single.just(CommandState(candidateCommandId, null))
                            } else {
                                // Another transaction won the same key. Its row is committed by now, so re-read it.
                                connection.preparedQuery(SELECT_COMMAND_LEDGER_QUERY)
                                    .rxExecute(scope)
                                    .flatMap { retry ->
                                        if (retry.size() == 0) {
                                            Single.error<CommandState>(IllegalStateException("Failed to claim work-order command key"))
                                        } else {
                                            Single.just(readCommandState(retry.first(), requestFingerprint))
                                        }
                                    }
                            }
                        }
                }
            }
    }

    private fun readCommandState(row: Row, expectedFingerprint: String): CommandState {
        if (row.getString("request_fingerprint") != expectedFingerprint) {
            throw ManufacturingWorkOrderConflict(IDEMPOTENCY_CONFLICT_MESSAGE)
        }
        val payload = row.getJsonObject("response_payload")
            ?: throw ManufacturingWorkOrderConflict(IDEMPOTENCY_CONFLICT_MESSAGE)
        return CommandState(row.getString("command_id"), payload)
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
        connection.preparedQuery(STORE_COMMAND_RESPONSE_QUERY)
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

    /**
     * Starts one PLANNED work order, or returns the current state of an IN_PROGRESS one. Lock order: the scoped
     * work-order row, then the command claim, then the graph advisory lock, then, for a PLANNED order only, the
     * pinned BOM row, the finished-product row and the location row. A saved response replays without a write.
     * A legacy order and a CANCELLED or COMPLETED order are refused, and the refusal writes nothing.
     */
    fun startWorkOrder(
        workOrderId: String,
        idempotencyKey: String,
        actorSubject: String,
        actorIssuer: String,
        organizationId: String,
        authorizedLocationIds: Set<String>
    ): Single<JsonObject> = Single.defer {
        val normalizedWorkOrderId = requiredUuid(workOrderId, "workOrderId").lowercase()
        val normalizedKey = requiredIdempotencyKey(idempotencyKey)
        val subject = requiredTrustedValue(actorSubject, "actorSubject")
        val issuer = requiredTrustedValue(actorIssuer, "actorIssuer")
        val organization = requiredTrustedValue(organizationId, "organizationId")
        requireGrants(authorizedLocationIds)
        val fingerprint = commandFingerprint(START_OPERATION_ID, "")

        inTransaction { connection ->
            lockScopedWorkOrder(connection, normalizedWorkOrderId, authorizedLocationIds)
                .flatMap { workOrder ->
                    claimCommand(
                        connection, organization, subject, issuer, START_OPERATION_ID, normalizedWorkOrderId,
                        normalizedKey, fingerprint
                    ).flatMap { command ->
                        val storedResponse = command.responsePayload
                        if (storedResponse != null) {
                            Single.just(storedResponse)
                        } else {
                            takeGraphLock(connection)
                                .flatMap {
                                    startWorkOrderTransition(connection, workOrder, subject, issuer, organization, command.commandId)
                                }
                                .flatMap { response -> storeCommandResponse(connection, command.commandId, 200, response) }
                        }
                    }
                }
        }
    }

    private fun startWorkOrderTransition(
        connection: SqlConnection,
        workOrder: Row,
        subject: String,
        issuer: String,
        organization: String,
        commandId: String
    ): Single<JsonObject> {
        val workOrderId = workOrder.getString("work_order_id")
        val status = workOrder.getString("work_order_status")
        return when {
            workOrder.getInteger("api_contract_version") == null ->
                Single.error<JsonObject>(ManufacturingWorkOrderConflict(LEGACY_RECORD_MESSAGE))
            status == PLANNED_STATUS ->
                startPlannedWorkOrder(connection, workOrder, subject, issuer, organization, commandId)
            status == IN_PROGRESS_STATUS -> readWorkOrder(connection, workOrderId)
            else -> Single.error<JsonObject>(ManufacturingWorkOrderConflict(WORK_ORDER_STATE_MESSAGE))
        }
    }

    /** A PLANNED order is started only when its pinned definition still matches and its references are eligible. */
    private fun startPlannedWorkOrder(
        connection: SqlConnection,
        workOrder: Row,
        subject: String,
        issuer: String,
        organization: String,
        commandId: String
    ): Single<JsonObject> {
        val workOrderId = workOrder.getString("work_order_id")
        val bomId = workOrder.getString("bom_id")
        val snapshot = pinnedSnapshot(workOrder)
        return lockPlanBillOfMaterial(connection, bomId)
            .flatMap { bom ->
                verifyPinnedBillOfMaterial(bom, workOrder, snapshot)
                loadBillOfMaterialComponents(connection, bomId)
                    .map { components -> verifyPinnedComponents(components, snapshot) }
            }
            .flatMap { lockFinishedProduct(connection, workOrder.getString("product_id")) }
            .flatMap { requireProductionLocation(connection, workOrder.getString("location_id")) }
            .flatMap { updateWorkOrderToInProgress(connection, workOrderId, subject, issuer) }
            .flatMap {
                insertTransitionEvent(
                    connection, workOrderId, STARTED_EVENT_TYPE, PLANNED_STATUS, IN_PROGRESS_STATUS,
                    organization, subject, issuer, commandId, null
                )
            }
            .flatMap { readWorkOrder(connection, workOrderId) }
    }

    /**
     * Closes one IN_PROGRESS work order that has at least one COMPLETED run and no open run (G7-D option A). Lock order:
     * the scoped work-order row, then the command claim, then the aggregate under that row lock, then the guarded
     * work-order UPDATE and the event. No graph lock and no BOM, product or location row is taken, because completion
     * reads none of them (ADS line 190). Every writer of an existing work order locks that row first, so no cycle is
     * possible. The order differs from start, cancel and run start by design. A COMPLETED order repeats with its current
     * state and writes no event. The handler refuses any body field before this call.
     */
    fun completeWorkOrder(
        workOrderId: String,
        idempotencyKey: String,
        actorSubject: String,
        actorIssuer: String,
        organizationId: String,
        authorizedLocationIds: Set<String>
    ): Single<JsonObject> = Single.defer {
        val normalizedWorkOrderId = requiredUuid(workOrderId, "workOrderId").lowercase()
        val normalizedKey = requiredIdempotencyKey(idempotencyKey)
        val subject = requiredTrustedValue(actorSubject, "actorSubject")
        val issuer = requiredTrustedValue(actorIssuer, "actorIssuer")
        val organization = requiredTrustedValue(organizationId, "organizationId")
        requireGrants(authorizedLocationIds)
        val fingerprint = commandFingerprint(COMPLETE_WORK_ORDER_OPERATION_ID, "")

        inTransaction { connection ->
            lockScopedWorkOrder(connection, normalizedWorkOrderId, authorizedLocationIds)
                .flatMap { workOrder ->
                    claimCommand(
                        connection, organization, subject, issuer, COMPLETE_WORK_ORDER_OPERATION_ID,
                        normalizedWorkOrderId, normalizedKey, fingerprint
                    ).flatMap { command ->
                        val storedResponse = command.responsePayload
                        if (storedResponse != null) {
                            Single.just(storedResponse)
                        } else {
                            completeWorkOrderTransition(connection, workOrder, subject, issuer, organization, command.commandId)
                                .flatMap { response -> storeCommandResponse(connection, command.commandId, 200, response) }
                        }
                    }
                }
        }
    }

    private fun completeWorkOrderTransition(
        connection: SqlConnection,
        workOrder: Row,
        subject: String,
        issuer: String,
        organization: String,
        commandId: String
    ): Single<JsonObject> {
        val workOrderId = workOrder.getString("work_order_id")
        val status = workOrder.getString("work_order_status")
        return when {
            workOrder.getInteger("api_contract_version") == null ->
                Single.error<JsonObject>(ManufacturingWorkOrderConflict(LEGACY_RECORD_MESSAGE))
            status == COMPLETED_STATUS -> readWorkOrder(connection, workOrderId)
            status != IN_PROGRESS_STATUS ->
                Single.error<JsonObject>(ManufacturingWorkOrderConflict(WORK_ORDER_STATE_MESSAGE))
            else ->
                requireNoOpenRun(connection, workOrderId)
                    .flatMap { requireCompletedRun(connection, workOrderId) }
                    .flatMap { completedOutputTotal(connection, workOrderId) }
                    .flatMap { total -> requireWithinCapacity(total) }
                    .flatMap { total -> updateWorkOrderToCompleted(connection, workOrderId, total, subject, issuer) }
                    .flatMap {
                        insertTransitionEvent(
                            connection, workOrderId, COMPLETED_EVENT_TYPE, IN_PROGRESS_STATUS, COMPLETED_STATUS,
                            organization, subject, issuer, commandId, null
                        )
                    }
                    .flatMap { readWorkOrder(connection, workOrderId) }
        }
    }

    private fun requireCompletedRun(connection: SqlConnection, workOrderId: String): Single<Unit> =
        connection.preparedQuery(COUNT_COMPLETED_RUNS_QUERY)
            .rxExecute(Tuple.of(workOrderId))
            .flatMap { rows ->
                if (rows.first().getLong("total") == 0L) {
                    Single.error<Unit>(ManufacturingWorkOrderConflict(NO_COMPLETED_RUN_MESSAGE))
                } else {
                    Single.just(Unit)
                }
            }

    /** A guarded UPDATE that does not match exactly one row means the order changed under the lock. */
    private fun updateWorkOrderToCompleted(
        connection: SqlConnection,
        workOrderId: String,
        total: BigDecimal,
        subject: String,
        issuer: String
    ): Single<Unit> =
        connection.preparedQuery(UPDATE_WORK_ORDER_COMPLETED_QUERY)
            // The NUMERIC total is bound as BigDecimal, as the planned quantity is.
            .rxExecute(Tuple.from(listOf(workOrderId, total, subject, issuer)))
            .flatMap { result -> requireOneRow(result.rowCount()) }

    /**
     * Cancels a PLANNED or IN_PROGRESS work order that has no production run. It uses the same lock order as
     * startWorkOrder. A CANCELLED order repeats only with the same reason. The cancellation records zero actual
     * output and an end time, keeps any actual start, and fabricates no production result.
     */
    fun cancelWorkOrder(
        workOrderId: String,
        payload: JsonObject,
        idempotencyKey: String,
        actorSubject: String,
        actorIssuer: String,
        organizationId: String,
        authorizedLocationIds: Set<String>
    ): Single<JsonObject> = Single.defer {
        val normalizedWorkOrderId = requiredUuid(workOrderId, "workOrderId").lowercase()
        val reason = parseCancelRequest(payload)
        val normalizedKey = requiredIdempotencyKey(idempotencyKey)
        val subject = requiredTrustedValue(actorSubject, "actorSubject")
        val issuer = requiredTrustedValue(actorIssuer, "actorIssuer")
        val organization = requiredTrustedValue(organizationId, "organizationId")
        requireGrants(authorizedLocationIds)
        val fingerprint = commandFingerprint(CANCEL_OPERATION_ID, reason)

        inTransaction { connection ->
            lockScopedWorkOrder(connection, normalizedWorkOrderId, authorizedLocationIds)
                .flatMap { workOrder ->
                    claimCommand(
                        connection, organization, subject, issuer, CANCEL_OPERATION_ID, normalizedWorkOrderId,
                        normalizedKey, fingerprint
                    ).flatMap { command ->
                        val storedResponse = command.responsePayload
                        if (storedResponse != null) {
                            Single.just(storedResponse)
                        } else {
                            takeGraphLock(connection)
                                .flatMap {
                                    cancelWorkOrderTransition(
                                        connection, workOrder, reason, subject, issuer, organization, command.commandId
                                    )
                                }
                                .flatMap { response -> storeCommandResponse(connection, command.commandId, 200, response) }
                        }
                    }
                }
        }
    }

    private fun cancelWorkOrderTransition(
        connection: SqlConnection,
        workOrder: Row,
        reason: String,
        subject: String,
        issuer: String,
        organization: String,
        commandId: String
    ): Single<JsonObject> {
        val workOrderId = workOrder.getString("work_order_id")
        val status = workOrder.getString("work_order_status")
        return when {
            workOrder.getInteger("api_contract_version") == null ->
                Single.error<JsonObject>(ManufacturingWorkOrderConflict(LEGACY_RECORD_MESSAGE))
            status == CANCELLED_STATUS ->
                if (workOrder.getString("cancellation_reason") == reason) {
                    readWorkOrder(connection, workOrderId)
                } else {
                    Single.error<JsonObject>(ManufacturingWorkOrderConflict(CANCELLATION_REASON_MESSAGE))
                }
            status == PLANNED_STATUS || status == IN_PROGRESS_STATUS ->
                requireNoProductionRun(connection, workOrderId)
                    .flatMap { updateWorkOrderToCancelled(connection, workOrderId, reason, subject, issuer) }
                    .flatMap {
                        insertTransitionEvent(
                            connection, workOrderId, CANCELLED_EVENT_TYPE, status, CANCELLED_STATUS,
                            organization, subject, issuer, commandId, reason
                        )
                    }
                    .flatMap { readWorkOrder(connection, workOrderId) }
            else -> Single.error<JsonObject>(ManufacturingWorkOrderConflict(WORK_ORDER_STATE_MESSAGE))
        }
    }

    private fun requireGrants(authorizedLocationIds: Set<String>) {
        if (authorizedLocationIds.isEmpty()) {
            throw ManufacturingWorkOrderForbidden(FORBIDDEN_MESSAGE)
        }
    }

    private fun parseCancelRequest(payload: JsonObject): String {
        if (payload.fieldNames().any { it != CANCEL_REASON_FIELD }) {
            throw ManufacturingWorkOrderValidation("Unsupported cancellation field")
        }
        val raw = payload.getValue(CANCEL_REASON_FIELD) as? String
            ?: throw ManufacturingWorkOrderValidation("reason is required")
        val reason = raw.trim()
        if (reason.isEmpty() || reason.length > MAX_CANCELLATION_REASON_LENGTH) {
            throw ManufacturingWorkOrderValidation("reason must be 1 to $MAX_CANCELLATION_REASON_LENGTH characters")
        }
        return reason
    }

    /** Operation name and normalised semantic payload only. Request IDs, times and grants are excluded. */
    private fun commandFingerprint(operationId: String, semanticPayload: String): String {
        val canonical = listOf(operationId, semanticPayload).joinToString(FIELD_SEPARATOR)
        val digest = MessageDigest.getInstance("SHA-256").digest(canonical.toByteArray(StandardCharsets.UTF_8))
        return HexFormat.of().formatHex(digest)
    }

    /** Locks the work-order row in SQL, scoped to the trusted grants. A missing or out-of-grant order is not found. */
    private fun lockScopedWorkOrder(
        connection: SqlConnection,
        workOrderId: String,
        authorizedLocationIds: Set<String>
    ): Single<Row> {
        val params = mutableListOf<Any?>(workOrderId)
        val scope = scopePredicate(params, "location_id", authorizedLocationIds)
        return connection.preparedQuery("$LOCK_WORK_ORDER_QUERY_PREFIX $scope FOR UPDATE")
            .rxExecute(Tuple.from(params))
            .flatMap { rows ->
                if (rows.size() == 0) {
                    Single.error<Row>(ManufacturingWorkOrderNotFound(WORK_ORDER_NOT_FOUND_MESSAGE))
                } else {
                    Single.just(rows.first())
                }
            }
    }

    private fun readWorkOrder(connection: SqlConnection, workOrderId: String): Single<JsonObject> =
        connection.preparedQuery("$WORK_ORDER_SELECT WHERE w.work_order_id = $1 GROUP BY w.work_order_id")
            .rxExecute(Tuple.of(workOrderId))
            .map { rows -> workOrderJson(rows.first()) }

    private fun requireNoProductionRun(connection: SqlConnection, workOrderId: String): Single<Unit> =
        connection.preparedQuery(COUNT_PRODUCTION_RUNS_QUERY)
            .rxExecute(Tuple.of(workOrderId))
            .flatMap { rows ->
                if (rows.first().getLong("total") > 0L) {
                    Single.error<Unit>(ManufacturingWorkOrderConflict(RUN_EXISTS_MESSAGE))
                } else {
                    Single.just(Unit)
                }
            }

    private fun updateWorkOrderToInProgress(
        connection: SqlConnection,
        workOrderId: String,
        subject: String,
        issuer: String
    ): Single<Unit> =
        connection.preparedQuery(START_WORK_ORDER_UPDATE_QUERY)
            .rxExecute(Tuple.from(listOf(workOrderId, subject, issuer)))
            .flatMap { result -> requireOneRow(result.rowCount()) }

    private fun updateWorkOrderToCancelled(
        connection: SqlConnection,
        workOrderId: String,
        reason: String,
        subject: String,
        issuer: String
    ): Single<Unit> =
        connection.preparedQuery(CANCEL_WORK_ORDER_UPDATE_QUERY)
            .rxExecute(Tuple.from(listOf(workOrderId, subject, issuer, reason)))
            .flatMap { result -> requireOneRow(result.rowCount()) }

    private fun insertTransitionEvent(
        connection: SqlConnection,
        workOrderId: String,
        eventType: String,
        fromStatus: String,
        toStatus: String,
        organization: String,
        subject: String,
        issuer: String,
        commandId: String,
        cancellationReason: String?
    ): Single<Unit> =
        connection.preparedQuery(INSERT_TRANSITION_EVENT_QUERY)
            .rxExecute(
                Tuple.from(
                    listOf(
                        UUID.randomUUID().toString(), workOrderId, eventType, fromStatus, toStatus,
                        organization, subject, issuer, commandId, cancellationReason
                    )
                )
            )
            .flatMap { result -> requireOneRow(result.rowCount()) }

    /** A guarded UPDATE that does not match exactly one row means the state changed under the lock: refuse it. */
    private fun requireOneRow(rowCount: Int): Single<Unit> =
        if (rowCount == 1) {
            Single.just(Unit)
        } else {
            Single.error<Unit>(ManufacturingWorkOrderConflict(WORK_ORDER_STATE_MESSAGE))
        }

    /** Reads the pinned execution snapshot. The json column may arrive as text or as a parsed object. */
    private fun pinnedSnapshot(workOrder: Row): JsonObject {
        val snapshot = when (val value = workOrder.getValue("execution_snapshot")) {
            is JsonObject -> value
            is String -> runCatching { JsonObject(value) }.getOrNull()
            else -> null
        }
        return snapshot ?: throw ManufacturingWorkOrderConflict(PINNED_DEFINITION_MESSAGE)
    }

    /** The pinned BOM must still be ACTIVE or DEPRECATED, and must be the same BOM, version and product. */
    private fun verifyPinnedBillOfMaterial(bom: Row, workOrder: Row, snapshot: JsonObject) {
        val status = bom.getString("bom_status_text")
        if (status != ACTIVE_BOM_STATUS && status != DEPRECATED_BOM_STATUS) {
            throw ManufacturingWorkOrderConflict(PINNED_BILL_OF_MATERIAL_STATUS_MESSAGE)
        }
        val bomId = workOrder.getString("bom_id")
        val productId = workOrder.getString("product_id")
        val identityMatches = snapshot.getString("bomId") == bomId &&
            bom.getString("bom_id") == bomId &&
            snapshot.getInteger("bomVersion") == bom.getInteger("bom_version") &&
            snapshot.getString("finishedProductId") == productId &&
            bom.getString("product_id") == productId
        if (!identityMatches) {
            throw ManufacturingWorkOrderConflict(PINNED_DEFINITION_MESSAGE)
        }
    }

    /** Every pinned component must match a current BOM line on identity, product, quantity, scrap and sequence. */
    private fun verifyPinnedComponents(components: List<Row>, snapshot: JsonObject) {
        val pinned = snapshot.getJsonArray("components")
        if (pinned == null || pinned.size() != components.size) {
            throw ManufacturingWorkOrderConflict(PINNED_DEFINITION_MESSAGE)
        }
        val linesById = components.associateBy { it.getString("bom_line_id") }
        for (index in 0 until pinned.size()) {
            val expected = pinned.getJsonObject(index)
            val actual = linesById[expected.getString("bomLineId")]
                ?: throw ManufacturingWorkOrderConflict(PINNED_DEFINITION_MESSAGE)
            val matches = actual.getString("component_product_id") == expected.getString("componentProductId") &&
                actual.getBigDecimal("quantity_per_unit").compareTo(pinnedDecimal(expected.getString("quantityPerUnit"))) == 0 &&
                actual.getBigDecimal("scrap_percentage").compareTo(pinnedDecimal(expected.getString("scrapPercentage"))) == 0 &&
                actual.getInteger("sequence") == expected.getInteger("sequence")
            if (!matches) {
                throw ManufacturingWorkOrderConflict(PINNED_DEFINITION_MESSAGE)
            }
        }
    }

    private fun pinnedDecimal(value: String?): BigDecimal =
        runCatching { BigDecimal(value) }.getOrElse { throw ManufacturingWorkOrderConflict(PINNED_DEFINITION_MESSAGE) }

    /**
     * Starts the one execution run of an IN_PROGRESS work order. Lock order (G6-D option B): the scoped work-order
     * row, then the command claim, then the graph advisory lock, then, for a new key only, the finished-product row
     * and the location row. Run start reads no bill-of-material definition and writes no work-order column. A saved
     * response replays without a write. The run, its STARTED event and the command response commit together. A second
     * open run is refused by an explicit count under the work-order lock and by the partial unique index as a backstop.
     * The run starts with zero output and scrap, and the starter is the trusted principal, never a body field.
     */
    fun startProductionRun(
        workOrderId: String,
        idempotencyKey: String,
        actorSubject: String,
        actorIssuer: String,
        organizationId: String,
        authorizedLocationIds: Set<String>
    ): Single<JsonObject> = Single.defer {
        val normalizedWorkOrderId = requiredUuid(workOrderId, "workOrderId").lowercase()
        val normalizedKey = requiredIdempotencyKey(idempotencyKey)
        val subject = requiredTrustedValue(actorSubject, "actorSubject")
        val issuer = requiredTrustedValue(actorIssuer, "actorIssuer")
        val organization = requiredTrustedValue(organizationId, "organizationId")
        requireGrants(authorizedLocationIds)
        val fingerprint = commandFingerprint(START_RUN_OPERATION_ID, "")

        inTransaction { connection ->
            lockScopedWorkOrder(connection, normalizedWorkOrderId, authorizedLocationIds)
                .flatMap { workOrder ->
                    claimCommand(
                        connection, organization, subject, issuer, START_RUN_OPERATION_ID, normalizedWorkOrderId,
                        normalizedKey, fingerprint
                    ).flatMap { command ->
                        val storedResponse = command.responsePayload
                        if (storedResponse != null) {
                            Single.just(storedResponse)
                        } else {
                            takeGraphLock(connection)
                                .flatMap {
                                    startRunTransition(connection, workOrder, subject, issuer, organization, command.commandId)
                                }
                                .flatMap { response -> storeCommandResponse(connection, command.commandId, 201, response) }
                        }
                    }
                }
        }
    }

    /** A new run starts only under an IN_PROGRESS parent with no open run, a readable snapshot and eligible references. */
    private fun startRunTransition(
        connection: SqlConnection,
        workOrder: Row,
        subject: String,
        issuer: String,
        organization: String,
        commandId: String
    ): Single<JsonObject> {
        val workOrderId = workOrder.getString("work_order_id")
        return when {
            workOrder.getInteger("api_contract_version") == null ->
                Single.error<JsonObject>(ManufacturingWorkOrderConflict(LEGACY_RECORD_MESSAGE))
            workOrder.getString("work_order_status") != IN_PROGRESS_STATUS ->
                Single.error<JsonObject>(ManufacturingWorkOrderConflict(WORK_ORDER_STATE_MESSAGE))
            else ->
                requireNoOpenRun(connection, workOrderId)
                    .flatMap { Single.fromCallable { pinnedSnapshot(workOrder) } }
                    .flatMap { lockFinishedProduct(connection, workOrder.getString("product_id")) }
                    .flatMap { requireProductionLocation(connection, workOrder.getString("location_id")) }
                    .flatMap { insertOpenRun(connection, workOrderId, subject, issuer) }
                    .flatMap { runId ->
                        insertRunStartedEvent(connection, runId, organization, subject, issuer, commandId)
                            .flatMap { readRun(connection, runId) }
                    }
        }
    }

    private fun requireNoOpenRun(connection: SqlConnection, workOrderId: String): Single<Unit> =
        connection.preparedQuery(COUNT_OPEN_RUNS_QUERY)
            .rxExecute(Tuple.of(workOrderId))
            .flatMap { rows ->
                if (rows.first().getLong("total") > 0L) {
                    Single.error<Unit>(ManufacturingWorkOrderConflict(RUN_OPEN_MESSAGE))
                } else {
                    Single.just(Unit)
                }
            }

    /** Inserts the IN_PROGRESS run with zero quantities and the trusted starter. A unique violation of the open-run index is a conflict. */
    private fun insertOpenRun(
        connection: SqlConnection,
        workOrderId: String,
        subject: String,
        issuer: String
    ): Single<String> {
        val runId = UUID.randomUUID().toString()
        return connection.preparedQuery(INSERT_PRODUCTION_RUN_QUERY)
            .rxExecute(Tuple.from(listOf(runId, workOrderId, subject, issuer)))
            .flatMap { result -> requireOneRow(result.rowCount()).map { runId } }
            .onErrorResumeNext { error ->
                Single.error<String>(
                    if (isOpenRunUniqueViolation(error)) ManufacturingWorkOrderConflict(RUN_OPEN_MESSAGE) else error
                )
            }
    }

    private fun insertRunStartedEvent(
        connection: SqlConnection,
        runId: String,
        organization: String,
        subject: String,
        issuer: String,
        commandId: String
    ): Single<Unit> =
        connection.preparedQuery(INSERT_RUN_STARTED_EVENT_QUERY)
            .rxExecute(Tuple.from(listOf(UUID.randomUUID().toString(), runId, organization, subject, issuer, commandId)))
            .flatMap { result -> requireOneRow(result.rowCount()) }

    private fun readRun(connection: SqlConnection, runId: String): Single<JsonObject> =
        connection.preparedQuery("$RUN_SELECT WHERE r.run_id = $1")
            .rxExecute(Tuple.of(runId))
            .map { rows -> runJson(rows.first()) }

    /**
     * True when the error chain holds the unique violation of the open-run partial index. The planning path maps every
     * other unique violation to a number collision, so run start must not reuse that mapping.
     */
    internal fun isOpenRunUniqueViolation(error: Throwable): Boolean {
        var current: Throwable? = error
        while (current != null) {
            if (current.message?.contains(OPEN_RUN_INDEX_NAME) == true && isUniqueViolation(current)) {
                return true
            }
            current = current.cause
        }
        return false
    }

    /** Decimal results of one run completion, normalised to scale 3. The canonical form feeds the fingerprint. */
    private data class RunQuantities(val output: BigDecimal, val scrap: BigDecimal) {
        fun canonical(): String = output.toPlainString() + FIELD_SEPARATOR + scrap.toPlainString()
    }

    /**
     * Records the observed output and scrap of one IN_PROGRESS run and closes it. Lock order (G7-D option A): the
     * scoped work-order row, then the command claim, then the run row matched on run_id and work_order_id. No graph
     * lock and no BOM, product or location row is taken. Completion reads no BOM definition and no product or location
     * row, and ADS line 190 allows closing already-started work after a reference is deactivated. Every writer of an
     * existing work order locks the work-order row first, and no transaction holds a run lock while it waits for a
     * graph, product or location lock, so no cycle is possible. This order differs from start, cancel and run start by
     * design. The run-pair existence check runs under the work-order lock and before the claim, so a replay for a run
     * of another work order is refused with 404 and returns no foreign data. A saved response replays before any state
     * check. An identical completed result is a no-op with no event.
     */
    fun completeProductionRun(
        workOrderId: String,
        runId: String,
        payload: JsonObject,
        idempotencyKey: String,
        actorSubject: String,
        actorIssuer: String,
        organizationId: String,
        authorizedLocationIds: Set<String>
    ): Single<JsonObject> = Single.defer {
        val normalizedWorkOrderId = requiredUuid(workOrderId, "workOrderId").lowercase()
        val normalizedRunId = requiredUuid(runId, "runId").lowercase()
        val normalizedKey = requiredIdempotencyKey(idempotencyKey)
        val subject = requiredTrustedValue(actorSubject, "actorSubject")
        val issuer = requiredTrustedValue(actorIssuer, "actorIssuer")
        val organization = requiredTrustedValue(organizationId, "organizationId")
        requireGrants(authorizedLocationIds)
        val quantities = parseRunResultRequest(payload)
        val fingerprint = commandFingerprint(COMPLETE_RUN_OPERATION_ID, quantities.canonical())

        inTransaction { connection ->
            lockScopedWorkOrder(connection, normalizedWorkOrderId, authorizedLocationIds)
                .flatMap { workOrder ->
                    requireRunOfWorkOrder(connection, normalizedWorkOrderId, normalizedRunId)
                        .flatMap {
                            claimCommand(
                                connection, organization, subject, issuer, COMPLETE_RUN_OPERATION_ID, normalizedRunId,
                                normalizedKey, fingerprint
                            )
                        }
                        .flatMap { command ->
                            val storedResponse = command.responsePayload
                            if (storedResponse != null) {
                                Single.just(storedResponse)
                            } else {
                                lockRunForCompletion(connection, normalizedWorkOrderId, normalizedRunId)
                                    .flatMap { run ->
                                        completeRunTransition(
                                            connection, workOrder, run, quantities, subject, issuer, organization,
                                            command.commandId
                                        )
                                    }
                                    .flatMap { response -> storeCommandResponse(connection, command.commandId, 200, response) }
                            }
                        }
                }
        }
    }

    /**
     * The body must contain exactly outputQuantity and scrapQuantity, each a JSON string that matches the published
     * DecimalQuantity pattern. JSON numbers, extra or missing fields, and a zero attempted total are refused. The
     * refusal writes nothing and echoes no body value.
     */
    private fun parseRunResultRequest(payload: JsonObject): RunQuantities {
        if (payload.size() != 2 || !payload.containsKey(OUTPUT_QUANTITY_FIELD) || !payload.containsKey(SCRAP_QUANTITY_FIELD)) {
            throw ManufacturingWorkOrderValidation(RUN_RESULT_FIELDS_MESSAGE)
        }
        val output = requiredResultQuantity(payload, OUTPUT_QUANTITY_FIELD)
        val scrap = requiredResultQuantity(payload, SCRAP_QUANTITY_FIELD)
        if (output.signum() == 0 && scrap.signum() == 0) {
            throw ManufacturingWorkOrderValidation(RUN_RESULT_TOTAL_MESSAGE)
        }
        return RunQuantities(output, scrap)
    }

    private fun requiredResultQuantity(payload: JsonObject, field: String): BigDecimal {
        val text = payload.getValue(field) as? String ?: throw ManufacturingWorkOrderValidation(RUN_RESULT_QUANTITY_MESSAGE)
        if (!DECIMAL_QUANTITY_PATTERN.matches(text)) {
            throw ManufacturingWorkOrderValidation(RUN_RESULT_QUANTITY_MESSAGE)
        }
        return BigDecimal(text).setScale(3)
    }

    /** Confirms, without a lock, that the run belongs to the work order. The caller already holds the work-order lock. */
    private fun requireRunOfWorkOrder(connection: SqlConnection, workOrderId: String, runId: String): Single<Unit> =
        connection.preparedQuery(COUNT_RUN_OF_WORK_ORDER_QUERY)
            .rxExecute(Tuple.of(runId, workOrderId))
            .flatMap { rows ->
                if (rows.first().getLong("total") == 0L) {
                    Single.error<Unit>(ManufacturingWorkOrderNotFound(RUN_NOT_FOUND_MESSAGE))
                } else {
                    Single.just(Unit)
                }
            }

    /** Locks the run row for update, matched on both run_id and work_order_id. A missing pair is not found. */
    private fun lockRunForCompletion(connection: SqlConnection, workOrderId: String, runId: String): Single<Row> =
        connection.preparedQuery(LOCK_PRODUCTION_RUN_QUERY)
            .rxExecute(Tuple.of(runId, workOrderId))
            .flatMap { rows ->
                if (rows.size() == 0) {
                    Single.error<Row>(ManufacturingWorkOrderNotFound(RUN_NOT_FOUND_MESSAGE))
                } else {
                    Single.just(rows.first())
                }
            }

    private fun completeRunTransition(
        connection: SqlConnection,
        workOrder: Row,
        run: Row,
        quantities: RunQuantities,
        subject: String,
        issuer: String,
        organization: String,
        commandId: String
    ): Single<JsonObject> {
        val workOrderId = workOrder.getString("work_order_id")
        val runId = run.getString("run_id")
        val status = run.getString("run_status")
        return when {
            workOrder.getInteger("api_contract_version") == null || run.getInteger("api_contract_version") == null ->
                Single.error<JsonObject>(ManufacturingWorkOrderConflict(LEGACY_RECORD_MESSAGE))
            status == COMPLETED_STATUS ->
                // An identical completed result is a no-op with no write. Different quantities are a conflict.
                if (sameRunResult(run, quantities)) {
                    readRun(connection, runId)
                } else {
                    Single.error<JsonObject>(ManufacturingWorkOrderConflict(RUN_RESULT_CONFLICT_MESSAGE))
                }
            status == IN_PROGRESS_STATUS && workOrder.getString("work_order_status") != IN_PROGRESS_STATUS ->
                Single.error<JsonObject>(ManufacturingWorkOrderConflict(WORK_ORDER_STATE_MESSAGE))
            status == IN_PROGRESS_STATUS ->
                completedOutputTotal(connection, workOrderId)
                    .flatMap { completed -> requireWithinCapacity(completed.add(quantities.output)) }
                    .flatMap { updateRunToCompleted(connection, runId, quantities, subject, issuer) }
                    .flatMap { insertRunCompletedEvent(connection, runId, organization, subject, issuer, commandId) }
                    .flatMap { readRun(connection, runId) }
            else -> Single.error<JsonObject>(ManufacturingWorkOrderConflict(RUN_STATE_MESSAGE))
        }
    }

    private fun sameRunResult(run: Row, quantities: RunQuantities): Boolean =
        run.getBigDecimal("output_quantity").setScale(3).compareTo(quantities.output) == 0 &&
            run.getBigDecimal("scrap_quantity").setScale(3).compareTo(quantities.scrap) == 0

    /** Sum of the good output of COMPLETED runs of one work order, at scale 3. Open and cancelled runs add nothing. */
    private fun completedOutputTotal(connection: SqlConnection, workOrderId: String): Single<BigDecimal> =
        connection.preparedQuery(SUM_COMPLETED_OUTPUT_QUERY)
            .rxExecute(Tuple.of(workOrderId))
            .map { rows -> rows.first().getBigDecimal("total_output").setScale(3) }

    /** The NUMERIC(12,3) capacity of the good-output total. A total above it is refused before any write. */
    private fun requireWithinCapacity(total: BigDecimal): Single<BigDecimal> =
        if (total > MAX_WORK_ORDER_QUANTITY) {
            Single.error<BigDecimal>(ManufacturingWorkOrderConflict(RESULT_CAPACITY_MESSAGE))
        } else {
            Single.just(total)
        }

    private fun updateRunToCompleted(
        connection: SqlConnection,
        runId: String,
        quantities: RunQuantities,
        subject: String,
        issuer: String
    ): Single<Unit> =
        connection.preparedQuery(UPDATE_RUN_COMPLETED_QUERY)
            // The NUMERIC parameters are bound as BigDecimal. The SQL client does not coerce a String to a numeric type.
            .rxExecute(Tuple.from(listOf(runId, quantities.output, quantities.scrap, subject, issuer)))
            .flatMap { result -> requireOneRunRow(result.rowCount()) }

    private fun insertRunCompletedEvent(
        connection: SqlConnection,
        runId: String,
        organization: String,
        subject: String,
        issuer: String,
        commandId: String
    ): Single<Unit> =
        connection.preparedQuery(INSERT_RUN_COMPLETED_EVENT_QUERY)
            .rxExecute(Tuple.from(listOf(UUID.randomUUID().toString(), runId, organization, subject, issuer, commandId)))
            .flatMap { result -> requireOneRunRow(result.rowCount()) }

    /** A guarded run UPDATE or event insert that does not match exactly one row means the run changed under the lock. */
    private fun requireOneRunRow(rowCount: Int): Single<Unit> =
        if (rowCount == 1) {
            Single.just(Unit)
        } else {
            Single.error<Unit>(ManufacturingWorkOrderConflict(RUN_STATE_MESSAGE))
        }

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
        const val START_OPERATION_ID = "startWorkOrder"
        const val CANCEL_OPERATION_ID = "cancelWorkOrder"
        const val CANCEL_REASON_FIELD = "reason"
        const val MAX_CANCELLATION_REASON_LENGTH = 500
        const val PLANNED_STATUS = "PLANNED"
        const val IN_PROGRESS_STATUS = "IN_PROGRESS"
        const val CANCELLED_STATUS = "CANCELLED"
        const val DEPRECATED_BOM_STATUS = "DEPRECATED"
        const val STARTED_EVENT_TYPE = "STARTED"
        const val CANCELLED_EVENT_TYPE = "CANCELLED"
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
        const val LEGACY_RECORD_MESSAGE = "Legacy work order is read-only"
        const val WORK_ORDER_STATE_MESSAGE = "Work order is not in a state that allows this command"
        const val CANCELLATION_REASON_MESSAGE = "Work order is already cancelled with a different reason"
        const val RUN_EXISTS_MESSAGE = "A production run exists for this work order"
        const val PINNED_DEFINITION_MESSAGE = "Pinned bill of material does not match the work-order snapshot"
        const val PINNED_BILL_OF_MATERIAL_STATUS_MESSAGE = "Pinned bill of material is not ACTIVE or DEPRECATED"
        const val START_RUN_OPERATION_ID = "startProductionRun"
        const val COMPLETE_RUN_OPERATION_ID = "completeProductionRun"
        const val COMPLETE_WORK_ORDER_OPERATION_ID = "completeWorkOrder"
        const val COMPLETED_EVENT_TYPE = "COMPLETED"
        const val OUTPUT_QUANTITY_FIELD = "outputQuantity"
        const val SCRAP_QUANTITY_FIELD = "scrapQuantity"
        const val RUN_RESULT_FIELDS_MESSAGE = "Complete run accepts only outputQuantity and scrapQuantity"
        const val RUN_RESULT_QUANTITY_MESSAGE =
            "outputQuantity and scrapQuantity must be JSON strings of at most 9 whole digits and 3 fractional digits, without leading zeros"
        const val RUN_RESULT_TOTAL_MESSAGE = "outputQuantity plus scrapQuantity must be greater than zero"
        const val RUN_RESULT_CONFLICT_MESSAGE = "Production run already has different recorded results"
        const val RUN_STATE_MESSAGE = "Production run is not in a state that allows this command"
        const val NO_COMPLETED_RUN_MESSAGE = "Work order needs at least one completed production run"
        const val RESULT_CAPACITY_MESSAGE = "Completed output exceeds the work-order quantity capacity"
        val DECIMAL_QUANTITY_PATTERN = Regex("^(0|[1-9][0-9]{0,8})(\\.[0-9]{1,3})?$")
        val MAX_WORK_ORDER_QUANTITY: BigDecimal = BigDecimal("999999999.999")
        const val OPEN_RUN_INDEX_NAME = "uq_production_run_one_open_per_work_order"
        const val RUN_OPEN_MESSAGE = "A production run is already open for this work order"
        val PLAN_REQUEST_FIELDS = setOf("bomId", "locationId", "plannedQuantity", "plannedStart", "plannedEnd", "notes")
        val PLANNED_QUANTITY_PATTERN = Regex("^(0|[1-9][0-9]{0,8})(\\.[0-9]{1,3})?$")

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

        const val SELECT_COMMAND_LEDGER_QUERY = """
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

        const val INSERT_COMMAND_LEDGER_QUERY = """
            INSERT INTO manufacturing_command_ledger (
                command_id, organization_id, actor_subject, operation_id, target_id,
                idempotency_key, request_fingerprint, issuer
            )
            VALUES ($1, $2, $3, $4, $5, $6, $7, $8)
            ON CONFLICT (organization_id, issuer, actor_subject, operation_id, target_id, idempotency_key)
            DO NOTHING
            RETURNING command_id
        """

        const val STORE_COMMAND_RESPONSE_QUERY = """
            UPDATE manufacturing_command_ledger
            SET response_status = $2, response_payload = $3, updated_at = NOW()
            WHERE command_id = $1
              AND response_payload IS NULL
        """

        const val NEXT_WORK_ORDER_NUMBER_QUERY = "SELECT nextval('work_order_number_seq') AS sequence_value"

        /** The scoped predicate is appended after this prefix. The order row is locked with FOR UPDATE. */
        const val LOCK_WORK_ORDER_QUERY_PREFIX = """
            SELECT work_order_id, status::text AS work_order_status, product_id, bom_id, location_id,
                   api_contract_version, cancellation_reason, execution_snapshot
            FROM work_order
            WHERE work_order_id = $1 AND
        """

        const val COUNT_PRODUCTION_RUNS_QUERY = "SELECT COUNT(*) AS total FROM production_run WHERE work_order_id = $1"

        const val START_WORK_ORDER_UPDATE_QUERY = """
            UPDATE work_order
            SET status = 'IN_PROGRESS'::work_order_status,
                actual_start = timezone('utc', now()),
                started_by_subject = $2,
                started_by_issuer = $3,
                updated_at = NOW()
            WHERE work_order_id = $1
              AND status = 'PLANNED'::work_order_status
        """

        const val CANCEL_WORK_ORDER_UPDATE_QUERY = """
            UPDATE work_order
            SET status = 'CANCELLED'::work_order_status,
                actual_quantity = 0,
                actual_end = timezone('utc', now()),
                cancelled_at = timezone('utc', now()),
                cancelled_by_subject = $2,
                cancelled_by_issuer = $3,
                cancellation_reason = $4,
                updated_at = NOW()
            WHERE work_order_id = $1
              AND status IN ('PLANNED'::work_order_status, 'IN_PROGRESS'::work_order_status)
        """

        const val INSERT_TRANSITION_EVENT_QUERY = """
            INSERT INTO work_order_event (
                event_id, work_order_id, event_type, from_status, to_status,
                organization_id, actor_subject, actor_issuer, command_id, cancellation_reason, created_at
            )
            VALUES ($1, $2, $3, $4::work_order_status, $5::work_order_status, $6, $7, $8, $9, $10, NOW())
        """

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

        const val COUNT_OPEN_RUNS_QUERY = """
            SELECT COUNT(*) AS total FROM production_run
            WHERE work_order_id = $1 AND status = 'IN_PROGRESS'::run_status
        """

        /** Zero quantities and the trusted starter. run_date is the UTC date at start, not the session date. */
        const val INSERT_PRODUCTION_RUN_QUERY = """
            INSERT INTO production_run (
                run_id, work_order_id, run_date, operator_id, material_consumed, output_quantity, scrap_quantity,
                status, created_at, updated_at, api_contract_version, started_at, completed_at,
                started_by_subject, started_by_issuer, completed_by_subject, completed_by_issuer
            )
            VALUES ($1, $2, (timezone('utc', now()))::date, NULL, NULL, 0, 0,
                    'IN_PROGRESS'::run_status, timezone('utc', now()), timezone('utc', now()), 1,
                    timezone('utc', now()), NULL, $3, $4, NULL, NULL)
        """

        const val INSERT_RUN_STARTED_EVENT_QUERY = """
            INSERT INTO production_run_event (
                event_id, run_id, event_type, from_status, to_status, organization_id,
                actor_subject, actor_issuer, command_id, cancellation_reason, created_at
            )
            VALUES ($1, $2, 'STARTED', NULL, 'IN_PROGRESS'::run_status, $3, $4, $5, $6, NULL, NOW())
        """

        const val COUNT_RUN_OF_WORK_ORDER_QUERY = """
            SELECT COUNT(*) AS total FROM production_run WHERE run_id = $1 AND work_order_id = $2
        """

        const val LOCK_PRODUCTION_RUN_QUERY = """
            SELECT run_id, work_order_id, status::text AS run_status, output_quantity, scrap_quantity,
                   api_contract_version
            FROM production_run
            WHERE run_id = $1 AND work_order_id = $2
            FOR UPDATE
        """

        const val SUM_COMPLETED_OUTPUT_QUERY = """
            SELECT COALESCE(SUM(output_quantity), 0) AS total_output
            FROM production_run
            WHERE work_order_id = $1 AND status = 'COMPLETED'::run_status
        """

        const val COUNT_COMPLETED_RUNS_QUERY = """
            SELECT COUNT(*) AS total FROM production_run
            WHERE work_order_id = $1 AND status = 'COMPLETED'::run_status
        """

        /** The run is closed only while IN_PROGRESS. Quantities are stored as text cast to NUMERIC(12,3). */
        const val UPDATE_RUN_COMPLETED_QUERY = """
            UPDATE production_run
            SET status = 'COMPLETED'::run_status,
                output_quantity = $2::numeric,
                scrap_quantity = $3::numeric,
                completed_at = timezone('utc', now()),
                completed_by_subject = $4,
                completed_by_issuer = $5,
                updated_at = timezone('utc', now())
            WHERE run_id = $1
              AND status = 'IN_PROGRESS'::run_status
        """

        const val INSERT_RUN_COMPLETED_EVENT_QUERY = """
            INSERT INTO production_run_event (
                event_id, run_id, event_type, from_status, to_status, organization_id,
                actor_subject, actor_issuer, command_id, cancellation_reason, created_at
            )
            VALUES ($1, $2, 'COMPLETED', 'IN_PROGRESS'::run_status, 'COMPLETED'::run_status, $3, $4, $5, $6, NULL, NOW())
        """

        /** The work order is closed only while IN_PROGRESS. actual_end is the completion time; there is no completed_at column. */
        const val UPDATE_WORK_ORDER_COMPLETED_QUERY = """
            UPDATE work_order
            SET status = 'COMPLETED'::work_order_status,
                actual_quantity = $2::numeric,
                actual_end = timezone('utc', now()),
                completed_by_subject = $3,
                completed_by_issuer = $4,
                updated_at = timezone('utc', now())
            WHERE work_order_id = $1
              AND status = 'IN_PROGRESS'::work_order_status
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
