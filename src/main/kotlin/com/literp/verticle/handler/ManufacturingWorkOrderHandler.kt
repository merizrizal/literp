package com.literp.verticle.handler

import com.literp.security.AuthenticatedPrincipal
import io.vertx.rxjava3.ext.web.RoutingContext

/**
 * Task 05.5 Chunk 1 placeholders. Every operation returns 501 NOT_IMPLEMENTED only after the
 * authentication, capability, eligibility, and grant-presence checks that run before this handler.
 * No service, repository, or database call is made, and no success-shaped response is returned.
 * No path, body, or principal value is echoed into the response.
 */
class ManufacturingWorkOrderHandler : BaseHandler(ManufacturingWorkOrderHandler::class.java) {

    fun listWorkOrders(context: RoutingContext) = respondNotImplemented(context)

    fun planWorkOrder(context: RoutingContext) = respondNotImplemented(context)

    fun getWorkOrder(context: RoutingContext) = respondNotImplemented(context)

    fun startWorkOrder(context: RoutingContext) = respondNotImplemented(context)

    fun completeWorkOrder(context: RoutingContext) = respondNotImplemented(context)

    fun cancelWorkOrder(context: RoutingContext) = respondNotImplemented(context)

    fun listProductionRuns(context: RoutingContext) = respondNotImplemented(context)

    fun getProductionRun(context: RoutingContext) = respondNotImplemented(context)

    fun startProductionRun(context: RoutingContext) = respondNotImplemented(context)

    fun completeProductionRun(context: RoutingContext) = respondNotImplemented(context)

    private fun respondNotImplemented(context: RoutingContext) {
        authenticatedPrincipal(context) ?: return
        putErrorResponse(
            context = context,
            statusCode = 501,
            message = "Manufacturing work-order operation is not implemented",
            errorCode = NOT_IMPLEMENTED_ERROR_CODE
        )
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
        const val NOT_IMPLEMENTED_ERROR_CODE = "NOT_IMPLEMENTED"
    }
}
