package com.literp.contract

import io.vertx.core.json.JsonObject
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ManufacturingBomContractTest {
    @Test
    fun manufacturingBomBrunoInventoryMatchesNineOperations() {
        val expectedFiles = BRUNO_REQUESTS.map { it.fileName }.sorted()
        val actualFiles = Files.newDirectoryStream(COLLECTION_DIRECTORY, "Bom-*.bru").use { files ->
            files.map { it.fileName.toString() }.sorted()
        }

        assertEquals(expectedFiles, actualFiles, "BOM Bruno request inventory must match the contract")
        assertEquals(9, actualFiles.size, "Every BOM operation must have one Bruno request")
    }

    @Test
    fun everyBomBrunoRequestIsAnInheritedAuthPlaceholder() {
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
            val implementedPhrase = IMPLEMENTED_OPERATION_PHRASES[request.operationId]
            if (implementedPhrase != null) {
                assertTrue(
                    document.contains(implementedPhrase),
                    "${request.fileName} must document the implemented behavior"
                )
                assertFalse(
                    document.contains("501 NOT_IMPLEMENTED"),
                    "${request.fileName} must not advertise a placeholder after implementation"
                )
            } else {
                assertTrue(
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
    fun openApiJsonTwinPublishesExactlyTheNineBomOperations() {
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
        assertEquals(9, published.size, "JSON twin must publish nine BOM operations")

        BRUNO_REQUESTS.forEach { request ->
            val operation = requireNotNull(published["${request.method} ${request.contractPath}"])
            assertEquals(request.operationId, operation.getString("operationId"))
            val responses = operation.getJsonObject("responses")
            if (request.operationId in IMPLEMENTED_OPERATION_PHRASES) {
                val successCode = IMPLEMENTED_SUCCESS_CODES.getValue(request.operationId)
                assertTrue(responses.containsKey(successCode), "${request.operationId} must document its $successCode response")
                assertFalse(responses.containsKey("501"), "${request.operationId} must not document a placeholder")
            } else {
                assertTrue(
                    responses.containsKey("501"),
                    "${request.operationId} must document 501 NOT_IMPLEMENTED"
                )
            }
            assertFalse(responses.containsKey("501"), "${request.operationId} must not document 501 NOT_IMPLEMENTED")
            REQUIRED_ERROR_RESPONSES[request.operationId]?.forEach { code ->
                assertTrue(responses.containsKey(code), "${request.operationId} must document $code")
            }
        }
    }

    private data class BrunoRequest(
        val fileName: String,
        val operationId: String,
        val method: String,
        val brunoPath: String,
        val contractPath: String
    )

    private companion object {
        val COLLECTION_DIRECTORY: Path = Path.of("api_collections/Literp")
        val JSON_SPEC: Path = Path.of("api_collections/open_api_spec/manufacturing-bom.json")
        val HTTP_METHODS = setOf("get", "post", "put", "patch", "delete")
        val IMPLEMENTED_OPERATION_PHRASES = mapOf(
            "listBillsOfMaterial" to "Implemented read-only operation",
            "getBillOfMaterial" to "Implemented read-only operation",
            "createBillOfMaterial" to "Implemented draft write",
            "updateBillOfMaterial" to "Implemented draft write",
            "addBillOfMaterialLine" to "Implemented draft write",
            "updateBillOfMaterialLine" to "Implemented draft write",
            "removeBillOfMaterialLine" to "Implemented draft write",
            "activateBillOfMaterial" to "Implemented lifecycle write",
            "deprecateBillOfMaterial" to "Implemented lifecycle write"
        )
        val IMPLEMENTED_SUCCESS_CODES = mapOf(
            "listBillsOfMaterial" to "200",
            "getBillOfMaterial" to "200",
            "createBillOfMaterial" to "201",
            "updateBillOfMaterial" to "200",
            "addBillOfMaterialLine" to "201",
            "updateBillOfMaterialLine" to "200",
            "removeBillOfMaterialLine" to "204",
            "activateBillOfMaterial" to "200",
            "deprecateBillOfMaterial" to "200"
        )
        val REQUIRED_ERROR_RESPONSES = mapOf(
            "getBillOfMaterial" to listOf("400", "404"),
            "createBillOfMaterial" to listOf("400", "404", "409"),
            "updateBillOfMaterial" to listOf("400", "404", "409"),
            "addBillOfMaterialLine" to listOf("400", "404", "409"),
            "updateBillOfMaterialLine" to listOf("400", "404", "409"),
            "removeBillOfMaterialLine" to listOf("400", "404", "409"),
            "activateBillOfMaterial" to listOf("400", "404", "409"),
            "deprecateBillOfMaterial" to listOf("400", "404", "409")
        )

        val BRUNO_REQUESTS = listOf(
            BrunoRequest("Bom-Manufacturing-List.bru", "listBillsOfMaterial", "GET", "/api/v1/manufacturing/boms", "/api/v1/manufacturing/boms"),
            BrunoRequest("Bom-Get.bru", "getBillOfMaterial", "GET", "/api/v1/manufacturing/boms/{{bomId}}", "/api/v1/manufacturing/boms/{bomId}"),
            BrunoRequest("Bom-Create.bru", "createBillOfMaterial", "POST", "/api/v1/manufacturing/boms", "/api/v1/manufacturing/boms"),
            BrunoRequest("Bom-Update.bru", "updateBillOfMaterial", "PUT", "/api/v1/manufacturing/boms/{{bomId}}", "/api/v1/manufacturing/boms/{bomId}"),
            BrunoRequest("Bom-Activate.bru", "activateBillOfMaterial", "POST", "/api/v1/manufacturing/boms/{{bomId}}/activate", "/api/v1/manufacturing/boms/{bomId}/activate"),
            BrunoRequest("Bom-Deprecate.bru", "deprecateBillOfMaterial", "POST", "/api/v1/manufacturing/boms/{{bomId}}/deprecate", "/api/v1/manufacturing/boms/{bomId}/deprecate"),
            BrunoRequest("Bom-Add-Line.bru", "addBillOfMaterialLine", "POST", "/api/v1/manufacturing/boms/{{bomId}}/lines", "/api/v1/manufacturing/boms/{bomId}/lines"),
            BrunoRequest("Bom-Update-Line.bru", "updateBillOfMaterialLine", "PUT", "/api/v1/manufacturing/boms/{{bomId}}/lines/{{bomLineId}}", "/api/v1/manufacturing/boms/{bomId}/lines/{bomLineId}"),
            BrunoRequest("Bom-Remove-Line.bru", "removeBillOfMaterialLine", "DELETE", "/api/v1/manufacturing/boms/{{bomId}}/lines/{{bomLineId}}", "/api/v1/manufacturing/boms/{bomId}/lines/{bomLineId}")
        )
    }
}
