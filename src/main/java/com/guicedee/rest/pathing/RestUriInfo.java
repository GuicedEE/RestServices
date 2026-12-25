// SPDX-License-Identifier: Apache-2.0
package com.guicedee.rest.pathing;

import io.vertx.core.internal.net.RFC3986;
import io.vertx.ext.web.RoutingContext;
import jakarta.ws.rs.core.Context;
import jakarta.ws.rs.core.UriBuilder;
import jakarta.ws.rs.core.UriInfo;
import jakarta.ws.rs.core.MultivaluedHashMap;
import jakarta.ws.rs.core.MultivaluedMap;
import jakarta.ws.rs.core.PathSegment;

import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Modifier;
import java.lang.reflect.Proxy;
import java.net.URI;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/** Supplies URI metadata for the REST invocation currently running on this thread. */
final class RestUriInfo {
    private static final ThreadLocal<RequestScope> CURRENT = new ThreadLocal<>();
    private static final UriInfo PROXY = (UriInfo) Proxy.newProxyInstance(UriInfo.class.getClassLoader(),
            new Class<?>[]{UriInfo.class}, (proxy, method, arguments) -> {
                if (method.getDeclaringClass() == Object.class) {
                    return switch (method.getName()) {
                        case "equals" -> proxy == arguments[0];
                        case "hashCode" -> System.identityHashCode(proxy);
                        default -> "Current REST request UriInfo";
                    };
                }
                var request = CURRENT.get();
                if (request == null) throw new IllegalStateException("No active REST request for @Context UriInfo");
                try {
                    return method.invoke(request.uriInfo(), arguments);
                } catch (InvocationTargetException failure) {
                    throw failure.getCause();
                }
            });

    private static final ClassValue<List<Field>> FIELDS = new ClassValue<>() {
        @Override
        protected List<Field> computeValue(Class<?> type) {
            var fields = new ArrayList<Field>();
            for (Class<?> owner = type; owner != null; owner = owner.getSuperclass()) {
                for (var field : owner.getDeclaredFields()) {
                    int modifiers = field.getModifiers();
                    if (field.getType() != UriInfo.class || !field.isAnnotationPresent(Context.class)
                            || Modifier.isStatic(modifiers) || Modifier.isFinal(modifiers)) continue;
                    if (!field.trySetAccessible()) {
                        throw new IllegalStateException("Open " + owner.getPackageName()
                                + " to com.guicedee.rest to inject @Context UriInfo into " + field);
                    }
                    fields.add(field);
                }
            }
            return List.copyOf(fields);
        }
    };

    private RestUriInfo() {}

    /** The {@code UriInfo} that answers for whichever REST request is running on the calling thread. */
    static UriInfo proxy() {
        return PROXY;
    }

    /** The routing context of the REST invocation running on this thread, or null outside one. */
    static RoutingContext currentContext() {
        var request = CURRENT.get();
        return request == null ? null : request.context;
    }

    static void inject(Object instance) throws IllegalAccessException {
        RestSecurityContext.inject(instance);
        RestContexts.inject(instance);
        var fields = FIELDS.get(instance.getClass());
        if (fields.isEmpty()) return;
        synchronized (instance) {
            for (var field : fields) {
                if (field.get(instance) != PROXY) field.set(instance, PROXY);
            }
        }
    }

    static void inScope(RoutingContext context, OperationRegistry.ScopedAction action) throws Exception {
        var previous = CURRENT.get();
        if (previous != null && previous.context == context) {
            action.run();
            return;
        }
        CURRENT.set(new RequestScope(context));
        try {
            action.run();
        } finally {
            if (previous == null) CURRENT.remove();
            else CURRENT.set(previous);
        }
    }

    static UriInfo forRequest(RoutingContext context) {
        var request = CURRENT.get();
        return request != null && request.context == context ? request.uriInfo() : new RequestUri(context);
    }

    private static final class RequestScope {
        private final RoutingContext context;
        private UriInfo uri;

        private RequestScope(RoutingContext context) {
            this.context = context;
        }

        private UriInfo uriInfo() {
            if (uri == null) uri = new RequestUri(context);
            return uri;
        }
    }

    private static final class RequestUri implements UriInfo {
        private final RoutingContext context;
        private final URI requestUri;
        private final URI absolutePath;
        private final URI baseUri;
        private final String relativePath;

