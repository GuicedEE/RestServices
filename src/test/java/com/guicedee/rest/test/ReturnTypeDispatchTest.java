// SPDX-License-Identifier: Apache-2.0
package com.guicedee.rest.test;

import com.guicedee.client.IGuiceContext;
import com.guicedee.client.scopes.CallScopeProperties;
import com.guicedee.client.scopes.CallScoper;
import com.guicedee.telemetry.GuicedTelemetry;
import io.smallrye.mutiny.Uni;
import io.vertx.core.Future;
import io.vertx.core.Vertx;
import io.vertx.ext.web.RoutingContext;
import jakarta.annotation.security.PermitAll;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.QueryParam;
import jakarta.ws.rs.WebApplicationException;
import jakarta.ws.rs.core.Application;
import jakarta.ws.rs.core.Context;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import jakarta.ws.rs.core.SecurityContext;
import jakarta.ws.rs.ext.ExceptionMapper;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * With no property set, resource methods are dispatched by return type: {@code Uni} and {@code Future} methods run on
 * the Vert.x event loop and every other method runs on a Vert.x worker thread. The request scope, routing context,
 * telemetry span, security context, response handling and exception mapping must all work on the worker thread.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
public class ReturnTypeDispatchTest {
    private static final String TRACE_ID = "4bf92f3577b34da6a3ce929d0e0e4736";
    private static final String TRACEPARENT = "00-" + TRACE_ID + "-00f067aa0ba902b7-01";
    private static final CountDownLatch RELEASE = new CountDownLatch(1);

    private HttpClient client;

    @BeforeAll
    void start() throws Exception {
        System.clearProperty("guicedee.rest.blocking");
        System.setProperty("REST_APPLICATION_CLASS", DispatchApplication.class.getName());
        System.setProperty("REST_APPLICATION_PATH", "/dispatch");
        IGuiceContext.registerModule(DispatchApplication.class);
        IGuiceContext.instance().inject();
        TestServerReady.waitForServer();
        client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
    }

    @AfterAll
    void stop() throws Exception {
        RELEASE.countDown();
        if (client != null) client.close();
        IGuiceContext.get(Vertx.class).close().toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
        System.clearProperty("REST_APPLICATION_CLASS");
        System.clearProperty("REST_APPLICATION_PATH");
    }

    @AfterEach
    void clearOverride() {
        System.clearProperty("guicedee.rest.blocking");
    }

    @Test
    void withNoPropertyAPlainMethodRunsOnAWorkerAndUniAndFutureMethodsRunOnTheEventLoop() throws Exception {
        assertEquals("worker", get("/dispatch/threads/plain").body());
        assertEquals("event-loop", get("/dispatch/threads/uni").body());
        assertEquals("event-loop", get("/dispatch/threads/future").body());
        assertEquals("worker", get("/dispatch/threads/response").body());
    }

    @Test
    void theEventLoopOverrideForcesEveryMethodOntoTheEventLoop() throws Exception {
        System.setProperty("guicedee.rest.blocking", "event-loop");
        assertEquals("event-loop", get("/dispatch/threads/plain").body());
        assertEquals("event-loop", get("/dispatch/threads/uni").body());
        assertEquals("event-loop", get("/dispatch/threads/future").body());
        System.setProperty("guicedee.rest.blocking", "EVENT-LOOP");
        assertEquals("event-loop", get("/dispatch/threads/plain").body());
    }

    @Test
    void theWorkerAndTrueValuesAndUnknownValuesKeepReturnTypeDispatch() throws Exception {
        for (String value : List.of("worker", "true", "WORKER", "unknown")) {
            System.setProperty("guicedee.rest.blocking", value);
            assertEquals("worker", get("/dispatch/threads/plain").body(), value);
            assertEquals("event-loop", get("/dispatch/threads/uni").body(), value);
            assertEquals("event-loop", get("/dispatch/threads/future").body(), value);
        }
    }

    @Test
    void theCallScopeAndRoutingContextAreActiveOnTheWorkerThread() throws Exception {
        assertEquals("worker:true:Rest:true:true:true", get("/dispatch/scope/plain?q=1").body());
        assertEquals("event-loop:true:Rest:true:true:true", get("/dispatch/scope/uni?q=1").body());
    }

    @Test
    void concurrentWorkerRequestsEachSeeTheirOwnRoutingContext() throws Exception {
        var responses = new ArrayList<java.util.concurrent.CompletableFuture<HttpResponse<String>>>();
        for (int i = 0; i < 40; i++) {
            responses.add(client.sendAsync(request("/dispatch/scope/own?q=request-" + i).build(),
                    HttpResponse.BodyHandlers.ofString()));
        }
        for (int i = 0; i < responses.size(); i++) {
            assertEquals("worker:request-" + i + ":request-" + i, responses.get(i).get(10, TimeUnit.SECONDS).body());
        }
    }

