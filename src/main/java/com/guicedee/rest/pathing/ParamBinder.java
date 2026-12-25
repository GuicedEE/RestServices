// SPDX-License-Identifier: Apache-2.0
package com.guicedee.rest.pathing;

import io.vertx.ext.web.RoutingContext;
import jakarta.ws.rs.BadRequestException;
import jakarta.ws.rs.BeanParam;
import jakarta.ws.rs.CookieParam;
import jakarta.ws.rs.DefaultValue;
import jakarta.ws.rs.Encoded;
import jakarta.ws.rs.FormParam;
import jakarta.ws.rs.HeaderParam;
import jakarta.ws.rs.MatrixParam;
import jakarta.ws.rs.NotFoundException;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.QueryParam;
import jakarta.ws.rs.WebApplicationException;
import jakarta.ws.rs.core.PathSegment;

import java.lang.reflect.AnnotatedElement;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.lang.reflect.ParameterizedType;
import java.lang.reflect.Type;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.SortedSet;
import java.util.TreeSet;

/**
 * Binds the Jakarta REST parameter annotations (path, query, matrix, header, cookie and form parameters, bean
 * parameters) to resource method parameters, resource fields, resource setters and bean constructors.
 *
 * <p>Values are converted with the rules of the specification: primitives, types with a {@code String} constructor or
 * a static {@code valueOf}/{@code fromString} method, and {@code List}, {@code Set} and {@code SortedSet} of them. A
 * value that cannot be converted fails the request with 404 for path, query and matrix parameters and 400 for header,
 * cookie and form parameters, unless the conversion itself raised a {@link WebApplicationException}.</p>
 */
final class ParamBinder {
    /** Marks an element that carries no parameter annotation. */
    static final Object NOT_BOUND = new Object();

    private enum Kind { PATH, QUERY, MATRIX, HEADER, COOKIE, FORM, BEAN }

    private record Spec(Kind kind, String name, String defaultValue, boolean encoded) {}

    private static final ClassValue<List<Field>> FIELDS = new ClassValue<>() {
        @Override
        protected List<Field> computeValue(Class<?> type) {
            var fields = new ArrayList<Field>();
            for (Class<?> owner = type; owner != null && owner != Object.class; owner = owner.getSuperclass()) {
                for (var field : owner.getDeclaredFields()) {
                    if (Modifier.isStatic(field.getModifiers()) || spec(field, owner) == null) continue;
                    if (!field.trySetAccessible()) {
                        throw new IllegalStateException("Open " + owner.getPackageName()
                                + " to com.guicedee.rest to bind the parameter field " + field);
                    }
                    fields.add(field);
                }
            }
            return List.copyOf(fields);
        }
    };

    private static final ClassValue<List<Method>> SETTERS = new ClassValue<>() {
        @Override
        protected List<Method> computeValue(Class<?> type) {
            var setters = new ArrayList<Method>();
            for (var method : type.getMethods()) {
                if (Modifier.isStatic(method.getModifiers()) || method.getParameterCount() != 1
                        || !method.getName().startsWith("set")) continue;
                if (spec(method, method.getDeclaringClass()) != null) setters.add(method);
            }
            return List.copyOf(setters);
        }
    };

    private ParamBinder() {}

    private static final ClassValue<Boolean> BOUND_CONSTRUCTOR = new ClassValue<>() {
        @Override
        protected Boolean computeValue(Class<?> type) {
            for (var constructor : type.getConstructors()) {
                if (constructor.getParameterCount() > 0 && allAnnotated(constructor)
                        && java.util.Arrays.stream(constructor.getAnnotations()).noneMatch(a -> a.annotationType().getSimpleName().equals("Inject"))) return true;
            }
            return false;
        }
    };

    /** True when the class is created through a public constructor whose parameters are all request parameters. */
    static boolean hasBoundConstructor(Class<?> type) {
        return BOUND_CONSTRUCTOR.get(type);
    }

    /** Creates a resource through its parameter-annotated constructor. */
    static Object construct(Class<?> type, RoutingContext context) throws Exception {
        return bean(type, context);
    }

    /** True when the class has parameter fields or setters, so its instances cannot be shared between requests. */
    static boolean hasMemberParameters(Class<?> type) {
        return !FIELDS.get(type).isEmpty() || !SETTERS.get(type).isEmpty();
    }

