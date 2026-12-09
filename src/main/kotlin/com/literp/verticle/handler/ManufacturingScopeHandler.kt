package com.literp.verticle.handler

import com.literp.security.AuthorizationDecision
import com.literp.security.ResourceScopeRequirement
import io.vertx.core.Handler
import io.vertx.core.json.JsonObject
import io.vertx.openapi.validation.ValidatedRequest
import io.vertx.rxjava3.ext.web.RoutingContext
import io.vertx.rxjava3.ext.web.openapi.router.RouterBuilder

const val MANUFACTURING_AUTHORIZED_LOCATION_IDS_CONTEXT_KEY = "literp.manufacturing.authorizedLocationIds"

const val PLAN_WORK_ORDER_OPERATION_ID = "planWorkOrder"

// Operations whose handler reads the trusted grant set from the routing context.
private val MANUFACTURING_GRANT_CONTEXT_OPERATION_IDS = setOf(
    "listWorkOrders",
    "getWorkOrder",
    "listProductionRuns",
    "getProductionRun",
    PLAN_WORK_ORDER_OPERATION_ID,
    "startWorkOrder",
    "cancelWorkOrder",
    "startProductionRun",
    "completeWorkOrder",
    "completeProductionRun"
)

/**
 * Manufacturing scope gate for Task 05.5 Chunk 7.
 *
 * It refuses an empty location grant set and, for the work-order list, a `locationId` filter outside
 * the grant set. For planWorkOrder it reads the body `locationId` and refuses a location outside the
 * grant set (the repository checks it again). For the four reads and the implemented commands it stores the
 * trusted grant set in the routing context for the proxy call. Resource predicates are enforced in repository
 * SQL, not here. The two completion writes are in the allowlist, so their grant set reaches the repository.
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
            ResourceScopeRequirement.AUTHORIZED_LOCATION ->
                if (resourceDecision.operationId == PLAN_WORK_ORDER_OPERATION_ID) {
                    authorizePlanLocation(context, resourceDecision.operationId, principal.locationIds)
                } else {
                    authorizeGrantPresence(context, resourceDecision.operationId, principal.locationIds)
                }
            ResourceScopeRequirement.MANUFACTURING_WORK_ORDER_LOCATION,
            ResourceScopeRequirement.MANUFACTURING_PRODUCTION_RUN_LOCATION ->
                authorizeGrantPresence(context, resourceDecision.operationId, principal.locationIds)
            ResourceScopeRequirement.AUTHORIZED_LOCATION_SET ->
                authorizeWorkOrderList(context, resourceDecision.operationId, principal.locationIds)
            else -> respondForbidden(context)
        }
    }

    private fun authorizeGrantPresence(context: RoutingContext, operationId: String, authorizedLocationIds: Set<String>) {
        if (authorizedLocationIds.isEmpty()) {
            respondForbidden(context)
            return
        }

        continueWithGrants(context, operationId, authorizedLocationIds)
    }

    private fun authorizeWorkOrderList(context: RoutingContext, operationId: String, authorizedLocationIds: Set<String>) {
        if (authorizedLocationIds.isEmpty()) {
            respondForbidden(context)
            return
        }

        val requestedLocationId = context.queryParam("locationId").firstOrNull()?.trim()?.takeIf { it.isNotEmpty() }
        if (requestedLocationId != null && requestedLocationId !in authorizedLocationIds) {
            respondForbidden(context)
            return
        }

        continueWithGrants(context, operationId, authorizedLocationIds)
    }

    private fun authorizePlanLocation(context: RoutingContext, operationId: String, authorizedLocationIds: Set<String>) {
        if (authorizedLocationIds.isEmpty()) {
            respondForbidden(context)
            return
        }

        val locationId = (requestBody(context)?.getValue("locationId") as? String)
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
        if (locationId == null) {
            putErrorResponse(context, 400, "locationId is required")
            return
        }
        if (locationId !in authorizedLocationIds) {
            respondForbidden(context)
            return
        }

        continueWithGrants(context, operationId, authorizedLocationIds)
    }

    private fun requestBody(context: RoutingContext): JsonObject? {
        val validatedRequest = context.get<ValidatedRequest>(RouterBuilder.KEY_META_DATA_VALIDATED_REQUEST)
        return validatedRequest?.body?.jsonObject
            ?: runCatching { context.body().asJsonObject() }.getOrNull()
    }

    private fun continueWithGrants(context: RoutingContext, operationId: String, authorizedLocationIds: Set<String>) {
        if (operationId in MANUFACTURING_GRANT_CONTEXT_OPERATION_IDS) {
            context.put(MANUFACTURING_AUTHORIZED_LOCATION_IDS_CONTEXT_KEY, authorizedLocationIds.toSet())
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
