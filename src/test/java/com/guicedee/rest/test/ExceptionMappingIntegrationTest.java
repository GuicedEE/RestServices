// SPDX-License-Identifier: Apache-2.0
package com.guicedee.rest.test;

import com.guicedee.client.IGuiceContext;
import io.vertx.core.Future;
import io.vertx.core.Vertx;
import jakarta.annotation.Priority;
import jakarta.ws.rs.ClientErrorException;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.NotFoundException;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.WebApplicationException;
import jakarta.ws.rs.container.ContainerRequestContext;
import jakarta.ws.rs.container.ContainerResponseContext;
import jakarta.ws.rs.container.ContainerResponseFilter;
import jakarta.ws.rs.core.Application;
import jakarta.ws.rs.core.Context;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import jakarta.ws.rs.core.UriInfo;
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
import java.util.List;
import java.util.Set;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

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

    @Test
    void retainsCustomStatusAndFiltersMappedResponsesBeforeWriting() throws Exception {
        var status = Response.status(499, "Custom Client Error").clone().build().getStatusInfo();
        assertEquals(499, status.getStatusCode());
        assertEquals(Response.Status.Family.CLIENT_ERROR, status.getFamily());
        assertEquals("Custom Client Error", status.getReasonPhrase());

        var mapped = request("GET", "/exception-mapping/resource/custom");
        assertEquals(499, mapped.statusCode());
        assertEquals("mapped:first:second", mapped.body());
        assertEquals("/exception-mapping/", mapped.headers().firstValue("X-Application-Path").orElseThrow());
        assertEquals("/exception-mapping/resource/custom", mapped.headers().firstValue("X-Request-Path").orElseThrow());
    }

    @Test
    void injectsUriInfoForEachRequestToSharedResourcesAndFilters() throws Exception {
        var first = client.sendAsync(httpRequest("GET", "/exception-mapping/uri/one?q=first"),
                HttpResponse.BodyHandlers.ofString());
        var second = client.sendAsync(httpRequest("GET", "/exception-mapping/uri/two?q=second"),
                HttpResponse.BodyHandlers.ofString());
        var firstResponse = first.get(5, TimeUnit.SECONDS);
        var secondResponse = second.get(5, TimeUnit.SECONDS);
        assertEquals("one:first", firstResponse.body());
        assertEquals("two:second", secondResponse.body());
        assertEquals("first", firstResponse.headers().firstValue("X-Uri-Query").orElseThrow());
        assertEquals("second", secondResponse.headers().firstValue("X-Uri-Query").orElseThrow());
    }

    @Test
    void exposesMatchedUrisAndInstancesThroughSubresources() throws Exception {
        var response = request("GET", "/exception-mapping/uri;level=base/branch/%61%2Fb+c;note=x%20y/details?q=end");
        assertEquals(200, response.statusCode());
        assertEquals("uri;level=base/branch/%61%2Fb+c;note=x%20y/details|"
                + "uri;level=base/branch/%61%2Fb+c;note=x%20y|uri;level=base", response.body());
    }

    private HttpResponse<String> request(String method, String path) throws Exception {
        return client.send(httpRequest(method, path), HttpResponse.BodyHandlers.ofString());
    }

    private static HttpRequest httpRequest(String method, String path) {
        return HttpRequest.newBuilder(URI.create("http://localhost:8080" + path))
                .method(method, HttpRequest.BodyPublishers.noBody()).timeout(Duration.ofSeconds(5)).build();
    }

    public static class MappingApplication extends Application {
        @Override
        public Set<Class<?>> getClasses() {
            return Set.of(Resource.class, GeneralMapper.class, DefaultNotFoundMapper.class, BrokenMapper.class,
                    CustomStatusMapper.class, FirstFilter.class);
        }

        @Override
        public Set<Object> getSingletons() {
            return Set.of(new PreferredNotFoundMapper(), new SecondFilter(), new UriResource());
        }
    }

    public abstract static class UriFields {
        @Context
        private UriInfo uri;

        protected UriInfo uri() {
            return uri;
        }
    }

    @Path("uri")
    public static class UriResource extends UriFields {
        @GET
        @Path("{id}")
        @Produces(MediaType.TEXT_PLAIN)
        public String inspect(@Context UriInfo parameter) {
            return uri().getPathParameters().getFirst("id") + ":" + parameter.getQueryParameters().getFirst("q");
        }

        @Path("branch/{id}")
        public UriBranch locate(@Context UriInfo parameter) {
            assertEquals(List.of(this), parameter.getMatchedResources());
            assertEquals(List.of("uri;level=base/branch/a/b+c;note=x y", "uri;level=base"), parameter.getMatchedURIs());
            return new UriBranch(this);
        }
    }

    public static class UriBranch {
        private final UriResource parent;

        UriBranch(UriResource parent) {
            this.parent = parent;
        }

        @GET
        @Path("details")
        @Produces(MediaType.TEXT_PLAIN)
        public String details(@Context UriInfo uri) {
            assertEquals(List.of(this, parent), uri.getMatchedResources());
            assertEquals(List.of("uri;level=base/branch/a/b+c;note=x y/details",
                    "uri;level=base/branch/a/b+c;note=x y", "uri;level=base"), uri.getMatchedURIs(true));
            assertThrows(UnsupportedOperationException.class, () -> uri.getMatchedResources().clear());
            assertThrows(UnsupportedOperationException.class, () -> uri.getMatchedURIs(false).clear());
            return String.join("|", uri.getMatchedURIs(false));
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

        @GET
        @Path("custom")
        public String custom() {
            throw new CustomStatusException();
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

    public static class CustomStatusException extends ClientErrorException {
        public CustomStatusException() {
            super(499);
        }
    }

    public static class CustomStatusMapper implements ExceptionMapper<CustomStatusException> {
        @Override
        public Response toResponse(CustomStatusException failure) {
            return Response.status(failure.getResponse().getStatusInfo()).entity("mapped").type(MediaType.TEXT_PLAIN).build();
        }
    }

    @Priority(200)
    public static class FirstFilter implements ContainerResponseFilter {
        @Override
        public void filter(ContainerRequestContext request, ContainerResponseContext response) {
            if (response.getStatus() == 499) {
                response.setEntity(response.getEntity() + ":first", null, response.getMediaType());
                request.setProperty("filtered", true);
            }
        }
    }

    @Priority(100)
    public static class SecondFilter extends UriFields implements ContainerResponseFilter {
        @Override
        public void filter(ContainerRequestContext request, ContainerResponseContext response) {
            if (Boolean.TRUE.equals(request.getProperty("filtered"))) {
                response.setEntity(response.getEntity() + ":second");
                response.getHeaders().putSingle("X-Application-Path", uri().getBaseUri().getPath());
                response.getHeaders().putSingle("X-Request-Path", uri().getRequestUri().getPath());
            }
            var query = uri().getQueryParameters().getFirst("q");
            if (query != null) response.getHeaders().putSingle("X-Uri-Query", query);
        }
    }
}
