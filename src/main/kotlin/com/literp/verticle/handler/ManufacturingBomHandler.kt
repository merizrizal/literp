package com.literp.verticle.handler

import com.literp.service.manufacturing.ManufacturingBomService
import io.vertx.rxjava3.ext.web.RoutingContext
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
        respondNotImplemented(context)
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
        respondNotImplemented(context)
    }

    fun activateBillOfMaterial(context: RoutingContext) {
        respondNotImplemented(context)
    }

    fun deprecateBillOfMaterial(context: RoutingContext) {
        respondNotImplemented(context)
    }

    fun addBillOfMaterialLine(context: RoutingContext) {
        respondNotImplemented(context)
    }

    fun updateBillOfMaterialLine(context: RoutingContext) {
        respondNotImplemented(context)
    }

    fun removeBillOfMaterialLine(context: RoutingContext) {
        respondNotImplemented(context)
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
    }
}
