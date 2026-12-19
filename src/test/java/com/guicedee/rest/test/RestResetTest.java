// SPDX-License-Identifier: Apache-2.0
package com.guicedee.rest.test;

import com.guicedee.client.IGuiceContext;
import com.guicedee.rest.pathing.ExceptionStatusMapper;
import com.guicedee.rest.pathing.SecurityHandler;
import io.vertx.core.json.JsonObject;
import io.vertx.ext.auth.User;
import io.vertx.core.Future;
import io.vertx.core.Vertx;
import com.guicedee.rest.test.verticle1.Verticle1Resource;
import io.vertx.core.WorkerExecutor;
import com.guicedee.rest.pathing.EventLoopHandler;
import io.vertx.ext.auth.authentication.AuthenticationProvider;
import io.vertx.ext.auth.authentication.UsernamePasswordCredentials;
import io.vertx.ext.web.handler.BasicAuthHandler;
import org.junit.jupiter.api.Test;

import java.net.ConnectException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URI;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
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
 * exception status and caches a named {@code @Verticle} worker executor through {@link EventLoopHandler}. None
 * of it may survive into B, and B's own blocking calls must get an executor of B's Vert.x rather than A's.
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

    private static final String BASIC =
            "Basic " + Base64.getEncoder().encodeToString("alice:secret".getBytes(StandardCharsets.UTF_8));

    private static HttpResponse<String> get(HttpClient client, int port, String path, String... authorization)
            throws Exception {
        var request = HttpRequest.newBuilder(URI.create("http://" + HOST + ":" + port + path))
                .timeout(Duration.ofSeconds(10));
        if (authorization.length > 0) request.header("Authorization", authorization[0]);
        return client.send(request.build(), HttpResponse.BodyHandlers.ofString());
    }

    private static String onNamedWorkerPool(Vertx vertx, String value) throws Exception {
        var method = Verticle1Resource.class.getMethod("hello", String.class);
        return EventLoopHandler.executeTaskWithResult(
                vertx, null, () -> Thread.currentThread().getName().contains("rest-verticle1-pool") ? value : "wrong pool",
                method, Verticle1Resource.class);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, WorkerExecutor> workerExecutors() throws Exception {
        var field = EventLoopHandler.class.getDeclaredField("workerExecutors");
        field.setAccessible(true);
        return (Map<String, WorkerExecutor>) field.get(null);
    }

    private static void assertRefused(int port) throws Exception {
        try (var closed = new Socket()) {
            assertThrows(ConnectException.class, () -> closed.connect(new InetSocketAddress(HOST, port), 3000));
        }
    }

    @Test
    void securityExceptionStatusAndWorkerPoolsDoNotSurviveDestroy() throws Exception {
        Map<String, String> previous = new HashMap<>();
        for (String key : new String[] {"HTTP_HOST", "HTTP_PORT", "HTTP_ENABLED", "HTTPS_ENABLED"})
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
            System.setProperty("HTTP_HOST", HOST);
            System.setProperty("HTTP_ENABLED", "true");
            System.setProperty("HTTPS_ENABLED", "false");

            // ---- A
            System.setProperty("HTTP_PORT", Integer.toString(portA));
            start();
            // A's authentication: HTTP Basic, accepting alice/secret as an admin
            AuthenticationProvider providerA = credentials -> {
                if (credentials instanceof UsernamePasswordCredentials up
                        && "alice".equals(up.getUsername())
                        && "secret".equals(up.getPassword())) {
                    return Future.succeededFuture(
                            User.create(new JsonObject().put("username", "alice").put("roles", List.of("admin"))));
                }
                return Future.failedFuture("bad credentials");
            };
            SecurityHandler.setDefaultAuthenticationHandler(BasicAuthHandler.create(providerA));
            ExceptionStatusMapper.registerStatusCode(Teapot.class, 418);
            assertEquals(418, ExceptionStatusMapper.getStatusCode(new Teapot()));
            assertEquals(401, get(client, portA, "/rest/secured/admin").statusCode(), "A's handler challenges anonymous");
            assertEquals(200, get(client, portA, "/rest/secured/admin", BASIC).statusCode(), "A's handler authenticates");
            var workerA = get(client, portA, "/rest/verticle1/a");
            assertEquals(200, workerA.statusCode(), workerA.body());
            assertEquals(404, get(client, portA, "/rest/nothing-here").statusCode());
            // The request path runs on the event loop; EventLoopHandler is the exported worker-pool API,
            // so drive it directly the way an application embedding it would.
            assertEquals("a", onNamedWorkerPool(IGuiceContext.get(Vertx.class), "a"));
            var executorsA = workerExecutors();
            var executorA = executorsA.get("rest-verticle1-pool");
            assertNotNull(executorA, "A's request created the named worker executor: " + executorsA.keySet());

            IGuiceContext.instance().destroy();
            assertRefused(portA);
            assertTrue(workerExecutors().isEmpty(), "worker executors cached by A survived destroy");
            assertThrows(
                    Exception.class,
                    () -> executorA
                            .executeBlocking(() -> "still running")
                            .toCompletionStage()
                            .toCompletableFuture()
                            .get(5, TimeUnit.SECONDS),
                    "A's worker executor was not released at destroy");

            // ---- B
            System.setProperty("HTTP_PORT", Integer.toString(portB));
            start();
            assertRefused(portA);
            assertEquals(500, ExceptionStatusMapper.getStatusCode(new Teapot()), "A's exception status survived");
            assertEquals(
                    401,
                    get(client, portB, "/rest/secured/admin", BASIC).statusCode(),
                    "A's authentication handler survived into B");
            assertEquals(200, get(client, portB, "/rest/secured/public").statusCode());
            var workerB = get(client, portB, "/rest/verticle1/b");
            assertEquals(200, workerB.statusCode(), "B reused A's worker executor: " + workerB.body());
            assertTrue(workerB.body().contains("b"));
            assertEquals("b", onNamedWorkerPool(IGuiceContext.get(Vertx.class), "b"));
            var executorB = workerExecutors().get("rest-verticle1-pool");
            assertNotNull(executorB, "B created its own worker executor");
            assertNotSame(executorA, executorB, "B was handed A's worker executor");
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
