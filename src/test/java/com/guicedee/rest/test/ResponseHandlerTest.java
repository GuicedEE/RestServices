// SPDX-License-Identifier: Apache-2.0
package com.guicedee.rest.test;

import com.guicedee.rest.pathing.ResponseHandler;
import io.smallrye.mutiny.Uni;
import io.vertx.core.Handler;
import io.vertx.core.MultiMap;
import io.vertx.core.Promise;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.http.HttpConnection;
import io.vertx.core.http.HttpMethod;
import io.vertx.core.http.HttpServerRequest;
import io.vertx.core.http.HttpServerResponse;
import io.vertx.ext.web.RoutingContext;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.WebApplicationException;
import jakarta.ws.rs.core.HttpHeaders;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import org.junit.jupiter.api.Test;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.CompletionException;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.*;

class ResponseHandlerTest {
    @Produces(MediaType.TEXT_PLAIN)
    public void textResult() {}

    @Test
    void nullResultEndsWithNoContent() throws Exception {
        var exchange = new Exchange();
        ResponseHandler.processResponse(exchange.context, null, textMethod());

        assertEquals(204, exchange.status);
        assertNull(exchange.body);
        assertNull(exchange.headers.get(HttpHeaders.CONTENT_TYPE));
        assertEquals(1, exchange.ends);
    }

    @Test
    void wildcardMediaTypeFallsBackToTheMethodAndWritesUtf8Text() throws Exception {
        var exchange = new Exchange();
        exchange.acceptableContentType = "text/*";
        String text = "Café";
        ResponseHandler.processResponse(exchange.context, text, textMethod());

        assertEquals(200, exchange.status);
        assertEquals(MediaType.TEXT_PLAIN, exchange.headers.get(HttpHeaders.CONTENT_TYPE));
        assertArrayEquals(text.getBytes(StandardCharsets.UTF_8),
                assertInstanceOf(Buffer.class, exchange.body).getBytes());
        assertEquals(1, exchange.ends);
    }

    @Test
    void failedFuturePreservesTheSuppliedErrorStatusAndBody() throws Exception {
        var futureExchange = new Exchange();
        var promise = Promise.<String>promise();
        var failure = new WebApplicationException(Response.status(409)
                .entity(new byte[] {0, 42, (byte) 255}).header("X-Error", "conflict").build());
        ResponseHandler.processResponse(futureExchange.context, promise.future(), textMethod());
        promise.fail(new CompletionException(failure));

        assertEquals(409, futureExchange.status);
        assertEquals(MediaType.APPLICATION_OCTET_STREAM, futureExchange.headers.get(HttpHeaders.CONTENT_TYPE));
        assertEquals("conflict", futureExchange.headers.get("X-Error"));
        assertArrayEquals(new byte[] {0, 42, (byte) 255}, assertInstanceOf(Buffer.class, futureExchange.body).getBytes());
        assertEquals(1, futureExchange.ends);
    }

    @Test
    void failedUniUsesTheMappedStatusAndFallsBackToTheExceptionClassName() throws Exception {
        var uniExchange = new Exchange();
        ResponseHandler.processResponse(uniExchange.context,
                Uni.createFrom().failure(new IllegalStateException()), textMethod());

        assertEquals(400, uniExchange.status);
        assertEquals(MediaType.TEXT_PLAIN, uniExchange.headers.get(HttpHeaders.CONTENT_TYPE));
        assertEquals("IllegalStateException", uniExchange.body);
        assertEquals(1, uniExchange.ends);
    }

    @Test
    void connectionCloseDiscardsLateFutureResultAndCancelsTheUni() throws Exception {
        var futureExchange = new Exchange();
        var promise = Promise.<String>promise();
        ResponseHandler.processResponse(futureExchange.context, promise.future(), textMethod());
        futureExchange.closeHandler.handle(null);
        promise.complete("too late");
        assertEquals(0, futureExchange.ends);

        var uniExchange = new Exchange();
        var cancelled = new AtomicBoolean();
        var unfinished = Uni.createFrom().emitter(emitter -> emitter.onTermination(() -> cancelled.set(true)));
        ResponseHandler.processResponse(uniExchange.context, unfinished, textMethod());
        assertFalse(cancelled.get());
        uniExchange.closeHandler.handle(null);
        assertTrue(cancelled.get());
        assertEquals(0, uniExchange.ends);
    }

    @Test
    void committedResponseEndsWithoutReplacingItsStatusOrHeaders() {
        var exchange = new Exchange();
        exchange.status = 202;
        exchange.headers.set(HttpHeaders.CONTENT_TYPE, MediaType.APPLICATION_JSON);
        exchange.headWritten = true;

        ResponseHandler.handleException(exchange.context, new IllegalStateException("late failure"));
        ResponseHandler.handleException(exchange.context, new IllegalStateException("already ended"));

        assertEquals(202, exchange.status);
        assertEquals(MediaType.APPLICATION_JSON, exchange.headers.get(HttpHeaders.CONTENT_TYPE));
        assertNull(exchange.body);
        assertEquals(1, exchange.ends);
    }

    private static Method textMethod() throws NoSuchMethodException {
        return ResponseHandlerTest.class.getMethod("textResult");
    }

    private static <T> T proxy(Class<T> type, InvocationHandler handler) {
        return type.cast(Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[] {type}, handler));
    }

    private static class Exchange {
        int status;
        int ends;
        boolean headWritten;
        Object body;
        String acceptableContentType;
        final MultiMap headers = MultiMap.caseInsensitiveMultiMap();
        Handler<?> closeHandler;

        final HttpConnection connection = proxy(HttpConnection.class, (proxy, method, args) -> {
            assertEquals("closeHandler", method.getName());
            closeHandler = (Handler<?>) args[0];
            return proxy;
        });
        final HttpServerRequest request = proxy(HttpServerRequest.class,
                (proxy, method, args) -> switch (method.getName()) {
                    case "connection" -> connection;
                    case "method" -> HttpMethod.GET;
                    case "path" -> "/test";
                    default -> throw new AssertionError(method);
                });
        final HttpServerResponse response = proxy(HttpServerResponse.class,
                (proxy, method, args) -> switch (method.getName()) {
                    case "ended" -> ends > 0;
                    case "closed" -> false;
                    case "headWritten" -> headWritten;
                    case "setStatusCode" -> {
                        status = (int) args[0];
                        yield proxy;
                    }
                    case "putHeader" -> {
                        headers.set((CharSequence) args[0], (CharSequence) args[1]);
                        yield proxy;
                    }
                    case "end" -> {
                        ends++;
                        body = args == null ? null : args[0];
                        yield null;
                    }
                    default -> throw new AssertionError(method);
                });
        final RoutingContext context = proxy(RoutingContext.class, (proxy, method, args) -> switch (method.getName()) {
            case "response" -> response;
            case "request" -> request;
            case "get" -> null;
            case "getAcceptableContentType" -> acceptableContentType;
            default -> throw new AssertionError(method);
        });
    }
}
