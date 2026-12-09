package com.literp.contract

import io.vertx.core.json.JsonObject
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ManufacturingWorkOrderContractTest {
    @Test
    fun workOrderBrunoInventoryMatchesTenOperations() {
        val expectedFiles = BRUNO_REQUESTS.map { it.fileName }.sorted()
        val actualFiles = listOf("WorkOrder-*.bru", "ProductionRun-*.bru")
            .flatMap { glob ->
                Files.newDirectoryStream(COLLECTION_DIRECTORY, glob).use { files ->
                    files.map { it.fileName.toString() }
                }
            }
            .sorted()

        assertEquals(expectedFiles, actualFiles, "Work-order Bruno request inventory must match the contract")
        assertEquals(10, actualFiles.size, "Every work-order operation must have one Bruno request")
    }

    @Test
    fun everyWorkOrderBrunoRequestMatchesItsAvailability() {
        BRUNO_REQUESTS.forEach { request ->
            val document = Files.readString(COLLECTION_DIRECTORY.resolve(request.fileName))
            val operationIdCount = Regex(
                """(?m)^\s*operationId:\s*${Regex.escape(request.operationId)}\s*$"""
            ).findAll(document).count()

            assertEquals(1, operationIdCount, "Expected one operationId for ${request.fileName}")
            assertEquals(
                1,
                Regex("""(?m)^\s*auth: inherit\s*$""").findAll(document).count(),
                "${request.fileName} must inherit bearer authentication"
            )
            assertTrue(
                document.contains("${request.method.lowercase()} {"),
                "${request.fileName} must declare the ${request.method} method"
            )
            assertTrue(
                document.contains("url: http://{{host}}:{{port}}${request.brunoPath}"),
                "${request.fileName} must target ${request.brunoPath}"
            )
            assertTrue(
                document.contains("request: ${request.method} ${request.contractPath}"),
                "${request.fileName} must document its method and contract path"
            )
            when (request.availability) {
                Availability.READ -> {
                    assertTrue(document.contains("Implemented read"), "${request.fileName} must document the implemented read")
                    assertTrue(document.contains("200"), "${request.fileName} must document the 200 response")
                    assertFalse(document.contains("501 NOT_IMPLEMENTED"), "${request.fileName} must not document a placeholder")
                }
                Availability.COMMAND -> {
                    assertTrue(document.contains("Implemented command"), "${request.fileName} must document the implemented command")
                    assertTrue(document.contains(request.successCode), "${request.fileName} must document the ${request.successCode} response")
                    assertTrue(document.contains("Idempotency-Key"), "${request.fileName} must document the Idempotency-Key")
                    assertFalse(document.contains("501 NOT_IMPLEMENTED"), "${request.fileName} must not document a placeholder")
                }
                Availability.PLACEHOLDER -> assertTrue(
                    document.contains("501 NOT_IMPLEMENTED"),
                    "${request.fileName} must document placeholder availability"
                )
            }
            assertFalse(document.contains("Authorization:"), "${request.fileName} must not contain credentials")
            assertFalse(document.contains("accessToken"), "${request.fileName} must not contain token variables")
            assertFalse(document.contains("eyJ"), "${request.fileName} must not contain JWT-shaped credentials")
            assertFalse(
                document.contains("script:post-response"),
                "${request.fileName} must not treat a placeholder as successful data"
            )
        }
    }

    @Test
    fun openApiJsonTwinPublishesExactlyTheTenWorkOrderRoutesWithMatchingAvailability() {
        val paths = requireNotNull(JsonObject(Files.readString(JSON_SPEC)).getJsonObject("paths"))
        val published = mutableMapOf<String, JsonObject>()
        paths.fieldNames().forEach { path ->
            val pathItem = requireNotNull(paths.getJsonObject(path))
            pathItem.fieldNames()
                .filter { it in HTTP_METHODS }
                .forEach { method ->
                    published["${method.uppercase()} /api/v1$path"] = requireNotNull(pathItem.getJsonObject(method))
                }
        }

        val expectedRoutes = BRUNO_REQUESTS.associate { "${it.method} ${it.contractPath}" to it.operationId }
        assertEquals(expectedRoutes.keys, published.keys, "JSON twin must publish exactly the Bruno contract routes")
        assertEquals(10, published.size, "JSON twin must publish ten work-order operations")

        BRUNO_REQUESTS.forEach { request ->
            val operation = requireNotNull(published["${request.method} ${request.contractPath}"])
            assertEquals(request.operationId, operation.getString("operationId"))
            val responses = requireNotNull(operation.getJsonObject("responses"))
            when (request.availability) {
                Availability.READ -> {
                    assertTrue(responses.containsKey("200"), "${request.operationId} must document 200")
                    assertFalse(responses.containsKey("501"), "${request.operationId} must not document a placeholder 501")
                    assertEquals(
                        listOf("200"),
                        responses.fieldNames().filter { it.startsWith("2") },
                        "${request.operationId} must document only the 200 success response"
                    )
                    READ_RESPONSES.forEach { code ->
                        assertTrue(responses.containsKey(code), "${request.operationId} must document $code")
                    }
                    if (request.operationId in NOT_FOUND_READS) {
                        assertTrue(responses.containsKey("404"), "${request.operationId} must document 404 for out-of-scope resources")
                    }
                }
                Availability.COMMAND -> {
                    assertEquals(
                        listOf(request.successCode),
                        responses.fieldNames().filter { it.startsWith("2") },
                        "${request.operationId} must document only the ${request.successCode} success response"
                    )
                    assertFalse(responses.containsKey("501"), "${request.operationId} must not document a placeholder 501")
                    (listOf(request.successCode) + COMMAND_RESPONSES).forEach { code ->
                        assertTrue(responses.containsKey(code), "${request.operationId} must document $code")
                    }
                }
                Availability.PLACEHOLDER -> {
                    assertTrue(responses.containsKey("501"), "${request.operationId} must document 501 NOT_IMPLEMENTED")
                    assertEquals(
                        emptyList(),
                        responses.fieldNames().filter { it.startsWith("2") },
                        "${request.operationId} must document no 2xx response"
                    )
                    WRITE_RESPONSES.forEach { code ->
                        assertTrue(responses.containsKey(code), "${request.operationId} must document $code")
                    }
                }
            }
        }
    }

    /** READ: implemented read. COMMAND: implemented command with its success code. PLACEHOLDER: 501 only. */
    private enum class Availability { READ, COMMAND, PLACEHOLDER }

    private data class BrunoRequest(
        val fileName: String,
        val operationId: String,
        val method: String,
        val brunoPath: String,
        val contractPath: String,
        val availability: Availability,
        val successCode: String = "201"
    )

    private companion object {
        val COLLECTION_DIRECTORY: Path = Path.of("api_collections/Literp")
        val JSON_SPEC: Path = Path.of("api_collections/open_api_spec/manufacturing-work-orders.json")
        val HTTP_METHODS = setOf("get", "post", "put", "patch", "delete")
        val READ_RESPONSES = listOf("200", "400", "401", "403")
        val COMMAND_RESPONSES = listOf("400", "401", "403", "404", "409")
        val WRITE_RESPONSES = listOf("400", "401", "403", "501")
        val NOT_FOUND_READS = setOf("getWorkOrder", "listProductionRuns", "getProductionRun")

        private const val WORK_ORDERS = "/api/v1/manufacturing/work-orders"
        private const val WORK_ORDER = "$WORK_ORDERS/{workOrderId}"
        private const val RUN = "$WORK_ORDER/runs/{runId}"

        val BRUNO_REQUESTS = listOf(
            BrunoRequest("WorkOrder-List.bru", "listWorkOrders", "GET", WORK_ORDERS, WORK_ORDERS, Availability.READ),
            BrunoRequest("WorkOrder-Plan.bru", "planWorkOrder", "POST", WORK_ORDERS, WORK_ORDERS, Availability.COMMAND),
            BrunoRequest("WorkOrder-Get.bru", "getWorkOrder", "GET", WORK_ORDER.replace("{workOrderId}", "{{workOrderId}}"), WORK_ORDER, Availability.READ),
            BrunoRequest("WorkOrder-Start.bru", "startWorkOrder", "POST", "$WORK_ORDER/start".replace("{workOrderId}", "{{workOrderId}}"), "$WORK_ORDER/start", Availability.COMMAND, "200"),
            BrunoRequest("WorkOrder-Complete.bru", "completeWorkOrder", "POST", "$WORK_ORDER/complete".replace("{workOrderId}", "{{workOrderId}}"), "$WORK_ORDER/complete", Availability.COMMAND, "200"),
            BrunoRequest("WorkOrder-Cancel.bru", "cancelWorkOrder", "POST", "$WORK_ORDER/cancel".replace("{workOrderId}", "{{workOrderId}}"), "$WORK_ORDER/cancel", Availability.COMMAND, "200"),
            BrunoRequest("ProductionRun-List.bru", "listProductionRuns", "GET", "$WORK_ORDER/runs".replace("{workOrderId}", "{{workOrderId}}"), "$WORK_ORDER/runs", Availability.READ),
            BrunoRequest("ProductionRun-Get.bru", "getProductionRun", "GET", RUN.replace("{workOrderId}", "{{workOrderId}}").replace("{runId}", "{{runId}}"), RUN, Availability.READ),
            BrunoRequest("ProductionRun-Start.bru", "startProductionRun", "POST", "$WORK_ORDER/runs".replace("{workOrderId}", "{{workOrderId}}"), "$WORK_ORDER/runs", Availability.COMMAND),
            BrunoRequest("ProductionRun-Complete.bru", "completeProductionRun", "POST", "$RUN/complete".replace("{workOrderId}", "{{workOrderId}}").replace("{runId}", "{{runId}}"), "$RUN/complete", Availability.COMMAND, "200")
        )
    }
}
