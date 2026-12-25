// SPDX-License-Identifier: Apache-2.0
package com.guicedee.rest.pathing;

import tools.jackson.databind.JavaType;
import tools.jackson.databind.ObjectMapper;
import com.guicedee.client.IGuiceContext;
import io.vertx.core.json.JsonObject;
import io.vertx.ext.web.RoutingContext;
import io.vertx.ext.web.RequestBody;
import jakarta.ws.rs.*;
import jakarta.ws.rs.core.Context;
import jakarta.ws.rs.core.HttpHeaders;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.MultivaluedMap;
import jakarta.ws.rs.core.SecurityContext;
import jakarta.ws.rs.core.UriInfo;
import lombok.extern.log4j.Log4j2;

import java.lang.annotation.Annotation;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Parameter;
import java.lang.reflect.ParameterizedType;
import java.lang.reflect.Type;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.SortedSet;
import java.util.TreeSet;
import java.util.UUID;
import java.util.function.Function;

import static com.guicedee.modules.services.jsonrepresentation.ObjectBinderKeys.DefaultObjectMapper;
import static java.util.Map.entry;

/**
 * Extracts method parameters for Jakarta REST-style endpoints.
 *
 * <p>Supports common parameter annotations like {@link PathParam},
 * {@link QueryParam}, {@link HeaderParam}, {@link CookieParam},
 * {@link FormParam}, and {@link MatrixParam}. If no annotation is present,
 * the request body is deserialized using Vert.x JSON (backed by Jackson).</p>
 */
@Log4j2
public class ParameterExtractor {
    private static final Map<Class<?>, Function<String, ?>> SIMPLE_CONVERTERS = Map.ofEntries(
            entry(int.class, Integer::valueOf), entry(Integer.class, Integer::valueOf),
            entry(long.class, Long::valueOf), entry(Long.class, Long::valueOf),
            entry(double.class, Double::valueOf), entry(Double.class, Double::valueOf),
            entry(float.class, Float::valueOf), entry(Float.class, Float::valueOf),
            entry(boolean.class, Boolean::valueOf), entry(Boolean.class, Boolean::valueOf),
            entry(short.class, Short::valueOf), entry(Short.class, Short::valueOf),
            entry(byte.class, Byte::valueOf), entry(Byte.class, Byte::valueOf),
            entry(char.class, value -> value.charAt(0)), entry(Character.class, value -> value.charAt(0)),
            entry(UUID.class, UUID::fromString), entry(BigDecimal.class, BigDecimal::new),
            entry(BigInteger.class, BigInteger::new),
            entry(java.time.LocalDate.class, java.time.LocalDate::parse),
            entry(java.time.LocalDateTime.class, java.time.LocalDateTime::parse),
            entry(java.time.LocalTime.class, java.time.LocalTime::parse),
            entry(java.time.OffsetDateTime.class, java.time.OffsetDateTime::parse),
            entry(java.time.ZonedDateTime.class, java.time.ZonedDateTime::parse),
            entry(java.time.Instant.class, java.time.Instant::parse));

    /**
     * Extracts parameters for a method from the routing context.
     *
     * @param method  The method to extract parameters for
     * @param context The routing context
     * @return An array of parameter values, aligned to method parameters
     */
    public static Object[] extractParameters(Method method, RoutingContext context) {
        return extractParameters(method, context, JsonbResolvers.EMPTY);
    }

    static Object[] extractParameters(Method method, RoutingContext context, JsonbResolvers resolvers) {
        Parameter[] parameters = method.getParameters();
        Object[] paramValues = new Object[parameters.length];

        for (int i = 0; i < parameters.length; i++) {
            Parameter parameter = parameters[i];
            Object value = extractParameter(parameter, context, resolvers);
            if (value == null && parameter.getType().isPrimitive()) {
                value = primitiveDefault(parameter.getType());
            }
            paramValues[i] = value;
        }

        return paramValues;
    }

    /** The value of a primitive type when nothing was supplied, or null for any other type. */
    static Object primitiveFallback(Class<?> type) {
        return type.isPrimitive() ? primitiveDefault(type) : null;
    }

