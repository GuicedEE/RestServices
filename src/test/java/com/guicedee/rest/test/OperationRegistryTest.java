// SPDX-License-Identifier: Apache-2.0
package com.guicedee.rest.test;

import com.guicedee.client.IGuiceContext;
import com.guicedee.rest.pathing.OperationRegistry;
import io.vertx.core.Vertx;
import io.vertx.ext.web.Router;
import org.junit.jupiter.api.Test;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;

class OperationRegistryTest {
    @Test
    void mountsRestAlongsideOtherVertxRoutes() throws Exception {
        IGuiceContext.registerModule(OperationRegistryTest.class);
        var context = IGuiceContext.instance();
        try {
            context.inject();
            context.getLoadingFinished().toCompletionStage().toCompletableFuture().get(15, TimeUnit.SECONDS);
            var vertx = IGuiceContext.get(Vertx.class);
            var router = Router.router(vertx);
            router.get("/direct").handler(request -> request.response().end("Direct route works!"));
            IGuiceContext.get(OperationRegistry.class).builder(router);
            router.get("/after").handler(request -> request.response().end("After route works!"));

            var server = vertx.createHttpServer().requestHandler(router).listen(0, "127.0.0.1")
                    .toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
            try (var client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build()) {
                assertEquals("Direct route works!", get(client, server.actualPort(), "/direct").body());
                assertEquals("After route works!", get(client, server.actualPort(), "/after").body());
                assertEquals(200, get(client, server.actualPort(), "/rest/hello/world").statusCode());
            }
        } finally {
            context.destroy();
        }
    }

    private HttpResponse<String> get(HttpClient client, int port, String path) throws Exception {
        var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .timeout(Duration.ofSeconds(5)).build();
        return client.send(request, HttpResponse.BodyHandlers.ofString());
    }
}
