package com.literp.security

import java.time.Instant
import java.util.concurrent.ExecutionException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs

class SecurityPolicyTest {
    private val principal = AuthenticatedPrincipal(
        subject = "subject-1",
        issuer = "https://issuer.example/realm/literp",
        organizationId = "organization-1",
        capabilities = setOf("master-data.read"),
        locationIds = setOf("9b122b54-41f9-4e7a-aef6-26b1f196fe94"),
        principalKind = PrincipalKind.HUMAN,
        operator = false,
        expiresAt = Instant.parse("2030-01-01T00:00:00Z")
    )

    @Test
    fun denyAllPolicyRejectsKnownAndUnknownOperations() {
        val policy = DenyAllSecurityPolicy()

        assertDenied(policy.require(principal, "listProducts"), "listProducts")
        assertDenied(policy.require(principal, "unregisteredOperation"), "unregisteredOperation")
    }

    @Test
    fun explicitPolicyCoversExactlyApprovedBusinessOperations() {
        val expected = mapOf(
            "listUnitOfMeasures" to ("master-data.read" to ResourceScopeRequirement.NONE),
            "createUnitOfMeasure" to ("master-data.write" to ResourceScopeRequirement.NONE),
            "getUnitOfMeasure" to ("master-data.read" to ResourceScopeRequirement.NONE),
            "updateUnitOfMeasure" to ("master-data.write" to ResourceScopeRequirement.NONE),
            "deleteUnitOfMeasure" to ("master-data.write" to ResourceScopeRequirement.NONE),
            "listProducts" to ("master-data.read" to ResourceScopeRequirement.NONE),
            "createProduct" to ("master-data.write" to ResourceScopeRequirement.NONE),
            "getProduct" to ("master-data.read" to ResourceScopeRequirement.NONE),
            "updateProduct" to ("master-data.write" to ResourceScopeRequirement.NONE),
            "deleteProduct" to ("master-data.write" to ResourceScopeRequirement.NONE),
            "listProductVariants" to ("master-data.read" to ResourceScopeRequirement.NONE),
            "createProductVariant" to ("master-data.write" to ResourceScopeRequirement.NONE),
            "getProductVariant" to ("master-data.read" to ResourceScopeRequirement.NONE),
            "updateProductVariant" to ("master-data.write" to ResourceScopeRequirement.NONE),
            "deleteProductVariant" to ("master-data.write" to ResourceScopeRequirement.NONE),
            "listLocations" to ("master-data.read" to ResourceScopeRequirement.NONE),
            "createLocation" to ("master-data.write" to ResourceScopeRequirement.NONE),
            "getLocation" to ("master-data.read" to ResourceScopeRequirement.NONE),
            "updateLocation" to ("master-data.write" to ResourceScopeRequirement.NONE),
            "deleteLocation" to ("master-data.write" to ResourceScopeRequirement.NONE),
            "getLocationByCode" to ("master-data.read" to ResourceScopeRequirement.NONE),
            "listSalesOrders" to ("order.read" to ResourceScopeRequirement.AUTHORIZED_LOCATION_SET),
            "createSalesOrderDraft" to ("order.write" to ResourceScopeRequirement.AUTHORIZED_LOCATION),
            "getSalesOrder" to ("order.read" to ResourceScopeRequirement.SALES_ORDER_LOCATION),
            "addSalesOrderLine" to ("order.write" to ResourceScopeRequirement.SALES_ORDER_LOCATION),
            "confirmSalesOrder" to ("order.confirm" to ResourceScopeRequirement.SALES_ORDER_LOCATION),
            "capturePayment" to ("payment.capture" to ResourceScopeRequirement.SALES_ORDER_LOCATION),
            "fulfillSalesOrder" to ("order.fulfill" to ResourceScopeRequirement.SALES_ORDER_LOCATION),
            "cancelSalesOrder" to ("order.cancel" to ResourceScopeRequirement.SALES_ORDER_LOCATION),
            "getCurrentStock" to ("inventory.read" to ResourceScopeRequirement.AUTHORIZED_LOCATION),
            "getAvailableStock" to ("inventory.read" to ResourceScopeRequirement.AUTHORIZED_LOCATION),
            "listPosTerminals" to ("pos.terminal.read" to ResourceScopeRequirement.POS_AUTHORIZED_LOCATION_SET),
            "createPosTerminal" to ("pos.terminal.write" to ResourceScopeRequirement.POS_AUTHORIZED_LOCATION),
            "getPosTerminal" to ("pos.terminal.read" to ResourceScopeRequirement.POS_TERMINAL_LOCATION),
            "updatePosTerminal" to ("pos.terminal.write" to ResourceScopeRequirement.POS_TERMINAL_LOCATION),
            "deactivatePosTerminal" to ("pos.terminal.write" to ResourceScopeRequirement.POS_TERMINAL_LOCATION),
            "openPosShift" to ("pos.shift.open" to ResourceScopeRequirement.POS_TERMINAL_LOCATION),
            "getCurrentPosShift" to ("pos.shift.read" to ResourceScopeRequirement.POS_TERMINAL_LOCATION),
            "closePosShift" to ("pos.shift.close" to ResourceScopeRequirement.POS_SHIFT_TERMINAL_LOCATION),
            "getPosReceiptByNumber" to ("pos.receipt.read" to ResourceScopeRequirement.POS_RECEIPT_ORDER_LOCATION),
            "listPosReceiptsBySalesOrder" to ("pos.receipt.read" to ResourceScopeRequirement.POS_RECEIPT_ORDER_LOCATION),
            "generatePosReceipt" to ("pos.receipt.write" to ResourceScopeRequirement.POS_RECEIPT_ORDER_LOCATION),
            "createPosReceiptRefund" to ("pos.refund.create" to ResourceScopeRequirement.POS_RECEIPT_ORDER_LOCATION),
            "listBillsOfMaterial" to ("manufacturing.bom.read" to ResourceScopeRequirement.NONE),
            "createBillOfMaterial" to ("manufacturing.bom.write" to ResourceScopeRequirement.NONE),
            "getBillOfMaterial" to ("manufacturing.bom.read" to ResourceScopeRequirement.NONE),
            "updateBillOfMaterial" to ("manufacturing.bom.write" to ResourceScopeRequirement.NONE),
            "activateBillOfMaterial" to ("manufacturing.bom.write" to ResourceScopeRequirement.NONE),
            "deprecateBillOfMaterial" to ("manufacturing.bom.write" to ResourceScopeRequirement.NONE),
            "addBillOfMaterialLine" to ("manufacturing.bom.write" to ResourceScopeRequirement.NONE),
            "updateBillOfMaterialLine" to ("manufacturing.bom.write" to ResourceScopeRequirement.NONE),
            "removeBillOfMaterialLine" to ("manufacturing.bom.write" to ResourceScopeRequirement.NONE),
            "listWorkOrders" to ("manufacturing.work-order.read" to ResourceScopeRequirement.AUTHORIZED_LOCATION_SET),
            "planWorkOrder" to ("manufacturing.work-order.plan" to ResourceScopeRequirement.AUTHORIZED_LOCATION),
            "getWorkOrder" to ("manufacturing.work-order.read" to ResourceScopeRequirement.MANUFACTURING_WORK_ORDER_LOCATION),
            "startWorkOrder" to ("manufacturing.work-order.start" to ResourceScopeRequirement.MANUFACTURING_WORK_ORDER_LOCATION),
            "completeWorkOrder" to ("manufacturing.work-order.complete" to ResourceScopeRequirement.MANUFACTURING_WORK_ORDER_LOCATION),
            "cancelWorkOrder" to ("manufacturing.work-order.cancel" to ResourceScopeRequirement.MANUFACTURING_WORK_ORDER_LOCATION),
            "listProductionRuns" to ("manufacturing.production-run.read" to ResourceScopeRequirement.MANUFACTURING_WORK_ORDER_LOCATION),
            "getProductionRun" to ("manufacturing.production-run.read" to ResourceScopeRequirement.MANUFACTURING_PRODUCTION_RUN_LOCATION),
            "startProductionRun" to ("manufacturing.production-run.start" to ResourceScopeRequirement.MANUFACTURING_WORK_ORDER_LOCATION),
            "completeProductionRun" to ("manufacturing.production-run.complete" to ResourceScopeRequirement.MANUFACTURING_PRODUCTION_RUN_LOCATION)
        )

        assertEquals(62, expected.size)
        assertEquals(expected.keys, ExplicitSecurityPolicy.businessOperationIds)
        val humanOnlyOperations = setOf(
            "openPosShift",
            "closePosShift",
            "generatePosReceipt",
            "createPosReceiptRefund",
            "createBillOfMaterial",
            "updateBillOfMaterial",
            "activateBillOfMaterial",
            "deprecateBillOfMaterial",
            "addBillOfMaterialLine",
            "updateBillOfMaterialLine",
            "removeBillOfMaterialLine"
        )
        val operatorOnlyOperations = setOf("startProductionRun", "completeProductionRun")

        expected.forEach { (operationId, expectedRule) ->
            val decision = ExplicitSecurityPolicy("organization-1").require(
                principal.copy(
                    capabilities = setOf(expectedRule.first),
                    operator = operationId in operatorOnlyOperations
                ),
                operationId
            )
            val expectedEligibility = when (operationId) {
                in operatorOnlyOperations -> PrincipalEligibility.HUMAN_OPERATOR
                in humanOnlyOperations -> PrincipalEligibility.HUMAN
                else -> PrincipalEligibility.AUTHENTICATED
            }
            if (expectedRule.second == ResourceScopeRequirement.NONE) {
                val allowed = assertAllowed(decision, operationId)
                assertEquals(expectedRule.first, allowed.capability)
                assertEquals(expectedEligibility, allowed.principalEligibility)
            } else {
                val required = assertRequiresResourceScope(decision, operationId)
                assertEquals(expectedRule.first, required.capability)
                assertEquals(expectedRule.second, required.resourceScope)
                assertEquals(expectedEligibility, required.principalEligibility)
            }
        }
    }

