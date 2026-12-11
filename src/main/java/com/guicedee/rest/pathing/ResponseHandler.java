package com.guicedee.rest.pathing;

import com.guicedee.client.IGuiceContext;
import io.smallrye.mutiny.Uni;
import io.smallrye.mutiny.subscription.Cancellable;
import io.vertx.core.Future;
import io.vertx.core.buffer.Buffer;
import io.vertx.ext.web.RoutingContext;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.WebApplicationException;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.MultivaluedMap;
import jakarta.ws.rs.core.Response;
import lombok.extern.slf4j.Slf4j;
import tools.jackson.databind.ObjectMapper;

import java.lang.reflect.Method;
import java.lang.reflect.InvocationTargetException;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.atomic.AtomicBoolean;

import static com.guicedee.modules.services.jsonrepresentation.ObjectBinderKeys.DefaultObjectMapper;

/**
 * Converts resource method results into HTTP responses.
 *
 * <p>Handles synchronous results, {@link Future} and {@link Uni} types,
 * selects an appropriate content type, and writes the response body using
 * Vert.x JSON (backed by Jackson) for serialization.</p>
 */
@Slf4j
public class ResponseHandler {

    /**
     * Processes a method result and writes the HTTP response.
     *
     * @param context The routing context
     * @param result The result of the method invocation
     * @param method The resource method
     */
    public static void processResponse(RoutingContext context, Object result, Method method) {
        processResponse(context, result, method, RestProviders.EMPTY);
    }

    static void processResponse(RoutingContext context, Object result, Method method, RestProviders providers) {
        if (result == null && providers.responseFilters().isEmpty()) {
            context.response().setStatusCode(204).end();
            return;
        }

        // Handle Future — each Future has a definitive start (composition)
        // and end (onComplete callback) scoped to this request.
        if (result instanceof Future<?> future) {
            final AtomicBoolean completed = new AtomicBoolean(false);
            future.onComplete(ar -> {
                if (completed.compareAndSet(false, true)) {
                    if (ar.succeeded()) {
                        processResponse(context, ar.result(), method, providers);
                    } else {
                        handleException(context, ar.cause(), providers);
                    }
                }
            });

            // Cancel on client disconnect
            context.request().connection().closeHandler(v -> {
                if (completed.compareAndSet(false, true)) {
                    log.debug(
                            "Client disconnected, Future result discarded for {} {}",
                            context.request().method(),
                            context.request().path());
                }
            });
            return;
        }

        // Handle Uni — each request gets its own isolated Uni lifecycle with
        // a definitive start (subscription) and end (response completion).
        // The Uni is NOT chained into any shared/global pipeline — it is
        // self-contained per request. Cancellation on client disconnect
        // prevents orphaned work from continuing after the client is gone.
        if (result instanceof Uni<?> uni) {
            final AtomicBoolean completed = new AtomicBoolean(false);

            // Subscribe to the Uni — this is the definitive START of this request's reactive chain
            Cancellable cancellable = uni.subscribe()
                    .with(
                            item -> {
                                // Definitive END (success) — process the resolved value and write the response
                                if (completed.compareAndSet(false, true)) {
                                    processResponse(context, item, method, providers);
                                }
                            },
                            failure -> {
                                // Definitive END (failure) — write the error response
                                if (completed.compareAndSet(false, true)) {
                                    handleException(context, failure, providers);
                                }
                            });

            // If the client disconnects before the Uni completes, cancel the
            // subscription so no further work is performed for this request.
            context.request().connection().closeHandler(v -> {
                if (completed.compareAndSet(false, true)) {
                    cancellable.cancel();
                    log.debug(
                            "Client disconnected, cancelled Uni for {} {}",
                            context.request().method(),
                            context.request().path());
                }
            });
            return;
        }

        if (result instanceof Response || !providers.responseFilters().isEmpty()) {
            try {
                String contentType = result == null ? null : responseContentType(context, result, method);
                Response response = switch (result) {
                    case null -> Response.noContent().build();
                    case Response supplied -> supplied;
                    default -> Response.ok(result).build();
                };
                writeResponse(context, response, contentType, providers, method);
            } catch (Exception failure) {
                handleException(context, failure, providers);
            }
            return;
        }

        // Handle raw byte[] — write directly without JSON encoding
        if (result instanceof byte[] bytes) {
            String contentType = getContentType(context, method);
            if (isJsonContentType(contentType)) {
                // byte[] with JSON content type makes no sense; override to octet-stream
                contentType = MediaType.APPLICATION_OCTET_STREAM;
            }
            context.response().putHeader("Content-Type", contentType);
            context.response().setStatusCode(200).end(Buffer.buffer(bytes));
            return;
        }

        // Get the content type
        String contentType = getContentType(context, method);

        try {
            byte[] responseBody = convertToResponseBody(result, contentType, providers.jsonb());
            context.response().setStatusCode(200).putHeader("Content-Type", contentType).end(Buffer.buffer(responseBody));
        } catch (Exception e) {
            handleException(context, e, providers);
        }
    }