        private RequestUri(RoutingContext context) {
            this.context = context;
            requestUri = URI.create(context.request().absoluteURI());
            absolutePath = URI.create(requestUri.getScheme() + "://" + requestUri.getRawAuthority() + requestUri.getRawPath());
            String base = PathHandler.normalizePath(context.get(OperationRegistry.APPLICATION_PATH, "/"));
            baseUri = absolutePath.resolve(base.endsWith("/") ? base : base + "/");
            String rawPath = requestUri.getRawPath();
            String prefix = baseUri.getRawPath();
            relativePath = rawPath.startsWith(prefix) ? rawPath.substring(prefix.length())
                    : rawPath.equals(base) ? "" : rawPath.replaceFirst("^/", "");
        }

        @Override public String getPath() { return getPath(true); }
        @Override public String getPath(boolean decode) { return decode(relativePath, decode, false); }

        @Override public List<PathSegment> getPathSegments() { return getPathSegments(true); }

        @Override
        public List<PathSegment> getPathSegments(boolean decode) {
            if (relativePath.isEmpty()) return List.of();
            return Arrays.stream(relativePath.split("/", -1)).<PathSegment>map(segment -> {
                var parts = segment.split(";", 2);
                return new Segment(decode(parts[0], decode, false),
                        parameters(parts.length == 2 ? parts[1] : null, ";", decode, false));
            }).toList();
        }

        @Override public URI getRequestUri() { return requestUri; }
        @Override public UriBuilder getRequestUriBuilder() { return UriBuilder.fromUri(requestUri); }
        @Override public URI getAbsolutePath() { return absolutePath; }
        @Override public UriBuilder getAbsolutePathBuilder() { return UriBuilder.fromUri(absolutePath); }
        @Override public URI getBaseUri() { return baseUri; }
        @Override public UriBuilder getBaseUriBuilder() { return UriBuilder.fromUri(baseUri); }

        @Override public MultivaluedMap<String, String> getPathParameters() { return getPathParameters(true); }

        @Override
        public MultivaluedMap<String, String> getPathParameters(boolean decode) {
            var values = new MultivaluedHashMap<String, String>();
            context.pathParams().forEach((name, value) -> values.add(name,
                    decode ? value : UriBuilder.fromPath("{value}").build(value).toString()));
            return values;
        }

        @Override public MultivaluedMap<String, String> getQueryParameters() { return getQueryParameters(true); }

        @Override
        public MultivaluedMap<String, String> getQueryParameters(boolean decode) {
            return parameters(requestUri.getRawQuery(), "&", decode, true);
        }

        @Override public List<String> getMatchedURIs() { return getMatchedURIs(true); }

        @Override
        public List<String> getMatchedURIs(boolean decode) {
            var matches = ResourceMatches.get(context);
            return matches == null ? List.of() : matches.uris(decode);
        }

        @Override
        public String getMatchedResourceTemplate() {
            return OperationRegistry.selectedResourceTemplate(context);
        }

        @Override
        public List<Object> getMatchedResources() {
            var matches = ResourceMatches.get(context);
            return matches == null ? List.of() : matches.resources();
        }

        @Override public URI resolve(URI uri) { return baseUri.resolve(uri); }

        @Override
        public URI relativize(URI uri) {
            URI target = resolve(uri);
            URI directory = requestUri.resolve(".");
            if (!java.util.Objects.equals(directory.getScheme(), target.getScheme())
                    || !java.util.Objects.equals(directory.getRawAuthority(), target.getRawAuthority())) return target;
            String[] origin = directory.getRawPath().split("/");
            String[] destination = target.getRawPath().split("/", -1);
            int common = 0;
            while (common < origin.length && common < destination.length - 1
                    && origin[common].equals(destination[common])) common++;
            String path = "../".repeat(origin.length - common)
                    + String.join("/", Arrays.copyOfRange(destination, common, destination.length));
            if (path.isEmpty()) path = "./";
            if (path.split("/", 2)[0].contains(":")) path = "./" + path;
            if (target.getRawQuery() != null) path += "?" + target.getRawQuery();
            if (target.getRawFragment() != null) path += "#" + target.getRawFragment();
            return URI.create(path);
        }
    }

    private static MultivaluedMap<String, String> parameters(String raw, String separator, boolean decode, boolean form) {
        var result = new MultivaluedHashMap<String, String>();
        if (raw == null || raw.isEmpty()) return result;
        for (String parameter : raw.split(separator)) {
            var pair = parameter.split("=", 2);
            result.add(decode(pair[0], decode, form), pair.length == 2 ? decode(pair[1], decode, form) : "");
        }
        return result;
    }

    private static String decode(String value, boolean decode, boolean form) {
        return decode ? RFC3986.decodeURIComponent(value, form) : value;
    }

    private record Segment(String getPath, MultivaluedMap<String, String> getMatrixParameters) implements PathSegment {}
}