    /** Binds the parameter fields and setters of a resource or bean instance. */
    static void inject(Object instance, RoutingContext context) throws Exception {
        if (instance == null) return;
        var type = instance.getClass();
        for (var field : FIELDS.get(type)) {
            Object value = bind(field, field.getType(), field.getGenericType(), field.getDeclaringClass(), context);
            if (value == NOT_BOUND) continue;
            if (value == null && field.getType().isPrimitive()) continue;
            field.set(instance, value);
        }
        for (var setter : SETTERS.get(type)) {
            var parameter = setter.getParameters()[0];
            Object value = bind(setter, parameter.getType(), parameter.getParameterizedType(),
                    setter.getDeclaringClass(), context);
            if (value == NOT_BOUND || value == null && parameter.getType().isPrimitive()) continue;
            setter.invoke(instance, value);
        }
    }

    /**
     * Resolves the value for an annotated element.
     *
     * @return the value, or {@link #NOT_BOUND} when the element has no parameter annotation
     */
    static Object bind(AnnotatedElement element, Class<?> rawType, Type genericType, Class<?> owner,
                       RoutingContext context) throws Exception {
        var resolved = resolved(element, owner);
        var spec = resolved.spec();
        if (spec == null) return NOT_BOUND;
        if (spec.kind() == Kind.BEAN) return bean(rawType, context);
        if (spec.kind() == Kind.PATH && rawType == PathSegment.class) return pathSegment(spec, context);
        boolean collection = rawType == List.class || rawType == Set.class || rawType == SortedSet.class
                || rawType == Collection.class;
        var registry = OperationRegistry.selectedProviders(context).registry();
        return convert(values(spec, context, collection), rawType, genericType, spec,
                registry.hasConverters() ? registry : null, resolved.annotations());
    }

    private record SpecKey(AnnotatedElement element, Class<?> owner) {}

    /** A resolved annotation lookup: the spec, or none when the element carries no parameter annotation. */
    private record Resolved(Spec spec, java.lang.annotation.Annotation[] annotations) {}

    private static final java.util.Map<SpecKey, Resolved> SPECS = new java.util.concurrent.ConcurrentHashMap<>();

    /** The parameter annotation of an element, read once per element instead of once per request. */
    private static Spec spec(AnnotatedElement element, Class<?> owner) {
        return resolved(element, owner).spec();
    }

    private static Resolved resolved(AnnotatedElement element, Class<?> owner) {
        var key = new SpecKey(element, owner);
        var found = SPECS.get(key);
        if (found == null) {
            found = new Resolved(readSpec(element, owner), element.getAnnotations());
            SPECS.put(key, found);
        }
        return found;
    }

    private static Spec readSpec(AnnotatedElement element, Class<?> owner) {
        boolean encoded = element.isAnnotationPresent(Encoded.class) || owner.isAnnotationPresent(Encoded.class);
        if (element instanceof java.lang.reflect.Parameter parameter) {
            var executable = parameter.getDeclaringExecutable();
            encoded |= executable.isAnnotationPresent(Encoded.class);
        }
        var defaults = element.getAnnotation(DefaultValue.class);
        String fallback = defaults == null ? null : defaults.value();
        if (element.getAnnotation(PathParam.class) instanceof PathParam path) {
            return new Spec(Kind.PATH, path.value(), fallback, encoded);
        }
        if (element.getAnnotation(QueryParam.class) instanceof QueryParam query) {
            return new Spec(Kind.QUERY, query.value(), fallback, encoded);
        }
        if (element.getAnnotation(MatrixParam.class) instanceof MatrixParam matrix) {
            return new Spec(Kind.MATRIX, matrix.value(), fallback, encoded);
        }
        if (element.getAnnotation(HeaderParam.class) instanceof HeaderParam header) {
            return new Spec(Kind.HEADER, header.value(), fallback, false);
        }
        if (element.getAnnotation(CookieParam.class) instanceof CookieParam cookie) {
            return new Spec(Kind.COOKIE, cookie.value(), fallback, false);
        }
        if (element.getAnnotation(FormParam.class) instanceof FormParam form) {
            return new Spec(Kind.FORM, form.value(), fallback, encoded);
        }
        if (element.isAnnotationPresent(BeanParam.class)) return new Spec(Kind.BEAN, null, null, false);
        return null;
    }