    @Test
    fun humanOnlyPosOperationsRejectServicePrincipals() {
        val policy = ExplicitSecurityPolicy("organization-1")
        val servicePrincipal = principal.copy(
            capabilities = setOf(
                "pos.shift.open",
                "pos.shift.close",
                "pos.receipt.write",
                "pos.refund.create"
            ),
            principalKind = PrincipalKind.SERVICE,
            operator = false
        )

        assertDenied(
            policy.require(servicePrincipal, "openPosShift"),
            "openPosShift",
            AuthorizationDenyReason.PRINCIPAL_NOT_ELIGIBLE
        )
        assertDenied(
            policy.require(servicePrincipal, "closePosShift"),
            "closePosShift",
            AuthorizationDenyReason.PRINCIPAL_NOT_ELIGIBLE
        )
        assertDenied(
            policy.require(servicePrincipal, "generatePosReceipt"),
            "generatePosReceipt",
            AuthorizationDenyReason.PRINCIPAL_NOT_ELIGIBLE
        )
        assertDenied(
            policy.require(servicePrincipal, "createPosReceiptRefund"),
            "createPosReceiptRefund",
            AuthorizationDenyReason.PRINCIPAL_NOT_ELIGIBLE
        )
    }

    @Test
    fun humanOnlyBomWritesRejectServicePrincipalsAndReadsAllowServices() {
        val policy = ExplicitSecurityPolicy("organization-1")
        val servicePrincipal = principal.copy(
            capabilities = setOf("manufacturing.bom.write"),
            principalKind = PrincipalKind.SERVICE,
            operator = false
        )

        listOf(
            "createBillOfMaterial",
            "updateBillOfMaterial",
            "activateBillOfMaterial",
            "deprecateBillOfMaterial",
            "addBillOfMaterialLine",
            "updateBillOfMaterialLine",
            "removeBillOfMaterialLine"
        ).forEach { operationId ->
            assertDenied(
                policy.require(servicePrincipal, operationId),
                operationId,
                AuthorizationDenyReason.PRINCIPAL_NOT_ELIGIBLE
            )
        }

        val serviceReader = principal.copy(
            capabilities = setOf("manufacturing.bom.read"),
            principalKind = PrincipalKind.SERVICE,
            operator = false
        )
        listOf("listBillsOfMaterial", "getBillOfMaterial").forEach { operationId ->
            assertAllowed(policy.require(serviceReader, operationId), operationId)
        }
    }

