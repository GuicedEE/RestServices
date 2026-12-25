// SPDX-License-Identifier: Apache-2.0
package com.guicedee.rest.pathing;

import io.vertx.ext.web.RoutingContext;
import jakarta.ws.rs.container.ContainerRequestFilter;

/** Runs the request filters selected for a route. */
final class RequestFilters {
    private RequestFilters() {}

    /** Runs the filters in order until one aborts the request; the context says how the request was changed. */
    static ResponseFilterRequest run(RoutingContext context, ProviderRegistry.Entry[] filters,
                                     ResponseFilterRequest.Phase phase) throws Exception {
        var request = new ResponseFilterRequest(context, RestSecurityContext.forRequest(context), phase);
        for (var entry : filters) {
            var filter = (ContainerRequestFilter) entry.get();
            RestUriInfo.inject(filter);
            filter.filter(request);
            if (request.aborted() != null) break;
        }
        request.commit();
        return request;
    }
}