    private static List<String> values(Spec spec, RoutingContext context, boolean collection) {
        var request = context.request();
        boolean decode = !spec.encoded();
        var found = switch (spec.kind()) {
            case PATH -> decode ? decodedPath(spec, context, collection) : encodedPath(spec, context);
            case QUERY -> {
                if (!decode) yield RestUriInfo.forRequest(context).getQueryParameters(false).get(spec.name());
                var params = request.params();
                yield params == null ? null : params.getAll(spec.name());
            }
            case MATRIX -> matrix(spec, request.path());
            case HEADER -> {
                var headers = collection ? request.headers() : null;
                if (headers != null) yield headers.getAll(spec.name());
                String value = request.getHeader(spec.name());
                yield value == null ? null : List.of(value);
            }
            case COOKIE -> {
                var cookie = request.getCookie(spec.name());
                yield cookie == null ? null : List.of(cookie.getValue());
            }
            case FORM -> {
                var attributes = collection ? request.formAttributes() : null;
                List<String> values;
                if (attributes != null) {
                    values = attributes.getAll(spec.name());
                } else {
                    String value = request.getFormAttribute(spec.name());
                    values = value == null ? null : List.of(value);
                }
                yield values == null || decode ? values : values.stream().map(ParamBinder::encode).toList();
            }
            case BEAN -> null;
        };
        return found == null ? List.of() : found;
    }

    private static List<String> matrix(Spec spec, String path) {
        var values = new ArrayList<String>();
        if (path == null) return values;
        for (String segment : path.split("/")) {
            String[] parameters = segment.split(";");
            for (int i = 1; i < parameters.length; i++) {
                int equals = parameters[i].indexOf('=');
                if (equals <= 0) continue;
                String name = parameters[i].substring(0, equals);
                if (!spec.encoded()) name = decodeText(name);
                if (!name.equals(spec.name())) continue;
                String value = parameters[i].substring(equals + 1);
                values.add(spec.encoded() ? value : decodeText(value));
            }
        }
        return values;
    }

    private static String decodeText(String value) {
        return java.net.URLDecoder.decode(value.replace("+", "%2B"), StandardCharsets.UTF_8);
    }

    private static List<String> decodedPath(Spec spec, RoutingContext context, boolean collection) {
        if (collection) {
            java.util.Map<String, List<String>> repeated = context.get(OperationRegistry.PATH_VALUES);
            var all = repeated == null ? null : repeated.get(spec.name());
            if (all != null) return all;
        }
        String value = context.pathParam(spec.name());
        return value == null ? null : List.of(value);
    }

    /** The value a path parameter matched, as it was written in the request URI. */
    private static List<String> encodedPath(Spec spec, RoutingContext context) {
        var uri = RestUriInfo.forRequest(context);
        var decoded = uri.getPathParameters(true).get(spec.name());
        if (decoded == null) return null;
        var segments = uri.getPathSegments(false);
        var result = new ArrayList<String>();
        for (String value : decoded) {
            String raw = null;
            for (PathSegment segment : segments) {
                if (java.net.URLDecoder.decode(segment.getPath().replace("+", "%2B"), StandardCharsets.UTF_8)
                        .equals(value)) {
                    raw = segment.getPath();
                }
            }
            result.add(raw != null ? raw
                    : jakarta.ws.rs.core.UriBuilder.fromPath("{value}").build(value).toString());
        }
        return result;
    }

    /** The matched segment, with its matrix parameters. */
    private static Object pathSegment(Spec spec, RoutingContext context) {
        var uri = RestUriInfo.forRequest(context);
        var values = uri.getPathParameters(true).get(spec.name());
        if (values == null || values.isEmpty()) return null;
        String value = values.getLast();
        PathSegment found = null;
        for (PathSegment segment : uri.getPathSegments(!spec.encoded())) {
            if (segment.getPath().equals(value)) found = segment;
        }
        if (found != null) return found;
        return new PathSegment() {
            @Override
            public String getPath() {
                return value;
            }

            @Override
            public jakarta.ws.rs.core.MultivaluedMap<String, String> getMatrixParameters() {
                return new jakarta.ws.rs.core.MultivaluedHashMap<>();
            }
        };
    }

    private static String encode(String value) {
        return java.net.URLEncoder.encode(value, StandardCharsets.UTF_8);
    }

    private static Object convert(List<String> values, Class<?> rawType, Type genericType, Spec spec,
                                  ProviderRegistry registry, java.lang.annotation.Annotation[] annotations) {
        boolean collection = rawType == List.class || rawType == Set.class || rawType == SortedSet.class
                || rawType == Collection.class;
        if (!collection) {
            String value = values.isEmpty() ? spec.defaultValue() : values.getFirst();
            if (value == null) return rawType.isPrimitive() ? null : null;
            return convertOne(value, rawType, genericType, spec, registry, annotations);
        }
        if (!(genericType instanceof ParameterizedType parameterized)) {
            throw new IllegalArgumentException("Query parameter collection requires an element type: " + spec);
        }
        Type argument = parameterized.getActualTypeArguments()[0];
        if (argument instanceof ParameterizedType nested) argument = nested.getRawType();
        if (!(argument instanceof Class<?> element)) {
            throw new IllegalArgumentException("Unsupported query parameter element type: " + argument);
        }
        var sources = values.isEmpty() && spec.defaultValue() != null ? List.of(spec.defaultValue()) : values;
        var converted = new ArrayList<Object>(sources.size());
        for (String value : sources) converted.add(convertOne(value, element, argument, spec, registry, annotations));
        if (rawType == Set.class) return Collections.unmodifiableSet(new LinkedHashSet<>(converted));
        if (rawType == SortedSet.class) return Collections.unmodifiableSortedSet(new TreeSet<>(converted));
        return Collections.unmodifiableList(converted);
    }

