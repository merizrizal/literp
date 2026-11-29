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
            if (request.operationId in IMPLEMENTED_READ_OPERATIONS) {
                assertTrue(
                    document.contains("Implemented read-only operation"),
                    "${request.fileName} must document the implemented read behavior"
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
            if (request.operationId in IMPLEMENTED_READ_OPERATIONS) {
                assertTrue(responses.containsKey("200"), "${request.operationId} must document its 200 response")
                assertFalse(responses.containsKey("501"), "${request.operationId} must not document a placeholder")
            } else {
                assertTrue(
                    responses.containsKey("501"),
                    "${request.operationId} must document 501 NOT_IMPLEMENTED"
                )
            }
            if (request.operationId == "getBillOfMaterial") {
                assertTrue(responses.containsKey("400"), "getBillOfMaterial must document 400 for an invalid bomId")
                assertTrue(responses.containsKey("404"), "getBillOfMaterial must document 404 for a missing bill of material")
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
        val IMPLEMENTED_READ_OPERATIONS = setOf("listBillsOfMaterial", "getBillOfMaterial")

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
