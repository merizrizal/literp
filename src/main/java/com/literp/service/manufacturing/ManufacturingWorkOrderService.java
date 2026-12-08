package com.literp.service.manufacturing;

import io.vertx.codegen.annotations.ProxyGen;
import io.vertx.codegen.annotations.VertxGen;
import io.vertx.core.Future;
import io.vertx.core.Vertx;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import io.vertx.serviceproxy.ServiceBinder;

/**
 * Work-order and production-run service. The four reads are implemented in Task 05.5 Chunk 3,
 * planWorkOrder in Chunk 4, startWorkOrder and cancelWorkOrder in Chunk 5, and startProductionRun in Chunk 6.
 * The two remaining command methods (completeWorkOrder and completeProductionRun) are explicit failures until
 * their chunks implement them; they never return a success-shaped result. Every method receives the trusted
 * location grant as a JsonArray.
 */
@ProxyGen
@VertxGen
public interface ManufacturingWorkOrderService {
    String ADDRESS = "service.manufacturing.work-order";

    Future<JsonObject> listWorkOrders(
        int page,
        int size,
        String sort,
        String locationId,
        String productId,
        String status,
        JsonArray authorizedLocationIds
    );

    Future<JsonObject> planWorkOrder(
        JsonObject payload,
        String idempotencyKey,
        String actorSubject,
        String actorIssuer,
        String organizationId,
        JsonArray authorizedLocationIds
    );

    Future<JsonObject> getWorkOrder(String workOrderId, JsonArray authorizedLocationIds);

    Future<JsonObject> startWorkOrder(
        String workOrderId,
        String idempotencyKey,
        String actorSubject,
        String actorIssuer,
        String organizationId,
        JsonArray authorizedLocationIds
    );

    Future<JsonObject> completeWorkOrder(
        String workOrderId,
        String idempotencyKey,
        String actorSubject,
        String organizationId,
        JsonArray authorizedLocationIds
    );

    Future<JsonObject> cancelWorkOrder(
        String workOrderId,
        JsonObject payload,
        String idempotencyKey,
        String actorSubject,
        String actorIssuer,
        String organizationId,
        JsonArray authorizedLocationIds
    );

    Future<JsonObject> listProductionRuns(
        String workOrderId,
        int page,
        int size,
        String sort,
        String status,
        JsonArray authorizedLocationIds
    );

    Future<JsonObject> getProductionRun(String workOrderId, String runId, JsonArray authorizedLocationIds);

    Future<JsonObject> startProductionRun(
        String workOrderId,
        String idempotencyKey,
        String actorSubject,
        String actorIssuer,
        String organizationId,
        JsonArray authorizedLocationIds
    );

    Future<JsonObject> completeProductionRun(
        String workOrderId,
        String runId,
        JsonObject payload,
        String idempotencyKey,
        String actorSubject,
        String organizationId,
        JsonArray authorizedLocationIds
    );

    static ManufacturingWorkOrderService createProxy(Vertx vertx) {
        return new ManufacturingWorkOrderServiceVertxEBProxy(vertx, ADDRESS);
    }

    static void register(Vertx vertx, ManufacturingWorkOrderService service) {
        new ServiceBinder(vertx).setAddress(ADDRESS).register(ManufacturingWorkOrderService.class, service);
    }
}