    @Test
    fun operatorOnlyRunOperationsRejectServicePrincipalsAndNonOperatorHumans() {
        val policy = ExplicitSecurityPolicy("organization-1")
        val runCapabilities = setOf(
            "manufacturing.production-run.start",
            "manufacturing.production-run.complete"
        )
        val servicePrincipal = principal.copy(
            capabilities = runCapabilities,
            principalKind = PrincipalKind.SERVICE,
            operator = false
        )
        val nonOperatorHuman = principal.copy(
            capabilities = runCapabilities,
            principalKind = PrincipalKind.HUMAN,
            operator = false
        )

        listOf("startProductionRun", "completeProductionRun").forEach { operationId ->
            assertDenied(
                policy.require(servicePrincipal, operationId),
                operationId,
                AuthorizationDenyReason.PRINCIPAL_NOT_ELIGIBLE
            )
            assertDenied(
                policy.require(nonOperatorHuman, operationId),
                operationId,
                AuthorizationDenyReason.PRINCIPAL_NOT_ELIGIBLE
            )
            assertRequiresResourceScope(
                policy.require(nonOperatorHuman.copy(operator = true), operationId),
                operationId
            )
        }
    }

    @Test
    fun explicitPolicyRejectsUnknownOperationsAndAuthorizationMismatches() {
        val policy = ExplicitSecurityPolicy("organization-1")

        assertDenied(
            policy.require(principal, "unregisteredOperation"),
            "unregisteredOperation",
            AuthorizationDenyReason.NO_EXPLICIT_POLICY
        )
        assertDenied(
            policy.require(principal.copy(organizationId = "organization-2"), "listProducts"),
            "listProducts",
            AuthorizationDenyReason.WRONG_ORGANIZATION
        )
        assertDenied(
            policy.require(principal.copy(capabilities = emptySet()), "listProducts"),
            "listProducts",
            AuthorizationDenyReason.MISSING_CAPABILITY
        )
        assertDenied(
            policy.require(principal.copy(capabilities = setOf("*")), "listProducts"),
            "listProducts",
            AuthorizationDenyReason.MISSING_CAPABILITY
        )
    }