    @Test
    void theTelemetrySpanOfTheRequestIsCurrentOnTheWorkerThread() throws Exception {
        var plain = request("/dispatch/threads/span").header("traceparent", TRACEPARENT).build();
        var body = client.send(plain, HttpResponse.BodyHandlers.ofString()).body();
        assertEquals("worker:" + TRACE_ID, body);
        var uni = request("/dispatch/threads/span-uni").header("traceparent", TRACEPARENT).build();
        assertEquals("event-loop:" + TRACE_ID, client.send(uni, HttpResponse.BodyHandlers.ofString()).body());
    }

    @Test
    void theSecurityContextOfTheRequestIsInjectedOnTheWorkerThread() throws Exception {
        assertEquals("worker:alice:true:false", secured("/dispatch/security/parameter", "alice", "admin").body());
        assertEquals("worker:bob:false:true", secured("/dispatch/security/field", "bob", "user").body());
        assertEquals("worker:null:false:false", get("/dispatch/security/field").body());
    }

    @Test
    void aJsonBodyIsReadAndAnObjectIsRenderedOnTheWorkerThread() throws Exception {
        var request = request("/dispatch/json").header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString("{\"name\":\"widget\"}")).build();
        var response = client.send(request, HttpResponse.BodyHandlers.ofString());
        assertEquals(200, response.statusCode());
        assertTrue(response.body().contains("\"name\":\"widget\""), response.body());
        assertTrue(response.body().contains("\"thread\":\"worker\""), response.body());
    }

    @Test
    void aResponseReturnedFromAWorkerKeepsItsStatusHeadersAndEntity() throws Exception {
        var response = get("/dispatch/threads/response");
        assertEquals(201, response.statusCode());
        assertEquals("worker", response.headers().firstValue("X-Thread").orElseThrow());
        assertEquals("worker", response.body());
    }

    @Test
    void exceptionsThrownOnTheWorkerAreMappedAndRenderedOnTheWorker() throws Exception {
        var mapped = get("/dispatch/failures/mapped");
        assertEquals(418, mapped.statusCode());
        assertEquals("mapped", mapped.body());
        assertEquals("worker", mapped.headers().firstValue("X-Mapper-Thread").orElseThrow(),
                "the mapper runs on the same worker thread as the failed method");

        var embedded = get("/dispatch/failures/embedded");
        assertEquals(409, embedded.statusCode());
        assertEquals("embedded", embedded.body());

        // The default exception status table maps IllegalStateException to 400 and anything unknown to 500.
        assertEquals(400, get("/dispatch/failures/unmapped").statusCode());
        assertEquals(500, get("/dispatch/failures/error").statusCode());
        System.setProperty("guicedee.rest.blocking", "event-loop");
        assertEquals(400, get("/dispatch/failures/unmapped").statusCode(), "same status on the event loop");
        assertEquals(500, get("/dispatch/failures/error").statusCode(), "same status on the event loop");
        System.clearProperty("guicedee.rest.blocking");
        assertEquals("worker", get("/dispatch/threads/plain").body(), "a failed request leaves the dispatch intact");
    }

    @Test
    void aBlockingMethodDoesNotHoldTheEventLoop() throws Exception {
        var blocked = client.sendAsync(request("/dispatch/blocking/wait").build(), HttpResponse.BodyHandlers.ofString());
        Thread.sleep(300);
        assertEquals("pong", get("/dispatch/blocking/ping").body(), "the event loop serves while a worker blocks");
        assertEquals("released", get("/dispatch/blocking/release").body());
        assertEquals("released:worker", blocked.get(5, TimeUnit.SECONDS).body());
    }

    private HttpResponse<String> get(String path) throws Exception {
        return client.send(request(path).build(), HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> secured(String path, String user, String roles) throws Exception {
        var secured = request(path).header("X-Test-User", user).header("X-Test-Roles", roles).build();
        return client.send(secured, HttpResponse.BodyHandlers.ofString());
    }

    private static HttpRequest.Builder request(String path) {
        return HttpRequest.newBuilder(URI.create("http://localhost:8080" + path)).timeout(Duration.ofSeconds(10));
    }

    static String thread() {
        if (io.vertx.core.Context.isOnWorkerThread()) return "worker";
        if (io.vertx.core.Context.isOnEventLoopThread()) return "event-loop";
        return "other:" + Thread.currentThread().getName();
    }

    public static class DispatchApplication extends Application {
        @Override
        public Set<Class<?>> getClasses() {
            return Set.of(ThreadsResource.class, ScopeResource.class, SecurityResource.class, JsonResource.class,
                    FailureResource.class, BlockingResource.class, MappedFailureMapper.class);
        }
    }

    @Path("threads")
    @PermitAll
    public static class ThreadsResource {
        @GET
        @Path("plain")
        @Produces(MediaType.TEXT_PLAIN)
        public String plain() {
            return thread();
        }

        @GET
        @Path("uni")
        @Produces(MediaType.TEXT_PLAIN)
        public Uni<String> uni() {
            return Uni.createFrom().item(thread());
        }

        @GET
        @Path("future")
        @Produces(MediaType.TEXT_PLAIN)
        public Future<String> future() {
            return Future.succeededFuture(thread());
        }

        @GET
        @Path("response")
        @Produces(MediaType.TEXT_PLAIN)
        public Response response() {
            return Response.status(201).header("X-Thread", thread()).entity(thread()).build();
        }

        @GET
        @Path("span")
        @Produces(MediaType.TEXT_PLAIN)
        public String span() {
            return thread() + ":" + GuicedTelemetry.currentSpan().getSpanContext().getTraceId();
        }

        @GET
        @Path("span-uni")
        @Produces(MediaType.TEXT_PLAIN)
        public Uni<String> spanUni() {
            return Uni.createFrom().item(() -> thread() + ":" + GuicedTelemetry.currentSpan().getSpanContext().getTraceId());
        }
    }

    @Path("scope")
    @PermitAll
    public static class ScopeResource {
        @GET
        @Path("plain")
        @Produces(MediaType.TEXT_PLAIN)
        public String plain(RoutingContext routing) {
            return describe(routing);
        }

        @GET
        @Path("uni")
        @Produces(MediaType.TEXT_PLAIN)
        public Uni<String> uni(RoutingContext routing) {
            return Uni.createFrom().item(describe(routing));
        }

        @GET
        @Path("own")
        @Produces(MediaType.TEXT_PLAIN)
        public String own(@QueryParam("q") String query) throws InterruptedException {
            Thread.sleep(10); // keep several requests in flight on different workers at once
            var properties = IGuiceContext.get(CallScopeProperties.class).getProperties();
            var routing = (RoutingContext) properties.get("RoutingContext");
            var request = (io.vertx.core.http.HttpServerRequest) properties.get("HttpServerRequest");
            return thread() + ":" + routing.request().getParam("q") + ":" + request.getParam("q");
        }

        private static String describe(RoutingContext routing) {
            var scoper = IGuiceContext.get(CallScoper.class);
            var properties = IGuiceContext.get(CallScopeProperties.class);
            var stored = properties.getProperties();
            return thread() + ":" + scoper.isStartedScope() + ":" + properties.getSource() + ":"
                    + (stored.get("RoutingContext") == routing) + ":"
                    + (stored.get("HttpServerRequest") == routing.request()) + ":"
                    + (stored.get("HttpServerResponse") == routing.response());
        }
    }

    @Path("security")
    @PermitAll
    public static class SecurityResource {
        @Context
        private SecurityContext field;

        @GET
        @Path("parameter")
        @Produces(MediaType.TEXT_PLAIN)
        public String parameter(@Context SecurityContext parameter) {
            return describe(parameter);
        }

        @GET
        @Path("field")
        @Produces(MediaType.TEXT_PLAIN)
        public String field() {
            return describe(field);
        }

        private static String describe(SecurityContext context) {
            var principal = context.getUserPrincipal();
            return thread() + ":" + (principal == null ? null : principal.getName()) + ":"
                    + context.isUserInRole("admin") + ":" + context.isUserInRole("user");
        }
    }

    @Path("json")
    @PermitAll
    public static class JsonResource {
        @POST
        @Produces(MediaType.APPLICATION_JSON)
        public Map<String, String> echo(RequestObject body) {
            return Map.of("name", body.getName(), "thread", thread());
        }
    }

    public static class MappedFailure extends RuntimeException {
    }

    public static class MappedFailureMapper implements ExceptionMapper<MappedFailure> {
        @Override
        public Response toResponse(MappedFailure failure) {
            return Response.status(418).header("X-Mapper-Thread", thread()).entity("mapped")
                    .type(MediaType.TEXT_PLAIN).build();
        }
    }

    @Path("failures")
    @PermitAll
    public static class FailureResource {
        @GET
        @Path("mapped")
        @Produces(MediaType.TEXT_PLAIN)
        public String mapped() {
            throw new MappedFailure();
        }

        @GET
        @Path("embedded")
        @Produces(MediaType.TEXT_PLAIN)
        public String embedded() {
            throw new WebApplicationException(Response.status(409).entity("embedded").build());
        }

        @GET
        @Path("unmapped")
        @Produces(MediaType.TEXT_PLAIN)
        public String unmapped() {
            throw new IllegalStateException("unmapped");
        }

        @GET
        @Path("error")
        @Produces(MediaType.TEXT_PLAIN)
        public String error() {
            throw new AssertionError("an error, not an exception");
        }
    }

    @Path("blocking")
    @PermitAll
    public static class BlockingResource {
        @GET
        @Path("wait")
        @Produces(MediaType.TEXT_PLAIN)
        public String await() throws InterruptedException {
            assertTrue(RELEASE.await(8, TimeUnit.SECONDS), "released in time");
            return "released:" + thread();
        }

        @GET
        @Path("ping")
        @Produces(MediaType.TEXT_PLAIN)
        public Uni<String> ping() {
            return Uni.createFrom().item("pong");
        }

        @GET
        @Path("release")
        @Produces(MediaType.TEXT_PLAIN)
        public String release() {
            RELEASE.countDown();
            return "released";
        }
    }
}
