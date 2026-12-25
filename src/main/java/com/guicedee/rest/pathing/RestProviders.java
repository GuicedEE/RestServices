// SPDX-License-Identifier: Apache-2.0
package com.guicedee.rest.pathing;

import com.guicedee.client.utils.Discovery;
import jakarta.ws.rs.ext.Provider;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Providers belonging to a single REST application or implicit deployment. */
record RestProviders(JsonbResolvers jsonb, ExceptionMappers exceptions, ResponseFilters responseFilters,
                     ProviderRegistry registry) {
    static final RestProviders EMPTY = new RestProviders(JsonbResolvers.EMPTY, ExceptionMappers.EMPTY,
            ResponseFilters.EMPTY, ProviderRegistry.EMPTY);

    static List<Class<?>> discover() {
        return Discovery.annotatedClasses(Provider.class).stream().filter(Discovery::isConcrete).toList();
    }

    /** The features and dynamic features that deployments publish as JDK services. */
    static synchronized List<Class<?>> services() {
        if (SERVICES != null) return SERVICES;
        var found = new java.util.ArrayList<Class<?>>();
        java.util.ServiceLoader.load(jakarta.ws.rs.core.Feature.class).stream()
                .forEach(service -> found.add(service.type()));
        java.util.ServiceLoader.load(jakarta.ws.rs.container.DynamicFeature.class).stream()
                .forEach(service -> found.add(service.type()));
        SERVICES = List.copyOf(found);
        return SERVICES;
    }

    private static List<Class<?>> SERVICES;

    static RestProviders implicit(List<Class<?>> discovered, Class<?> deployment) {
        var registrations = new LinkedHashMap<Class<?>, Object>();
        discovered.stream().filter(type -> RestApplications.sameDeployment(deployment, type))
                .forEach(type -> registrations.put(type, null));
        services().forEach(type -> registrations.putIfAbsent(type, null));
        return registered(registrations, Map.of());
    }

    static RestProviders registered(Map<Class<?>, Object> registrations) {
        return registered(registrations, Map.of());
    }

    static RestProviders registered(Map<Class<?>, Object> registrations, Map<String, Object> properties) {
        var registry = new ProviderRegistry(registrations, properties, Map.of());
        return new RestProviders(JsonbResolvers.explicit(registry.registrations()), registry.exceptions(),
                new ResponseFilters(registry), registry);
    }
}