    private static Object convertOne(String value, Class<?> type, Type generic, Spec spec, ProviderRegistry registry,
                                     java.lang.annotation.Annotation[] annotations) {
        try {
            if (registry != null) {
                var converter = registry.converter(type, generic, annotations);
                if (converter != null) return converter.fromString(value);
            }
            Object converted = ParameterExtractor.convertParameter(value, type);
            if (converted == null && !type.isPrimitive()) {
                throw new IllegalArgumentException("No conversion from String to " + type.getName());
            }
            return converted;
        } catch (WebApplicationException failure) {
            throw failure;
        } catch (RuntimeException failure) {
            return fail(spec, failure);
        }
    }

    private static Object fail(Spec spec, Throwable cause) {
        switch (spec.kind()) {
            case PATH, QUERY, MATRIX -> throw new NotFoundException(cause);
            default -> throw new BadRequestException(cause);
        }
    }

    /** The constructor a bean is created with and how each of its parameters is supplied, decided once per class. */
    private record BeanPlan(Constructor<?> constructor, java.lang.reflect.Parameter[] parameters, boolean[] contexts) {}

    private static final ClassValue<BeanPlan> BEANS = new ClassValue<>() {
        @Override
        protected BeanPlan computeValue(Class<?> type) {
            RestDiagnostics.BEAN_PLANS.incrementAndGet();
            Constructor<?> chosen = null;
            for (var constructor : type.getConstructors()) {
                if (chosen == null || constructor.getParameterCount() > chosen.getParameterCount()) {
                    if (constructor.getParameterCount() == 0 || allAnnotated(constructor)) chosen = constructor;
                }
            }
            if (chosen == null) {
                try {
                    chosen = type.getDeclaredConstructor();
                } catch (NoSuchMethodException failure) {
                    throw new IllegalStateException(failure);
                }
                chosen.setAccessible(true);
            }
            var parameters = chosen.getParameters();
            var contexts = new boolean[parameters.length];
            for (int i = 0; i < parameters.length; i++) contexts[i] = isContext(parameters[i]);
            return new BeanPlan(chosen, parameters, contexts);
        }
    };

    private static Object bean(Class<?> type, RoutingContext context) throws Exception {
        var plan = BEANS.get(type);
        var chosen = plan.constructor();
        var parameters = plan.parameters();
        var arguments = new Object[parameters.length];
        for (int i = 0; i < parameters.length; i++) {
            Object value = plan.contexts()[i] ? contextValue(parameters[i].getType(), context)
                    : bind(parameters[i], parameters[i].getType(), parameters[i].getParameterizedType(), type, context);
            arguments[i] = value == NOT_BOUND || value == null && parameters[i].getType().isPrimitive()
                    ? ParameterExtractor.primitiveFallback(parameters[i].getType()) : value;
        }
        Object instance;
        try {
            instance = chosen.newInstance(arguments);
        } catch (InvocationTargetException failure) {
            if (failure.getCause() instanceof WebApplicationException web) throw web;
            throw failure;
        }
        inject(instance, context);
        RestUriInfo.inject(instance);
        return instance;
    }

    private static boolean allAnnotated(Constructor<?> constructor) {
        for (var parameter : constructor.getParameters()) {
            if (spec(parameter, constructor.getDeclaringClass()) == null && !isContext(parameter)) return false;
        }
        return true;
    }

    private static boolean isContext(java.lang.reflect.Parameter parameter) {
        if (!parameter.isAnnotationPresent(jakarta.ws.rs.core.Context.class)) return false;
        var type = parameter.getType();
        return type == jakarta.ws.rs.core.UriInfo.class || type == jakarta.ws.rs.core.SecurityContext.class
                || RestContexts.supports(type);
    }

    private static Object contextValue(Class<?> type, RoutingContext context) {
        if (type == jakarta.ws.rs.core.UriInfo.class) return RestUriInfo.forRequest(context);
        if (type == jakarta.ws.rs.core.SecurityContext.class) return RestSecurityContext.forRequest(context);
        return RestContexts.forRequest(type, context);
    }
}
