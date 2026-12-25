// SPDX-License-Identifier: Apache-2.0
package com.guicedee.rest.test;

import com.guicedee.client.IGuiceContext;
import io.vertx.core.Vertx;
import jakarta.annotation.security.PermitAll;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.container.ResourceInfo;
import jakarta.ws.rs.core.Application;
import jakarta.ws.rs.core.Context;
import jakarta.ws.rs.core.EntityTag;
import jakarta.ws.rs.core.HttpHeaders;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Request;
import jakarta.ws.rs.core.Response;
import jakarta.ws.rs.core.StreamingOutput;
import jakarta.ws.rs.core.Variant;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** {@code @Context} Request, HttpHeaders, ResourceInfo and Application reach resource fields and parameters. */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
public class ContextInjectionIntegrationTest {
    private HttpClient client;

    @BeforeAll
    void start() throws Exception {
        System.setProperty("REST_APPLICATION_CLASS", ContextApplication.class.getName());
        System.setProperty("REST_APPLICATION_PATH", "/ctx");
        IGuiceContext.registerModule(ContextApplication.class);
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
    void headersAreCaseInsensitiveAndParsed() throws Exception {
        var response = send("/ctx/probe/headers", "x-Custom", "one", "Accept", "text/plain;q=0.5, application/json",
                "Accept-Language", "en-GB;q=0.5, fr", "Cookie", "$Version=1; a=b; $Path=/p");
        assertEquals("one|application/json,text/plain;q=0.5|fr,en-GB|a=b;/p", response.body());
        assertEquals("text/plain", response.headers().firstValue("Content-Type").orElseThrow().split(";")[0]);
    }

    @Test
    void theRequestSelectsAVariantAndAddsVary() throws Exception {
        var response = send("/ctx/probe/variant", "Accept", "application/json", "Accept-Language", "en");
        assertTrue(response.body().contains("selected"), response.body());
        var vary = response.headers().allValues("Vary").toString();
        assertTrue(vary.contains("Accept-Language") && vary.contains("Accept-Encoding"), vary);
        assertEquals(406, send("/ctx/probe/variant", "Accept", "text/html").statusCode());
    }

    @Test
    void thePreconditionsOfTheRequestAreEvaluated() throws Exception {
        assertEquals(304, send("/ctx/probe/etag", "If-None-Match", "\"v1\"").statusCode());
        assertEquals(200, send("/ctx/probe/etag", "If-None-Match", "\"v2\"").statusCode());
        assertEquals(412, send("/ctx/probe/etag", "If-Match", "\"v2\"").statusCode());
        assertEquals(200, send("/ctx/probe/etag").statusCode());
    }

    @Test
    void theResourceInfoAndApplicationAreTheSelectedOnes() throws Exception {
        assertEquals(ProbeResource.class.getName() + "#info:ContextApplication", send("/ctx/probe/info").body());
    }

    @Test
    void entitiesWithoutAMediaTypeUseTheStandardProviderTypes() throws Exception {
        var text = send("/ctx/probe/number");
        assertEquals("42", text.body());
        assertTrue(text.headers().firstValue("Content-Type").orElseThrow().startsWith("text/plain"));
        assertEquals("streamed", send("/ctx/probe/stream").body());
    }

    @Test
    void aRelativeLocationResolvesAgainstTheBaseUri() throws Exception {
        var created = send("/ctx/probe/created");
        assertEquals(201, created.statusCode());
        assertEquals("http://localhost:8080/ctx/made", created.headers().firstValue("Location").orElseThrow());
    }

    @Test
    void aCompletionStageResultIsAwaitedWithoutBlocking() throws Exception {
        assertEquals("later", send("/ctx/probe/stage").body());
    }

    private HttpResponse<String> send(String path, String... headers) throws Exception {
        var request = HttpRequest.newBuilder(URI.create("http://localhost:8080" + path)).timeout(Duration.ofSeconds(5));
        for (int i = 0; i < headers.length; i += 2) request.header(headers[i], headers[i + 1]);
        return client.send(request.build(), HttpResponse.BodyHandlers.ofString());
    }

    public static class ContextApplication extends Application {
        @Override
        public Set<Class<?>> getClasses() {
            return Set.of(ProbeResource.class);
        }
    }

    @Path("probe")
    public static class ProbeResource {
        @Context
        private HttpHeaders headers;
        @Context
        private Request request;
        @Context
        private ResourceInfo info;
        @Context
        private Application application;

        @GET
        @Path("headers")
        @PermitAll
        @Produces(MediaType.TEXT_PLAIN)
        public String headers() {
            var cookie = headers.getCookies().get("a");
            return headers.getHeaderString("X-CUSTOM") + "|"
                    + String.join(",", headers.getAcceptableMediaTypes().stream().map(MediaType::toString).toList())
                    + "|" + String.join(",", headers.getAcceptableLanguages().stream()
                    .map(Locale::toLanguageTag).toList())
                    + "|" + cookie.getName() + "=" + cookie.getValue() + ";" + cookie.getPath();
        }

        @GET
        @Path("variant")
        @PermitAll
        public Response variant() {
            var variants = Variant.languages(Locale.ENGLISH).encodings("identity")
                    .mediaTypes(MediaType.APPLICATION_JSON_TYPE).add().build();
            var selected = request.selectVariant(variants);
            return selected == null ? Response.notAcceptable(variants).build() : Response.ok("selected").build();
        }

        @GET
        @Path("etag")
        @PermitAll
        public Response etag() {
            var builder = request.evaluatePreconditions(new EntityTag("v1"));
            return builder != null ? builder.build() : Response.ok("fresh").build();
        }

        @GET
        @Path("info")
        @PermitAll
        public String info() {
            return info.getResourceClass().getName() + "#" + info.getResourceMethod().getName() + ":"
                    + application.getClass().getSimpleName();
        }

        @GET
        @Path("number")
        @PermitAll
        public Integer number() {
            return 42;
        }

        @GET
        @Path("stream")
        @PermitAll
        public StreamingOutput stream() {
            return output -> output.write("streamed".getBytes(StandardCharsets.UTF_8));
        }

        @GET
        @Path("stage")
        @PermitAll
        @Produces(MediaType.TEXT_PLAIN)
        public java.util.concurrent.CompletionStage<String> stage() {
            return java.util.concurrent.CompletableFuture.supplyAsync(() -> "later");
        }

        @GET
        @Path("created")
        @PermitAll
        public Response created() {
            return Response.created(URI.create("made")).build();
        }
    }
}
