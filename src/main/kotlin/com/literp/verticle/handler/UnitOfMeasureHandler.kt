package com.literp.verticle.handler

import com.literp.common.ErrorCodes
import com.literp.service.master.UnitOfMeasureService
import io.vertx.core.Future
import io.vertx.openapi.validation.ValidatedRequest
import io.vertx.rxjava3.ext.web.RoutingContext
import io.vertx.rxjava3.ext.web.openapi.router.RouterBuilder

class UnitOfMeasureHandler(private val uomService: UnitOfMeasureService) : BaseHandler(UnitOfMeasureHandler::class.java) {

    fun listUnitOfMeasures(context: RoutingContext) {
        val query = parseListQuery(context, "code,asc", SORT_FIELDS) ?: return

        uomService.listUnitOfMeasures(query.page, query.size, query.sort)
            .onSuccess { result -> putSuccessEnvelopeResponse(context, 200, result) }
            .onFailure { error -> putErrorResponse(context, 500, "Failed to list UOM", error) }
    }

    fun createUnitOfMeasure(context: RoutingContext) {
        val validatedRequest: ValidatedRequest = context.get(RouterBuilder.KEY_META_DATA_VALIDATED_REQUEST)
        val body = validatedRequest.body.jsonObject
        val code = body?.getString("code")
        val name = body?.getString("name")
        val baseUnit = body?.getString("baseUnit")

        if (code.isNullOrEmpty() || name.isNullOrEmpty()) {
            putErrorResponse(context, 400, "Code and name are required")
            return
        }

        uomService.checkCodeExists(code)
            .compose { exists ->
                if (exists) {
                    Future.failedFuture(Exception(ErrorCodes.fromStatus(409)))
                } else {
                    uomService.createUnitOfMeasure(code, name, baseUnit)
                }
            }
            .onSuccess { result -> putSuccessResponse(context, 201, result) }
            .onFailure { error ->
                putMappedErrorResponse(
                    context = context,
                    error = error,
                    internalErrorMessage = "Failed to create UOM",
                    conflictMessage = "UOM code already exists"
                )
            }
    }

    fun getUnitOfMeasure(context: RoutingContext) {
        val uomId = context.pathParam("uomId")

        uomService.getUnitOfMeasure(uomId)
            .onSuccess { result -> putSuccessResponse(context, 200, result) }
            .onFailure { error ->
                putMappedErrorResponse(
                    context = context,
                    error = error,
                    internalErrorMessage = "Failed to get UOM",
                    notFoundMessage = "UOM not found"
                )
            }
    }

    fun updateUnitOfMeasure(context: RoutingContext) {
        val uomId = context.pathParam("uomId")
        val validatedRequest: ValidatedRequest = context.get(RouterBuilder.KEY_META_DATA_VALIDATED_REQUEST)
        val body = validatedRequest.body.jsonObject
        val name = body?.getString("name")
        val baseUnit = body?.getString("baseUnit")

        if (name.isNullOrEmpty()) {
            putErrorResponse(context, 400, "Name is required")
            return
        }

        uomService.updateUnitOfMeasure(uomId, name, baseUnit)
            .onSuccess { result -> putSuccessResponse(context, 200, result) }
            .onFailure { error ->
                putMappedErrorResponse(
                    context = context,
                    error = error,
                    internalErrorMessage = "Failed to update UOM",
                    notFoundMessage = "UOM not found",
                    conflictMessage = "UOM base unit is referenced and cannot be changed"
                )
            }
    }

    fun deleteUnitOfMeasure(context: RoutingContext) {
        val uomId = context.pathParam("uomId")

        uomService.deleteUnitOfMeasure(uomId)
            .onSuccess { context.response().setStatusCode(204).end() }
            .onFailure { error ->
                putMappedErrorResponse(
                    context = context,
                    error = error,
                    internalErrorMessage = "Failed to delete UOM",
                    notFoundMessage = "UOM not found",
                    conflictMessage = "UOM is referenced and cannot be deleted"
                )
            }
    }

    private companion object {
        private val SORT_FIELDS = setOf("code", "name", "createdAt", "created_at", "updatedAt", "updated_at")
    }
}
