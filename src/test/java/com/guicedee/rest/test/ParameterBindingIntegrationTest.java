// SPDX-License-Identifier: Apache-2.0
package com.guicedee.rest.test;

import com.guicedee.client.IGuiceContext;
import io.vertx.core.Vertx;
import jakarta.annotation.security.PermitAll;
import jakarta.ws.rs.BeanParam;
import jakarta.ws.rs.DefaultValue;
import jakarta.ws.rs.Encoded;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.HeaderParam;
import jakarta.ws.rs.MatrixParam;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.QueryParam;
import jakarta.ws.rs.core.Application;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.PathSegment;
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
import java.util.SortedSet;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** Parameter annotations bind to method parameters, resource fields, setters and bean parameters. */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
public class ParameterBindingIntegrationTest {
    private HttpClient client;

    @BeforeAll
    void start() throws Exception {
        System.setProperty("REST_APPLICATION_CLASS", BindingApplication.class.getName());
        System.setProperty("REST_APPLICATION_PATH", "/bind");
        IGuiceContext.registerModule(BindingApplication.class);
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
    void fieldsSettersAndBeansAreBoundPerRequest() throws Exception {
        assertEquals("field=a|setter=b|bean=c:7", send("/bind/p/members?f=a&s=b&c=c&n=7").body());
        assertEquals("field=x|setter=y|bean=z:1", send("/bind/p/members?f=x&s=y&c=z").body());
    }

    @Test
    void conversionFailuresAreNotFoundForUriParametersAndBadRequestForTheRest() throws Exception {
        assertEquals(404, send("/bind/p/number?n=abc").statusCode());
        assertEquals(400, send("/bind/p/header", "X-Count", "abc").statusCode());
        assertEquals(200, send("/bind/p/header", "X-Count", "5").statusCode());
    }

    @Test
    void collectionsDefaultsMatrixAndEncodedValuesAreBound() throws Exception {
        assertEquals("[1, 2, 2]|[1, 2]|[0]", send("/bind/p/collections?v=1&v=2&v=2&w=2&w=1").body());
        assertEquals("a b|a%20b", send("/bind/p/encoded?q=a%20b").body());
        assertEquals("one;k=v", send("/bind/p/one;k=v").body());
        assertEquals("7", send("/bind/p/matrix;size=7").body());
    }

    @Test
    void aResourceConstructorReceivesRequestParameters() throws Exception {
        assertEquals("one:2024-02-29", send("/bind/c/42?q=one&d=2024-02-29").body());
        assertEquals("two:2024-03-01", send("/bind/c/7?q=two&d=2024-03-01").body().replace("42", "7"));
    }

    @Test
    void concurrentRequestsKeepTheirOwnScope() throws Exception {
        var futures = new java.util.ArrayList<CompletableFuture<HttpResponse<String>>>();
        for (int i = 0; i < 40; i++) {
            var request = HttpRequest.newBuilder(URI.create("http://localhost:8080/bind/p/members?f=" + i + "&s=s&c=c"))
                    .timeout(Duration.ofSeconds(10)).build();
            futures.add(client.sendAsync(request, HttpResponse.BodyHandlers.ofString()));
        }
        for (int i = 0; i < futures.size(); i++) {
            var response = futures.get(i).get(15, TimeUnit.SECONDS);
            assertEquals(200, response.statusCode());
            assertEquals("field=" + i + "|setter=s|bean=c:1", response.body());
        }
    }

    private HttpResponse<String> send(String path, String... headers) throws Exception {
        var request = HttpRequest.newBuilder(URI.create("http://localhost:8080" + path)).timeout(Duration.ofSeconds(5));
        for (int i = 0; i < headers.length; i += 2) request.header(headers[i], headers[i + 1]);
        return client.send(request.build(), HttpResponse.BodyHandlers.ofString());
    }

    public static class BindingApplication extends Application {
        @Override
        public Set<Class<?>> getClasses() {
            return Set.of(BindingResource.class, ConstructorResource.class);
        }
    }

    public static class Bean {
        @QueryParam("c")
        public String code;
        private int number;

        public Bean() {}

        @QueryParam("n")
        @DefaultValue("1")
        public void setNumber(int number) {
            this.number = number;
        }
    }

    @Path("p")
    public static class BindingResource {
        @QueryParam("f")
        private String field;
        private String setter;

        @QueryParam("s")
        public void setSetter(String setter) {
            this.setter = setter;
        }

        @GET
        @Path("members")
        @PermitAll
        @Produces(MediaType.TEXT_PLAIN)
        public String members(@BeanParam Bean bean) {
            return "field=" + field + "|setter=" + setter + "|bean=" + bean.code + ":" + bean.number;
        }

        @GET
        @Path("number")
        @PermitAll
        @Produces(MediaType.TEXT_PLAIN)
        public String number(@QueryParam("n") int number) {
            return "n=" + number;
        }

        @GET
        @Path("header")
        @PermitAll
        @Produces(MediaType.TEXT_PLAIN)
        public String header(@HeaderParam("X-Count") int count) {
            return "count=" + count;
        }

        @GET
        @Path("collections")
        @PermitAll
        @Produces(MediaType.TEXT_PLAIN)
        public String collections(@QueryParam("v") List<Integer> list, @QueryParam("w") SortedSet<Integer> sorted,
                                  @QueryParam("x") @DefaultValue("0") List<Integer> defaults) {
            return list + "|" + sorted + "|" + defaults;
        }

        @GET
        @Path("encoded")
        @PermitAll
        @Produces(MediaType.TEXT_PLAIN)
        public String encoded(@QueryParam("q") String decoded, @Encoded @QueryParam("q") String raw) {
            return decoded + "|" + raw;
        }

        @GET
        @Path("{segment}")
        @PermitAll
        @Produces(MediaType.TEXT_PLAIN)
        public String segment(@PathParam("segment") PathSegment segment) {
            return segment.getPath() + segment.getMatrixParameters().entrySet().stream()
                    .map(entry -> ";" + entry.getKey() + "=" + entry.getValue().getFirst()).findFirst().orElse("");
        }

        @GET
        @Path("matrix")
        @PermitAll
        @Produces(MediaType.TEXT_PLAIN)
        public String matrix(@MatrixParam("size") int size) {
            return String.valueOf(size);
        }
    }

    @Path("c/{id}")
    public static class ConstructorResource {
        private final String query;
        private final java.time.LocalDate date;

        public ConstructorResource(@QueryParam("q") String query, @QueryParam("d") java.time.LocalDate date,
                                   @PathParam("id") int id) {
            this.query = query;
            this.date = date;
        }

        @GET
        @PermitAll
        @Produces(MediaType.TEXT_PLAIN)
        public String get() {
            return query + ":" + date;
        }
    }
}
