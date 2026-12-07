package com.literp.verticle.handler

import com.literp.security.AuthorizationDecision
import com.literp.security.ResourceScopeRequirement
import io.vertx.core.Handler
import io.vertx.rxjava3.ext.web.RoutingContext

/**
 * Manufacturing scope gate for Task 05.5 Chunk 1.
 *
 * It checks grant presence only: a principal with an empty location grant set is refused, and
 * every other request continues. Resource predicates (work-order location in SQL, the body
 * locationId check, and the run-to-parent pair) arrive with the implementing chunks. This class
 * performs no SQL and reads no request body.
 */
class ManufacturingScopeHandler : BaseHandler(ManufacturingScopeHandler::class.java) {

    fun authorize(operationId: String): Handler<RoutingContext> {
        require(operationId.isNotBlank()) { "Operation ID must not be blank" }
        return Handler { context -> authorize(context, operationId) }
    }

    fun authorize(context: RoutingContext) {
        val decision = context.get<AuthorizationDecision>(AUTHORIZATION_DECISION_CONTEXT_KEY)
        authorize(context, decision)
    }

    fun authorize(context: RoutingContext, operationId: String) {
        val decision = context.get<AuthorizationDecision>(AUTHORIZATION_DECISION_CONTEXT_KEY)
        if (decision == null || decision.operationId != operationId) {
            respondForbidden(context)
            return
        }
        authorize(context, decision)
    }

    private fun authorize(context: RoutingContext, decision: AuthorizationDecision?) {
        val principal = context.authenticatedPrincipal()
        if (principal == null) {
            respondUnauthenticated(context)
            return
        }

        val resourceDecision = decision as? AuthorizationDecision.RequiresResourceScope
        if (resourceDecision == null || resourceDecision.capability !in principal.capabilities) {
            respondForbidden(context)
            return
        }

        when (resourceDecision.resourceScope) {
            ResourceScopeRequirement.AUTHORIZED_LOCATION,
            ResourceScopeRequirement.AUTHORIZED_LOCATION_SET,
            ResourceScopeRequirement.MANUFACTURING_WORK_ORDER_LOCATION,
            ResourceScopeRequirement.MANUFACTURING_PRODUCTION_RUN_LOCATION ->
                authorizeGrantPresence(context, principal.locationIds)
            else -> respondForbidden(context)
        }
    }

    private fun authorizeGrantPresence(context: RoutingContext, authorizedLocationIds: Set<String>) {
        if (authorizedLocationIds.isEmpty()) {
            respondForbidden(context)
            return
        }

        context.next()
    }

    private fun respondUnauthenticated(context: RoutingContext) {
        context.response().putHeader("WWW-Authenticate", "Bearer")
        putErrorResponse(context, 401, "Authentication required", SecurityFailureCodes.UNAUTHENTICATED)
    }

    private fun respondForbidden(context: RoutingContext) {
        putErrorResponse(context, 403, "Forbidden", SecurityFailureCodes.FORBIDDEN)
    }
}
