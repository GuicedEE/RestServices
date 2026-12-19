// SPDX-License-Identifier: Apache-2.0
package com.guicedee.rest.pathing;

import com.guicedee.client.IGuiceContext;
import com.guicedee.client.utils.Discovery;
import io.vertx.ext.web.RoutingContext;
import jakarta.annotation.Priority;
import jakarta.ws.rs.NameBinding;
import jakarta.ws.rs.Priorities;
import jakarta.ws.rs.container.ContainerResponseFilter;
import jakarta.ws.rs.core.Response;
import jakarta.ws.rs.core.SecurityContext;

import java.lang.annotation.Annotation;
import java.lang.reflect.AnnotatedElement;
import java.lang.reflect.Method;
import java.security.Principal;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

/** Applies the owning application's response filters before Vert.x commits the response. */
final class ResponseFilters {
    static final ResponseFilters EMPTY = new ResponseFilters(Map.of());
    private static final String APPLIED = ResponseFilters.class.getName();

    private final List<Registration> filters;

    ResponseFilters(Map<Class<?>, Object> providers) {
        filters = providers.entrySet().stream()
                .filter(entry -> ContainerResponseFilter.class.isAssignableFrom(entry.getKey())
                        && Discovery.isConcrete(entry.getKey()))
                .map(entry -> new Registration(entry.getKey(), entry.getValue(), priority(entry.getKey()),
                        bindings(entry.getKey())))
                .sorted(Comparator.comparingInt(Registration::priority).reversed()).toList();
    }

    boolean isEmpty() {
        return filters.isEmpty();
    }

    ResponseFilterResponse apply(RoutingContext context, Response response, String contentType, Method method) throws Exception {
        if (filters.isEmpty() || Boolean.TRUE.equals(context.get(APPLIED))) return null;
        var names = new HashSet<Class<? extends Annotation>>();
        var resource = OperationRegistry.selectedResource(context);
        if (resource != null) names.addAll(bindings(resource));
        if (method != null) names.addAll(bindings(method));
        var eligible = filters.stream().filter(filter -> names.containsAll(filter.names())).toList();
        if (eligible.isEmpty()) return null;

        var responseContext = new ResponseFilterResponse(response, contentType,
                method == null ? new Annotation[0] : method.getAnnotations());
        var requestContext = new ResponseFilterRequest(context, security(context));
        context.put(APPLIED, true);
        OperationRegistry.invokeInRequestScope(context, () -> {
            for (var registration : eligible) {
                var filter = registration.instanceForRequest();
                RestUriInfo.inject(filter);
                filter.filter(requestContext, responseContext);
            }
        });
        return responseContext;
    }

    private static int priority(Class<?> type) {
        var priority = type.getAnnotation(Priority.class);
        return priority == null ? Priorities.USER : priority.value();
    }

    private static Set<Class<? extends Annotation>> bindings(AnnotatedElement element) {
        return Arrays.stream(element.getAnnotations()).map(Annotation::annotationType)
                .filter(type -> type.isAnnotationPresent(NameBinding.class)).collect(Collectors.toUnmodifiableSet());
    }

    private static SecurityContext security(RoutingContext context) {
        return new SecurityContext() {
            @Override
            public Principal getUserPrincipal() {
                var user = context.user();
                if (user == null) return null;
                String name = user.principal().getString("sub", user.principal().getString("username"));
                return name == null ? null : () -> name;
            }

            @Override public boolean isUserInRole(String role) { return SecurityHandler.hasAnyRole(context.user(), Set.of(role)); }
            @Override public boolean isSecure() { return context.request().isSSL(); }
            @Override public String getAuthenticationScheme() { return null; }
        };
    }

    private record Registration(Class<?> type, Object instance, int priority, Set<Class<? extends Annotation>> names) {
        ContainerResponseFilter instanceForRequest() {
            return (ContainerResponseFilter) (instance == null ? IGuiceContext.get(type) : instance);
        }
    }

}
