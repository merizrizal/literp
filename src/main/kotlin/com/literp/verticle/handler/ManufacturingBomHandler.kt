package com.literp.verticle.handler

import com.literp.security.AuthenticatedPrincipal
import com.literp.service.manufacturing.ManufacturingBomService
import io.vertx.core.Future
import io.vertx.core.json.JsonObject
import io.vertx.openapi.validation.ValidatedRequest
import io.vertx.rxjava3.ext.web.RoutingContext
import io.vertx.rxjava3.ext.web.openapi.router.RouterBuilder
import io.vertx.serviceproxy.ServiceException

class ManufacturingBomHandler(
    private val manufacturingBomService: ManufacturingBomService
) : BaseHandler(ManufacturingBomHandler::class.java) {
    fun listBillsOfMaterial(context: RoutingContext) {
        val query = parseListQuery(context, "productId,asc", BILL_OF_MATERIAL_SORT_FIELDS) ?: return
        val productId = context.queryParam("productId").firstOrNull()?.trim()?.takeIf { it.isNotEmpty() }
        val status = context.queryParam("status").firstOrNull()?.trim()
        if (status != null && status !in BILL_OF_MATERIAL_STATUSES) {
            putErrorResponse(context, 400, "status must be DRAFT, ACTIVE, or DEPRECATED")
            return
        }

        manufacturingBomService.listBillsOfMaterial(query.page, query.size, query.sort, productId, status)
            .onSuccess { result -> putSuccessEnvelopeResponse(context, 200, result) }
            .onFailure { error ->
                putMappedErrorResponse(
                    context = context,
                    error = error,
                    internalErrorMessage = "Failed to list bills of material",
                    validationMessage = "Invalid bill of material query",
                    conflictMessage = "Bill of material query conflicts with current state"
                )
            }
    }

    fun createBillOfMaterial(context: RoutingContext) {
        val idempotencyKey = context.request().getHeader("Idempotency-Key")?.trim()
        if (idempotencyKey.isNullOrEmpty()) {
            putErrorResponse(context, 400, "Idempotency-Key is required")
            return
        }
        val body = requestBody(context)
        if (hasUnsupportedFields(context, body)) return

        val identity = billOfMaterialIdentity(context, body) ?: return
        val principal = authenticatedPrincipal(context) ?: return

        manufacturingBomService.createBillOfMaterial(
            identity.productId,
            identity.bomVersion,
            idempotencyKey,
            principal.subject,
            principal.organizationId
        )
            .onSuccess { result -> putSuccessResponse(context, 201, result) }
            .onFailure { error -> putBillOfMaterialWriteFailure(context, error, "Failed to create bill of material") }
    }

    fun getBillOfMaterial(context: RoutingContext) {
        val bomId = context.pathParam("bomId")?.trim()
        if (bomId.isNullOrEmpty()) {
            putErrorResponse(context, 400, "bomId is required")
            return
        }

        manufacturingBomService.getBillOfMaterial(bomId)
            .onSuccess { result -> putSuccessResponse(context, 200, result) }
            .onFailure { error ->
                if (error is ServiceException && error.failureCode() == 404) {
                    putErrorResponse(context, 404, "Bill of material not found")
                } else {
                    putMappedErrorResponse(
                        context = context,
                        error = error,
                        internalErrorMessage = "Failed to get bill of material",
                        validationMessage = "Invalid bill of material identifier",
                        conflictMessage = "Bill of material request conflicts with current state"
                    )
                }
            }
    }

    fun updateBillOfMaterial(context: RoutingContext) {
        val bomId = context.pathParam("bomId")?.trim()
        if (bomId.isNullOrEmpty()) {
            putErrorResponse(context, 400, "bomId is required")
            return
        }
        val body = requestBody(context)
        if (hasUnsupportedFields(context, body)) return

        val identity = billOfMaterialIdentity(context, body) ?: return
        val principal = authenticatedPrincipal(context) ?: return

        manufacturingBomService.updateBillOfMaterial(
            bomId,
            identity.productId,
            identity.bomVersion,
            principal.subject,
            principal.organizationId
        )
            .onSuccess { result -> putSuccessResponse(context, 200, result) }
            .onFailure { error -> putBillOfMaterialWriteFailure(context, error, "Failed to update bill of material") }
    }

    fun activateBillOfMaterial(context: RoutingContext) {
        respondLifecycleCommand(context, "Failed to activate bill of material") { bomId, idempotencyKey, subject, organizationId ->
            manufacturingBomService.activateBillOfMaterial(bomId, idempotencyKey, subject, organizationId)
        }
    }

    fun deprecateBillOfMaterial(context: RoutingContext) {
        respondLifecycleCommand(context, "Failed to deprecate bill of material") { bomId, idempotencyKey, subject, organizationId ->
            manufacturingBomService.deprecateBillOfMaterial(bomId, idempotencyKey, subject, organizationId)
        }
    }

    fun addBillOfMaterialLine(context: RoutingContext) {
        val idempotencyKey = context.request().getHeader("Idempotency-Key")?.trim()
        if (idempotencyKey.isNullOrEmpty()) {
            putErrorResponse(context, 400, "Idempotency-Key is required")
            return
        }
        val bomId = context.pathParam("bomId")?.trim()
        if (bomId.isNullOrEmpty()) {
            putErrorResponse(context, 400, "bomId is required")
            return
        }
        val body = requestBody(context)
        if (hasUnsupportedLineFields(context, body, BILL_OF_MATERIAL_LINE_ADD_FIELDS)) return

        val fields = billOfMaterialLineAddFields(context, body) ?: return
        val principal = authenticatedPrincipal(context) ?: return

        manufacturingBomService.addBillOfMaterialLine(
            bomId,
            fields.componentProductId,
            fields.quantityPerUnit,
            fields.scrapPercentage,
            fields.sequence,
            idempotencyKey,
            principal.subject,
            principal.organizationId
        )
            .onSuccess { result -> putSuccessResponse(context, 201, result) }
            .onFailure { error -> putBillOfMaterialWriteFailure(context, error, "Failed to add bill of material line") }
    }

    fun updateBillOfMaterialLine(context: RoutingContext) {
        val bomId = context.pathParam("bomId")?.trim()
        if (bomId.isNullOrEmpty()) {
            putErrorResponse(context, 400, "bomId is required")
            return
        }
        val bomLineId = context.pathParam("bomLineId")?.trim()
        if (bomLineId.isNullOrEmpty()) {
            putErrorResponse(context, 400, "bomLineId is required")
            return
        }
        val body = requestBody(context)
        if (hasUnsupportedLineFields(context, body, BILL_OF_MATERIAL_LINE_UPDATE_FIELDS)) return

        val fields = billOfMaterialLineUpdateFields(context, body) ?: return
        val principal = authenticatedPrincipal(context) ?: return

        manufacturingBomService.updateBillOfMaterialLine(
            bomId,
            bomLineId,
            fields.quantityPerUnit,
            fields.scrapPercentage,
            fields.sequence,
            principal.subject,
            principal.organizationId
        )
            .onSuccess { result -> putSuccessResponse(context, 200, result) }
            .onFailure { error -> putBillOfMaterialWriteFailure(context, error, "Failed to update bill of material line") }
    }

    fun removeBillOfMaterialLine(context: RoutingContext) {
        val bomId = context.pathParam("bomId")?.trim()
        if (bomId.isNullOrEmpty()) {
            putErrorResponse(context, 400, "bomId is required")
            return
        }
        val bomLineId = context.pathParam("bomLineId")?.trim()
        if (bomLineId.isNullOrEmpty()) {
            putErrorResponse(context, 400, "bomLineId is required")
            return
        }
        val principal = authenticatedPrincipal(context) ?: return

        manufacturingBomService.removeBillOfMaterialLine(bomId, bomLineId, principal.subject, principal.organizationId)
            .onSuccess { context.response().setStatusCode(204).end() }
            .onFailure { error -> putBillOfMaterialWriteFailure(context, error, "Failed to remove bill of material line") }
    }

    private data class BillOfMaterialIdentity(val productId: String, val bomVersion: Int)

    private fun requestBody(context: RoutingContext): JsonObject? {
        val validatedRequest = context.get<ValidatedRequest>(RouterBuilder.KEY_META_DATA_VALIDATED_REQUEST)
        return validatedRequest?.body?.jsonObject
            ?: runCatching { context.body().asJsonObject() }.getOrNull()
    }

    private fun hasUnsupportedFields(context: RoutingContext, body: JsonObject?): Boolean {
        val hasUnsupportedField = body?.fieldNames()?.any { it !in BILL_OF_MATERIAL_WRITE_FIELDS } == true
        if (hasUnsupportedField) {
            putErrorResponse(context, 400, "Unsupported bill of material field")
            return true
        }
        return false
    }

    private fun billOfMaterialIdentity(context: RoutingContext, body: JsonObject?): BillOfMaterialIdentity? {
        val productId = (body?.getValue("productId") as? String)?.trim()
        val bomVersion = body?.getValue("bomVersion") as? Int
        if (productId.isNullOrEmpty() || bomVersion == null) {
            putErrorResponse(context, 400, "productId and bomVersion are required")
            return null
        }
        return BillOfMaterialIdentity(productId, bomVersion)
    }

    private data class BillOfMaterialLineAddFields(
        val componentProductId: String,
        val quantityPerUnit: String,
        val scrapPercentage: String,
        val sequence: Int
    )

    private data class BillOfMaterialLineUpdateFields(
        val quantityPerUnit: String,
        val scrapPercentage: String,
        val sequence: Int
    )

    private fun hasUnsupportedLineFields(context: RoutingContext, body: JsonObject?, allowedFields: Set<String>): Boolean {
        val hasUnsupportedField = body?.fieldNames()?.any { it !in allowedFields } == true
        if (hasUnsupportedField) {
            putErrorResponse(context, 400, "Unsupported bill of material line field")
            return true
        }
        return false
    }

    private fun billOfMaterialLineAddFields(context: RoutingContext, body: JsonObject?): BillOfMaterialLineAddFields? {
        val componentProductId = (body?.getValue("componentProductId") as? String)?.trim()
        val quantityPerUnit = numericText(body, "quantityPerUnit")
        val scrapPercentage = numericText(body, "scrapPercentage")
        val sequence = body?.getValue("sequence") as? Int
        if (componentProductId.isNullOrEmpty() || quantityPerUnit == null || scrapPercentage == null || sequence == null) {
            putErrorResponse(context, 400, "componentProductId, quantityPerUnit, scrapPercentage, and sequence are required")
            return null
        }
        return BillOfMaterialLineAddFields(componentProductId, quantityPerUnit, scrapPercentage, sequence)
    }

    private fun billOfMaterialLineUpdateFields(context: RoutingContext, body: JsonObject?): BillOfMaterialLineUpdateFields? {
        val quantityPerUnit = numericText(body, "quantityPerUnit")
        val scrapPercentage = numericText(body, "scrapPercentage")
        val sequence = body?.getValue("sequence") as? Int
        if (quantityPerUnit == null || scrapPercentage == null || sequence == null) {
            putErrorResponse(context, 400, "quantityPerUnit, scrapPercentage, and sequence are required")
            return null
        }
        return BillOfMaterialLineUpdateFields(quantityPerUnit, scrapPercentage, sequence)
    }

    private fun numericText(body: JsonObject?, field: String): String? = (body?.getValue(field) as? Number)?.toString()

    private fun authenticatedPrincipal(context: RoutingContext): AuthenticatedPrincipal? {
        val principal = context.authenticatedPrincipal()
        if (principal == null) {
            context.response().putHeader("WWW-Authenticate", "Bearer")
            putErrorResponse(context, 401, "Authentication required", SecurityFailureCodes.UNAUTHENTICATED)
            return null
        }
        return principal
    }

    private fun putBillOfMaterialWriteFailure(context: RoutingContext, error: Throwable, internalErrorMessage: String) {
        if (error is ServiceException && error.failureCode() in SERVICE_WRITE_FAILURE_CODES) {
            putErrorResponse(context, error.failureCode(), error.message)
        } else {
            putMappedErrorResponse(
                context = context,
                error = error,
                internalErrorMessage = internalErrorMessage,
                validationMessage = "Invalid bill of material request",
                conflictMessage = "Bill of material request conflicts with current state"
            )
        }
    }

    private fun respondLifecycleCommand(
        context: RoutingContext,
        failureMessage: String,
        command: (String, String?, String, String) -> Future<JsonObject>
    ) {
        val bomId = context.pathParam("bomId")?.trim()
        if (bomId.isNullOrEmpty()) {
            putErrorResponse(context, 400, "bomId is required")
            return
        }
        val idempotencyKey = context.request().getHeader("Idempotency-Key")?.trim()
        if (idempotencyKey != null && idempotencyKey.isEmpty()) {
            putErrorResponse(context, 400, "Idempotency-Key must not be blank")
            return
        }
        val principal = authenticatedPrincipal(context) ?: return

        command(bomId, idempotencyKey, principal.subject, principal.organizationId)
            .onSuccess { result -> putSuccessResponse(context, 200, result) }
            .onFailure { error -> putBillOfMaterialWriteFailure(context, error, failureMessage) }
    }

    private fun respondNotImplemented(context: RoutingContext) {
        putErrorResponse(
            context = context,
            statusCode = 501,
            message = "Manufacturing BOM operation is not implemented",
            errorCode = NOT_IMPLEMENTED_ERROR_CODE
        )
    }

    private companion object {
        const val NOT_IMPLEMENTED_ERROR_CODE = "NOT_IMPLEMENTED"
        val BILL_OF_MATERIAL_SORT_FIELDS = setOf("productId", "bomVersion", "status")
        val BILL_OF_MATERIAL_STATUSES = setOf("DRAFT", "ACTIVE", "DEPRECATED")
        val BILL_OF_MATERIAL_WRITE_FIELDS = setOf("productId", "bomVersion")
        val BILL_OF_MATERIAL_LINE_ADD_FIELDS = setOf("componentProductId", "quantityPerUnit", "scrapPercentage", "sequence")
        val BILL_OF_MATERIAL_LINE_UPDATE_FIELDS = setOf("quantityPerUnit", "scrapPercentage", "sequence")
        val SERVICE_WRITE_FAILURE_CODES = setOf(400, 404, 409)
    }
}