    private static Object primitiveDefault(Class<?> type) {
        if (type == boolean.class) return false;
        if (type == char.class) return '\0';
        if (type == byte.class) return (byte) 0;
        if (type == short.class) return (short) 0;
        if (type == int.class) return 0;
        if (type == long.class) return 0L;
        if (type == float.class) return 0F;
        if (type == double.class) return 0D;
        throw new IllegalArgumentException("Not a parameter primitive: " + type);
    }

    /**
     * Extracts a single parameter value from the routing context.
     *
     * <p>The method recognizes Jakarta REST parameter annotations and performs
     * basic string-to-type conversions for primitives, boxed types, and enums.</p>
     *
     * @param parameter The parameter to extract
     * @param context   The routing context
     * @return The parameter value, or {@code null} when unavailable
     */
    private static Object extractParameter(Parameter parameter, RoutingContext context, JsonbResolvers resolvers) {
        Class<?> type = parameter.getType();
        if (type == RoutingContext.class) {
            return context;
        }
        if (type == jakarta.ws.rs.sse.SseEventSink.class && parameter.isAnnotationPresent(Context.class)) {
            return ServerSentEvents.sink(context);
        }
        if (type == jakarta.ws.rs.sse.Sse.class && parameter.isAnnotationPresent(Context.class)) {
            return ServerSentEvents.FACTORY;
        }
        if (type == UriInfo.class && parameter.isAnnotationPresent(Context.class)) {
            return RestUriInfo.forRequest(context);
        }
        if (type == SecurityContext.class && parameter.isAnnotationPresent(Context.class)) {
            return RestSecurityContext.forRequest(context);
        }

        if (parameter.isAnnotationPresent(Context.class) && RestContexts.supports(type)) {
            return RestContexts.forRequest(type, context);
        }

        try {
            Object bound = ParamBinder.bind(parameter, type, parameter.getParameterizedType(),
                    parameter.getDeclaringExecutable().getDeclaringClass(), context);
            if (bound != ParamBinder.NOT_BOUND) return bound;
        } catch (RuntimeException failure) {
            throw failure;
        } catch (Exception failure) {
            throw new IllegalStateException("Cannot bind parameter " + parameter, failure);
        }
        return extractBody(parameter, context, resolvers);
    }

    private static Object extractBody(Parameter parameter, RoutingContext context, JsonbResolvers resolvers) {
        var providers = OperationRegistry.selectedProviders(context);
        var registry = providers.registry();
        var chain = OperationRegistry.selectedChain(context, registry);
        var replaced = ResponseFilterRequest.replacedEntity(context);
        if (replaced == null && !registry.hasUserReaders() && chain.readerInterceptors().length == 0) {
            return extractPlainBody(parameter, context, resolvers, registry);
        }
        return readThroughProviders(parameter, context, resolvers, registry, chain, replaced);
    }

    /**
     * The entity of the request. Vert.x folds a URL-encoded form into the form attributes and keeps no body, so the
     * entity is put back together from the attributes when there is no body to read.
     */
    private static io.vertx.core.buffer.Buffer requestEntity(RoutingContext context) {
        RequestBody body = context.body();
        var buffer = body == null ? null : body.buffer();
        if (buffer != null && buffer.length() > 0) return buffer;
        String contentType = context.request().getHeader(HttpHeaders.CONTENT_TYPE);
        if (contentType == null || !contentType.toLowerCase(java.util.Locale.ROOT).startsWith(MediaType.APPLICATION_FORM_URLENCODED)) {
            return buffer;
        }
        var attributes = context.request().formAttributes();
        if (attributes == null || attributes.isEmpty()) return buffer;
        var pairs = new ArrayList<String>();
        attributes.forEach(entry -> pairs.add(java.net.URLEncoder.encode(entry.getKey(), java.nio.charset.StandardCharsets.UTF_8)
                + "=" + java.net.URLEncoder.encode(entry.getValue(), java.nio.charset.StandardCharsets.UTF_8)));
        return io.vertx.core.buffer.Buffer.buffer(String.join("&", pairs));
    }

    /** True for the types the standard entity providers read; every other type is read as JSON. */
    private static boolean readsStandard(Class<?> type) {
        return type == java.io.InputStream.class || javax.xml.transform.Source.class.isAssignableFrom(type)
                || type.getName().equals("jakarta.activation.DataSource") || type == java.io.Reader.class || type == java.io.File.class
                || type == MultivaluedMap.class || type == Boolean.class || type == boolean.class
                || type == Character.class || type == char.class || (type.isPrimitive() && type != void.class)
                || Number.class.isAssignableFrom(type);
    }

