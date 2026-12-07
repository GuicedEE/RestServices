package com.guicedee.rest.pathing;

import io.vertx.ext.web.RoutingContext;
import jakarta.ws.rs.core.Context;
import jakarta.ws.rs.core.UriBuilder;
import jakarta.ws.rs.core.UriInfo;
import org.jboss.resteasy.specimpl.ResteasyUriInfo;

import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Modifier;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.List;

/** Supplies URI metadata for the REST invocation currently running on this thread. */
final class RestUriInfo {
    private static final ThreadLocal<RequestUri> CURRENT = new ThreadLocal<>();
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

    static void inject(Object instance) throws IllegalAccessException {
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
        CURRENT.set(new RequestUri(context));
        try {
            action.run();
        } finally {
            if (previous == null) CURRENT.remove();
            else CURRENT.set(previous);
        }
    }

    static ResteasyUriInfo forRequest(RoutingContext context) {
        var request = CURRENT.get();
        return request != null && request.context == context ? request.uriInfo() : create(context);
    }

    private static ResteasyUriInfo create(RoutingContext context) {
        String basePath = context.get(OperationRegistry.APPLICATION_PATH, "/");
        var matches = ResourceMatches.get(context);
        var uri = new ResteasyUriInfo(context.request().absoluteURI(), PathHandler.normalizePath(basePath)) {
            @Override
            public List<String> getMatchedURIs(boolean decode) {
                return matches == null ? List.of() : matches.uris(decode);
            }

            @Override
            public List<Object> getMatchedResources() {
                return matches == null ? List.of() : matches.resources();
            }
        };
        context.pathParams().forEach((name, value) ->
                uri.addEncodedPathParameter(name, UriBuilder.fromPath("{value}").build(value).toString()));
        return uri;
    }

    private static final class RequestUri {
        private final RoutingContext context;
        private ResteasyUriInfo uri;

        private RequestUri(RoutingContext context) {
            this.context = context;
        }

        private ResteasyUriInfo uriInfo() {
            if (uri == null) uri = create(context);
            return uri;
        }
    }
}
