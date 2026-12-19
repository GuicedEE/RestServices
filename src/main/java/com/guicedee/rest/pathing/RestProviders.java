// SPDX-License-Identifier: Apache-2.0
package com.guicedee.rest.pathing;

import com.guicedee.client.utils.Discovery;
import jakarta.ws.rs.ext.Provider;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Providers belonging to a single REST application or implicit deployment. */
record RestProviders(JsonbResolvers jsonb, ExceptionMappers exceptions, ResponseFilters responseFilters) {
    static final RestProviders EMPTY = new RestProviders(JsonbResolvers.EMPTY, ExceptionMappers.EMPTY, ResponseFilters.EMPTY);

    static List<Class<?>> discover() {
        return Discovery.annotatedClasses(Provider.class).stream().filter(Discovery::isConcrete).toList();
    }

    static RestProviders implicit(List<Class<?>> discovered, Class<?> deployment) {
        var registrations = new LinkedHashMap<Class<?>, Object>();
        discovered.stream().filter(type -> RestApplications.sameDeployment(deployment, type))
                .forEach(type -> registrations.put(type, null));
        return registered(registrations);
    }

    static RestProviders registered(Map<Class<?>, Object> registrations) {
        return new RestProviders(JsonbResolvers.explicit(registrations), new ExceptionMappers(registrations),
                new ResponseFilters(registrations));
    }
}
