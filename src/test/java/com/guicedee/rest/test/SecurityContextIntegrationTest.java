// SPDX-License-Identifier: Apache-2.0
package com.guicedee.rest.test;

import com.guicedee.client.IGuiceContext;
import io.vertx.core.Vertx;
import jakarta.annotation.security.PermitAll;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.core.Application;
import jakarta.ws.rs.core.Context;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.SecurityContext;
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

/** {@code @Context SecurityContext} reaches resource methods and resource fields for the request being served. */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
public class SecurityContextIntegrationTest {
    private HttpClient client;

    @BeforeAll
    void start() throws Exception {
        System.setProperty("REST_APPLICATION_CLASS", SecurityApplication.class.getName());
        System.setProperty("REST_APPLICATION_PATH", "/security-context");
        System.setProperty("guicedee.rest.blocking", "worker");
        IGuiceContext.registerModule(SecurityApplication.class);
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
        System.clearProperty("guicedee.rest.blocking");
    }

    @Test
    void theParameterAndTheFieldSeeTheAuthenticatedPrincipalAndItsRoles() throws Exception {
        assertEquals("alice:true:false", get("/security-context/who/parameter", "alice", "admin"));
        assertEquals("alice:true:false", get("/security-context/who/field", "alice", "admin"));
        assertEquals("bob:false:true", get("/security-context/who/field", "bob", "user"));
    }

    @Test
    void anAnonymousRequestHasNoPrincipal() throws Exception {
        assertEquals("null:false:false", get("/security-context/who/parameter", null, null));
        assertEquals("null:false:false", get("/security-context/who/field", null, null));
    }

    @Test
    void aBlockingResourceMethodMayCallBackIntoItsOwnServer() throws Exception {
        assertEquals("carol:false:true", get("/security-context/who/self", "carol", "user"));
    }

    private String get(String path, String user, String roles) throws Exception {
        var request = HttpRequest.newBuilder(URI.create("http://localhost:8080" + path)).timeout(Duration.ofSeconds(5));
        if (user != null) request.header("X-Test-User", user);
        if (roles != null) request.header("X-Test-Roles", roles);
        return client.send(request.build(), HttpResponse.BodyHandlers.ofString()).body();
    }

    public static class SecurityApplication extends Application {
        @Override
        public Set<Class<?>> getClasses() {
            return Set.of(WhoResource.class);
        }
    }

    @Path("who")
    public static class WhoResource {
        @Context
        private SecurityContext field;

        @GET
        @Path("parameter")
        @PermitAll
        @Produces(MediaType.TEXT_PLAIN)
        public String parameter(@Context SecurityContext parameter) {
            return describe(parameter);
        }

        @GET
        @Path("field")
        @PermitAll
        @Produces(MediaType.TEXT_PLAIN)
        public String field() {
            return describe(field);
        }

        @GET
        @Path("self")
        @PermitAll
        @Produces(MediaType.TEXT_PLAIN)
        public String self() throws Exception {
            // Blocks on a request served by the same server, which needs the event loop to stay free.
            try (var inner = HttpClient.newHttpClient()) {
                var request = HttpRequest.newBuilder(URI.create("http://localhost:8080/security-context/who/field"))
                        .header("X-Test-User", "carol").header("X-Test-Roles", "user").build();
                return inner.send(request, HttpResponse.BodyHandlers.ofString()).body();
            }
        }

        private static String describe(SecurityContext context) {
            var principal = context.getUserPrincipal();
            return (principal == null ? null : principal.getName()) + ":" + context.isUserInRole("admin") + ":"
                    + context.isUserInRole("user");
        }
    }
}