    private static Object extractPlainBody(Parameter parameter, RoutingContext context, JsonbResolvers resolvers,
                                           ProviderRegistry registry) {
        RequestBody body = context.body();
        var buffer = requestEntity(context);
        if (buffer == null || buffer.length() == 0) return null;

        Class<?> targetType = parameter.getType();
        if (targetType == byte[].class) return buffer.getBytes();
        Type genericType = parameter.getParameterizedType();

        if (readsStandard(targetType) && (targetType == java.io.InputStream.class || targetType == java.io.Reader.class
                || targetType == java.io.File.class || targetType == MultivaluedMap.class
                || javax.xml.transform.Source.class.isAssignableFrom(targetType)
                || targetType.getName().equals("jakarta.activation.DataSource")
                || !isJsonContentType(context.request().getHeader(HttpHeaders.CONTENT_TYPE)))) {
            var media = mediaType(context);
            var reader = registry.reader(targetType, genericType, parameter.getAnnotations(), media);
            if (reader != null) {
                try {
                    return reader.readFrom((Class) targetType, genericType, parameter.getAnnotations(), media,
                            requestHeaders(context), new java.io.ByteArrayInputStream(buffer.getBytes()));
                } catch (java.io.IOException failure) {
                    throw sneaky(failure);
                }
            }
        }

        String bodyString = body != null && body.buffer() == buffer ? body.asString() : buffer.toString();
        if (bodyString == null || bodyString.isEmpty()) bodyString = buffer.toString();
        if (bodyString.isEmpty()) return null;

        log.trace("Deserializing request body to type: {} (generic: {}) from body: {}",
                targetType.getName(), genericType.getTypeName(), bodyString);
        if (targetType == String.class) return bodyString;
        return decodeEntity(bodyString, targetType, genericType, context.request().getHeader(HttpHeaders.CONTENT_TYPE), resolvers);
    }

    private static boolean isJsonContentType(String contentType) {
        if (contentType == null) return false;
        String lower = contentType.toLowerCase(java.util.Locale.ROOT);
        return lower.contains("json");
    }

    private static MediaType mediaType(RoutingContext context) {
        String contentType = context.request().getHeader(HttpHeaders.CONTENT_TYPE);
        if (contentType == null || contentType.isBlank()) return MediaType.APPLICATION_OCTET_STREAM_TYPE;
        return MediaType.valueOf(contentType);
    }

    private static MultivaluedMap<String, String> requestHeaders(RoutingContext context) {
        var headers = new FilterHeaders<String>();
        context.request().headers().forEach(entry -> headers.add(entry.getKey(), entry.getValue()));
        return headers;
    }

    @SuppressWarnings("unchecked")
    private static <E extends Throwable> RuntimeException sneaky(Throwable failure) throws E {
        throw (E) failure;
    }

    /** Reads the request entity through the application's entity providers and reader interceptors. */
    @SuppressWarnings({"unchecked", "rawtypes"})
    private static Object readThroughProviders(Parameter parameter, RoutingContext context, JsonbResolvers resolvers,
                                               ProviderRegistry registry, ProviderRegistry.RouteChain chain,
                                               java.io.InputStream replaced) {
        java.io.InputStream stream = replaced;
        if (stream == null) {
            var buffer = requestEntity(context);
            // a reader is consulted even without a body: it may take the entity from elsewhere, as the headers
            stream = buffer == null || buffer.length() == 0 ? java.io.InputStream.nullInputStream()
                    : new java.io.ByteArrayInputStream(buffer.getBytes());
        }
        var media = mediaType(context);
        EntityInterceptors.Reading terminal = (type, generic, annotations, wanted, headers, input) -> {
            var reader = registry.reader(type, generic, annotations, wanted);
            if (reader != null) return reader.readFrom((Class) type, generic, annotations, wanted, headers, input);
            if (!(wanted.isWildcardType() || wanted.isWildcardSubtype() && wanted.getType().equals("application")
                    || isJsonContentType(wanted.toString()) || wanted.getType().equals("text"))) {
                throw new NotSupportedException();
            }
            byte[] bytes = input.readAllBytes();
            if (bytes.length == 0) return null;
            String text = new String(bytes, StandardProviders.charset(wanted));
            return decodeEntity(text, type, generic, wanted.toString(), resolvers);
        };
        var reading = new EntityInterceptors.Reader(chain.readerInterceptors(), RequestProperties.of(context),
                parameter.getType(), parameter.getParameterizedType(), parameter.getAnnotations(), media,
                requestHeaders(context), stream, terminal);
        try {
            return reading.proceed();
        } catch (java.io.IOException failure) {
            throw sneaky(failure);
        }
    }

