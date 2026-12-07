package com.literp.service.manufacturing.impl

import com.literp.common.ErrorCodes
import com.literp.repository.ManufacturingBomConflict
import com.literp.repository.ManufacturingBomNotFound
import com.literp.repository.ManufacturingBomRepository
import com.literp.repository.ManufacturingBomValidation
import com.literp.service.manufacturing.ManufacturingBomService
import com.literp.service.toVertxFuture
import com.literp.service.toVertxVoidFuture
import io.reactivex.rxjava3.core.Single
import io.vertx.core.Future
import io.vertx.core.json.JsonObject
import io.vertx.serviceproxy.ServiceException

class ManufacturingBomServiceImpl(
    private val repository: ManufacturingBomRepository
) : ManufacturingBomService {

    override fun listBillsOfMaterial(
        page: Int,
        size: Int,
        sort: String,
        productId: String?,
        status: String?
    ): Future<JsonObject> = repository.listBillsOfMaterial(page, size, sort, productId, status)
        .mapBomFailures()
        .toVertxFuture()

    override fun getBillOfMaterial(bomId: String): Future<JsonObject> = repository.getBillOfMaterial(bomId)
        .mapBomFailures()
        .toVertxFuture()

    override fun createBillOfMaterial(
        productId: String,
        bomVersion: Int,
        idempotencyKey: String,
        actorSubject: String,
        organizationId: String
    ): Future<JsonObject> = repository.createBillOfMaterial(productId, bomVersion, idempotencyKey, actorSubject, organizationId)
        .mapBomWriteFailures()
        .toVertxFuture()

    override fun updateBillOfMaterial(
        bomId: String,
        productId: String,
        bomVersion: Int,
        actorSubject: String,
        organizationId: String
    ): Future<JsonObject> = repository.updateBillOfMaterial(bomId, productId, bomVersion, actorSubject, organizationId)
        .mapBomWriteFailures()
        .toVertxFuture()

    override fun addBillOfMaterialLine(
        bomId: String,
        componentProductId: String,
        quantityPerUnit: String,
        scrapPercentage: String,
        sequence: Int,
        idempotencyKey: String,
        actorSubject: String,
        organizationId: String
    ): Future<JsonObject> = repository.addBillOfMaterialLine(
        bomId,
        componentProductId,
        quantityPerUnit,
        scrapPercentage,
        sequence,
        idempotencyKey,
        actorSubject,
        organizationId
    )
        .mapBomWriteFailures()
        .toVertxFuture()

    override fun updateBillOfMaterialLine(
        bomId: String,
        bomLineId: String,
        quantityPerUnit: String,
        scrapPercentage: String,
        sequence: Int,
        actorSubject: String,
        organizationId: String
    ): Future<JsonObject> = repository.updateBillOfMaterialLine(
        bomId,
        bomLineId,
        quantityPerUnit,
        scrapPercentage,
        sequence,
        actorSubject,
        organizationId
    )
        .mapBomWriteFailures()
        .toVertxFuture()

    override fun removeBillOfMaterialLine(
        bomId: String,
        bomLineId: String,
        actorSubject: String,
        organizationId: String
    ): Future<Void> = repository.removeBillOfMaterialLine(bomId, bomLineId, actorSubject, organizationId)
        .mapBomWriteFailures()
        .toVertxVoidFuture()

    override fun activateBillOfMaterial(
        bomId: String,
        idempotencyKey: String?,
        actorSubject: String,
        organizationId: String
    ): Future<JsonObject> = repository.activateBillOfMaterial(bomId, idempotencyKey, actorSubject, organizationId)
        .mapBomWriteFailures()
        .toVertxFuture()

    override fun deprecateBillOfMaterial(
        bomId: String,
        idempotencyKey: String?,
        actorSubject: String,
        organizationId: String
    ): Future<JsonObject> = repository.deprecateBillOfMaterial(bomId, idempotencyKey, actorSubject, organizationId)
        .mapBomWriteFailures()
        .toVertxFuture()

    private fun Single<JsonObject>.mapBomFailures(): Single<JsonObject> =
        onErrorResumeNext { error -> Single.error<JsonObject>(error.toBomServiceFailure()) }

    private fun <T : Any> Single<T>.mapBomWriteFailures(): Single<T> =
        onErrorResumeNext { error -> Single.error<T>(error.toBomWriteServiceFailure()) }

    private fun Throwable.toBomServiceFailure(): Throwable = when (this) {
        is ManufacturingBomNotFound -> ServiceException(404, ErrorCodes.RESOURCE_NOT_FOUND)
        is ManufacturingBomValidation -> ServiceException(400, message)
        else -> this
    }

    private fun Throwable.toBomWriteServiceFailure(): Throwable = when (this) {
        is ManufacturingBomNotFound -> ServiceException(404, message)
        is ManufacturingBomValidation -> ServiceException(400, message)
        is ManufacturingBomConflict -> ServiceException(409, message)
        else -> this
    }
}
