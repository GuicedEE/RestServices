package com.guicedee.rest.pathing;

import io.vertx.ext.web.RoutingContext;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.core.MediaType;

import java.lang.reflect.Method;
import java.util.Arrays;
import java.util.List;

/** Compiles the resource's request-entity media contract once, during route registration. */
final class ConsumedMediaTypes {
    private final List<MediaType> accepted;

    ConsumedMediaTypes(Class<?> resourceClass, Method method) {
        Consumes annotation = method.getAnnotation(Consumes.class);
        if (annotation == null) annotation = resourceClass.getAnnotation(Consumes.class);
        accepted = annotation == null
                ? List.of(MediaType.WILDCARD_TYPE)
                : Arrays.stream(annotation.value())
                        .flatMap(value -> Arrays.stream(value.split(",")))
                        .map(String::trim)
                        .map(MediaType::valueOf)
                        .toList();
    }

    boolean accepts(RoutingContext context) {
        String header = context.request().getHeader("Content-Type");
        // An absent header is a wildcard during route matching. Readers determine their own default type.
        if (header == null || header.isBlank()) return true;
        MediaType actual = MediaType.valueOf(header);
        return accepted.stream().anyMatch(type -> type.isCompatible(actual));
    }
}
