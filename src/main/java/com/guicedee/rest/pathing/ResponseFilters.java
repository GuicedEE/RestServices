package com.guicedee.rest.pathing;

import com.guicedee.client.IGuiceContext;
import com.guicedee.client.utils.Discovery;
import com.guicedee.rest.implementations.GuicedRuntimeDelegate;
import io.vertx.ext.web.RoutingContext;
import jakarta.annotation.Priority;
import jakarta.ws.rs.NameBinding;
import jakarta.ws.rs.Priorities;
import jakarta.ws.rs.container.ContainerResponseFilter;
import jakarta.ws.rs.core.HttpHeaders;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.MultivaluedMap;
import jakarta.ws.rs.core.NewCookie;
import jakarta.ws.rs.core.Request;
import jakarta.ws.rs.core.Response;
import jakarta.ws.rs.core.SecurityContext;
import org.jboss.resteasy.core.Headers;
import org.jboss.resteasy.core.interception.jaxrs.ContainerResponseContextImpl;
import org.jboss.resteasy.core.interception.jaxrs.ResponseContainerRequestContext;
import org.jboss.resteasy.specimpl.BuiltResponse;
import org.jboss.resteasy.specimpl.RequestImpl;
import org.jboss.resteasy.spi.HttpResponse;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.lang.annotation.Annotation;
import java.lang.reflect.AnnotatedElement;
import java.lang.reflect.Method;
import java.lang.reflect.Type;
import java.security.Principal;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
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

    Filtered apply(RoutingContext context, Response response, String contentType, Method method) throws Exception {
        if (filters.isEmpty() || Boolean.TRUE.equals(context.get(APPLIED))) return null;
        var names = new HashSet<Class<? extends Annotation>>();
        var resource = OperationRegistry.selectedResource(context);
        if (resource != null) names.addAll(bindings(resource));
        if (method != null) names.addAll(bindings(method));
        var eligible = filters.stream().filter(filter -> names.containsAll(filter.names())).toList();
        if (eligible.isEmpty()) return null;

        var headers = new Headers<Object>();
        if (response.getHeaders() != null) {
            response.getHeaders().forEach((name, values) -> headers.put(name, new ArrayList<>(values)));
        }
        if (contentType != null && (response.hasEntity() || response.getMediaType() != null)
                && !headers.containsKey(HttpHeaders.CONTENT_TYPE)) {
            headers.putSingle(HttpHeaders.CONTENT_TYPE, MediaType.valueOf(contentType));
        }
        var status = response.getStatusInfo();
        var filtered = new BuiltResponse(response.getStatus(), status == null ? null : status.getReasonPhrase(),
                headers, response.getEntity(), GuicedRuntimeDelegate.responseEntityAnnotations(response));
        if (method != null) filtered.addMethodAnnotations(method.getAnnotations());
        var output = new FilterOutput(filtered);
        var request = new ResponseFilterRequest(context);
        var requestContext = new ResponseContainerRequestContext(request) {
            @Override public Request getRequest() { return new RequestImpl(request, output); }
            @Override public SecurityContext getSecurityContext() { return security(context); }
        };
        var responseContext = new ContainerResponseContextImpl(request, output, filtered) {
            @Override
            public Type getEntityType() {
                var type = super.getEntityType();
                return type == null ? getEntityClass() : type;
            }

            @Override
            public void setStatus(int statusCode) {
                super.setStatus(statusCode);
                filtered.setReasonPhrase(null);
            }

            @Override
            public void setStatusInfo(Response.StatusType status) {
                super.setStatusInfo(status);
                filtered.setReasonPhrase(status.getReasonPhrase());
            }
        };
        context.put(APPLIED, true);
        OperationRegistry.invokeInRequestScope(context, () -> {
            for (var registration : eligible) {
                var filter = registration.instanceForRequest();
                RestUriInfo.inject(filter);
                filter.filter(requestContext, responseContext);
            }
        });
        return new Filtered(filtered, output);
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

    record Filtered(BuiltResponse response, FilterOutput output) {
        byte[] finish(byte[] entity) throws IOException {
            if (entity != null) output.stream.write(entity);
            output.stream.flush();
            return output.body.size() == 0 && entity == null ? null : output.body.toByteArray();
        }
    }

    private static final class FilterOutput implements HttpResponse {
        private final BuiltResponse response;
        private final ByteArrayOutputStream body = new ByteArrayOutputStream();
        private OutputStream stream = body;

        private FilterOutput(BuiltResponse response) {
            this.response = response;
        }

        @Override public int getStatus() { return response.getStatus(); }
        @Override public void setStatus(int status) { response.setStatus(status); }
        @Override public MultivaluedMap<String, Object> getOutputHeaders() { return response.getHeaders(); }
        @Override public OutputStream getOutputStream() { return stream; }
        @Override public void setOutputStream(OutputStream stream) { this.stream = Objects.requireNonNull(stream); }
        @Override public void addNewCookie(NewCookie cookie) { response.getHeaders().add(HttpHeaders.SET_COOKIE, cookie); }
        @Override public boolean isCommitted() { return false; }
        @Override public void flushBuffer() throws IOException { stream.flush(); }

        @Override
        public void sendError(int status) {
            setStatus(status);
            response.setEntity(null);
        }

        @Override
        public void sendError(int status, String message) {
            setStatus(status);
            response.setEntity(message);
        }

        @Override
        public void reset() {
            body.reset();
            stream = body;
            response.setStatus(200);
            response.getHeaders().clear();
            response.setEntity(null);
        }
    }
}
