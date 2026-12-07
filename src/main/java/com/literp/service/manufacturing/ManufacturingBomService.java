package com.literp.service.manufacturing;

import io.vertx.codegen.annotations.ProxyGen;
import io.vertx.codegen.annotations.VertxGen;
import io.vertx.core.Future;
import io.vertx.core.Vertx;
import io.vertx.core.json.JsonObject;
import io.vertx.serviceproxy.ServiceBinder;

@ProxyGen
@VertxGen
public interface ManufacturingBomService {
    String ADDRESS = "service.manufacturing.bom";

    Future<JsonObject> listBillsOfMaterial(int page, int size, String sort, String productId, String status);

    Future<JsonObject> getBillOfMaterial(String bomId);

    Future<JsonObject> createBillOfMaterial(String productId, int bomVersion, String idempotencyKey, String actorSubject, String organizationId);

    Future<JsonObject> updateBillOfMaterial(String bomId, String productId, int bomVersion, String actorSubject, String organizationId);

    Future<JsonObject> addBillOfMaterialLine(String bomId, String componentProductId, String quantityPerUnit, String scrapPercentage, int sequence, String idempotencyKey, String actorSubject, String organizationId);

    Future<JsonObject> updateBillOfMaterialLine(String bomId, String bomLineId, String quantityPerUnit, String scrapPercentage, int sequence, String actorSubject, String organizationId);

    Future<Void> removeBillOfMaterialLine(String bomId, String bomLineId, String actorSubject, String organizationId);

    Future<JsonObject> activateBillOfMaterial(String bomId, String idempotencyKey, String actorSubject, String organizationId);

    Future<JsonObject> deprecateBillOfMaterial(String bomId, String idempotencyKey, String actorSubject, String organizationId);

    static ManufacturingBomService createProxy(Vertx vertx) {
        return new ManufacturingBomServiceVertxEBProxy(vertx, ADDRESS);
    }

    static void register(Vertx vertx, ManufacturingBomService service) {
        new ServiceBinder(vertx).setAddress(ADDRESS).register(ManufacturingBomService.class, service);
    }
}
