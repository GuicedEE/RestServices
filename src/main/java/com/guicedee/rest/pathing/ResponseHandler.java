// SPDX-License-Identifier: Apache-2.0
package com.guicedee.rest.pathing;

import com.guicedee.client.IGuiceContext;
import io.smallrye.mutiny.Uni;
import io.smallrye.mutiny.subscription.Cancellable;
import io.vertx.core.Future;
import io.vertx.core.buffer.Buffer;
import io.vertx.ext.web.RoutingContext;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.WebApplicationException;
import jakarta.ws.rs.core.HttpHeaders;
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
import java.util.Set;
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
        boolean filtered = !providers.responseFilters().isEmpty();
        if (result == null && !filtered) {
            context.response().setStatusCode(204).end();
        } else if (result instanceof Future<?> future) {
            processFuture(context, future, method, providers);
        } else if (result instanceof Uni<?> uni) {
            processUni(context, uni, method, providers);
        } else if (result instanceof java.util.concurrent.CompletionStage<?> stage) {
            processFuture(context, Future.fromCompletionStage(stage), method, providers);
        } else {
            writeResult(context, result, method, providers, filtered);
        }
    }

    private static void processFuture(RoutingContext context, Future<?> future, Method method, RestProviders providers) {
        var completed = new AtomicBoolean();
        future.onComplete(outcome -> {
            if (!completed.compareAndSet(false, true)) return;
            if (outcome.succeeded()) {
                processResponse(context, outcome.result(), method, providers);
            } else {
                handleException(context, outcome.cause(), providers);
            }
        });
        context.request().connection().closeHandler(ignored -> {
            if (completed.compareAndSet(false, true)) {
                log.debug("Client disconnected, Future result discarded for {} {}",
                        context.request().method(), context.request().path());
            }
        });
    }

    private static void processUni(RoutingContext context, Uni<?> uni, Method method, RestProviders providers) {
        var completed = new AtomicBoolean();
        Cancellable subscription = uni.subscribe().with(
                item -> {
                    if (completed.compareAndSet(false, true)) {
                        processResponse(context, item, method, providers);
                    }
                },
                failure -> {
                    if (completed.compareAndSet(false, true)) {
                        handleException(context, failure, providers);
                    }
                });
        context.request().connection().closeHandler(ignored -> {
            if (completed.compareAndSet(false, true)) {
                subscription.cancel();
                log.debug("Client disconnected, cancelled Uni for {} {}",
                        context.request().method(), context.request().path());
            }
        });
    }

    private static void writeResult(RoutingContext context, Object result, Method method,
                                    RestProviders providers, boolean filtered) {
        try {
            String contentType = result == null ? null : responseContentType(context, result, method);
            if (result instanceof Response || filtered) {
                Response response = switch (result) {
                    case null -> Response.noContent().build();
                    case Response supplied -> supplied;
                    default -> Response.ok(result).build();
                };
                writeResponse(context, response, contentType, providers, method);
            } else {
                byte[] body = convertToResponseBody(result, contentType, providers.jsonb());
                applyVary(context);
                context.response().setStatusCode(200).putHeader(HttpHeaders.CONTENT_TYPE, contentType).end(Buffer.buffer(body));
            }
        } catch (Exception failure) {
            handleException(context, failure, providers);
        }
    }

    private static String responseContentType(RoutingContext context, Object result, Method method) {
        String type = getContentType(context, method);
        if (result instanceof Response) return type;
        if (type == null) return defaultContentType(result);
        return result instanceof byte[] && isJsonContentType(type) ? MediaType.APPLICATION_OCTET_STREAM : type;
    }

    /**
     * The media type of an entity when neither the resource method nor the request settled on one. The standard
     * entity providers write text, numbers and booleans as {@code text/plain} and binary entities as
     * {@code application/octet-stream}; everything else is rendered as JSON.
     */
    static String defaultContentType(Object entity) {
        return switch (entity) {
            case null -> MediaType.APPLICATION_JSON;
            case CharSequence ignored -> MediaType.TEXT_PLAIN;
            case Number ignored -> MediaType.TEXT_PLAIN;
            case Boolean ignored -> MediaType.TEXT_PLAIN;
            case Character ignored -> MediaType.TEXT_PLAIN;
            case byte[] ignored -> MediaType.APPLICATION_OCTET_STREAM;
            case java.io.InputStream ignored -> MediaType.APPLICATION_OCTET_STREAM;
            case jakarta.ws.rs.core.StreamingOutput ignored -> MediaType.APPLICATION_OCTET_STREAM;
            case java.io.File ignored -> MediaType.APPLICATION_OCTET_STREAM;
            default -> MediaType.APPLICATION_JSON;
        };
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
        if (entity != null && (contentType == null || contentType.isEmpty())) contentType = defaultContentType(entity);
        byte[] body = entity == null ? null : convertToResponseBody(entity, contentType, providers.jsonb());
        if (filtered != null) body = filtered.finish(body);
        var target = context.response().setStatusCode(response.getStatus());
        MultivaluedMap<String, Object> headers = response.getHeaders();
        if (headers != null) {
            headers.forEach((name, values) -> {
                if (values != null) {
                    var strings = values.stream().map(value -> FilterHeaders.format(
                            name.equalsIgnoreCase("Location") ? absoluteLocation(context, value) : value)).toList();
                    if (filtered != null) {
                        target.headers().set(name, strings);
                    } else {
                        String joined = String.join(",", strings);
                        if (!joined.isEmpty()) target.putHeader(name, joined);
                    }
                }
            });
        }
        if (contentType != null && !contentType.isEmpty()) target.putHeader(HttpHeaders.CONTENT_TYPE, contentType);
        applyVary(context);
        if (body == null) {
            target.end();
        } else {
            target.end(Buffer.buffer(body));
        }
    }

    /** Adds the Vary tokens that {@code Request.selectVariant} recorded, keeping any the resource already set. */
    private static void applyVary(RoutingContext context) {
        Set<String> vary = context.get(RestContexts.VARY);
        if (vary == null || vary.isEmpty()) return;
        var tokens = new java.util.LinkedHashSet<String>();
        var headers = context.response().headers();
        for (var existing : headers.getAll(HttpHeaders.VARY)) {
            for (var token : existing.split(",")) if (!token.isBlank()) tokens.add(token.trim());
        }
        tokens.addAll(vary);
        headers.set(HttpHeaders.VARY, String.join(", ", tokens));
    }

    /** A relative {@code Location} resolves against the base URI of the application, as for UriInfo. */
    private static Object absoluteLocation(RoutingContext context, Object value) {
        if (value instanceof java.net.URI uri && !uri.isAbsolute()) {
            return RestUriInfo.forRequest(context).getBaseUri().resolve(uri);
        }
        return value;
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

        return null;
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
        if (result instanceof java.io.InputStream stream) {
            try (stream) {
                return stream.readAllBytes();
            } catch (java.io.IOException failure) {
                throw new java.io.UncheckedIOException(failure);
            }
        }
        if (result instanceof jakarta.ws.rs.core.StreamingOutput streaming) {
            var buffer = new java.io.ByteArrayOutputStream();
            try {
                streaming.write(buffer);
            } catch (java.io.IOException failure) {
                throw new java.io.UncheckedIOException(failure);
            }
            return buffer.toByteArray();
        }
        if (result instanceof java.io.File file) {
            try {
                return java.nio.file.Files.readAllBytes(file.toPath());
            } catch (java.io.IOException failure) {
                throw new java.io.UncheckedIOException(failure);
            }
        }
        // Check if the content type is JSON (handles variations like application/json;charset=utf-8)
        if (isJsonContentType(contentType)) {
            if (isJsonValue(result.getClass())) {
                // Jakarta JSON Processing values already know their JSON text
                return result.toString().getBytes(StandardCharsets.UTF_8);
            }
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

    /** Recognizes a Jakarta JSON Processing value without linking the optional {@code jakarta.json} API. */
    private static boolean isJsonValue(Class<?> type) {
        for (Class<?> current = type; current != null; current = current.getSuperclass()) {
            if (current.getName().equals("jakarta.json.JsonValue")) return true;
            for (Class<?> implemented : current.getInterfaces()) {
                if (isJsonValue(implemented)) return true;
            }
        }
        return false;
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

        log.error("Error handling request: {} {}", context.request().method(), context.request().path(), exception);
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
                .putHeader(HttpHeaders.CONTENT_TYPE, MediaType.TEXT_PLAIN)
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