    @Test
    fun explicitPolicyDefinesPublicUtilityExceptions() {
        val policy = ExplicitSecurityPolicy("organization-1")
        val expectedUtilities = setOf(
            UtilityOperationIds.ROOT,
            UtilityOperationIds.HEALTH_LIVE,
            UtilityOperationIds.METRICS,
            UtilityOperationIds.HEALTH_READY,
            UtilityOperationIds.HEALTH_DB
        )

        assertEquals(expectedUtilities, ExplicitSecurityPolicy.utilityOperationIds)

        listOf(UtilityOperationIds.ROOT, UtilityOperationIds.HEALTH_LIVE).forEach { operationId ->
            val allowed = assertAllowed(
                policy.require(principal.copy(organizationId = "organization-2", capabilities = emptySet()), operationId),
                operationId
            )
            assertEquals(null, allowed.capability)
            assertEquals(PrincipalEligibility.PUBLIC, allowed.principalEligibility)
        }
    }

    @Test
    fun operationalUtilitiesRequireCapabilityAndOperatorOrServiceEligibility() {
        val policy = ExplicitSecurityPolicy("organization-1")
        val capability = setOf("operations.read")

        assertDenied(
            policy.require(principal.copy(capabilities = capability), UtilityOperationIds.METRICS),
            UtilityOperationIds.METRICS,
            AuthorizationDenyReason.PRINCIPAL_NOT_ELIGIBLE
        )
        assertAllowed(
            policy.require(principal.copy(capabilities = capability, operator = true), UtilityOperationIds.METRICS),
            UtilityOperationIds.METRICS
        )
        assertAllowed(
            policy.require(
                principal.copy(
                    capabilities = capability,
                    principalKind = PrincipalKind.SERVICE,
                    operator = false
                ),
                UtilityOperationIds.HEALTH_READY
            ),
            UtilityOperationIds.HEALTH_READY
        )
        assertDenied(
            policy.require(
                principal.copy(
                    capabilities = emptySet(),
                    principalKind = PrincipalKind.SERVICE
                ),
                UtilityOperationIds.HEALTH_DB
            ),
            UtilityOperationIds.HEALTH_DB,
            AuthorizationDenyReason.MISSING_CAPABILITY
        )
        assertDenied(
            policy.require(
                principal.copy(
                    organizationId = "organization-2",
                    capabilities = capability,
                    operator = true
                ),
                UtilityOperationIds.METRICS
            ),
            UtilityOperationIds.METRICS,
            AuthorizationDenyReason.WRONG_ORGANIZATION
        )
    }

    @Test
    fun denyAllCredentialVerifierNeverCreatesAPrincipal() {
        val failure = assertFailsWith<ExecutionException> {
            DenyAllCredentialVerifier()
                .verify("not-a-token")
                .toCompletionStage()
                .toCompletableFuture()
                .get()
        }

        val cause = assertIs<CredentialVerificationUnavailable>(failure.cause)
        assertEquals(CredentialFailureReason.VERIFICATION_UNAVAILABLE, cause.reason)
    }

    private fun assertAllowed(
        decision: AuthorizationDecision,
        operationId: String
    ): AuthorizationDecision.Allowed {
        val allowed = assertIs<AuthorizationDecision.Allowed>(decision)
        assertEquals(operationId, allowed.operationId)
        return allowed
    }

    private fun assertRequiresResourceScope(
        decision: AuthorizationDecision,
        operationId: String
    ): AuthorizationDecision.RequiresResourceScope {
        val required = assertIs<AuthorizationDecision.RequiresResourceScope>(decision)
        assertEquals(operationId, required.operationId)
        return required
    }

    private fun assertDenied(
        decision: AuthorizationDecision,
        operationId: String,
        reason: AuthorizationDenyReason = AuthorizationDenyReason.NO_EXPLICIT_POLICY
    ) {
        val denied = assertIs<AuthorizationDecision.Denied>(decision)
        assertEquals(operationId, denied.operationId)
        assertEquals(reason, denied.reason)
    }
}