    /** Decodes JSON (or a convertible text) into the entity type with the application's JSON-B or the managed Jackson. */
    static Object decodeEntity(String bodyString, Class<?> targetType, Type genericType, String contentType,
                               JsonbResolvers resolvers) {
        if (targetType == String.class) return bodyString;
        var jsonb = resolvers.resolve(targetType, contentType);
        if (jsonb != null) return jsonb.fromJson(bodyString, genericType);
        try {
            ObjectMapper mapper = IGuiceContext.get(DefaultObjectMapper);
            JavaType javaType = mapper.getTypeFactory().constructType(genericType);
            return mapper.readValue(bodyString, javaType);
        } catch (Exception failure) {
            log.error("Failed to deserialize request body to type: {} from body: {}",
                    targetType.getName(), bodyString, failure);
            return convertValue(bodyString, targetType);
        }
    }

    /**
     * Converts a string value to the specified Java type.
     *
     * <p>Only a small set of simple types is supported. For complex types, a
     * {@link jakarta.ws.rs.ext.MessageBodyReader} would be required.</p>
     *
     * @param value The string value
     * @param type  The target type
     * @return The converted value, or {@code null} when conversion is unsupported
     */
    private static Object convertValue(String value, Class<?> type) {
        try {
            return convertParameter(value, type);
        } catch (RuntimeException failure) {
            log.trace("Cannot convert {} to {}: {}", value, type.getName(), failure.getMessage());
            return null;
        }
    }

    /**
     * Converts a parameter string to a type with the specification rules: primitives and their wrappers, a static
     * {@code valueOf(String)} or {@code fromString(String)} method (an enum prefers {@code fromString}) or a
     * {@code String} constructor. Failures raised by the conversion propagate as runtime exceptions.
     *
     * @return the converted value, or {@code null} when the type offers no string conversion
     */
    static Object convertParameter(String value, Class<?> type) {
        if (value == null || type == String.class) return value;
        var converter = SIMPLE_CONVERTERS.get(type);
        if (converter != null) return converter.apply(value);
        // WebApplicationException is the application's own answer and wins at once. Any other failure falls through to the
        // next conversion, and the first of them is reported when none of the conversions succeeds.
        RuntimeException first = null;
        var plan = CONVERSIONS.get(type);
        for (Method factory : plan.factories()) {
            try {
                return invoke(() -> factory.invoke(null, value));
            } catch (WebApplicationException web) {
                throw web;
            } catch (RuntimeException failure) {
                if (first == null) first = failure;
            }
        }
        if (type.isEnum()) {
            try {
                return enumValue(value, type);
            } catch (RuntimeException failure) {
                throw first != null ? first : failure;
            }
        }
        if (plan.constructor() != null) {
            try {
                return invoke(() -> plan.constructor().newInstance(value));
            } catch (WebApplicationException web) {
                throw web;
            } catch (RuntimeException failure) {
                if (first == null) first = failure;
            }
        }
        if (first != null) throw first;
        return null;
    }

    /** What a type offers for conversion from a string, found once per type instead of once per request. */
    private record ConversionPlan(Method[] factories, java.lang.reflect.Constructor<?> constructor) {}

