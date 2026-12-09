package com.guicedee.rest.test;

import com.guicedee.client.IGuiceContext;
import com.guicedee.rest.pathing.ExceptionStatusMapper;
import com.guicedee.rest.pathing.SecurityHandler;
import io.vertx.core.json.JsonObject;
import io.vertx.ext.auth.User;
import io.vertx.ext.web.RoutingContext;
import io.vertx.ext.web.handler.AuthenticationHandler;
import org.junit.jupiter.api.Test;

import java.net.ConnectException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Owner-level evidence for GuicedEE/GuicedVertxWeb#4 (REST): configuration A, operation, destroy,
 * configuration B, operation, in one JVM on loopback. A installs an authentication handler, a custom
 * exception status and serves blocking calls from a named {@code @Verticle} worker pool. None of it may
 * survive into B, and B's own blocking calls must run on B's Vert.x rather than a closed executor from A.
 */
public class RestResetTest {
    private static final String HOST = "127.0.0.1";

    static final class Teapot extends RuntimeException {}

    private static int freePort() throws Exception {
        try (var socket = new ServerSocket(0, 1, InetAddress.getByName(HOST))) {
            return socket.getLocalPort();
        }
    }

    private static void start() throws Exception {
        IGuiceContext.registerModule(RestResetTest.class);
        var context = IGuiceContext.instance();
        context.inject();
        context.getLoadingFinished().toCompletionStage().toCompletableFuture().get(15, TimeUnit.SECONDS);
    }

    private static HttpResponse<String> get(HttpClient client, int port, String path) throws Exception {
        return client.send(
                HttpRequest.newBuilder(URI.create("http://" + HOST + ":" + port + path))
                        .timeout(Duration.ofSeconds(10))
                        .build(),
                HttpResponse.BodyHandlers.ofString());
    }

    private static void assertRefused(int port) throws Exception {
        try (var closed = new Socket()) {
            assertThrows(ConnectException.class, () -> closed.connect(new InetSocketAddress(HOST, port), 3000));
        }
    }

    @Test
    void securityExceptionStatusAndWorkerPoolsDoNotSurviveDestroy() throws Exception {
        Map<String, String> previous = new HashMap<>();
        for (String key : new String[] {"HTTP_HOST", "HTTP_PORT", "HTTP_ENABLED", "HTTPS_ENABLED", "GUICEDEE_DISCOVERY_MODE"})
            previous.put(key, System.getProperty(key));
        int portA = freePort();
        int portB;
        do {
            portB = freePort();
        } while (portB == portA);
        try (var client = HttpClient.newBuilder()
                .version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(Duration.ofSeconds(3))
                .build()) {
            System.setProperty("GUICEDEE_DISCOVERY_MODE", "spi");
            System.setProperty("HTTP_HOST", HOST);
            System.setProperty("HTTP_ENABLED", "true");
            System.setProperty("HTTPS_ENABLED", "false");

            // ---- A
            System.setProperty("HTTP_PORT", Integer.toString(portA));
            start();
            SecurityHandler.setDefaultAuthenticationHandler(new AuthenticationHandler() {
                @Override
                public void handle(RoutingContext context) {
                    context.setUser(User.create(new JsonObject().put("roles", List.of("admin"))));
                    context.next();
                }
            });
            ExceptionStatusMapper.registerStatusCode(Teapot.class, 418);
            assertEquals(418, ExceptionStatusMapper.getStatusCode(new Teapot()));
            assertEquals(200, get(client, portA, "/rest/secured/admin").statusCode(), "A's handler authenticates");
            var workerA = get(client, portA, "/rest/verticle1/a");
            assertEquals(200, workerA.statusCode(), workerA.body());
            assertEquals(404, get(client, portA, "/rest/nothing-here").statusCode());

            IGuiceContext.instance().destroy();
            assertRefused(portA);

            // ---- B
            System.setProperty("HTTP_PORT", Integer.toString(portB));
            start();
            assertRefused(portA);
            assertEquals(500, ExceptionStatusMapper.getStatusCode(new Teapot()), "A's exception status survived");
            assertEquals(
                    401,
                    get(client, portB, "/rest/secured/admin").statusCode(),
                    "A's authentication handler survived into B");
            assertEquals(200, get(client, portB, "/rest/secured/public").statusCode());
            var workerB = get(client, portB, "/rest/verticle1/b");
            assertEquals(200, workerB.statusCode(), "B reused A's worker executor: " + workerB.body());
            assertTrue(workerB.body().contains("b"));
        } finally {
            try {
                IGuiceContext.instance().destroy();
            } finally {
                SecurityHandler.setDefaultAuthenticationHandler(null);
                previous.forEach((key, value) -> {
                    if (value == null) System.clearProperty(key);
                    else System.setProperty(key, value);
                });
            }
        }
    }
}
