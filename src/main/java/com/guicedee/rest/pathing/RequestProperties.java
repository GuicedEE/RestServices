// SPDX-License-Identifier: Apache-2.0
package com.guicedee.rest.pathing;

import io.vertx.ext.web.RoutingContext;

import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/** The request properties shared by request filters, response filters and entity interceptors. */
final class RequestProperties {
    private static final String KEY = RequestProperties.class.getName();

    private RequestProperties() {}

    static Map<String, Object> of(RoutingContext context) {
        Map<String, Object> properties = context.get(KEY);
        if (properties == null) {
            properties = new ConcurrentHashMap<>();
            context.put(KEY, properties);
        }
        return properties;
    }

    static Collection<String> names(Map<String, Object> properties) {
        return List.copyOf(properties.keySet());
    }
}
