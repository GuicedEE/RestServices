// SPDX-License-Identifier: Apache-2.0
package com.guicedee.rest.pathing;

import io.vertx.ext.web.RoutingContext;
import jakarta.ws.rs.container.ContainerResponseFilter;
import jakarta.ws.rs.core.Response;
import jakarta.ws.rs.core.SecurityContext;

import java.lang.annotation.Annotation;
import java.lang.reflect.Method;

/** Applies the owning application's response filters before Vert.x commits the response. */
final class ResponseFilters {
    static final ResponseFilters EMPTY = new ResponseFilters(ProviderRegistry.EMPTY);
    private static final String APPLIED = ResponseFilters.class.getName();

    private final ProviderRegistry registry;

    ResponseFilters(ProviderRegistry registry) {
        this.registry = registry;
    }

    boolean isEmpty() {
        return !registry.hasResponseFilters();
    }

    ResponseFilterResponse apply(RoutingContext context, Response response, String contentType, Method method) throws Exception {
        if (isEmpty() || Boolean.TRUE.equals(context.get(APPLIED))) return null;
        var chain = method == null ? registry.globalChain() : OperationRegistry.selectedChain(context, registry);
        var eligible = chain.responseFilters();
        if (eligible.length == 0) return null;

        var responseContext = new ResponseFilterResponse(response, contentType,
                method == null ? new Annotation[0] : method.getAnnotations());
        var requestContext = new ResponseFilterRequest(context, security(context));
        context.put(APPLIED, true);
        OperationRegistry.invokeInRequestScope(context, () -> {
            for (var registration : eligible) {
                var filter = (ContainerResponseFilter) registration.get();
                RestUriInfo.inject(filter);
                filter.filter(requestContext, responseContext);
            }
        });
        return responseContext;
    }

    private static SecurityContext security(RoutingContext context) {
        return RestSecurityContext.forRequest(context);
    }
}
