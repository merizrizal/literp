package com.literp.service.manufacturing.impl

import com.literp.repository.ManufacturingWorkOrderConflict
import com.literp.repository.ManufacturingWorkOrderForbidden
import com.literp.repository.ManufacturingWorkOrderNotFound
import com.literp.repository.ManufacturingWorkOrderNotImplemented
import com.literp.repository.ManufacturingWorkOrderRepository
import com.literp.repository.ManufacturingWorkOrderValidation
import com.literp.service.manufacturing.ManufacturingWorkOrderService
import com.literp.service.toVertxFuture
import io.reactivex.rxjava3.core.Single
import io.vertx.core.Future
import io.vertx.core.json.JsonArray
import io.vertx.core.json.JsonObject
import io.vertx.serviceproxy.ServiceException

class ManufacturingWorkOrderServiceImpl(
    private val repository: ManufacturingWorkOrderRepository
) : ManufacturingWorkOrderService {

    override fun listWorkOrders(
        page: Int,
        size: Int,
        sort: String,
        locationId: String?,
        productId: String?,
        status: String?,
        authorizedLocationIds: JsonArray
    ): Future<JsonObject> = repository.listWorkOrders(page, size, sort, authorizedLocationIds.toScopeSet(), locationId, productId, status)
        .mapWorkOrderFailures()
        .toVertxFuture()

    override fun planWorkOrder(
        payload: JsonObject,
        idempotencyKey: String,
        actorSubject: String,
        actorIssuer: String,
        organizationId: String,
        authorizedLocationIds: JsonArray
    ): Future<JsonObject> = repository.planWorkOrder(
        payload,
        idempotencyKey,
        actorSubject,
        actorIssuer,
        organizationId,
        authorizedLocationIds.toScopeSet()
    )
        .mapWorkOrderFailures()
        .toVertxFuture()

    override fun getWorkOrder(workOrderId: String, authorizedLocationIds: JsonArray): Future<JsonObject> =
        repository.getWorkOrder(workOrderId, authorizedLocationIds.toScopeSet())
            .mapWorkOrderFailures()
            .toVertxFuture()

    override fun startWorkOrder(
        workOrderId: String,
        idempotencyKey: String,
        actorSubject: String,
        actorIssuer: String,
        organizationId: String,
        authorizedLocationIds: JsonArray
    ): Future<JsonObject> = repository.startWorkOrder(workOrderId, idempotencyKey, actorSubject, actorIssuer, organizationId, authorizedLocationIds.toScopeSet())
        .mapWorkOrderFailures()
        .toVertxFuture()

    override fun completeWorkOrder(
        workOrderId: String,
        idempotencyKey: String,
        actorSubject: String,
        organizationId: String,
        authorizedLocationIds: JsonArray
    ): Future<JsonObject> = repository.completeWorkOrder(workOrderId, idempotencyKey, actorSubject, organizationId, authorizedLocationIds.toScopeSet())
        .mapWorkOrderFailures()
        .toVertxFuture()

    override fun cancelWorkOrder(
        workOrderId: String,
        payload: JsonObject,
        idempotencyKey: String,
        actorSubject: String,
        actorIssuer: String,
        organizationId: String,
        authorizedLocationIds: JsonArray
    ): Future<JsonObject> = repository.cancelWorkOrder(workOrderId, payload, idempotencyKey, actorSubject, actorIssuer, organizationId, authorizedLocationIds.toScopeSet())
        .mapWorkOrderFailures()
        .toVertxFuture()

    override fun listProductionRuns(
        workOrderId: String,
        page: Int,
        size: Int,
        sort: String,
        status: String?,
        authorizedLocationIds: JsonArray
    ): Future<JsonObject> = repository.listProductionRuns(workOrderId, page, size, sort, status, authorizedLocationIds.toScopeSet())
        .mapWorkOrderFailures()
        .toVertxFuture()

    override fun getProductionRun(workOrderId: String, runId: String, authorizedLocationIds: JsonArray): Future<JsonObject> =
        repository.getProductionRun(workOrderId, runId, authorizedLocationIds.toScopeSet())
            .mapWorkOrderFailures()
            .toVertxFuture()

    override fun startProductionRun(
        workOrderId: String,
        idempotencyKey: String,
        actorSubject: String,
        actorIssuer: String,
        organizationId: String,
        authorizedLocationIds: JsonArray
    ): Future<JsonObject> = repository.startProductionRun(
        workOrderId,
        idempotencyKey,
        actorSubject,
        actorIssuer,
        organizationId,
        authorizedLocationIds.toScopeSet()
    )
        .mapWorkOrderFailures()
        .toVertxFuture()

    override fun completeProductionRun(
        workOrderId: String,
        runId: String,
        payload: JsonObject,
        idempotencyKey: String,
        actorSubject: String,
        organizationId: String,
        authorizedLocationIds: JsonArray
    ): Future<JsonObject> = repository.completeProductionRun(
        workOrderId,
        runId,
        payload,
        idempotencyKey,
        actorSubject,
        organizationId,
        authorizedLocationIds.toScopeSet()
    )
        .mapWorkOrderFailures()
        .toVertxFuture()

    private fun JsonArray.toScopeSet(): Set<String> = filterIsInstance<String>().toSet()

    private fun Single<JsonObject>.mapWorkOrderFailures(): Single<JsonObject> =
        onErrorResumeNext { error -> Single.error<JsonObject>(error.toWorkOrderServiceFailure()) }

    private fun Throwable.toWorkOrderServiceFailure(): Throwable = when (this) {
        is ManufacturingWorkOrderNotFound -> ServiceException(404, message)
        is ManufacturingWorkOrderValidation -> ServiceException(400, message)
        is ManufacturingWorkOrderForbidden -> ServiceException(403, message)
        is ManufacturingWorkOrderConflict -> ServiceException(409, message)
        is ManufacturingWorkOrderNotImplemented -> ServiceException(501, message)
        else -> this
    }
}
