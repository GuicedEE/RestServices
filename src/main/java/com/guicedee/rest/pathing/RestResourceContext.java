// SPDX-License-Identifier: Apache-2.0
package com.guicedee.rest.pathing;

import com.guicedee.client.IGuiceContext;
import io.vertx.ext.web.RoutingContext;
import jakarta.ws.rs.container.ResourceContext;

/** Creates and initialises resources and providers for a request, through Guice. */
final class RestResourceContext implements ResourceContext {
    private final RoutingContext context;

    RestResourceContext(RoutingContext context) {
        this.context = context;
    }

    @Override
    public <T> T getResource(Class<T> type) {
        return initResource(IGuiceContext.get(type));
    }

    @Override
    public <T> T initResource(T resource) {
        try {
            OperationRegistry.selectedProviders(context).registry().inject(resource);
            ParamBinder.inject(resource, context);
        } catch (Exception failure) {
            throw new IllegalStateException("Cannot initialise " + resource.getClass().getName(), failure);
        }
        return resource;
    }
}
