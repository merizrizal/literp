package com.literp.repository

import io.reactivex.rxjava3.core.Single
import io.vertx.core.json.JsonArray
import io.vertx.core.json.JsonObject
import io.vertx.pgclient.PgException
import io.vertx.rxjava3.sqlclient.Pool
import io.vertx.rxjava3.sqlclient.Row
import io.vertx.rxjava3.sqlclient.SqlConnection
import io.vertx.rxjava3.sqlclient.Tuple
import java.math.BigDecimal
import java.math.RoundingMode
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.time.LocalDateTime
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.HexFormat
import java.util.UUID

class ManufacturingBomNotFound(message: String) : RuntimeException(message)

class ManufacturingBomValidation(message: String) : IllegalArgumentException(message)

class ManufacturingBomConflict(message: String) : IllegalStateException(message)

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

    fun createBillOfMaterial(
        productId: String,
        bomVersion: Int,
        idempotencyKey: String,
        actorSubject: String,
        organizationId: String
    ): Single<JsonObject> = Single.defer {
        val normalizedProductId = requiredValue(productId, "productId", MAX_PRODUCT_ID_LENGTH)
        val normalizedVersion = requiredVersion(bomVersion)
        val normalizedIdempotencyKey = requiredValue(idempotencyKey, "Idempotency-Key", MAX_IDEMPOTENCY_KEY_LENGTH)
        val normalizedActorSubject = requiredValue(actorSubject, "actorSubject", MAX_ACTOR_LENGTH)
        val normalizedOrganizationId = requiredValue(organizationId, "organizationId", MAX_ACTOR_LENGTH)
        val fingerprint = requestFingerprint(CREATE_OPERATION_ID, normalizedProductId, normalizedVersion.toString())

        inTransaction { connection ->
            claimCommand(
                connection = connection,
                organizationId = normalizedOrganizationId,
                actorSubject = normalizedActorSubject,
                operationId = CREATE_OPERATION_ID,
                targetId = CREATE_TARGET_ID,
                idempotencyKey = normalizedIdempotencyKey,
                requestFingerprint = fingerprint
            ).flatMap { command ->
                val storedResponse = command.responsePayload
                if (storedResponse != null) {
                    Single.just(storedResponse)
                } else {
                    requireStockProduct(connection, normalizedProductId)
                        .flatMap {
                            insertDraftBillOfMaterial(
                                connection,
                                normalizedProductId,
                                normalizedVersion,
                                normalizedActorSubject,
                                normalizedIdempotencyKey
                            )
                        }
                        .flatMap { response ->
                            storeCommand(
                                connection = connection,
                                organizationId = normalizedOrganizationId,
                                actorSubject = normalizedActorSubject,
                                operationId = CREATE_OPERATION_ID,
                                targetId = CREATE_TARGET_ID,
                                idempotencyKey = normalizedIdempotencyKey,
                                requestFingerprint = fingerprint,
                                responseStatus = 201,
                                responsePayload = response
                            )
                        }
                }
            }
        }.onErrorResumeNext { error -> Single.error<JsonObject>(error.toBillOfMaterialWriteFailure()) }
    }

    fun updateBillOfMaterial(
        bomId: String,
        productId: String,
        bomVersion: Int,
        actorSubject: String,
        organizationId: String
    ): Single<JsonObject> = Single.defer {
        val normalizedBomId = requiredValue(bomId, "bomId", MAX_BOM_ID_LENGTH)
        val normalizedProductId = requiredValue(productId, "productId", MAX_PRODUCT_ID_LENGTH)
        val normalizedVersion = requiredVersion(bomVersion)
        val normalizedActorSubject = requiredValue(actorSubject, "actorSubject", MAX_ACTOR_LENGTH)
        requiredValue(organizationId, "organizationId", MAX_ACTOR_LENGTH)

        inTransaction { connection ->
            takeGraphLock(connection)
                .flatMap { lockBillOfMaterial(connection, normalizedBomId) }
                .flatMap { header ->
                when {
                    header.getString("bom_status_text") != DRAFT_STATUS ->
                        Single.error<JsonObject>(ManufacturingBomConflict(NOT_DRAFT_MESSAGE))
                    header.getString("product_id") == normalizedProductId &&
                        header.getInteger("bom_version") == normalizedVersion ->
                        readLines(connection, normalizedBomId).map { lines ->
                            billOfMaterialJson(header).put("lines", lines)
                        }
                    else ->
                        requireNoWorkOrderReference(connection, normalizedBomId)
                            .flatMap { requireStockProduct(connection, normalizedProductId) }
                            .flatMap { requireNoSelfReference(connection, normalizedBomId, normalizedProductId) }
                            .flatMap {
                                writeDraftIdentity(
                                    connection,
                                    normalizedBomId,
                                    normalizedProductId,
                                    normalizedVersion,
                                    normalizedActorSubject
                                )
                            }
                            .flatMap { updated ->
                                connection.preparedQuery(INSERT_UPDATED_EVENT_QUERY)
                                    .rxExecute(
                                        Tuple.of(UUID.randomUUID().toString(), normalizedBomId, EVENT_UPDATED, normalizedActorSubject)
                                    )
                                    .flatMap { readLines(connection, normalizedBomId) }
                                    .map { lines -> billOfMaterialJson(updated).put("lines", lines) }
                            }
                }
            }
        }.onErrorResumeNext { error -> Single.error<JsonObject>(error.toBillOfMaterialWriteFailure()) }
    }

    fun addBillOfMaterialLine(
        bomId: String,
        componentProductId: String,
        quantityPerUnit: String,
        scrapPercentage: String,
        sequence: Int,
        idempotencyKey: String,
        actorSubject: String,
        organizationId: String
    ): Single<JsonObject> = Single.defer {
        val normalizedBomId = requiredValue(bomId, "bomId", MAX_BOM_ID_LENGTH)
        val normalizedComponentId = requiredValue(componentProductId, "componentProductId", MAX_PRODUCT_ID_LENGTH)
        val quantity = parseQuantity(quantityPerUnit)
        val scrap = parseScrap(scrapPercentage)
        val normalizedSequence = requiredSequence(sequence)
        val normalizedIdempotencyKey = requiredValue(idempotencyKey, "Idempotency-Key", MAX_IDEMPOTENCY_KEY_LENGTH)
        val normalizedActorSubject = requiredValue(actorSubject, "actorSubject", MAX_ACTOR_LENGTH)
        val normalizedOrganizationId = requiredValue(organizationId, "organizationId", MAX_ACTOR_LENGTH)
        val fingerprint = requestFingerprint(
            ADD_LINE_OPERATION_ID,
            normalizedBomId,
            normalizedComponentId,
            quantity.toPlainString(),
            scrap.toPlainString(),
            normalizedSequence.toString()
        )

        inTransaction { connection ->
            takeGraphLock(connection)
                .flatMap { lockBillOfMaterial(connection, normalizedBomId) }
                .flatMap { header ->
                    claimCommand(
                        connection = connection,
                        organizationId = normalizedOrganizationId,
                        actorSubject = normalizedActorSubject,
                        operationId = ADD_LINE_OPERATION_ID,
                        targetId = ADD_LINE_TARGET_ID,
                        idempotencyKey = normalizedIdempotencyKey,
                        requestFingerprint = fingerprint
                    ).flatMap { command ->
                        val storedResponse = command.responsePayload
                        if (storedResponse != null) {
                            Single.just(storedResponse)
                        } else {
                            requireDraftHeader(header)
                                .flatMap { requireNoWorkOrderReference(connection, normalizedBomId) }
                                .flatMap { loadComponentProduct(connection, normalizedComponentId) }
                                .flatMap { component ->
                                    requireNotFinishedProduct(header, normalizedComponentId)
                                        .flatMap {
                                            insertBillOfMaterialLine(
                                                connection = connection,
                                                bomId = normalizedBomId,
                                                componentProductId = normalizedComponentId,
                                                componentSku = component.getString("sku"),
                                                quantity = quantity,
                                                scrap = scrap,
                                                sequence = normalizedSequence
                                            )
                                        }
                                }
                                .flatMap { line ->
                                    insertLineEventWithKey(
                                        connection = connection,
                                        bomId = normalizedBomId,
                                        eventType = EVENT_LINE_ADDED,
                                        actorSubject = normalizedActorSubject,
                                        idempotencyKey = normalizedIdempotencyKey
                                    )
                                        .flatMap { touchBillOfMaterial(connection, normalizedBomId, normalizedActorSubject) }
                                        .map { line }
                                }
                                .flatMap { line ->
                                    storeCommand(
                                        connection = connection,
                                        organizationId = normalizedOrganizationId,
                                        actorSubject = normalizedActorSubject,
                                        operationId = ADD_LINE_OPERATION_ID,
                                        targetId = ADD_LINE_TARGET_ID,
                                        idempotencyKey = normalizedIdempotencyKey,
                                        requestFingerprint = fingerprint,
                                        responseStatus = 201,
                                        responsePayload = line
                                    )
                                }
                        }
                    }
                }
        }.onErrorResumeNext { error -> Single.error<JsonObject>(error.toBillOfMaterialWriteFailure()) }
    }

    fun updateBillOfMaterialLine(
        bomId: String,
        bomLineId: String,
        quantityPerUnit: String,
        scrapPercentage: String,
        sequence: Int,
        actorSubject: String,
        organizationId: String
    ): Single<JsonObject> = Single.defer {
        val normalizedBomId = requiredValue(bomId, "bomId", MAX_BOM_ID_LENGTH)
        val normalizedLineId = requiredValue(bomLineId, "bomLineId", MAX_BOM_LINE_ID_LENGTH)
        val quantity = parseQuantity(quantityPerUnit)
        val scrap = parseScrap(scrapPercentage)
        val normalizedSequence = requiredSequence(sequence)
        val normalizedActorSubject = requiredValue(actorSubject, "actorSubject", MAX_ACTOR_LENGTH)
        requiredValue(organizationId, "organizationId", MAX_ACTOR_LENGTH)

        inTransaction { connection ->
            takeGraphLock(connection)
                .flatMap { lockBillOfMaterial(connection, normalizedBomId) }
                .flatMap { header ->
                    requireDraftHeader(header)
                        .flatMap { requireNoWorkOrderReference(connection, normalizedBomId) }
                        .flatMap { lockBillOfMaterialLine(connection, normalizedBomId, normalizedLineId) }
                        .flatMap { line ->
                            loadComponentProduct(connection, line.getString("component_product_id"))
                                .map { line }
                        }
                        .flatMap { line ->
                            if (isUnchangedLine(line, quantity, scrap, normalizedSequence)) {
                                Single.just(lineJson(line))
                            } else {
                                writeBillOfMaterialLine(
                                    connection = connection,
                                    bomId = normalizedBomId,
                                    bomLineId = normalizedLineId,
                                    quantity = quantity,
                                    scrap = scrap,
                                    sequence = normalizedSequence,
                                    actorSubject = normalizedActorSubject
                                )
                            }
                        }
                }
        }.onErrorResumeNext { error -> Single.error<JsonObject>(error.toBillOfMaterialWriteFailure()) }
    }

    fun removeBillOfMaterialLine(
        bomId: String,
        bomLineId: String,
        actorSubject: String,
        organizationId: String
    ): Single<Unit> = Single.defer {
        val normalizedBomId = requiredValue(bomId, "bomId", MAX_BOM_ID_LENGTH)
        val normalizedLineId = requiredValue(bomLineId, "bomLineId", MAX_BOM_LINE_ID_LENGTH)
        val normalizedActorSubject = requiredValue(actorSubject, "actorSubject", MAX_ACTOR_LENGTH)
        requiredValue(organizationId, "organizationId", MAX_ACTOR_LENGTH)

        inTransaction { connection ->
            takeGraphLock(connection)
                .flatMap { lockBillOfMaterial(connection, normalizedBomId) }
                .flatMap { header ->
                    requireDraftHeader(header)
                        .flatMap { requireNoWorkOrderReference(connection, normalizedBomId) }
                }
                .flatMap { deleteBillOfMaterialLine(connection, normalizedBomId, normalizedLineId, normalizedActorSubject) }
        }.onErrorResumeNext { error -> Single.error<Unit>(error.toBillOfMaterialWriteFailure()) }
    }

    fun activateBillOfMaterial(
        bomId: String,
        idempotencyKey: String?,
        actorSubject: String,
        organizationId: String
    ): Single<JsonObject> = Single.defer {
        val normalizedBomId = requiredValue(bomId, "bomId", MAX_BOM_ID_LENGTH)
        val normalizedKey = optionalIdempotencyKey(idempotencyKey)
        val normalizedActorSubject = requiredValue(actorSubject, "actorSubject", MAX_ACTOR_LENGTH)
        requiredValue(organizationId, "organizationId", MAX_ACTOR_LENGTH)

        inTransaction { connection ->
            takeGraphLock(connection)
                .flatMap { lockBillOfMaterial(connection, normalizedBomId) }
                .flatMap { header ->
                    when (header.getString("bom_status_text")) {
                        ACTIVE_STATUS -> readDetail(connection, normalizedBomId)
                        DEPRECATED_STATUS ->
                            Single.error<JsonObject>(ManufacturingBomConflict(DEPRECATED_ACTIVATION_MESSAGE))
                        DRAFT_STATUS -> activateDraft(connection, header, normalizedActorSubject, normalizedKey)
                        else -> Single.error<JsonObject>(ManufacturingBomConflict(NOT_DRAFT_MESSAGE))
                    }
                }
        }.onErrorResumeNext { error -> Single.error<JsonObject>(error.toBillOfMaterialWriteFailure()) }
    }

    fun deprecateBillOfMaterial(
        bomId: String,
        idempotencyKey: String?,
        actorSubject: String,
        organizationId: String
    ): Single<JsonObject> = Single.defer {
        val normalizedBomId = requiredValue(bomId, "bomId", MAX_BOM_ID_LENGTH)
        val normalizedKey = optionalIdempotencyKey(idempotencyKey)
        val normalizedActorSubject = requiredValue(actorSubject, "actorSubject", MAX_ACTOR_LENGTH)
        requiredValue(organizationId, "organizationId", MAX_ACTOR_LENGTH)

        inTransaction { connection ->
            takeGraphLock(connection)
                .flatMap { lockBillOfMaterial(connection, normalizedBomId) }
                .flatMap { header ->
                    val currentStatus = header.getString("bom_status_text")
                    if (currentStatus == DEPRECATED_STATUS) {
                        readDetail(connection, normalizedBomId)
                    } else {
                        deprecateCurrentVersion(connection, normalizedBomId, currentStatus, normalizedActorSubject, normalizedKey)
                    }
                }
        }.onErrorResumeNext { error -> Single.error<JsonObject>(error.toBillOfMaterialWriteFailure()) }
    }

    private fun activateDraft(
        connection: SqlConnection,
        header: Row,
        actorSubject: String,
        idempotencyKey: String?
    ): Single<JsonObject> {
        val bomId = header.getString("bom_id")
        val productId = header.getString("product_id")
        return requireNoWorkOrderReference(connection, bomId)
            .flatMap { requireActivatableBillOfMaterial(connection, bomId, productId) }
            .flatMap { requireNoActivationCycle(connection, bomId, productId) }
            .flatMap { deprecatePriorActiveVersion(connection, bomId, productId, actorSubject) }
            .flatMap { promoteDraft(connection, bomId, actorSubject, idempotencyKey) }
            .flatMap { readDetail(connection, bomId) }
    }

    private fun deprecateCurrentVersion(
        connection: SqlConnection,
        bomId: String,
        fromStatus: String,
        actorSubject: String,
        idempotencyKey: String?
    ): Single<JsonObject> =
        connection.preparedQuery(DEPRECATE_BILL_OF_MATERIAL_QUERY)
            .rxExecute(Tuple.of(bomId, actorSubject))
            .flatMap { updated ->
                if (updated.rowCount() == 0) {
                    Single.error<JsonObject>(ManufacturingBomConflict(STATE_CHANGED_MESSAGE))
                } else {
                    insertStatusEvent(connection, bomId, EVENT_DEPRECATED, fromStatus, DEPRECATED_STATUS, actorSubject, idempotencyKey)
                        .flatMap { readDetail(connection, bomId) }
                }
            }

    private fun requireActivatableBillOfMaterial(connection: SqlConnection, bomId: String, productId: String): Single<Unit> =
        connection.preparedQuery(ACTIVATION_LINE_QUERY)
            .rxExecute(Tuple.of(bomId))
            .flatMap { lines ->
                if (lines.size() == 0) {
                    Single.error<Unit>(ManufacturingBomConflict(NO_LINES_MESSAGE))
                } else {
                    requireStockProduct(connection, productId)
                        .flatMap { validateActivationLines(lines, productId) }
                }
            }

    private fun validateActivationLines(lines: Iterable<Row>, productId: String): Single<Unit> {
        lines.forEach { line ->
            if (line.getString("product_type") != STOCK_PRODUCT_TYPE || line.getBoolean("active") != true) {
                return Single.error<Unit>(ManufacturingBomConflict(COMPONENT_NOT_STOCK_MESSAGE))
            }
            if (line.getString("component_sku") != line.getString("current_sku")) {
                return Single.error<Unit>(ManufacturingBomConflict(STALE_SKU_MESSAGE))
            }
            if (line.getString("component_product_id") == productId) {
                return Single.error<Unit>(ManufacturingBomConflict(SELF_REFERENCE_MESSAGE))
            }
        }
        return Single.just(Unit)
    }

    private fun requireNoActivationCycle(connection: SqlConnection, bomId: String, productId: String): Single<Unit> =
        connection.preparedQuery(ACTIVATION_CYCLE_QUERY)
            .rxExecute(Tuple.of(productId, bomId))
            .flatMap { rows ->
                if (rows.size() > 0) {
                    Single.error<Unit>(ManufacturingBomConflict(CYCLE_MESSAGE))
                } else {
                    Single.just(Unit)
                }
            }

    private fun deprecatePriorActiveVersion(
        connection: SqlConnection,
        bomId: String,
        productId: String,
        actorSubject: String
    ): Single<Unit> =
        connection.preparedQuery(PRIOR_ACTIVE_VERSION_QUERY)
            .rxExecute(Tuple.of(productId, bomId))
            .flatMap { priorRows ->
                if (priorRows.size() == 0) {
                    Single.just(Unit)
                } else {
                    val priorBomId = priorRows.first().getString("bom_id")
                    connection.preparedQuery(SUPERSEDE_BILL_OF_MATERIAL_QUERY)
                        .rxExecute(Tuple.of(priorBomId, actorSubject))
                        .flatMap { updated ->
                            if (updated.rowCount() == 0) {
                                Single.error<Unit>(ManufacturingBomConflict(STATE_CHANGED_MESSAGE))
                            } else {
                                insertStatusEvent(
                                    connection,
                                    priorBomId,
                                    EVENT_SUPERSEDED,
                                    ACTIVE_STATUS,
                                    DEPRECATED_STATUS,
                                    actorSubject,
                                    null
                                )
                            }
                        }
                }
            }

    private fun promoteDraft(
        connection: SqlConnection,
        bomId: String,
        actorSubject: String,
        idempotencyKey: String?
    ): Single<Unit> =
        connection.preparedQuery(PROMOTE_BILL_OF_MATERIAL_QUERY)
            .rxExecute(Tuple.of(bomId, actorSubject))
            .flatMap { updated ->
                if (updated.rowCount() == 0) {
                    Single.error<Unit>(ManufacturingBomConflict(STATE_CHANGED_MESSAGE))
                } else {
                    insertStatusEvent(connection, bomId, EVENT_ACTIVATED, DRAFT_STATUS, ACTIVE_STATUS, actorSubject, idempotencyKey)
                }
            }

    private fun insertStatusEvent(
        connection: SqlConnection,
        bomId: String,
        eventType: String,
        fromStatus: String,
        toStatus: String,
        actorSubject: String,
        idempotencyKey: String?
    ): Single<Unit> =
        connection.preparedQuery(INSERT_STATUS_EVENT_QUERY)
            .rxExecute(
                Tuple.from(listOf(UUID.randomUUID().toString(), bomId, eventType, fromStatus, toStatus, actorSubject, idempotencyKey))
            )
            .map { }

    private fun readDetail(connection: SqlConnection, bomId: String): Single<JsonObject> =
        connection.preparedQuery(BILL_OF_MATERIAL_HEADER_QUERY)
            .rxExecute(Tuple.of(bomId))
            .flatMap { headerRows ->
                val header = headerRows.firstOrNull()
                    ?: return@flatMap Single.error<JsonObject>(ManufacturingBomNotFound(BILL_OF_MATERIAL_NOT_FOUND_MESSAGE))
                readLines(connection, bomId).map { lines ->
                    billOfMaterialJson(header).put("lines", lines)
                }
            }

    private fun optionalIdempotencyKey(value: String?): String? {
        if (value == null) {
            return null
        }
        val normalized = value.trim()
        if (normalized.isEmpty()) {
            throw ManufacturingBomValidation(BLANK_IDEMPOTENCY_KEY_MESSAGE)
        }
        if (normalized.length > MAX_IDEMPOTENCY_KEY_LENGTH) {
            throw ManufacturingBomValidation("Idempotency-Key must be at most $MAX_IDEMPOTENCY_KEY_LENGTH characters")
        }
        return normalized
    }

    private fun lockBillOfMaterial(connection: SqlConnection, bomId: String): Single<Row> =
        connection.preparedQuery(LOCK_BILL_OF_MATERIAL_QUERY)
            .rxExecute(Tuple.of(bomId))
            .flatMap { rows ->
                if (rows.size() == 0) {
                    Single.error<Row>(ManufacturingBomNotFound(BILL_OF_MATERIAL_NOT_FOUND_MESSAGE))
                } else {
                    Single.just(rows.first())
                }
            }

    private fun requireNoWorkOrderReference(connection: SqlConnection, bomId: String): Single<Unit> =
        connection.preparedQuery(WORK_ORDER_REFERENCE_QUERY)
            .rxExecute(Tuple.of(bomId))
            .flatMap { rows ->
                if (rows.size() > 0) {
                    Single.error<Unit>(ManufacturingBomConflict(REFERENCED_MESSAGE))
                } else {
                    Single.just(Unit)
                }
            }

    private fun requireNoSelfReference(connection: SqlConnection, bomId: String, productId: String): Single<Unit> =
        connection.preparedQuery(SELF_REFERENCE_QUERY)
            .rxExecute(Tuple.of(bomId, productId))
            .flatMap { rows ->
                if (rows.size() > 0) {
                    Single.error<Unit>(ManufacturingBomConflict(SELF_REFERENCE_MESSAGE))
                } else {
                    Single.just(Unit)
                }
            }

    private fun requireStockProduct(connection: SqlConnection, productId: String): Single<Unit> =
        connection.preparedQuery(PRODUCT_VALIDATION_QUERY)
            .rxExecute(Tuple.of(productId))
            .flatMap { rows ->
                if (rows.size() == 0) {
                    Single.error<Unit>(ManufacturingBomNotFound(PRODUCT_NOT_FOUND_MESSAGE))
                } else {
                    val product = rows.first()
                    if (product.getString("product_type") != STOCK_PRODUCT_TYPE || !product.getBoolean("active")) {
                        Single.error<Unit>(ManufacturingBomConflict(FINISHED_PRODUCT_MESSAGE))
                    } else {
                        Single.just(Unit)
                    }
                }
            }

    private fun insertDraftBillOfMaterial(
        connection: SqlConnection,
        productId: String,
        bomVersion: Int,
        actorSubject: String,
        idempotencyKey: String
    ): Single<JsonObject> {
        val bomId = UUID.randomUUID().toString()
        return connection.preparedQuery(INSERT_DRAFT_BILL_OF_MATERIAL_QUERY)
            .rxExecute(Tuple.of(bomId, productId, bomVersion, actorSubject))
            .flatMap { rows ->
                if (rows.size() == 0) {
                    Single.error<JsonObject>(IllegalStateException("Bill of material creation returned no row"))
                } else {
                    val header = rows.first()
                    connection.preparedQuery(INSERT_CREATED_EVENT_QUERY)
                        .rxExecute(Tuple.of(UUID.randomUUID().toString(), bomId, EVENT_CREATED, actorSubject, idempotencyKey))
                        .map { billOfMaterialJson(header).put("lines", JsonArray()) }
                }
            }
    }

    private fun writeDraftIdentity(
        connection: SqlConnection,
        bomId: String,
        productId: String,
        bomVersion: Int,
        actorSubject: String
    ): Single<Row> =
        connection.preparedQuery(UPDATE_DRAFT_IDENTITY_QUERY)
            .rxExecute(Tuple.of(bomId, productId, bomVersion, actorSubject))
            .flatMap { rows ->
                if (rows.rowCount() == 0) {
                    Single.error<Row>(ManufacturingBomConflict(NOT_DRAFT_MESSAGE))
                } else {
                    Single.just(rows.first())
                }
            }

    private fun readLines(connection: SqlConnection, bomId: String): Single<JsonArray> =
        connection.preparedQuery(BOM_LINE_QUERY)
            .rxExecute(Tuple.of(bomId))
            .map { lineRows ->
                val lines = JsonArray()
                lineRows.forEach { lines.add(lineJson(it)) }
                lines
            }

    private fun takeGraphLock(connection: SqlConnection): Single<Unit> =
        connection.preparedQuery(GRAPH_LOCK_QUERY)
            .rxExecute(Tuple.tuple())
            .map { }

    private fun requireDraftHeader(header: Row): Single<Unit> =
        if (header.getString("bom_status_text") != DRAFT_STATUS) {
            Single.error<Unit>(ManufacturingBomConflict(NOT_DRAFT_MESSAGE))
        } else {
            Single.just(Unit)
        }

    private fun requireNotFinishedProduct(header: Row, componentProductId: String): Single<Unit> =
        if (header.getString("product_id") == componentProductId) {
            Single.error<Unit>(ManufacturingBomConflict(SELF_REFERENCE_MESSAGE))
        } else {
            Single.just(Unit)
        }

    private fun loadComponentProduct(connection: SqlConnection, productId: String): Single<Row> =
        connection.preparedQuery(COMPONENT_PRODUCT_QUERY)
            .rxExecute(Tuple.of(productId))
            .flatMap { rows ->
                if (rows.size() == 0) {
                    Single.error<Row>(ManufacturingBomNotFound(COMPONENT_NOT_FOUND_MESSAGE))
                } else {
                    val product = rows.first()
                    if (product.getString("product_type") != STOCK_PRODUCT_TYPE || !product.getBoolean("active")) {
                        Single.error<Row>(ManufacturingBomConflict(COMPONENT_NOT_STOCK_MESSAGE))
                    } else {
                        Single.just(product)
                    }
                }
            }

    private fun insertBillOfMaterialLine(
        connection: SqlConnection,
        bomId: String,
        componentProductId: String,
        componentSku: String,
        quantity: BigDecimal,
        scrap: BigDecimal,
        sequence: Int
    ): Single<JsonObject> =
        connection.preparedQuery(INSERT_BILL_OF_MATERIAL_LINE_QUERY)
            .rxExecute(
                Tuple.from(listOf(UUID.randomUUID().toString(), bomId, componentProductId, componentSku, quantity, scrap, sequence))
            )
            .flatMap { rows ->
                if (rows.size() == 0) {
                    Single.error<JsonObject>(IllegalStateException("Bill of material line creation returned no row"))
                } else {
                    Single.just(lineJson(rows.first()))
                }
            }
            .onErrorResumeNext { error ->
                if (isForeignKeyViolation(error)) {
                    Single.error<JsonObject>(ManufacturingBomNotFound(COMPONENT_NOT_FOUND_MESSAGE))
                } else {
                    Single.error<JsonObject>(error)
                }
            }

    private fun lockBillOfMaterialLine(connection: SqlConnection, bomId: String, bomLineId: String): Single<Row> =
        connection.preparedQuery(LOCK_BILL_OF_MATERIAL_LINE_QUERY)
            .rxExecute(Tuple.of(bomLineId, bomId))
            .flatMap { rows ->
                if (rows.size() == 0) {
                    Single.error<Row>(ManufacturingBomNotFound(LINE_NOT_FOUND_MESSAGE))
                } else {
                    Single.just(rows.first())
                }
            }

    private fun isUnchangedLine(line: Row, quantity: BigDecimal, scrap: BigDecimal, sequence: Int): Boolean =
        line.getBigDecimal("quantity_per_unit").compareTo(quantity) == 0 &&
            line.getBigDecimal("scrap_percentage").compareTo(scrap) == 0 &&
            line.getInteger("sequence") == sequence

    private fun writeBillOfMaterialLine(
        connection: SqlConnection,
        bomId: String,
        bomLineId: String,
        quantity: BigDecimal,
        scrap: BigDecimal,
        sequence: Int,
        actorSubject: String
    ): Single<JsonObject> =
        connection.preparedQuery(UPDATE_BILL_OF_MATERIAL_LINE_QUERY)
            .rxExecute(Tuple.of(bomLineId, bomId, quantity, scrap, sequence))
            .flatMap { rows ->
                if (rows.rowCount() == 0) {
                    Single.error<Row>(ManufacturingBomNotFound(LINE_NOT_FOUND_MESSAGE))
                } else {
                    Single.just(rows.first())
                }
            }
            .flatMap { updated ->
                insertLineEvent(connection, bomId, EVENT_LINE_UPDATED, actorSubject)
                    .flatMap { touchBillOfMaterial(connection, bomId, actorSubject) }
                    .map { lineJson(updated) }
            }

    private fun deleteBillOfMaterialLine(
        connection: SqlConnection,
        bomId: String,
        bomLineId: String,
        actorSubject: String
    ): Single<Unit> =
        connection.preparedQuery(DELETE_BILL_OF_MATERIAL_LINE_QUERY)
            .rxExecute(Tuple.of(bomLineId, bomId))
            .flatMap { rows ->
                if (rows.rowCount() == 0) {
                    Single.just(Unit)
                } else {
                    insertLineEvent(connection, bomId, EVENT_LINE_REMOVED, actorSubject)
                        .flatMap { touchBillOfMaterial(connection, bomId, actorSubject) }
                }
            }

    private fun insertLineEvent(
        connection: SqlConnection,
        bomId: String,
        eventType: String,
        actorSubject: String
    ): Single<Unit> =
        connection.preparedQuery(INSERT_DRAFT_LINE_EVENT_QUERY)
            .rxExecute(Tuple.of(UUID.randomUUID().toString(), bomId, eventType, actorSubject))
            .map { }

    private fun insertLineEventWithKey(
        connection: SqlConnection,
        bomId: String,
        eventType: String,
        actorSubject: String,
        idempotencyKey: String
    ): Single<Unit> =
        connection.preparedQuery(INSERT_DRAFT_LINE_EVENT_WITH_KEY_QUERY)
            .rxExecute(Tuple.of(UUID.randomUUID().toString(), bomId, eventType, actorSubject, idempotencyKey))
            .map { }

    private fun touchBillOfMaterial(connection: SqlConnection, bomId: String, actorSubject: String): Single<Unit> =
        connection.preparedQuery(UPDATE_BILL_OF_MATERIAL_AUDIT_QUERY)
            .rxExecute(Tuple.of(bomId, actorSubject))
            .flatMap { rows ->
                if (rows.rowCount() == 0) {
                    Single.error<Unit>(ManufacturingBomConflict(NOT_DRAFT_MESSAGE))
                } else {
                    Single.just(Unit)
                }
            }

    private fun requiredSequence(sequence: Int): Int {
        if (sequence < 1) {
            throw ManufacturingBomValidation(SEQUENCE_MESSAGE)
        }
        return sequence
    }

    private fun parseQuantity(text: String): BigDecimal {
        val value = parseDecimal(text, QUANTITY_MESSAGE)
        if (value.signum() <= 0 || value > MAX_QUANTITY || value.stripTrailingZeros().scale() > QUANTITY_SCALE) {
            throw ManufacturingBomValidation(QUANTITY_MESSAGE)
        }
        return canonicalDecimal(value, QUANTITY_SCALE, QUANTITY_MESSAGE)
    }

    private fun parseScrap(text: String): BigDecimal {
        val value = parseDecimal(text, SCRAP_MESSAGE)
        if (value.signum() < 0 || value > MAX_SCRAP || value.stripTrailingZeros().scale() > SCRAP_SCALE) {
            throw ManufacturingBomValidation(SCRAP_MESSAGE)
        }
        return canonicalDecimal(value, SCRAP_SCALE, SCRAP_MESSAGE)
    }

    private fun parseDecimal(text: String, message: String): BigDecimal =
        try {
            BigDecimal(text)
        } catch (error: NumberFormatException) {
            throw ManufacturingBomValidation(message)
        }

    private fun canonicalDecimal(value: BigDecimal, scale: Int, message: String): BigDecimal =
        try {
            value.setScale(scale, RoundingMode.UNNECESSARY)
        } catch (error: ArithmeticException) {
            throw ManufacturingBomValidation(message)
        }

    private data class CommandLedgerState(val responsePayload: JsonObject?)

    private fun claimCommand(
        connection: SqlConnection,
        organizationId: String,
        actorSubject: String,
        operationId: String,
        targetId: String,
        idempotencyKey: String,
        requestFingerprint: String
    ): Single<CommandLedgerState> {
        val scopeTuple = Tuple.of(organizationId, actorSubject, operationId, targetId, idempotencyKey, BOM_COMMAND_ISSUER)
        return connection.preparedQuery(SELECT_COMMAND_LEDGER_QUERY)
            .rxExecute(scopeTuple)
            .flatMap { existing ->
                if (existing.size() > 0) {
                    Single.just(readCommandState(existing.first(), requestFingerprint))
                } else {
                    connection.preparedQuery(INSERT_COMMAND_LEDGER_QUERY)
                        .rxExecute(
                            Tuple.tuple()
                                .addString(UUID.randomUUID().toString())
                                .addString(organizationId)
                                .addString(actorSubject)
                                .addString(operationId)
                                .addString(targetId)
                                .addString(idempotencyKey)
                                .addString(requestFingerprint)
                                .addString(BOM_COMMAND_ISSUER)
                        )
                        .flatMap { inserted ->
                            if (inserted.size() > 0) {
                                Single.just(CommandLedgerState(null))
                            } else {
                                connection.preparedQuery(SELECT_COMMAND_LEDGER_QUERY)
                                    .rxExecute(scopeTuple)
                                    .flatMap { retry ->
                                        if (retry.size() == 0) {
                                            Single.error<CommandLedgerState>(
                                                IllegalStateException("Failed to claim bill-of-material command key")
                                            )
                                        } else {
                                            Single.just(readCommandState(retry.first(), requestFingerprint))
                                        }
                                    }
                            }
                        }
                }
            }
    }

    private fun readCommandState(row: Row, expectedFingerprint: String): CommandLedgerState {
        if (row.getString("request_fingerprint") != expectedFingerprint) {
            throw ManufacturingBomConflict(IDEMPOTENCY_CONFLICT_MESSAGE)
        }
        return CommandLedgerState(
            row.getJsonObject("response_payload")
                ?: throw ManufacturingBomConflict(IDEMPOTENCY_CONFLICT_MESSAGE)
        )
    }

    private fun storeCommand(
        connection: SqlConnection,
        organizationId: String,
        actorSubject: String,
        operationId: String,
        targetId: String,
        idempotencyKey: String,
        requestFingerprint: String,
        responseStatus: Int,
        responsePayload: JsonObject
    ): Single<JsonObject> =
        connection.preparedQuery(STORE_COMMAND_RESPONSE_QUERY)
            .rxExecute(
                Tuple.tuple()
                    .addString(organizationId)
                    .addString(actorSubject)
                    .addString(operationId)
                    .addString(targetId)
                    .addString(idempotencyKey)
                    .addInteger(responseStatus)
                    .addValue(responsePayload)
                    .addString(requestFingerprint)
                    .addString(BOM_COMMAND_ISSUER)
            )
            .flatMap { result ->
                if (result.rowCount() == 0) {
                    Single.error<JsonObject>(ManufacturingBomConflict(IDEMPOTENCY_CONFLICT_MESSAGE))
                } else {
                    Single.just(responsePayload)
                }
            }

    private fun requestFingerprint(vararg values: String): String {
        val canonicalValue = values.joinToString(0x1f.toChar().toString())
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(canonicalValue.toByteArray(StandardCharsets.UTF_8))
        return HexFormat.of().formatHex(digest)
    }

    private fun requiredValue(value: String?, field: String, maxLength: Int): String {
        val normalized = value?.trim()
        if (normalized.isNullOrEmpty()) {
            throw ManufacturingBomValidation("$field is required")
        }
        if (normalized.length > maxLength) {
            throw ManufacturingBomValidation("$field must be at most $maxLength characters")
        }
        return normalized
    }

    private fun requiredVersion(bomVersion: Int): Int {
        if (bomVersion < 1) {
            throw ManufacturingBomValidation("bomVersion must be a positive integer")
        }
        return bomVersion
    }

    private fun Throwable.toBillOfMaterialWriteFailure(): Throwable = when {
        this is ManufacturingBomNotFound || this is ManufacturingBomValidation || this is ManufacturingBomConflict -> this
        constraintName(this) == UNIQUE_PRODUCT_VERSION_CONSTRAINT -> ManufacturingBomConflict(VERSION_EXISTS_MESSAGE)
        constraintName(this) == UNIQUE_LINE_COMPONENT_CONSTRAINT -> ManufacturingBomConflict(COMPONENT_EXISTS_MESSAGE)
        constraintName(this) == UNIQUE_LINE_SEQUENCE_CONSTRAINT -> ManufacturingBomConflict(SEQUENCE_EXISTS_MESSAGE)
        constraintName(this) == UNIQUE_ONE_ACTIVE_CONSTRAINT -> ManufacturingBomConflict(ACTIVATION_CONFLICT_MESSAGE)
        isForeignKeyViolation(this) -> ManufacturingBomNotFound(PRODUCT_NOT_FOUND_MESSAGE)
        else -> this
    }

    private fun constraintName(error: Throwable): String? {
        var current: Throwable? = error
        while (current != null) {
            if (current is PgException) {
                return current.constraint
            }
            current = current.cause
        }
        return null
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
        const val MAX_BOM_ID_LENGTH = 36
        const val MAX_PRODUCT_ID_LENGTH = 36
        const val MAX_IDEMPOTENCY_KEY_LENGTH = 128
        const val MAX_ACTOR_LENGTH = 255
        const val CREATE_OPERATION_ID = "createBillOfMaterial"
        const val CREATE_TARGET_ID = "bill_of_material"
        const val DRAFT_STATUS = "DRAFT"
        const val STOCK_PRODUCT_TYPE = "STOCK"
        const val EVENT_CREATED = "CREATED"
        const val EVENT_UPDATED = "UPDATED"
        const val UNIQUE_PRODUCT_VERSION_CONSTRAINT = "uq_bill_of_material_product_version"
        const val ADD_LINE_OPERATION_ID = "addBillOfMaterialLine"
        const val ADD_LINE_TARGET_ID = "bill_of_material_line"
        const val EVENT_LINE_ADDED = "LINE_ADDED"
        const val EVENT_LINE_UPDATED = "LINE_UPDATED"
        const val EVENT_LINE_REMOVED = "LINE_REMOVED"
        const val UNIQUE_LINE_COMPONENT_CONSTRAINT = "uq_bom_line_component"
        const val UNIQUE_LINE_SEQUENCE_CONSTRAINT = "uq_bom_line_sequence"
        const val MAX_BOM_LINE_ID_LENGTH = 36
        const val QUANTITY_SCALE = 3
        const val SCRAP_SCALE = 2
        const val COMPONENT_NOT_FOUND_MESSAGE = "Component product not found"
        const val COMPONENT_NOT_STOCK_MESSAGE = "Component product must be an active STOCK product"
        const val COMPONENT_EXISTS_MESSAGE = "Component already exists in this bill of material"
        const val SEQUENCE_EXISTS_MESSAGE = "Line sequence already exists in this bill of material"
        const val LINE_NOT_FOUND_MESSAGE = "Bill of material line not found"
        const val QUANTITY_MESSAGE =
            "quantityPerUnit must be greater than 0 with at most 3 decimal places and at most 999999999.999"
        const val SCRAP_MESSAGE = "scrapPercentage must be from 0 through 100 with at most 2 decimal places"
        const val SEQUENCE_MESSAGE = "sequence must be a positive integer"
        val MAX_QUANTITY: BigDecimal = BigDecimal("999999999.999")
        val MAX_SCRAP: BigDecimal = BigDecimal("100")
        const val PRODUCT_NOT_FOUND_MESSAGE = "Product not found"
        const val FINISHED_PRODUCT_MESSAGE = "Finished product must be an active STOCK product"
        const val NOT_DRAFT_MESSAGE = "Bill of material is not in DRAFT state"
        const val REFERENCED_MESSAGE = "Bill of material is referenced by a work order"
        const val SELF_REFERENCE_MESSAGE = "Finished product cannot be a component of its own bill of material"
        const val VERSION_EXISTS_MESSAGE = "Bill of material version already exists for this product"
        const val IDEMPOTENCY_CONFLICT_MESSAGE = "Idempotency key conflict"
        // Bill-of-material commands carry no trusted issuer; the ledger stores NULL for them.
        val BOM_COMMAND_ISSUER: String? = null
        const val BILL_OF_MATERIAL_NOT_FOUND_MESSAGE = "Bill of material not found"
        const val INVALID_STATUS_MESSAGE = "status must be DRAFT, ACTIVE, or DEPRECATED"
        val BILL_OF_MATERIAL_STATUSES = setOf("DRAFT", "ACTIVE", "DEPRECATED")

        const val ACTIVE_STATUS = "ACTIVE"
        const val DEPRECATED_STATUS = "DEPRECATED"
        const val EVENT_ACTIVATED = "ACTIVATED"
        const val EVENT_SUPERSEDED = "SUPERSEDED"
        const val EVENT_DEPRECATED = "DEPRECATED"
        const val UNIQUE_ONE_ACTIVE_CONSTRAINT = "uq_bill_of_material_one_active_per_product"
        const val BLANK_IDEMPOTENCY_KEY_MESSAGE = "Idempotency-Key must not be blank"
        const val DEPRECATED_ACTIVATION_MESSAGE = "Bill of material is deprecated and cannot be activated"
        const val NO_LINES_MESSAGE = "Bill of material has no lines"
        const val STALE_SKU_MESSAGE = "Bill of material line SKU is stale"
        const val CYCLE_MESSAGE = "Bill of material would create a cycle"
        const val ACTIVATION_CONFLICT_MESSAGE = "Bill of material activation conflicts with another active version"
        const val STATE_CHANGED_MESSAGE = "Bill of material state changed during the command"

        val ACTIVATION_LINE_QUERY = """
            SELECT line.bom_line_id, line.component_product_id, line.component_sku, product.sku AS current_sku,
                   product.product_type::text AS product_type, product.active
            FROM bom_line line
            LEFT JOIN product ON product.product_id = line.component_product_id
            WHERE line.bom_id = $1
            ORDER BY line.sequence ASC, line.bom_line_id ASC
        """.trimIndent()

        val ACTIVATION_CYCLE_QUERY = """
            WITH RECURSIVE graph_edges(parent_product_id, child_product_id) AS (
                SELECT $1::varchar, line.component_product_id
                FROM bom_line line
                WHERE line.bom_id = $2
                UNION
                SELECT bom.product_id::varchar, line.component_product_id
                FROM bill_of_material bom
                JOIN bom_line line ON line.bom_id = bom.bom_id
                WHERE bom.status = 'ACTIVE'::bom_status
                  AND bom.product_id::varchar <> $1::varchar
            ),
            reachable(product_id) AS (
                SELECT edge.child_product_id
                FROM graph_edges edge
                WHERE edge.parent_product_id = $1::varchar
                UNION
                SELECT edge.child_product_id
                FROM reachable
                JOIN graph_edges edge ON edge.parent_product_id = reachable.product_id
            )
            SELECT 1
            FROM reachable
            WHERE product_id = $1::varchar
            LIMIT 1
        """.trimIndent()

        val PRIOR_ACTIVE_VERSION_QUERY = """
            SELECT bom_id
            FROM bill_of_material
            WHERE product_id = $1
              AND bom_id <> $2
              AND status = 'ACTIVE'::bom_status
        """.trimIndent()

        val SUPERSEDE_BILL_OF_MATERIAL_QUERY = """
            UPDATE bill_of_material
            SET status = 'DEPRECATED'::bom_status, updated_by = $2, updated_at = NOW()
            WHERE bom_id = $1
              AND status = 'ACTIVE'::bom_status
        """.trimIndent()

        val PROMOTE_BILL_OF_MATERIAL_QUERY = """
            UPDATE bill_of_material
            SET status = 'ACTIVE'::bom_status, updated_by = $2, updated_at = NOW()
            WHERE bom_id = $1
              AND status = 'DRAFT'::bom_status
        """.trimIndent()

        val DEPRECATE_BILL_OF_MATERIAL_QUERY = """
            UPDATE bill_of_material
            SET status = 'DEPRECATED'::bom_status, updated_by = $2, updated_at = NOW()
            WHERE bom_id = $1
              AND status IN ('DRAFT'::bom_status, 'ACTIVE'::bom_status)
        """.trimIndent()

        val INSERT_STATUS_EVENT_QUERY = """
            INSERT INTO bill_of_material_event (event_id, bom_id, event_type, from_status, to_status, actor_subject, idempotency_key, created_at)
            VALUES ($1, $2, $3, $4::bom_status, $5::bom_status, $6, $7, NOW())
        """.trimIndent()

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

        val SELECT_COMMAND_LEDGER_QUERY = """
            SELECT request_fingerprint, response_payload
            FROM manufacturing_command_ledger
            WHERE organization_id = $1
              AND actor_subject = $2
              AND operation_id = $3
              AND target_id = $4
              AND idempotency_key = $5
              AND issuer IS NOT DISTINCT FROM $6
            FOR UPDATE
        """.trimIndent()

        val INSERT_COMMAND_LEDGER_QUERY = """
            INSERT INTO manufacturing_command_ledger (
                command_id,
                organization_id,
                actor_subject,
                operation_id,
                target_id,
                idempotency_key,
                request_fingerprint,
                issuer
            )
            VALUES ($1, $2, $3, $4, $5, $6, $7, $8)
            ON CONFLICT (organization_id, issuer, actor_subject, operation_id, target_id, idempotency_key)
            DO NOTHING
            RETURNING command_id
        """.trimIndent()

        val STORE_COMMAND_RESPONSE_QUERY = """
            UPDATE manufacturing_command_ledger
            SET response_status = $6, response_payload = $7, updated_at = NOW()
            WHERE organization_id = $1
              AND actor_subject = $2
              AND operation_id = $3
              AND target_id = $4
              AND idempotency_key = $5
              AND request_fingerprint = $8
              AND issuer IS NOT DISTINCT FROM $9
        """.trimIndent()

        val PRODUCT_VALIDATION_QUERY = """
            SELECT product_type::text AS product_type, active
            FROM product
            WHERE product_id = $1
        """.trimIndent()

        val INSERT_DRAFT_BILL_OF_MATERIAL_QUERY = """
            INSERT INTO bill_of_material (bom_id, product_id, bom_version, status, created_by, updated_by, created_at, updated_at)
            VALUES ($1, $2, $3, 'DRAFT'::bom_status, $4, $4, NOW(), NOW())
            RETURNING bom_id, product_id, bom_version, status::text AS bom_status_text, created_at, updated_at
        """.trimIndent()

        val INSERT_CREATED_EVENT_QUERY = """
            INSERT INTO bill_of_material_event (event_id, bom_id, event_type, from_status, to_status, actor_subject, idempotency_key, created_at)
            VALUES ($1, $2, $3, NULL, 'DRAFT'::bom_status, $4, $5, NOW())
        """.trimIndent()

        val LOCK_BILL_OF_MATERIAL_QUERY = """
            SELECT bom_id, product_id, bom_version, status::text AS bom_status_text, created_at, updated_at
            FROM bill_of_material
            WHERE bom_id = $1
            FOR UPDATE
        """.trimIndent()

        val WORK_ORDER_REFERENCE_QUERY = """
            SELECT 1
            FROM work_order
            WHERE bom_id = $1
            LIMIT 1
        """.trimIndent()

        val SELF_REFERENCE_QUERY = """
            SELECT 1
            FROM bom_line
            WHERE bom_id = $1
              AND component_product_id = $2
            LIMIT 1
        """.trimIndent()

        val UPDATE_DRAFT_IDENTITY_QUERY = """
            UPDATE bill_of_material
            SET product_id = $2, bom_version = $3, updated_by = $4, updated_at = NOW()
            WHERE bom_id = $1
              AND status = 'DRAFT'::bom_status
            RETURNING bom_id, product_id, bom_version, status::text AS bom_status_text, created_at, updated_at
        """.trimIndent()

        val INSERT_UPDATED_EVENT_QUERY = """
            INSERT INTO bill_of_material_event (event_id, bom_id, event_type, from_status, to_status, actor_subject, idempotency_key, created_at)
            VALUES ($1, $2, $3, 'DRAFT'::bom_status, 'DRAFT'::bom_status, $4, NULL, NOW())
        """.trimIndent()

        val GRAPH_LOCK_QUERY = """
            SELECT pg_advisory_xact_lock(hashtextextended('literp.bill_of_material.graph', 0))::text AS graph_lock
        """.trimIndent()

        val COMPONENT_PRODUCT_QUERY = """
            SELECT product_type::text AS product_type, active, sku
            FROM product
            WHERE product_id = $1
        """.trimIndent()

        val INSERT_BILL_OF_MATERIAL_LINE_QUERY = """
            INSERT INTO bom_line (bom_line_id, bom_id, component_product_id, component_sku, quantity_per_unit, scrap_percentage, sequence, created_at, updated_at)
            VALUES ($1, $2, $3, $4, $5::numeric, $6::numeric, $7, NOW(), NOW())
            RETURNING bom_line_id, component_product_id, component_sku, quantity_per_unit, scrap_percentage, sequence, created_at, updated_at
        """.trimIndent()

        val LOCK_BILL_OF_MATERIAL_LINE_QUERY = """
            SELECT bom_line_id, bom_id, component_product_id, component_sku, quantity_per_unit, scrap_percentage, sequence, created_at, updated_at
            FROM bom_line
            WHERE bom_line_id = $1
              AND bom_id = $2
            FOR UPDATE
        """.trimIndent()

        val UPDATE_BILL_OF_MATERIAL_LINE_QUERY = """
            UPDATE bom_line
            SET quantity_per_unit = $3::numeric, scrap_percentage = $4::numeric, sequence = $5, updated_at = NOW()
            WHERE bom_line_id = $1
              AND bom_id = $2
            RETURNING bom_line_id, component_product_id, component_sku, quantity_per_unit, scrap_percentage, sequence, created_at, updated_at
        """.trimIndent()

        val DELETE_BILL_OF_MATERIAL_LINE_QUERY = """
            DELETE FROM bom_line
            WHERE bom_line_id = $1
              AND bom_id = $2
        """.trimIndent()

        val UPDATE_BILL_OF_MATERIAL_AUDIT_QUERY = """
            UPDATE bill_of_material
            SET updated_by = $2, updated_at = NOW()
            WHERE bom_id = $1
              AND status = 'DRAFT'::bom_status
        """.trimIndent()

        val INSERT_DRAFT_LINE_EVENT_QUERY = """
            INSERT INTO bill_of_material_event (event_id, bom_id, event_type, from_status, to_status, actor_subject, idempotency_key, created_at)
            VALUES ($1, $2, $3, 'DRAFT'::bom_status, 'DRAFT'::bom_status, $4, NULL, NOW())
        """.trimIndent()

        val INSERT_DRAFT_LINE_EVENT_WITH_KEY_QUERY = """
            INSERT INTO bill_of_material_event (event_id, bom_id, event_type, from_status, to_status, actor_subject, idempotency_key, created_at)
            VALUES ($1, $2, $3, 'DRAFT'::bom_status, 'DRAFT'::bom_status, $4, $5, NOW())
        """.trimIndent()
    }
}
