package com.literp.verticle.handler

import com.literp.security.AuthenticatedPrincipal
import com.literp.service.manufacturing.ManufacturingWorkOrderService
import io.vertx.core.json.JsonArray
import io.vertx.core.json.JsonObject
import io.vertx.openapi.validation.ValidatedRequest
import io.vertx.rxjava3.ext.web.RoutingContext
import io.vertx.rxjava3.ext.web.openapi.router.RouterBuilder
import io.vertx.serviceproxy.ServiceException

/**
 * Task 05.5 Chunk 7 work-order handler. The four reads call the service proxy with the trusted location grant set
 * stored by [ManufacturingScopeHandler]. All six writes call the proxy with the trusted principal subject, issuer,
 * organization and grant set. No write returns 501. No path, body, or principal value is echoed in a message.
 */
class ManufacturingWorkOrderHandler(
    private val manufacturingWorkOrderService: ManufacturingWorkOrderService
) : BaseHandler(ManufacturingWorkOrderHandler::class.java) {

    fun listWorkOrders(context: RoutingContext) {
        val query = parseListQuery(context, DEFAULT_WORK_ORDER_SORT, WORK_ORDER_SORT_FIELDS) ?: return
        val locationId = context.queryParam("locationId").firstOrNull()?.trim()?.takeIf { it.isNotEmpty() }
        val productId = context.queryParam("productId").firstOrNull()?.trim()?.takeIf { it.isNotEmpty() }
        val status = context.queryParam("status").firstOrNull()?.trim()
        if (status != null && status !in WORK_ORDER_STATUSES) {
            putErrorResponse(context, 400, WORK_ORDER_STATUS_MESSAGE)
            return
        }
        val authorizedLocationIds = authorizedLocationIds(context) ?: return

        manufacturingWorkOrderService.listWorkOrders(
            query.page,
            query.size,
            query.sort,
            locationId,
            productId,
            status,
            JsonArray(authorizedLocationIds.toList())
        )
            .onSuccess { result -> putSuccessEnvelopeResponse(context, 200, result) }
            .onFailure { error ->
                putWorkOrderReadFailure(context, error, "Failed to list work orders", WORK_ORDER_NOT_FOUND_MESSAGE)
            }
    }

    fun planWorkOrder(context: RoutingContext) {
        val principal = authenticatedPrincipal(context) ?: return
        val idempotencyKey = context.request().getHeader("Idempotency-Key")?.trim()
        if (idempotencyKey.isNullOrEmpty()) {
            putErrorResponse(context, 400, "Idempotency-Key is required")
            return
        }
        if (idempotencyKey.length > MAX_IDEMPOTENCY_KEY_LENGTH) {
            putErrorResponse(context, 400, "Idempotency-Key must be 1 to $MAX_IDEMPOTENCY_KEY_LENGTH characters")
            return
        }
        val payload = requestBody(context)
        if (payload == null) {
            putErrorResponse(context, 400, "Request body must be a JSON object")
            return
        }
        val authorizedLocationIds = authorizedLocationIds(context) ?: return

        manufacturingWorkOrderService.planWorkOrder(
            payload,
            idempotencyKey,
            principal.subject,
            principal.issuer,
            principal.organizationId,
            JsonArray(authorizedLocationIds.toList())
        )
            .onSuccess { result -> putSuccessResponse(context, 201, result) }
            .onFailure { error -> putWorkOrderWriteFailure(context, error, "Failed to plan work order") }
    }

    fun getWorkOrder(context: RoutingContext) {
        val workOrderId = context.pathParam("workOrderId")?.trim()
        if (workOrderId.isNullOrEmpty()) {
            putErrorResponse(context, 400, "workOrderId is required")
            return
        }
        val authorizedLocationIds = authorizedLocationIds(context) ?: return

        manufacturingWorkOrderService.getWorkOrder(workOrderId, JsonArray(authorizedLocationIds.toList()))
            .onSuccess { result -> putSuccessResponse(context, 200, result) }
            .onFailure { error ->
                putWorkOrderReadFailure(context, error, "Failed to get work order", WORK_ORDER_NOT_FOUND_MESSAGE)
            }
    }

    fun startWorkOrder(context: RoutingContext) {
        val principal = authenticatedPrincipal(context) ?: return
        val idempotencyKey = idempotencyKeyHeader(context) ?: return
        val workOrderId = workOrderIdPath(context) ?: return
        // The start command accepts only an absent body or an empty object (EmptyCommandRequest).
        if ((requestBody(context)?.size() ?: 0) > 0) {
            putErrorResponse(context, 400, "Start accepts no body fields")
            return
        }
        val authorizedLocationIds = authorizedLocationIds(context) ?: return

        manufacturingWorkOrderService.startWorkOrder(
            workOrderId,
            idempotencyKey,
            principal.subject,
            principal.issuer,
            principal.organizationId,
            JsonArray(authorizedLocationIds.toList())
        )
            .onSuccess { result -> putSuccessResponse(context, 200, result) }
            .onFailure { error -> putWorkOrderWriteFailure(context, error, "Failed to start work order") }
    }

    fun completeWorkOrder(context: RoutingContext) {
        val principal = authenticatedPrincipal(context) ?: return
        val idempotencyKey = idempotencyKeyHeader(context) ?: return
        val workOrderId = workOrderIdPath(context) ?: return
        // The complete command accepts only an absent body or an empty object (EmptyCommandRequest), as start does.
        if ((requestBody(context)?.size() ?: 0) > 0) {
            putErrorResponse(context, 400, "Complete accepts no body fields")
            return
        }
        val authorizedLocationIds = authorizedLocationIds(context) ?: return

        manufacturingWorkOrderService.completeWorkOrder(
            workOrderId,
            idempotencyKey,
            principal.subject,
            principal.issuer,
            principal.organizationId,
            JsonArray(authorizedLocationIds.toList())
        )
            .onSuccess { result -> putSuccessResponse(context, 200, result) }
            .onFailure { error -> putWorkOrderWriteFailure(context, error, "Failed to complete work order") }
    }

    fun cancelWorkOrder(context: RoutingContext) {
        val principal = authenticatedPrincipal(context) ?: return
        val idempotencyKey = idempotencyKeyHeader(context) ?: return
        val workOrderId = workOrderIdPath(context) ?: return
        val payload = requestBody(context)
        if (payload == null) {
            putErrorResponse(context, 400, "Request body must be a JSON object")
            return
        }
        val authorizedLocationIds = authorizedLocationIds(context) ?: return

        manufacturingWorkOrderService.cancelWorkOrder(
            workOrderId,
            payload,
            idempotencyKey,
            principal.subject,
            principal.issuer,
            principal.organizationId,
            JsonArray(authorizedLocationIds.toList())
        )
            .onSuccess { result -> putSuccessResponse(context, 200, result) }
            .onFailure { error -> putWorkOrderWriteFailure(context, error, "Failed to cancel work order") }
    }

    /** Returns the trimmed Idempotency-Key, or writes a 400 and returns null when it is missing or too long. */
    private fun idempotencyKeyHeader(context: RoutingContext): String? {
        val key = context.request().getHeader("Idempotency-Key")?.trim()
        if (key.isNullOrEmpty()) {
            putErrorResponse(context, 400, "Idempotency-Key is required")
            return null
        }
        if (key.length > MAX_IDEMPOTENCY_KEY_LENGTH) {
            putErrorResponse(context, 400, "Idempotency-Key must be 1 to $MAX_IDEMPOTENCY_KEY_LENGTH characters")
            return null
        }
        return key
    }

    private fun workOrderIdPath(context: RoutingContext): String? {
        val workOrderId = context.pathParam("workOrderId")?.trim()
        if (workOrderId.isNullOrEmpty()) {
            putErrorResponse(context, 400, "workOrderId is required")
            return null
        }
        return workOrderId
    }

    fun listProductionRuns(context: RoutingContext) {
        val workOrderId = context.pathParam("workOrderId")?.trim()
        if (workOrderId.isNullOrEmpty()) {
            putErrorResponse(context, 400, "workOrderId is required")
            return
        }
        val query = parseListQuery(context, DEFAULT_RUN_SORT, RUN_SORT_FIELDS) ?: return
        val status = context.queryParam("status").firstOrNull()?.trim()
        if (status != null && status !in RUN_STATUSES) {
            putErrorResponse(context, 400, RUN_STATUS_MESSAGE)
            return
        }
        val authorizedLocationIds = authorizedLocationIds(context) ?: return

        manufacturingWorkOrderService.listProductionRuns(
            workOrderId,
            query.page,
            query.size,
            query.sort,
            status,
            JsonArray(authorizedLocationIds.toList())
        )
            .onSuccess { result -> putSuccessEnvelopeResponse(context, 200, result) }
            .onFailure { error ->
                putWorkOrderReadFailure(context, error, "Failed to list production runs", WORK_ORDER_NOT_FOUND_MESSAGE)
            }
    }

    fun getProductionRun(context: RoutingContext) {
        val workOrderId = context.pathParam("workOrderId")?.trim()
        val runId = context.pathParam("runId")?.trim()
        if (workOrderId.isNullOrEmpty() || runId.isNullOrEmpty()) {
            putErrorResponse(context, 400, "workOrderId and runId are required")
            return
        }
        val authorizedLocationIds = authorizedLocationIds(context) ?: return

        manufacturingWorkOrderService.getProductionRun(workOrderId, runId, JsonArray(authorizedLocationIds.toList()))
            .onSuccess { result -> putSuccessResponse(context, 200, result) }
            .onFailure { error ->
                putWorkOrderReadFailure(context, error, "Failed to get production run", RUN_NOT_FOUND_MESSAGE)
            }
    }

    fun startProductionRun(context: RoutingContext) {
        val principal = authenticatedPrincipal(context) ?: return
        val idempotencyKey = idempotencyKeyHeader(context) ?: return
        val workOrderId = workOrderIdPath(context) ?: return
        // The run-start command accepts only an absent body or an empty object, as startWorkOrder does.
        if ((requestBody(context)?.size() ?: 0) > 0) {
            putErrorResponse(context, 400, "Start accepts no body fields")
            return
        }
        val authorizedLocationIds = authorizedLocationIds(context) ?: return

        manufacturingWorkOrderService.startProductionRun(
            workOrderId,
            idempotencyKey,
            principal.subject,
            principal.issuer,
            principal.organizationId,
            JsonArray(authorizedLocationIds.toList())
        )
            .onSuccess { result -> putSuccessResponse(context, 201, result) }
            .onFailure { error -> putWorkOrderWriteFailure(context, error, "Failed to start production run") }
    }

    fun completeProductionRun(context: RoutingContext) {
        val principal = authenticatedPrincipal(context) ?: return
        val idempotencyKey = idempotencyKeyHeader(context) ?: return
        val workOrderId = workOrderIdPath(context) ?: return
        val runId = context.pathParam("runId")?.trim()
        if (runId.isNullOrEmpty()) {
            putErrorResponse(context, 400, "runId is required")
            return
        }
        // The body (outputQuantity and scrapQuantity) is validated by the repository, before any write.
        val payload = requestBody(context)
        if (payload == null) {
            putErrorResponse(context, 400, "Request body must be a JSON object")
            return
        }
        val authorizedLocationIds = authorizedLocationIds(context) ?: return

        manufacturingWorkOrderService.completeProductionRun(
            workOrderId,
            runId,
            payload,
            idempotencyKey,
            principal.subject,
            principal.issuer,
            principal.organizationId,
            JsonArray(authorizedLocationIds.toList())
        )
            .onSuccess { result -> putSuccessResponse(context, 200, result) }
            .onFailure { error -> putWorkOrderWriteFailure(context, error, "Failed to complete production run") }
    }

    private fun authorizedLocationIds(context: RoutingContext): Set<String>? {
        val locationIds = context.get<Set<String>>(MANUFACTURING_AUTHORIZED_LOCATION_IDS_CONTEXT_KEY)
        if (locationIds.isNullOrEmpty()) {
            putErrorResponse(context, 403, "Forbidden", SecurityFailureCodes.FORBIDDEN)
            return null
        }
        return locationIds
    }

    private fun putWorkOrderReadFailure(
        context: RoutingContext,
        error: Throwable,
        internalErrorMessage: String,
        notFoundMessage: String
    ) {
        if (error is ServiceException && error.failureCode() == 404) {
            putErrorResponse(context, 404, notFoundMessage)
        } else {
            putMappedErrorResponse(
                context = context,
                error = error,
                internalErrorMessage = internalErrorMessage,
                validationMessage = "Invalid manufacturing work-order request",
                conflictMessage = "Manufacturing work-order request conflicts with current state"
            )
        }
    }

    private fun requestBody(context: RoutingContext): JsonObject? {
        val validatedRequest = context.get<ValidatedRequest>(RouterBuilder.KEY_META_DATA_VALIDATED_REQUEST)
        return validatedRequest?.body?.jsonObject
            ?: runCatching { context.body().asJsonObject() }.getOrNull()
    }

    private fun putWorkOrderWriteFailure(context: RoutingContext, error: Throwable, internalErrorMessage: String) {
        if (error is ServiceException && error.failureCode() == 403) {
            putErrorResponse(context, 403, "Forbidden", SecurityFailureCodes.FORBIDDEN)
        } else if (error is ServiceException && error.failureCode() in WORK_ORDER_WRITE_FAILURE_CODES) {
            putErrorResponse(context, error.failureCode(), error.message)
        } else {
            putMappedErrorResponse(
                context = context,
                error = error,
                internalErrorMessage = internalErrorMessage,
                validationMessage = "Invalid manufacturing work-order request",
                conflictMessage = "Manufacturing work-order request conflicts with current state"
            )
        }
    }

    private fun authenticatedPrincipal(context: RoutingContext): AuthenticatedPrincipal? {
        val principal = context.authenticatedPrincipal()
        if (principal == null) {
            context.response().putHeader("WWW-Authenticate", "Bearer")
            putErrorResponse(context, 401, "Authentication required", SecurityFailureCodes.UNAUTHENTICATED)
            return null
        }
        return principal
    }

    private companion object {
        const val MAX_IDEMPOTENCY_KEY_LENGTH = 128
        val WORK_ORDER_WRITE_FAILURE_CODES = setOf(400, 404, 409)
        const val DEFAULT_WORK_ORDER_SORT = "workOrderNumber,asc"
        const val DEFAULT_RUN_SORT = "runDate,asc"
        const val WORK_ORDER_NOT_FOUND_MESSAGE = "Work order not found"
        const val RUN_NOT_FOUND_MESSAGE = "Production run not found"
        const val WORK_ORDER_STATUS_MESSAGE = "status must be PLANNED, IN_PROGRESS, COMPLETED, or CANCELLED"
        const val RUN_STATUS_MESSAGE = "status must be IN_PROGRESS or COMPLETED"
        val WORK_ORDER_SORT_FIELDS = setOf("workOrderNumber", "plannedStart", "status")
        val WORK_ORDER_STATUSES = setOf("PLANNED", "IN_PROGRESS", "COMPLETED", "CANCELLED")
        val RUN_SORT_FIELDS = setOf("runDate", "status")
        val RUN_STATUSES = setOf("IN_PROGRESS", "COMPLETED")
    }
}
