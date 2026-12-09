package com.literp.verticle

import com.literp.common.ErrorCodes
import com.literp.observability.HttpMetrics
import com.literp.repository.LocationRepository
import com.literp.repository.ManufacturingBomRepository
import com.literp.repository.ProductRepository
import com.literp.repository.ProductVariantRepository
import com.literp.repository.UnitOfMeasureRepository
import com.literp.service.master.impl.LocationServiceImpl
import com.literp.service.master.impl.ProductServiceImpl
import com.literp.service.master.impl.ProductVariantServiceImpl
import com.literp.service.master.impl.UnitOfMeasureServiceImpl
import com.literp.test.HttpResult
import com.literp.test.HttpTestSupport
import com.literp.test.ManufacturingWorkOrderReadFixtures
import com.literp.test.SecurityTestFixture
import com.literp.test.TestDatabase
import com.literp.verticle.handler.LocationHandler
import com.literp.verticle.handler.OpenApiBearerAuthenticationHandler
import com.literp.verticle.handler.ProductHandler
import com.literp.verticle.handler.UnitOfMeasureHandler
import io.vertx.core.Vertx
import io.vertx.core.json.JsonObject
import io.vertx.ext.web.handler.HttpException
import io.vertx.rxjava3.core.http.HttpServer
import io.vertx.rxjava3.ext.web.Router
import io.vertx.rxjava3.ext.web.openapi.router.RouterBuilder
import io.vertx.rxjava3.openapi.contract.OpenAPIContract
import io.vertx.rxjava3.sqlclient.Pool
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.BeforeAll
import kotlin.test.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import java.util.UUID
import io.vertx.rxjava3.core.Vertx as RxVertx

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class MasterDataHttpIntegrationTest {
    private lateinit var coreVertx: Vertx
    private lateinit var rxVertx: RxVertx
    private lateinit var pool: Pool
    private lateinit var server: HttpServer
    private lateinit var baseUrl: String
    private lateinit var http: HttpTestSupport
    private lateinit var healthHttp: HttpTestSupport
    private lateinit var securityFixture: SecurityTestFixture

    @BeforeAll
    fun setUp() {
        coreVertx = Vertx.vertx()
        rxVertx = RxVertx.newInstance(coreVertx)
        pool = TestDatabase.createPool(rxVertx)
        TestDatabase.assumeAvailable(pool)
        securityFixture = SecurityTestFixture(coreVertx)

        server = rxVertx.createHttpServer()
            .requestHandler(createRouter())
            .rxListen(0, "127.0.0.1")
            .blockingGet()
        val rootUrl = "http://127.0.0.1:${server.actualPort()}"
        baseUrl = "$rootUrl/api/v1"
        http = HttpTestSupport(baseUrl)
        healthHttp = HttpTestSupport(rootUrl)
    }

    @AfterAll
    fun tearDown() {
        if (::server.isInitialized) {
            server.rxClose().blockingAwait()
        }
        if (::pool.isInitialized) {
            pool.rxClose().blockingAwait()
        }
        if (::securityFixture.isInitialized) {
            securityFixture.close()
        }
        if (::coreVertx.isInitialized) {
            coreVertx.close().toCompletionStage().toCompletableFuture().get()
        }
    }

    @Test
    fun masterDataEndpointsCoverHappyPaths() {
        val suffix = suffix()

        val requestId = "REQ-$suffix"
        val uomResponse = expect(
            "POST",
            "/uom",
            201,
            JsonObject()
                .put("code", "H$suffix")
                .put("name", "HTTP UOM $suffix")
                .put("baseUnit", "unit"),
            headers = mapOf("X-Request-ID" to requestId)
        )
        check(uomResponse.header("X-Request-ID") == requestId)
        val uom = uomResponse.json!!.getJsonObject("data")
        val uomId = uom.getString("uomId")
        expect("GET", "/uom?page=0&size=10&sort=code,asc", 200)
        expect("GET", "/uom/$uomId", 200)
        expect("PUT", "/uom/$uomId", 200, JsonObject().put("name", "HTTP UOM Updated $suffix").put("baseUnit", "unit"))
        expect("DELETE", "/uom/$uomId", 204)

        val product = expect(
            "POST",
            "/products",
            201,
            JsonObject()
                .put("sku", "HP-$suffix")
                .put("name", "HTTP Product $suffix")
                .put("productType", "STOCK")
                .put("baseUom", TestDatabase.SEED_UOM_UNIT)
                .put("metadata", JsonObject().put("testRun", suffix))
        ).json!!.getJsonObject("data")
        val productId = product.getString("productId")
        expect("GET", "/products?page=0&size=10&sort=sku,asc&sku=HP-$suffix&productType=STOCK&activeOnly=true", 200)
        expect("GET", "/products/$productId?includeVariants=true", 200)
        expect(
            "PUT",
            "/products/$productId",
            200,
            JsonObject()
                .put("name", "HTTP Product Updated $suffix")
                .put("productType", "STOCK")
                .put("active", true)
                .put("metadata", JsonObject().put("updated", true))
        )

        val variant = expect(
            "POST",
            "/products/$productId/variants",
            201,
            JsonObject()
                .put("sku", "HV-$suffix")
                .put("name", "HTTP Variant $suffix")
                .put("attributes", JsonObject().put("testRun", suffix))
        ).json!!.getJsonObject("data")
        val variantId = variant.getString("variantId")
        expect("GET", "/products/$productId/variants?page=0&size=10&sort=sku,asc&activeOnly=true", 200)
        expect("GET", "/products/$productId/variants/$variantId", 200)
        expect(
            "PUT",
            "/products/$productId/variants/$variantId",
            200,
            JsonObject()
                .put("name", "HTTP Variant Updated $suffix")
                .put("active", true)
                .put("attributes", JsonObject().put("updated", true))
        )
        expect("DELETE", "/products/$productId/variants/$variantId", 204)
        expect("DELETE", "/products/$productId", 204)

        val location = expect(
            "POST",
            "/locations",
            201,
            JsonObject()
                .put("code", "HL-$suffix")
                .put("name", "HTTP Location $suffix")
                .put("locationType", "WAREHOUSE")
                .put("isActive", false)
                .put("address", JsonObject().put("testRun", suffix))
        ).json!!.getJsonObject("data")
        val locationId = location.getString("locationId")
        val locationCode = location.getString("code")
        expect("GET", "/locations?page=0&size=10&sort=code,asc&code=$locationCode&activeOnly=false", 200)
        expect("GET", "/locations/$locationId", 200)
        expect("GET", "/locations/by-code/$locationCode", 200)
        expect(
            "PUT",
            "/locations/$locationId",
            200,
            JsonObject()
                .put("name", "HTTP Location Updated $suffix")
                .put("locationType", "WAREHOUSE")
                .put("isActive", true)
                .put("address", JsonObject().put("updated", true))
        )
        expect("DELETE", "/locations/$locationId", 204)
    }

    @Test
    fun healthEndpointsCoverLivenessAndReadiness() {
        val liveResponse = healthHttp.request("GET", "/health/live")
        check(liveResponse.status == 200) { "Unexpected status for GET /health/live with body ${liveResponse.rawBody}" }
        val live = requireNotNull(liveResponse.json)
        check(live.getString("status") == "UP")
        check(!live.containsKey("database"))

        val readyResponse = healthHttp.request("GET", "/health/ready")
        check(readyResponse.status == 200) { "Unexpected status for GET /health/ready with body ${readyResponse.rawBody}" }
        val ready = requireNotNull(readyResponse.json)
        check(ready.getString("status") == "UP")
        check(ready.getString("database") == "UP")

        val dbResponse = healthHttp.request("GET", "/health/db")
        check(dbResponse.status == 200) { "Unexpected status for GET /health/db with body ${dbResponse.rawBody}" }
        val db = requireNotNull(dbResponse.json)
        check(db.getString("status") == "UP")
        check(db.getString("database") == "UP")
        check(ready.encode() == db.encode())
    }

    @Test
    fun productionRouterExposesUtilityAndFailureContracts() {
        val deploymentId = coreVertx.deployVerticle(HttpServerVerticle(rxVertx, securityFixture.securityHandler))
            .toCompletionStage()
            .toCompletableFuture()
            .get()

        try {
            val productionHttp = HttpTestSupport("http://127.0.0.1:8010")
            val requestId = "production-router-request"

            val indexResponse = productionHttp.request(
                "GET",
                "/",
                headers = mapOf("X-Request-ID" to requestId)
            )
            check(indexResponse.status == 200) {
                "Unexpected status for production GET / with body ${indexResponse.rawBody}"
            }
            check(indexResponse.header("X-Request-ID") == requestId)
            check(requireNotNull(indexResponse.json).getBoolean("success"))

            val unauthenticatedMetrics = productionHttp.request("GET", "/metrics")
            check(unauthenticatedMetrics.status == 401) {
                "Unexpected status for unauthenticated production GET /metrics with body ${unauthenticatedMetrics.rawBody}"
            }
            HttpTestSupport.assertErrorEnvelope(
                requireNotNull(unauthenticatedMetrics.json),
                401,
                ErrorCodes.UNAUTHENTICATED
            )
            check(unauthenticatedMetrics.header("WWW-Authenticate") == "Bearer")

            val metricsResponse = productionHttp.request(
                "GET",
                "/metrics",
                headers = securityFixture.authorization()
            )
            check(metricsResponse.status == 200) {
                "Unexpected status for authenticated production GET /metrics with body ${metricsResponse.rawBody}"
            }
            check(requireNotNull(metricsResponse.json).containsKey("requestCount"))

            val liveResponse = productionHttp.request("GET", "/health/live")
            check(liveResponse.status == 200) {
                "Unexpected status for production GET /health/live with body ${liveResponse.rawBody}"
            }
            check(requireNotNull(liveResponse.json).getString("status") == "UP")

            val readyResponse = productionHttp.request(
                "GET",
                "/health/ready",
                headers = securityFixture.authorization()
            )
            check(readyResponse.status == 200) {
                "Unexpected status for authenticated production GET /health/ready with body ${readyResponse.rawBody}"
            }
            check(requireNotNull(readyResponse.json).getString("database") == "UP")

            val databaseResponse = productionHttp.request(
                "GET",
                "/health/db",
                headers = securityFixture.authorization()
            )
            check(databaseResponse.status == 200) {
                "Unexpected status for authenticated production GET /health/db with body ${databaseResponse.rawBody}"
            }
            check(requireNotNull(databaseResponse.json).getString("database") == "UP")

            val protectedResponse = productionHttp.request(
                "GET",
                "/api/v1/uom?size=1",
                headers = securityFixture.authorization()
            )
            check(protectedResponse.status == 200) {
                "Unexpected status for authenticated production GET /api/v1/uom with body ${protectedResponse.rawBody}"
            }
            HttpTestSupport.assertListEnvelope(requireNotNull(protectedResponse.json))

            val insufficientCapability = productionHttp.request(
                "GET",
                "/api/v1/uom/${UUID.randomUUID()}",
                headers = securityFixture.authorization(capabilities = setOf("master-data.write"))
            )
            check(insufficientCapability.status == 403) {
                "Unexpected status for unauthorized production operation with body ${insufficientCapability.rawBody}"
            }
            HttpTestSupport.assertErrorEnvelope(
                requireNotNull(insufficientCapability.json),
                403,
                ErrorCodes.FORBIDDEN
            )

            val unauthenticatedFailure = productionHttp.request("GET", "/api/v1/does-not-exist")
            check(unauthenticatedFailure.status == 401) {
                "Unexpected status for unauthenticated production unmatched route with body ${unauthenticatedFailure.rawBody}"
            }
            HttpTestSupport.assertErrorEnvelope(
                requireNotNull(unauthenticatedFailure.json),
                401,
                ErrorCodes.UNAUTHENTICATED
            )

            val failureResponse = productionHttp.request(
                "GET",
                "/api/v1/does-not-exist",
                headers = securityFixture.authorization() + ("X-Request-ID" to requestId)
            )
            check(failureResponse.status == 404) {
                "Unexpected status for authenticated production unmatched route with body ${failureResponse.rawBody}"
            }
            val failureJson = requireNotNull(failureResponse.json)
            HttpTestSupport.assertErrorEnvelope(failureJson, 404)
            check(failureResponse.header("X-Request-ID") == requestId)
        } finally {
            coreVertx.undeploy(deploymentId)
                .toCompletionStage()
                .toCompletableFuture()
                .get()
        }
    }

    @Test
    fun metricsEndpointTracksRequestsAndErrors() {
        val before = metricsSnapshot()

        healthHttp.request("GET", "/health/live")
        val afterLive = metricsSnapshot()
        check(afterLive.longValue("requestCount") == before.longValue("requestCount") + 2L) {
            "Expected requestCount to increase by 2 after /health/live and /metrics"
        }
        check(afterLive.longValue("errorCount") == before.longValue("errorCount")) {
            "Expected errorCount to remain unchanged after /health/live"
        }
        check(afterLive.longValue("databaseFailureCount") == before.longValue("databaseFailureCount")) {
            "Expected databaseFailureCount to remain unchanged after /health/live"
        }

        val missingId = UUID.randomUUID().toString()
        val errorResponse = healthHttp.request(
            "GET",
            "/api/v1/uom/$missingId",
            headers = securityFixture.authorization()
        )
        check(errorResponse.status == 404) { "Unexpected status for GET /api/v1/uom/$missingId with body ${errorResponse.rawBody}" }
        val afterError = metricsSnapshot()
        check(afterError.longValue("requestCount") == afterLive.longValue("requestCount") + 2L) {
            "Expected requestCount to increase by 2 after 404 request and /metrics"
        }
        check(afterError.longValue("errorCount") == afterLive.longValue("errorCount") + 1L) {
            "Expected errorCount to increase by 1 after 404 request"
        }
        check(afterError.longValue("databaseFailureCount") == afterLive.longValue("databaseFailureCount")) {
            "Expected databaseFailureCount to remain unchanged after 404 request"
        }
    }

    @Test
    fun masterDataEndpointsCoverErrorsAndListValidation() {
        val suffix = suffix()
        val missingId = UUID.randomUUID().toString()

        val notFoundResponse = expect("GET", "/uom/$missingId", 404)
        requireNotNull(notFoundResponse.header("X-Request-ID"))
        UUID.fromString(notFoundResponse.header("X-Request-ID"))
        expect("PUT", "/uom/$missingId", 404, JsonObject().put("name", "Missing UOM"))
        expect("DELETE", "/uom/$missingId", 404)

        val uomCode = "E$suffix"
        expect("POST", "/uom", 201, JsonObject().put("code", uomCode).put("name", "Error UOM $suffix"))
        expect("POST", "/uom", 409, JsonObject().put("code", uomCode).put("name", "Error UOM duplicate $suffix"))

        expect("GET", "/products/$missingId", 404)
        expect(
            "PUT",
            "/products/$missingId",
            404,
            JsonObject().put("name", "Missing Product").put("productType", "STOCK")
        )
        expect("DELETE", "/products/$missingId", 404)
        expect("GET", "/products/$missingId/variants", 404)
        expect(
            "POST",
            "/products/$missingId/variants",
            404,
            JsonObject().put("sku", "EV-$suffix").put("name", "Missing Product Variant")
        )
        expect("GET", "/products/$missingId/variants/$missingId", 404)
        expect(
            "PUT",
            "/products/$missingId/variants/$missingId",
            404,
            JsonObject().put("name", "Missing Variant")
        )
        expect("DELETE", "/products/$missingId/variants/$missingId", 404)

        expect("GET", "/locations/$missingId", 404)
        expect("GET", "/locations/by-code/MISSING-$suffix", 404)
        expect(
            "PUT",
            "/locations/$missingId",
            404,
            JsonObject().put("name", "Missing Location").put("locationType", "WAREHOUSE")
        )
        expect("DELETE", "/locations/$missingId", 404)

        expect("GET", "/uom?page=-1", 400)
        expect("GET", "/uom?size=0", 400)
        expect("GET", "/uom?size=101", 400)
        expect("GET", "/uom?sort=code", 400)
        expect("GET", "/uom?sort=unknown,asc", 400)
        expect("GET", "/uom?sort=code,sideways", 400)
        expect("GET", "/products?activeOnly=maybe", 400)
        expect("GET", "/products/$missingId?includeVariants=maybe", 400)
        expect("GET", "/locations?activeOnly=maybe", 400)

        val createdUom = expect("GET", "/uom?sort=code,asc&size=100", 200).json!!
            .getJsonArray("data")
            .filterIsInstance<JsonObject>()
            .first { it.getString("code") == uomCode }
        expect("DELETE", "/uom/${createdUom.getString("uomId")}", 204)
    }

    private fun metricsSnapshot(): JsonObject {
        val response = healthHttp.request("GET", "/metrics")
        check(response.status == 200) { "Unexpected status for GET /metrics with body ${response.rawBody}" }
        return requireNotNull(response.json)
    }

    private fun JsonObject.longValue(name: String): Long =
        requireNotNull(getNumber(name)) { "Expected $name" }.toLong()

    private fun createRouter(): Router {
        val uomRepository = UnitOfMeasureRepository(pool)
        val productRepository = ProductRepository(pool)
        val variantRepository = ProductVariantRepository(pool)
        val locationRepository = LocationRepository(pool)

        val uomHandler = UnitOfMeasureHandler(UnitOfMeasureServiceImpl(uomRepository))
        val productHandler = ProductHandler(ProductServiceImpl(productRepository), ProductVariantServiceImpl(variantRepository))
        val locationHandler = LocationHandler(LocationServiceImpl(locationRepository))

        val productContract = OpenAPIContract.rxFrom(rxVertx, "api_collections/open_api_spec/product-catalog.yaml").blockingGet()
        val locationContract = OpenAPIContract.rxFrom(rxVertx, "api_collections/open_api_spec/locations.yaml").blockingGet()
        val productRouterBuilder = RouterBuilder.create(rxVertx, productContract)
        val locationRouterBuilder = RouterBuilder.create(rxVertx, locationContract)
        val apiAuthenticationHandler = OpenApiBearerAuthenticationHandler(securityFixture.securityHandler).asRxHandler()
        productRouterBuilder.security("bearerAuth").httpHandler(apiAuthenticationHandler)
        locationRouterBuilder.security("bearerAuth").httpHandler(apiAuthenticationHandler)

        productRouterBuilder.getRoute("listUnitOfMeasures").addHandler(uomHandler::listUnitOfMeasures)
        productRouterBuilder.getRoute("createUnitOfMeasure").addHandler(uomHandler::createUnitOfMeasure)
        productRouterBuilder.getRoute("getUnitOfMeasure").addHandler(uomHandler::getUnitOfMeasure)
        productRouterBuilder.getRoute("updateUnitOfMeasure").addHandler(uomHandler::updateUnitOfMeasure)
        productRouterBuilder.getRoute("deleteUnitOfMeasure").addHandler(uomHandler::deleteUnitOfMeasure)

        productRouterBuilder.getRoute("listProducts").addHandler(productHandler::listProducts)
        productRouterBuilder.getRoute("createProduct").addHandler(productHandler::createProduct)
        productRouterBuilder.getRoute("getProduct").addHandler(productHandler::getProduct)
        productRouterBuilder.getRoute("updateProduct").addHandler(productHandler::updateProduct)
        productRouterBuilder.getRoute("deleteProduct").addHandler(productHandler::deleteProduct)
        productRouterBuilder.getRoute("listProductVariants").addHandler(productHandler::listProductVariants)
        productRouterBuilder.getRoute("createProductVariant").addHandler(productHandler::createProductVariant)
        productRouterBuilder.getRoute("getProductVariant").addHandler(productHandler::getProductVariant)
        productRouterBuilder.getRoute("updateProductVariant").addHandler(productHandler::updateProductVariant)
        productRouterBuilder.getRoute("deleteProductVariant").addHandler(productHandler::deleteProductVariant)

        locationRouterBuilder.getRoute("listLocations").addHandler(locationHandler::listLocations)
        locationRouterBuilder.getRoute("createLocation").addHandler(locationHandler::createLocation)
        locationRouterBuilder.getRoute("getLocation").addHandler(locationHandler::getLocation)
        locationRouterBuilder.getRoute("getLocationByCode").addHandler(locationHandler::getLocationByCode)
        locationRouterBuilder.getRoute("updateLocation").addHandler(locationHandler::updateLocation)
        locationRouterBuilder.getRoute("deleteLocation").addHandler(locationHandler::deleteLocation)

        return Router.router(rxVertx).apply {
            val metrics = HttpMetrics()

            route().handler { context ->
                val startedAt = System.nanoTime()
                context.response().endHandler {
                    try {
                        metrics.recordRequest(context.response().statusCode, System.nanoTime() - startedAt)
                    } catch (_: Throwable) {
                    }
                }
                context.next()
            }
            route().failureHandler { context ->
                val failure = context.failure()
                val statusCode = when {
                    failure is HttpException -> failure.statusCode
                    context.statusCode() > 0 -> context.statusCode()
                    else -> 500
                }
                context.response()
                    .setStatusCode(statusCode)
                    .putHeader("Content-Type", "application/json")
                    .end(
                        JsonObject()
                            .put("error", failure?.message ?: "Bad request")
                            .put("errorCode", ErrorCodes.fromStatus(statusCode))
                            .put("status", statusCode)
                            .put("errorId", UUID.randomUUID().toString())
                            .encode()
                    )
            }
            get("/metrics").handler { context ->
                context.response()
                    .setStatusCode(200)
                    .putHeader("Content-Type", "application/json")
                    .end(metrics.snapshot().encode())
            }
            get("/health/live").handler { context ->
                context.response()
                    .setStatusCode(200)
                    .putHeader("Content-Type", "application/json")
                    .end(JsonObject().put("status", "UP").encode())
            }
            get("/health/ready").handler { context ->
                pool.preparedQuery("SELECT 1")
                    .rxExecute()
                    .timeout(3, java.util.concurrent.TimeUnit.SECONDS)
                    .subscribe(
                        {
                            context.response()
                                .setStatusCode(200)
                                .putHeader("Content-Type", "application/json")
                                .end(
                                    JsonObject()
                                        .put("status", "UP")
                                        .put("database", "UP")
                                        .encode()
                                )
                        },
                        { error ->
                            metrics.recordDatabaseFailure()
                            val errorCode = if (error is java.util.concurrent.TimeoutException) {
                                ErrorCodes.DB_TIMEOUT
                            } else {
                                ErrorCodes.INTERNAL_ERROR
                            }
                            context.response()
                                .setStatusCode(503)
                                .putHeader("Content-Type", "application/json")
                                .end(
                                    JsonObject()
                                        .put("status", "DOWN")
                                        .put("database", "DOWN")
                                        .put("errorCode", errorCode)
                                        .put("error", error.message ?: "Database unavailable")
                                        .encode()
                                )
                        }
                    )
            }
            get("/health/db").handler { context ->
                pool.preparedQuery("SELECT 1")
                    .rxExecute()
                    .timeout(3, java.util.concurrent.TimeUnit.SECONDS)
                    .subscribe(
                        {
                            context.response()
                                .setStatusCode(200)
                                .putHeader("Content-Type", "application/json")
                                .end(
                                    JsonObject()
                                        .put("status", "UP")
                                        .put("database", "UP")
                                        .encode()
                                )
                        },
                        { error ->
                            metrics.recordDatabaseFailure()
                            val errorCode = if (error is java.util.concurrent.TimeoutException) {
                                ErrorCodes.DB_TIMEOUT
                            } else {
                                ErrorCodes.INTERNAL_ERROR
                            }
                            context.response()
                                .setStatusCode(503)
                                .putHeader("Content-Type", "application/json")
                                .end(
                                    JsonObject()
                                        .put("status", "DOWN")
                                        .put("database", "DOWN")
                                        .put("errorCode", errorCode)
                                        .put("error", error.message ?: "Database unavailable")
                                        .encode()
                                )
                        }
                    )
            }
            route("/api/v1/*").subRouter(productRouterBuilder.createRouter())
            route("/api/v1/*").subRouter(locationRouterBuilder.createRouter())
        }
    }

    @Test
    fun uomBaseUnitChangeReturns409WhileReferencedByBillOfMaterial() {
        val databaseName = ManufacturingWorkOrderReadFixtures.disposableDatabaseName()
        assumeTrue(
            databaseName != null,
            "W-9 HTTP fixture writes a bill of material; it runs only against a confirmed disposable database"
        )
        ManufacturingWorkOrderReadFixtures.assertCurrentDatabase(pool, requireNotNull(databaseName))
        val suffix = suffix()
        val uomId = UnitOfMeasureRepository(pool)
            .createUnitOfMeasure("R$suffix", "HTTP Referenced $suffix", null)
            .blockingGet()
            .getString("uomId")
        val productId = ProductRepository(pool)
            .createProduct("HR-$suffix", "HTTP Referenced Product $suffix", "STOCK", uomId, true, JsonObject())
            .blockingGet()
            .getString("productId")
        ManufacturingBomRepository(pool)
            .createBillOfMaterial(productId, 1, "http-w9-key-$suffix", "http-w9-actor-$suffix", "http-w9-org-$suffix")
            .blockingGet()

        expect("PUT", "/uom/$uomId", 409, JsonObject().put("name", "HTTP Referenced $suffix").put("baseUnit", "KG"))
        val current = expect("GET", "/uom/$uomId", 200).json!!.getJsonObject("data")
        assertEquals(null, current.getString("baseUnit"))
    }

    private fun expect(
        method: String,
        path: String,
        status: Int,
        body: JsonObject? = null,
        headers: Map<String, String> = emptyMap()
    ): HttpResult {
        val effectiveHeaders = if ("Authorization" !in headers) {
            headers + securityFixture.authorization()
        } else {
            headers
        }
        return http.expect(method, path, status, body, effectiveHeaders)
    }

    private fun suffix(): String = UUID.randomUUID().toString().replace("-", "").take(8).uppercase()
}