    private static String responseContentType(RoutingContext context, Object result, Method method) {
        String type = getContentType(context, method);
        return result instanceof byte[] && isJsonContentType(type) ? MediaType.APPLICATION_OCTET_STREAM : type;
    }

    private static void writeResponse(RoutingContext context, Response response, String fallbackType,
                                      RestProviders providers, Method method) throws Exception {
        var media = response.getMediaType();
        String contentType = media == null ? fallbackType : media.toString();
        var filtered = providers.responseFilters().apply(context, response, contentType, method);
        if (filtered != null) {
            response = filtered.response();
            media = response.getMediaType();
            contentType = media == null ? null : media.toString();
        }
        Object entity = response.getEntity();
        byte[] body = entity == null ? null : convertToResponseBody(entity,
                contentType == null ? MediaType.APPLICATION_JSON : contentType, providers.jsonb());
        if (filtered != null) body = filtered.finish(body);
        var target = context.response().setStatusCode(response.getStatus());
        MultivaluedMap<String, Object> headers = response.getHeaders();
        if (headers != null) {
            headers.forEach((name, values) -> {
                if (values != null) {
                    var strings = values.stream().map(FilterHeaders::format).toList();
                    if (filtered != null) {
                        target.headers().set(name, strings);
                    } else {
                        String joined = String.join(",", strings);
                        if (!joined.isEmpty()) target.putHeader(name, joined);
                    }
                }
            });
        }
        if (contentType != null && !contentType.isEmpty()) target.putHeader("Content-Type", contentType);
        if (body == null) {
            target.end();
        } else {
            target.end(Buffer.buffer(body));
        }
    }

    /**
     * Determines the response content type based on {@link Produces} annotations.
     *
     * @param context The routing context with the negotiated media type
     * @param method The method to inspect
     * @return The selected content type
     */
    private static String getContentType(RoutingContext context, Method method) {
        String negotiated = context.get(OperationRegistry.NEGOTIATED_MEDIA_TYPE);
        if (negotiated == null) negotiated = context.getAcceptableContentType();
        if (negotiated != null && !negotiated.contains("*")) return negotiated;
        if (method.isAnnotationPresent(Produces.class)) {
            Produces produces = method.getAnnotation(Produces.class);
            if (produces.value().length > 0) {
                return produces.value()[0];
            }
        }

        Class<?> declaringClass = method.getDeclaringClass();
        if (declaringClass.isAnnotationPresent(Produces.class)) {
            Produces produces = declaringClass.getAnnotation(Produces.class);
            if (produces.value().length > 0) {
                return produces.value()[0];
            }
        }

        return MediaType.APPLICATION_JSON;
    }

    /**
     * Converts a result object to the byte representation for the response body.
     *
     * <p>Uses the Guiced-configured {@code DefaultObjectMapper} (Jackson) for JSON
     * serialization. Vert.x's built-in {@code Json}/{@code DatabindCodec} is intentionally
     * avoided because it binds to Jackson 2 ({@code com.fasterxml.jackson.databind}); the
     * Guiced runtime uses Jackson 3 ({@code tools.jackson.databind}), so delegating to the
     * managed mapper keeps serialization consistent and avoids the
     * "Mapping ... is not available without Jackson Databind on the classpath" error.
     * For text/plain and other content types, the result is converted to a string.</p>
     *
     * @param result The result object
     * @param contentType The content type
     * @return The response body as a byte array
     */
    private static byte[] convertToResponseBody(Object result, String contentType, JsonbResolvers resolvers) {
        // Raw byte arrays are written as-is regardless of content type
        if (result instanceof byte[] bytes) {
            return bytes;
        }
        // Check if the content type is JSON (handles variations like application/json;charset=utf-8)
        if (isJsonContentType(contentType)) {
            var jsonb = resolvers.resolve(result.getClass(), contentType);
            if (jsonb != null) {
                return jsonb.toJson(result).getBytes(StandardCharsets.UTF_8);
            }
            return encodeJson(result);
        } else if (contentType.equals(MediaType.TEXT_PLAIN) || contentType.startsWith("text/")) {
            return result.toString().getBytes(StandardCharsets.UTF_8);
        } else {
            // For other content types, try JSON encoding as a sensible default
            return encodeJson(result);
        }
    }

