package com.literp.service.manufacturing.impl

import com.literp.common.ErrorCodes
import com.literp.repository.ManufacturingBomNotFound
import com.literp.repository.ManufacturingBomRepository
import com.literp.repository.ManufacturingBomValidation
import com.literp.service.manufacturing.ManufacturingBomService
import com.literp.service.toVertxFuture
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

    private fun Single<JsonObject>.mapBomFailures(): Single<JsonObject> =
        onErrorResumeNext { error -> Single.error<JsonObject>(error.toBomServiceFailure()) }

    private fun Throwable.toBomServiceFailure(): Throwable = when (this) {
        is ManufacturingBomNotFound -> ServiceException(404, ErrorCodes.RESOURCE_NOT_FOUND)
        is ManufacturingBomValidation -> ServiceException(400, message)
        else -> this
    }
}
