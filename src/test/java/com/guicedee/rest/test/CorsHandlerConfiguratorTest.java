// SPDX-License-Identifier: Apache-2.0
package com.guicedee.rest.test;

import com.guicedee.client.IGuiceContext;
import com.guicedee.rest.implementations.CorsHandlerConfigurator;
import com.guicedee.rest.pathing.JakartaWsScanner.ResourceInfo;
import com.guicedee.rest.test.cors.OrderPolicies;
import com.guicedee.rest.services.Cors;
import io.vertx.core.Vertx;
import io.vertx.core.http.HttpServer;
import io.vertx.ext.web.Router;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

@Cors(allowedOrigins = "https://annotation.example", allowedMethods = {"GET", "POST"},
        allowedHeaders = "X-Test-Header", allowCredentials = false, maxAgeSeconds = 42)
class CorsHandlerConfiguratorTest {
    private static final String ENABLED = "REST_CORS_ENABLED";
    private static final String ORIGIN = "https://annotation.example";
    private static final String RESOURCE_PATH = "/rest/hello/probe";
    private static final String OTHER_PATH = "/outside/probe";
    private static final Duration TIMEOUT = Duration.ofSeconds(5);

    private static Vertx vertx;
    private static HttpClient client;

    @BeforeAll
    static void start() throws Exception {
        IGuiceContext.registerModule(CorsHandlerConfiguratorTest.class);
        IGuiceContext.instance().inject();
        TestServerReady.waitForServer();
        vertx = IGuiceContext.get(Vertx.class);
        client = HttpClient.newBuilder().connectTimeout(TIMEOUT).build();
    }

    @AfterAll
    static void stop() throws Exception {
        if (client != null) client.close();
        if (vertx != null) vertx.close().toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
    }

    @Test
    void configuredAnnotationWritesPreflightHeadersAndRejectsAnotherOrigin() throws Exception {
        Cors cors = getClass().getAnnotation(Cors.class);
        HttpServer server = listen(cors, Map.of(ENABLED, "true"));
        try {
            var preflight = send(server, "OPTIONS", OTHER_PATH, ORIGIN);
            assertEquals(204, preflight.statusCode());
            assertEquals(ORIGIN, preflight.headers().firstValue("Access-Control-Allow-Origin").orElseThrow());
            assertEquals("42", preflight.headers().firstValue("Access-Control-Max-Age").orElseThrow());
            assertTrue(preflight.headers().firstValue("Access-Control-Allow-Methods").orElseThrow().contains("POST"));
            assertEquals("X-Test-Header", preflight.headers().firstValue("Access-Control-Allow-Headers").orElseThrow());
            assertTrue(preflight.headers().firstValue("Access-Control-Allow-Credentials").isEmpty());

            var rejected = send(server, "GET", OTHER_PATH, "https://elsewhere.example");
            assertEquals(403, rejected.statusCode());
            assertTrue(rejected.headers().firstValue("Access-Control-Allow-Origin").isEmpty());
        } finally {
            close(server);
        }
    }

    @Test
    void propertyCanDisableAnEnabledAnnotation() throws Exception {
        HttpServer server = listen(getClass().getAnnotation(Cors.class), Map.of(ENABLED, "false"));
        try {
            var response = send(server, "GET", OTHER_PATH, ORIGIN);
            assertEquals(200, response.statusCode());
            assertEquals("route handler", response.body());
            assertTrue(response.headers().firstValue("Access-Control-Allow-Origin").isEmpty());
        } finally {
            close(server);
        }
    }

    @Test
    void unannotatedConfigurationUsesPropertiesOnlyOnDiscoveredResourcePaths() throws Exception {
        String configuredOrigin = "https://override.example";
        HttpServer server = listen(null, Map.of(
                ENABLED, "true",
                "REST_CORS_ALLOWED_ORIGINS", configuredOrigin,
                "REST_CORS_ALLOW_CREDENTIALS", "true",
                "REST_CORS_MAX_AGE", "60"));
        try {
            var preflight = send(server, "OPTIONS", RESOURCE_PATH, configuredOrigin);
            assertEquals(204, preflight.statusCode());
            assertEquals(configuredOrigin, preflight.headers().firstValue("Access-Control-Allow-Origin").orElseThrow());
            assertEquals("true", preflight.headers().firstValue("Access-Control-Allow-Credentials").orElseThrow());
            assertEquals("60", preflight.headers().firstValue("Access-Control-Max-Age").orElseThrow());

            var outside = send(server, "GET", OTHER_PATH, configuredOrigin);
            assertEquals(200, outside.statusCode());
            assertTrue(outside.headers().firstValue("Access-Control-Allow-Origin").isEmpty());
        } finally {
            close(server);
        }
    }

    @Test
    void mostSpecificPolicyHandlesPreflightAndOrdinaryRequests() throws Exception {
        Router router = Router.router(vertx);
        CorsHandlerConfigurator.configureCors(router, null, List.of(
                new ResourceInfo(OrderPolicies.class, "/orders", List.of()),
                new ResourceInfo(OrderPolicies.Custom.class, "/custom", List.of())));
        HttpServer server = startServer(router);
        try {
            for (String method : List.of("OPTIONS", "GET")) {
                int success = method.equals("OPTIONS") ? 204 : 200;
                assertEquals(success, send(server, method, "/orders", "https://package.example").statusCode());
                var disabled = send(server, method, "/orders/internal", "https://package.example");
                assertTrue(disabled.headers().firstValue("Access-Control-Allow-Origin").isEmpty());
                assertEquals(success, send(server, method, "/custom", "https://class.example").statusCode());
                assertEquals(403, send(server, method, "/custom", "https://package.example").statusCode());
                for (String path : List.of("/orders/summary", "/custom/summary")) {
                    var response = send(server, method, path, "https://reports.example");
                    assertEquals(success, response.statusCode());
                    assertEquals(List.of("https://reports.example"), response.headers().allValues("Access-Control-Allow-Origin"));
                    assertEquals(403, send(server, method, path, "https://package.example").statusCode());
                    assertEquals(403, send(server, method, path, "https://class.example").statusCode());
                }
            }
        } finally {
            close(server);
        }
    }

    private static HttpServer listen(Cors cors, Map<String, String> properties) throws Exception {
        Router router = Router.router(vertx);
        var previous = new LinkedHashMap<String, String>();
        try {
            properties.forEach((key, value) -> previous.put(key, System.setProperty(key, value)));
            CorsHandlerConfigurator.configureCors(router, cors);
        } finally {
            previous.forEach((key, value) -> {
                if (value == null) System.clearProperty(key);
                else System.setProperty(key, value);
            });
        }
        return startServer(router);
    }

    private static HttpServer startServer(Router router) throws Exception {
        router.route().handler(context -> context.response().end("route handler"));
        return vertx.createHttpServer().requestHandler(router).listen(0, "127.0.0.1")
                .toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
    }

    private static HttpResponse<String> send(HttpServer server, String method, String path, String origin)
            throws Exception {
        var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.actualPort() + path))
                .timeout(TIMEOUT).header("Origin", origin).method(method, HttpRequest.BodyPublishers.noBody());
        if ("OPTIONS".equals(method)) request.header("Access-Control-Request-Method", path.endsWith("/summary") ? "GET" : "POST");
        return client.send(request.build(), HttpResponse.BodyHandlers.ofString());
    }

    private static void close(HttpServer server) throws Exception {
        server.close().toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
    }
}
