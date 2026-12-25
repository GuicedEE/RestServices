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
import jakarta.ws.rs.core.SecurityContext;
import jakarta.ws.rs.core.UriInfo;
import lombok.extern.log4j.Log4j2;

import java.lang.annotation.Annotation;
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
            entry(BigInteger.class, BigInteger::new));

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
            DefaultValue defaultValue = parameter.getAnnotation(DefaultValue.class);
            if (value == null && defaultValue != null) {
                value = convertValue(defaultValue.value(), parameter.getType());
            }
            if (value == null && parameter.getType().isPrimitive()) {
                value = primitiveDefault(parameter.getType());
            }
            paramValues[i] = value;
        }

        return paramValues;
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
        if (type == UriInfo.class && parameter.isAnnotationPresent(Context.class)) {
            return RestUriInfo.forRequest(context);
        }
        if (type == SecurityContext.class && parameter.isAnnotationPresent(Context.class)) {
            return RestSecurityContext.forRequest(context);
        }

        if (parameter.isAnnotationPresent(Context.class) && RestContexts.supports(type)) {
            return RestContexts.forRequest(type, context);
        }

        for (Annotation annotation : parameter.getAnnotations()) {
            switch (annotation) {
                case PathParam path -> { return convertValue(context.pathParam(path.value()), type); }
                case QueryParam query -> { return extractQueryParameter(parameter, context, query.value()); }
                case HeaderParam header -> { return convertValue(context.request().getHeader(header.value()), type); }
                case CookieParam cookie -> {
                    var value = context.request().getCookie(cookie.value());
                    return value == null ? null : convertValue(value.getValue(), type);
                }
                case FormParam form -> { return convertValue(context.request().getFormAttribute(form.value()), type); }
                case MatrixParam matrix -> { return convertValue(findMatrixValue(context.request().path(), matrix.value()), type); }
                case BeanParam ignored -> { return null; }
                default -> {
                    // Annotations such as @DefaultValue do not identify the parameter source.
                }
            }
        }
        return extractBody(parameter, context, resolvers);
    }

    private static String findMatrixValue(String path, String name) {
        for (String segment : path.split("/")) {
            String[] matrixParams = segment.split(";");
            for (int i = 1; i < matrixParams.length; i++) {
                String[] keyValue = matrixParams[i].split("=");
                if (keyValue.length == 2 && keyValue[0].equals(name)) {
                    return keyValue[1];
                }
            }
        }
        return null;
    }

    private static Object extractBody(Parameter parameter, RoutingContext context, JsonbResolvers resolvers) {
        RequestBody body = context.body();
        var buffer = body == null ? null : body.buffer();
        if (buffer == null || buffer.length() == 0) return null;

        Class<?> targetType = parameter.getType();
        if (targetType == byte[].class) return buffer.getBytes();

        String bodyString = body.asString();
        if (bodyString == null || bodyString.isEmpty()) bodyString = buffer.toString();
        if (bodyString.isEmpty()) return null;

        Type genericType = parameter.getParameterizedType();
        log.trace("Deserializing request body to type: {} (generic: {}) from body: {}",
                targetType.getName(), genericType.getTypeName(), bodyString);
        if (targetType == String.class) {
            if (MediaType.APPLICATION_JSON.equalsIgnoreCase(context.parsedHeaders().contentType().value())) {
                JsonObject json = body.asJsonObject();
                return json.mapTo(targetType);
            }
            return bodyString;
        }

        var jsonb = resolvers.resolve(targetType, context.request().getHeader(HttpHeaders.CONTENT_TYPE));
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

    private static Object extractQueryParameter(Parameter parameter, RoutingContext context, String name) {
        Class<?> targetType = parameter.getType();
        DefaultValue defaultValue = parameter.getAnnotation(DefaultValue.class);
        String fallback = defaultValue == null ? null : defaultValue.value();
        if (targetType != List.class && targetType != Set.class && targetType != SortedSet.class) {
            String value = context.request().getParam(name);
            return convertQueryValue(value == null ? fallback : value, targetType);
        }

        if (!(parameter.getParameterizedType() instanceof ParameterizedType collectionType)) {
            throw new IllegalArgumentException("Query parameter collection requires an element type: " + parameter);
        }
        Type element = collectionType.getActualTypeArguments()[0];
        if (element instanceof ParameterizedType parameterizedElement) {
            element = parameterizedElement.getRawType();
        }
        if (!(element instanceof Class<?> elementType)) {
            throw new IllegalArgumentException("Unsupported query parameter element type: " + element);
        }

        List<String> values = context.request().params().getAll(name);
        if (values.isEmpty() && fallback != null) {
            values = List.of(fallback);
        }
        var converted = new ArrayList<Object>(values.size());
        for (String value : values) {
            converted.add(convertQueryValue(value, elementType));
        }
        if (targetType == Set.class) {
            return Collections.unmodifiableSet(new LinkedHashSet<>(converted));
        }
        if (targetType == SortedSet.class) {
            return Collections.unmodifiableSortedSet(new TreeSet<>(converted));
        }
        return Collections.unmodifiableList(converted);
    }

    private static Object convertQueryValue(String value, Class<?> type) {
        if (value == null) return null;
        try {
            Object converted = convertValue(value, type);
            if (converted == null) {
                throw new IllegalArgumentException("Cannot convert query parameter to " + type.getTypeName());
            }
            return converted;
        } catch (WebApplicationException failure) {
            throw failure;
        } catch (IllegalArgumentException | IndexOutOfBoundsException failure) {
            throw new NotFoundException(failure);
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
        if (value == null || type == String.class) return value;
        var converter = SIMPLE_CONVERTERS.get(type);
        if (converter != null) return converter.apply(value);
        return type.isEnum() ? enumValue(value, type) : convertWithFactory(value, type);
    }

    private static Enum<?> enumValue(String value, Class<?> type) {
        for (Object constant : type.getEnumConstants()) {
            Enum<?> candidate = (Enum<?>) constant;
            if (candidate.name().equals(value)) return candidate;
        }
        throw new IllegalArgumentException("No enum constant " + type.getCanonicalName() + "." + value);
    }

    private static Object convertWithFactory(String value, Class<?> type) {
        // JAX-RS 3.2 fallback: try static valueOf(String), fromString(String), then String constructor
        try {
            java.lang.reflect.Method valueOf = type.getDeclaredMethod("valueOf", String.class);
            if (java.lang.reflect.Modifier.isStatic(valueOf.getModifiers())
                    && type.isAssignableFrom(valueOf.getReturnType())) {
                return valueOf.invoke(null, value);
            }
        } catch (NoSuchMethodException ignored) {
            // Try fromString next when valueOf is absent.
        } catch (Exception e) {
            log.trace("valueOf(String) failed for type {}: {}", type.getName(), e.getMessage());
        }
        try {
            java.lang.reflect.Method fromString = type.getDeclaredMethod("fromString", String.class);
            if (java.lang.reflect.Modifier.isStatic(fromString.getModifiers())
                    && type.isAssignableFrom(fromString.getReturnType())) {
                return fromString.invoke(null, value);
            }
        } catch (NoSuchMethodException ignored) {
            // Try a String constructor when fromString is absent.
        } catch (Exception e) {
            log.trace("fromString(String) failed for type {}: {}", type.getName(), e.getMessage());
        }
        try {
            return type.getDeclaredConstructor(String.class).newInstance(value);
        } catch (NoSuchMethodException ignored) {
            // This type offers none of the supported string conversions.
        } catch (Exception e) {
            log.trace("String constructor failed for type {}: {}", type.getName(), e.getMessage());
        }

        return null;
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
