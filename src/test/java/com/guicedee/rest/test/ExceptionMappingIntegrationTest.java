package com.guicedee.rest.test;

import com.guicedee.client.IGuiceContext;
import io.vertx.core.Future;
import io.vertx.core.Vertx;
import jakarta.annotation.Priority;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.NotFoundException;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.WebApplicationException;
import jakarta.ws.rs.core.Application;
import jakarta.ws.rs.core.Response;
import jakarta.ws.rs.ext.ExceptionMapper;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Set;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
public class ExceptionMappingIntegrationTest {
    private HttpClient client;

    @BeforeAll
    void start() throws Exception {
        System.setProperty("REST_APPLICATION_CLASS", MappingApplication.class.getName());
        System.setProperty("REST_APPLICATION_PATH", "/exception-mapping");
        IGuiceContext.registerModule(MappingApplication.class);
        IGuiceContext.instance().inject();
        TestServerReady.waitForServer();
        client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
    }

    @AfterAll
    void stop() throws Exception {
        if (client != null) client.close();
        IGuiceContext.get(Vertx.class).close().toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
        System.clearProperty("REST_APPLICATION_CLASS");
        System.clearProperty("REST_APPLICATION_PATH");
    }

    @Test
    void routingUsesTheApplicationAndKeepsTheOriginalAllowForTheMapper() throws Exception {
        var missing = request("GET", "/exception-mapping/missing");
        assertEquals(410, missing.statusCode());
        assertEquals("gone", missing.body());
        assertEquals("highest", missing.headers().firstValue("X-Mapper").orElseThrow());
        assertEquals(404, request("GET", "/exception-mapping-other/missing").statusCode());

        var unsupported = request("POST", "/exception-mapping/resource/future");
        assertEquals(418, unsupported.statusCode());
        assertEquals("405", unsupported.body());
        assertEquals("GET, HEAD, OPTIONS", unsupported.headers().firstValue("X-Original-Allow").orElseThrow());
        assertEquals(200, request("OPTIONS", "/exception-mapping/resource/future").statusCode());
    }

    @Test
    void runtimeHandlesAsynchronousAndEmbeddedResponsesAndStopsOnMapperFailure() throws Exception {
        var future = request("GET", "/exception-mapping/resource/future");
        assertEquals(418, future.statusCode());
        assertEquals("IllegalStateException", future.body());
        var embedded = request("GET", "/exception-mapping/resource/embedded");
        assertEquals(409, embedded.statusCode());
        assertEquals("embedded", embedded.body());
        assertEquals(500, request("GET", "/exception-mapping/resource/broken").statusCode());
    }

    private HttpResponse<String> request(String method, String path) throws Exception {
        var request = HttpRequest.newBuilder(URI.create("http://localhost:8080" + path))
                .method(method, HttpRequest.BodyPublishers.noBody()).timeout(Duration.ofSeconds(5)).build();
        return client.send(request, HttpResponse.BodyHandlers.ofString());
    }

    public static class MappingApplication extends Application {
        @Override
        public Set<Class<?>> getClasses() {
            return Set.of(Resource.class, GeneralMapper.class, DefaultNotFoundMapper.class, BrokenMapper.class);
        }

        @Override
        public Set<Object> getSingletons() {
            return Set.of(new PreferredNotFoundMapper());
        }
    }

    @Path("resource")
    public static class Resource {
        @GET
        @Path("future")
        public Future<String> future() {
            return Future.failedFuture(new IllegalStateException());
        }

        @GET
        @Path("embedded")
        public String embedded() {
            throw new WebApplicationException(Response.status(409).entity("embedded").build());
        }

        @GET
        @Path("broken")
        public String broken() {
            throw new UnsupportedOperationException();
        }
    }

    @Priority(1)
    public static class GeneralMapper implements ExceptionMapper<Exception> {
        @Override
        public Response toResponse(Exception failure) {
            var response = Response.status(418);
            if (failure instanceof WebApplicationException web) {
                return response.entity(Integer.toString(web.getResponse().getStatus()))
                        .header("X-Original-Allow", web.getResponse().getHeaderString("Allow")).build();
            }
            return response.entity(failure.getClass().getSimpleName()).build();
        }
    }

    public static class DefaultNotFoundMapper implements ExceptionMapper<NotFoundException> {
        @Override
        public Response toResponse(NotFoundException failure) {
            return Response.status(404).build();
        }
    }

    @Priority(10)
    public static class PreferredNotFoundMapper extends DefaultNotFoundMapper {
        @Override
        public Response toResponse(NotFoundException failure) {
            return Response.status(410).entity("gone").header("X-Mapper", "highest").build();
        }
    }

    public static class BrokenMapper implements ExceptionMapper<UnsupportedOperationException> {
        @Override
        public Response toResponse(UnsupportedOperationException failure) {
            throw new IllegalStateException();
        }
    }
}
