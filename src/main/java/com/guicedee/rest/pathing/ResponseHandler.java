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
        if (result == null && ServerSentEvents.owns(context)) return;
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
            String contentType = result == null ? null : responseContentType(context, result, method, providers);
            if (result instanceof Response || filtered || customWriting(context, providers)) {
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

    private static String responseContentType(RoutingContext context, Object result, Method method,
                                              RestProviders providers) {
        String type = getContentType(context, method);
        if (result instanceof Response) return type;
        if (type == null) return writerContentType(context, result, method, providers);
        // bytes declared as JSON are binary, but an explicitly requested media type is honoured as it was asked for
        return result instanceof byte[] && isJsonContentType(type) && !requested(context)
                ? MediaType.APPLICATION_OCTET_STREAM : type;
    }

    /** True when the request itself asked for a concrete media type. */
    private static boolean requested(RoutingContext context) {
        if (context.request().getHeader(HttpHeaders.ACCEPT) == null) return false;
        String negotiated = context.get(OperationRegistry.NEGOTIATED_MEDIA_TYPE);
        if (negotiated == null) negotiated = context.getAcceptableContentType();
        return negotiated != null && !negotiated.contains("*");
    }

    /** The media type an application entity writer declares for the entity, else the standard default. */
    private static String writerContentType(RoutingContext context, Object entity, Method method,
                                            RestProviders providers) {
        var registry = providers.registry();
        if (registry.hasUserWriters()) {
            var accepted = new java.util.ArrayList<MediaType>();
            for (var header : context.parsedHeaders().accept()) accepted.add(MediaType.valueOf(header.rawValue()));
            var produced = registry.producedType(entity, entityType(method, entity), accepted);
            if (produced != null) return produced.toString();
        }
        return defaultContentType(entity);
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
        if (entity != null && (contentType == null || contentType.isEmpty() || media != null && media.isWildcardType()
                || media != null && media.isWildcardSubtype() && !media.getType().equals("*"))) {
            contentType = writerContentType(context, entity, method, providers);
        }
        MultivaluedMap<String, Object> headers = response.getHeaders();
        byte[] body;
        if (entity == null) {
            body = null;
        } else if (customWriting(context, providers)) {
            var written = writeEntity(context, response, entity, contentType, method, providers);
            body = written.body();
            headers = written.headers();
            contentType = written.contentType();
        } else {
            body = convertToResponseBody(entity, contentType, providers.jsonb());
        }
        if (filtered != null) body = filtered.finish(body);
        var target = context.response().setStatusCode(response.getStatus());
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

    /** True when entity providers or interceptors, not just the built-in handling, take part in writing entities. */
    private static boolean customWriting(RoutingContext context, RestProviders providers) {
        var registry = providers.registry();
        if (registry.hasUserWriters()) return true;
        return OperationRegistry.selectedChain(context, registry).writerInterceptors().length > 0;
    }

    private record Written(byte[] body, String contentType, MultivaluedMap<String, Object> headers) {}

    /** Writes an entity through the registered entity providers and the writer interceptors of the route. */
    @SuppressWarnings({"unchecked", "rawtypes"})
    private static Written writeEntity(RoutingContext context, Response response, Object entity, String contentType,
                                       Method method, RestProviders providers) throws Exception {
        var registry = providers.registry();
        var chain = OperationRegistry.selectedChain(context, registry);
        var headers = new FilterHeaders<Object>();
        if (response.getHeaders() != null) response.getHeaders().forEach((name, values) -> headers.put(name, new java.util.ArrayList<>(values)));
        var media = MediaType.valueOf(contentType);
        // a wildcard cannot be sent as the Content-Type of an entity the application provides the writers for
        if (media.isWildcardType() || media.isWildcardSubtype()) throw new jakarta.ws.rs.NotAcceptableException();
        var generic = com.guicedee.rest.implementations.GuicedRuntimeDelegate.responseEntityType(response);
        if (generic == null) generic = entityType(method, entity);
        var annotations = response.hasEntity() && response.getEntity() != null && method != null
                ? methodAnnotations(method) : NO_ANNOTATIONS;
        var supplied = com.guicedee.rest.implementations.GuicedRuntimeDelegate.responseEntityAnnotations(response);
        if (supplied.length > 0) annotations = supplied;
        var out = new java.io.ByteArrayOutputStream();
        EntityInterceptors.Writing terminal = (value, type, genericType, entityAnnotations, wanted, header, stream) -> {
            if (value == null) return;
            var writer = registry.writer(type, genericType, entityAnnotations, wanted);
            if (writer != null) {
                writer.writeTo(value, type, genericType, entityAnnotations, wanted, header, stream);
            } else {
                stream.write(convertToResponseBody(value, wanted.toString(), providers.jsonb()));
            }
        };
        var writing = new EntityInterceptors.Writer(chain.writerInterceptors(), RequestProperties.of(context), entity,
                entity.getClass(), generic, annotations, media, headers, out, terminal);
        writing.proceed();
        out.flush();
        var finalMedia = writing.mediaType();
        return new Written(out.toByteArray(), finalMedia == null ? contentType : finalMedia.toString(), headers);
    }

    private static final java.lang.annotation.Annotation[] NO_ANNOTATIONS = new java.lang.annotation.Annotation[0];
    private static final java.util.Map<Method, java.lang.annotation.Annotation[]> METHOD_ANNOTATIONS =
            new java.util.concurrent.ConcurrentHashMap<>();

    /** The annotations of a resource method, read once; {@code Method.getAnnotations()} copies them on every call. */
    private static java.lang.annotation.Annotation[] methodAnnotations(Method method) {
        return METHOD_ANNOTATIONS.computeIfAbsent(method, Method::getAnnotations);
    }

    /** The generic type of an entity: the declared return type when it describes the entity, else its class. */
    private static java.lang.reflect.Type entityType(Method method, Object entity) {
        if (method != null) {
            var declared = method.getGenericReturnType();
            Class<?> raw = declared instanceof Class<?> type ? type
                    : declared instanceof java.lang.reflect.ParameterizedType parameterized
                    && parameterized.getRawType() instanceof Class<?> rawType ? rawType : null;
            if (raw != null && raw != Object.class && raw.isInstance(entity)) return declared;
        }
        return entity.getClass();
    }

    /** Writes a response a filter aborted the request with. */
    static void writeAborted(RoutingContext context, Response response, RestProviders providers, Method method) {
        try {
            writeResponse(context, response, errorEntityType(response), providers, method);
        } catch (Exception failure) {
            handleException(context, failure, providers);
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
    static byte[] convertToResponseBody(Object result, String contentType, JsonbResolvers resolvers) {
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
        if (result instanceof java.io.Reader || result instanceof javax.xml.transform.Source
                || isDataSource(result) || (result instanceof MultivaluedMap<?, ?>
                && MediaType.APPLICATION_FORM_URLENCODED.equals(contentType))) {
            var writer = ProviderRegistry.EMPTY.writer(result.getClass(), result.getClass(), new java.lang.annotation.Annotation[0],
                    MediaType.valueOf(contentType));
            if (writer != null) {
                var buffer = new java.io.ByteArrayOutputStream();
                try {
                    writer.writeTo(result, result.getClass(), result.getClass(), new java.lang.annotation.Annotation[0],
                            MediaType.valueOf(contentType), new FilterHeaders<>(), buffer);
                } catch (java.io.IOException failure) {
                    throw new java.io.UncheckedIOException(failure);
                }
                return buffer.toByteArray();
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
        } else if (result instanceof CharSequence || result instanceof Number || result instanceof Boolean
                || result instanceof Character) {
            // The standard providers write text, numbers and booleans as they are for any non-JSON media type
            return result.toString().getBytes(StandardCharsets.UTF_8);
        } else {
            // For other content types, try JSON encoding as a sensible default
            return encodeJson(result);
        }
    }

    /** Recognizes a {@code jakarta.activation.DataSource} without linking the optional activation API. */
    private static boolean isDataSource(Object entity) {
        for (Class<?> current = entity.getClass(); current != null; current = current.getSuperclass()) {
            for (Class<?> implemented : current.getInterfaces()) {
                if (implemented.getName().equals("jakarta.activation.DataSource")) return true;
            }
        }
        return false;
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
        var failureResponse = context.response().setStatusCode(statusCode);
        if (failure instanceof WebApplicationException web && web.getResponse().getHeaders() != null) {
            // the headers the application put on the exception's response, such as Retry-After or Allow
            web.getResponse().getStringHeaders().forEach((name, values) -> {
                if (!name.equalsIgnoreCase(HttpHeaders.CONTENT_TYPE) && !name.equalsIgnoreCase(HttpHeaders.CONTENT_LENGTH)) {
                    failureResponse.putHeader(name, String.join(",", values));
                }
            });
        }
        failureResponse.putHeader(HttpHeaders.CONTENT_TYPE, MediaType.TEXT_PLAIN).end(message);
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
