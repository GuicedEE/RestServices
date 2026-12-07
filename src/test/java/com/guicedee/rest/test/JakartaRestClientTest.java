package com.guicedee.rest.test;

import com.guicedee.rest.implementations.GuicedRuntimeDelegate;
import com.sun.net.httpserver.HttpServer;
import jakarta.ws.rs.client.ClientBuilder;
import jakarta.ws.rs.core.Link;
import jakarta.ws.rs.core.UriBuilder;
import jakarta.ws.rs.ext.RuntimeDelegate;
import org.junit.jupiter.api.Test;

import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;

class JakartaRestClientTest {
    @Test
    void clientUsesUriAndLinkBuildersWithTheGuicedRuntimeDelegate() throws Exception {
        assertInstanceOf(GuicedRuntimeDelegate.class, RuntimeDelegate.getInstance());
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/items/example", exchange -> {
            try (exchange) {
                var body = exchange.getRequestURI().getRawQuery().getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type", "text/plain");
                exchange.sendResponseHeaders(200, body.length);
                exchange.getResponseBody().write(body);
            }
        });
        server.start();
        try (var client = ClientBuilder.newClient()) {
            URI uri = UriBuilder.fromUri("http://127.0.0.1")
                    .port(server.getAddress().getPort())
                    .path("items/{id}")
                    .queryParam("sort", "first result")
                    .build("example");
            var link = Link.fromUri(uri).rel("item").build();
            var parsed = Link.valueOf(link.toString());
            assertEquals(uri, parsed.getUri());
            assertEquals("item", parsed.getRel());
            try (var response = client.invocation(parsed).get()) {
                assertEquals(200, response.getStatus());
                assertEquals(uri.getRawQuery(), response.readEntity(String.class));
            }
        } finally {
            server.stop(0);
        }
    }
}
