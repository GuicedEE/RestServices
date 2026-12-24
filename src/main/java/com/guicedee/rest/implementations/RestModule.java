// SPDX-License-Identifier: Apache-2.0
package com.guicedee.rest.implementations;

import com.google.inject.AbstractModule;
import com.guicedee.client.services.lifecycle.IGuiceModule;
import com.guicedee.rest.pathing.RestSecurityContext;
import jakarta.ws.rs.core.SecurityContext;

/**
 * Guice module for REST-specific bindings and interceptors.
 *
 * <p>Currently this module does not register interceptors by default, but it
 * serves as the extension point to wire in request-scoped behavior.</p>
 */
public class RestModule extends AbstractModule implements IGuiceModule<RestModule> {

    /**
     * Configures Guice bindings for REST services.
     */
    @Override
    protected void configure() {
        // OperationRegistry establishes the call scope around each resource invocation.
        // Resource and bean fields annotated with @Context SecurityContext resolve to the current request
        bind(SecurityContext.class).toInstance(RestSecurityContext.proxy());
    }
}
