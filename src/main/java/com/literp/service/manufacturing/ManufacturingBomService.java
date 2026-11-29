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

    static ManufacturingBomService createProxy(Vertx vertx) {
        return new ManufacturingBomServiceVertxEBProxy(vertx, ADDRESS);
    }

    static void register(Vertx vertx, ManufacturingBomService service) {
        new ServiceBinder(vertx).setAddress(ADDRESS).register(ManufacturingBomService.class, service);
    }
}