    private static final ClassValue<ConversionPlan> CONVERSIONS = new ClassValue<>() {
        @Override
        protected ConversionPlan computeValue(Class<?> type) {
            RestDiagnostics.CONVERSION_PLANS.incrementAndGet();
            var factories = new ArrayList<Method>();
            for (String name : type.isEnum() ? new String[]{"fromString"} : new String[]{"valueOf", "fromString"}) {
                Method factory = factory(type, name);
                if (factory != null) factories.add(factory);
            }
            java.lang.reflect.Constructor<?> constructor = null;
            if (!type.isEnum()) {
                try {
                    var candidate = type.getDeclaredConstructor(String.class);
                    if (java.lang.reflect.Modifier.isPublic(candidate.getModifiers())) constructor = candidate;
                } catch (NoSuchMethodException ignored) {
                    // This type offers none of the supported string conversions.
                }
            }
            return new ConversionPlan(factories.toArray(Method[]::new), constructor);
        }
    };

    private static Enum<?> enumValue(String value, Class<?> type) {
        for (Object constant : type.getEnumConstants()) {
            Enum<?> candidate = (Enum<?>) constant;
            if (candidate.name().equals(value)) return candidate;
        }
        throw new IllegalArgumentException("No enum constant " + type.getCanonicalName() + "." + value);
    }

    private static Method factory(Class<?> type, String name) {
        try {
            Method method = type.getMethod(name, String.class);
            return java.lang.reflect.Modifier.isStatic(method.getModifiers())
                    && type.isAssignableFrom(method.getReturnType()) ? method : null;
        } catch (NoSuchMethodException absent) {
            return null;
        }
    }

    private interface Conversion {
        Object call() throws Exception;
    }

    private static Object invoke(Conversion conversion) {
        try {
            return conversion.call();
        } catch (InvocationTargetException failure) {
            Throwable cause = failure.getCause();
            if (cause instanceof RuntimeException runtime) throw runtime;
            throw new IllegalArgumentException(cause);
        } catch (Exception failure) {
            throw new IllegalArgumentException(failure);
        }
    }

    /**
     * Describes how each parameter in a method is sourced.
     *
     * @param method The method to describe
     * @return A list of parameter metadata
     */
    public static List<ParameterInfo> getParameterInfo(Method method) {
        Parameter[] parameters = method.getParameters();
        List<ParameterInfo> parameterInfos = new ArrayList<>();

        for (Parameter parameter : parameters) {
            ParameterType type = ParameterType.BODY; // Default to body
            String name = parameter.getName();

            for (Annotation annotation : parameter.getAnnotations()) {
                if (annotation instanceof PathParam) {
                    type = ParameterType.PATH;
                    name = ((PathParam) annotation).value();
                } else if (annotation instanceof QueryParam) {
                    type = ParameterType.QUERY;
                    name = ((QueryParam) annotation).value();
                } else if (annotation instanceof HeaderParam) {
                    type = ParameterType.HEADER;
                    name = ((HeaderParam) annotation).value();
                } else if (annotation instanceof CookieParam) {
                    type = ParameterType.COOKIE;
                    name = ((CookieParam) annotation).value();
                } else if (annotation instanceof FormParam) {
                    type = ParameterType.FORM;
                    name = ((FormParam) annotation).value();
                } else if (annotation instanceof MatrixParam) {
                    type = ParameterType.MATRIX;
                    name = ((MatrixParam) annotation).value();
                } else if (annotation instanceof BeanParam) {
                    type = ParameterType.BEAN;
                }
            }

            parameterInfos.add(new ParameterInfo(name, type, parameter.getType()));
        }

        return parameterInfos;
    }

    /**
     * Enumerates supported parameter sources.
     */
    public enum ParameterType {
        PATH,
        QUERY,
        HEADER,
        COOKIE,
        FORM,
        MATRIX,
        BEAN,
        BODY
    }

    /**
     * Describes a single parameter's name, source type, and Java type.
     */
    public static class ParameterInfo {
        private final String name;
        private final ParameterType type;
        private final Class<?> javaType;

        /**
         * Creates a parameter descriptor.
         *
         * @param name     The parameter name or annotation value
         * @param type     The parameter source type
         * @param javaType The Java type of the parameter
         */
        public ParameterInfo(String name, ParameterType type, Class<?> javaType) {
            this.name = name;
            this.type = type;
            this.javaType = javaType;
        }

        /**
         * @return The parameter name or annotation value
         */
        public String getName() {
            return name;
        }

        /**
         * @return The parameter source type
         */
        public ParameterType getType() {
            return type;
        }

        /**
         * @return The Java type of the parameter
         */
        public Class<?> getJavaType() {
            return javaType;
        }
    }
}