    /**
     * Serializes the given value to JSON bytes using the Guiced-managed Jackson 3
     * {@code DefaultObjectMapper} binding.
     *
     * @param result The value to serialize
     * @return The JSON-encoded bytes
     */
    private static byte[] encodeJson(Object result) {
        ObjectMapper mapper = IGuiceContext.get(DefaultObjectMapper);
        return mapper.writeValueAsBytes(result);
    }

    /**
     * Checks if the content type indicates JSON.
     *
     * @param contentType The content type string
     * @return true if the content type is a JSON type
     */
    private static boolean isJsonContentType(String contentType) {
        if (contentType == null) {
            return false;
        }
        String lowerContentType = contentType.toLowerCase();
        return lowerContentType.equals(MediaType.APPLICATION_JSON)
                || lowerContentType.startsWith(MediaType.APPLICATION_JSON + ";")
                || lowerContentType.contains("json");
    }

    /**
     * Handles an exception that occurred during processing.
     *
     * <p>The status code is derived using {@link ExceptionStatusMapper} and the
     * exception message is returned as plain text.</p>
     *
     * @param context The routing context
     * @param exception The exception
     */
    public static void handleException(RoutingContext context, Throwable exception) {
        handleException(context, exception, RestProviders.EMPTY);
    }

    static void handleException(RoutingContext context, Throwable exception, RestProviders providers) {
        if (context.response().ended() || context.response().closed()) return;
        if (context.response().headWritten()) {
            context.response().end();
            return;
        }

        Throwable failure = exception;
        while ((failure instanceof InvocationTargetException || failure instanceof CompletionException
                || failure instanceof ExecutionException) && failure.getCause() != null && failure.getCause() != failure) {
            failure = failure.getCause();
        }
        if (failure instanceof WebApplicationException webFailure && webFailure.getResponse().hasEntity()) {
            try {
                writeResponse(context, webFailure.getResponse(), errorEntityType(webFailure.getResponse()), providers,
                        OperationRegistry.selectedMethod(context));
            } catch (Exception writingFailure) {
                failMappedResponse(context, writingFailure);
            }
            return;
        }
        var mapper = providers.exceptions().find(failure.getClass());
        if (mapper != null) {
            writeMappedResponse(context, failure, providers, mapper);
            return;
        }

        // Get the status code for the exception
        int statusCode = ExceptionStatusMapper.getStatusCode(exception);

        log.error(
                "Error handling request: " + context.request().method() + " "
                        + context.request().path(),
                exception);
        String message = exception.getMessage();
        if (message == null) {
            message = exception.getClass().getSimpleName();
        }
        if (!providers.responseFilters().isEmpty()) {
            try {
                writeResponse(context, Response.status(statusCode).entity(message).build(), MediaType.TEXT_PLAIN,
                        providers, OperationRegistry.selectedMethod(context));
            } catch (Exception writingFailure) {
                failMappedResponse(context, writingFailure);
            }
            return;
        }
        context.response()
                .setStatusCode(statusCode)
                .putHeader("Content-Type", MediaType.TEXT_PLAIN)
                .end(message);
    }

    static void writeMappedResponse(RoutingContext context, Throwable failure, RestProviders providers,
                                    ExceptionMappers.Registration mapper) {
        try {
            OperationRegistry.invokeInRequestScope(context, () -> {
                Response response = mapper.toResponse(failure);
                if (response == null) response = Response.noContent().build();
                writeResponse(context, response, errorEntityType(response), providers, OperationRegistry.selectedMethod(context));
            });
        } catch (Exception mapperFailure) {
            failMappedResponse(context, mapperFailure);
        }
    }

    private static String errorEntityType(Response response) {
        return switch (response.getEntity()) {
            case null -> null;
            case String ignored -> MediaType.TEXT_PLAIN;
            case byte[] ignored -> MediaType.APPLICATION_OCTET_STREAM;
            default -> MediaType.APPLICATION_JSON;
        };
    }

    private static void failMappedResponse(RoutingContext context, Exception failure) {
        log.error("Failed to write a REST error response", failure);
        if (context.response().ended() || context.response().closed()) return;
        if (!context.response().headWritten()) context.response().setStatusCode(500);
        context.response().end();
    }
}
