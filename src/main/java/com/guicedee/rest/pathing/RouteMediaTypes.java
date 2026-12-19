// SPDX-License-Identifier: Apache-2.0
package com.guicedee.rest.pathing;

import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.core.MediaType;

import java.lang.reflect.Method;
import java.util.Arrays;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;

/** Media capabilities and ranking for the candidates at a single URI. */
record RouteMediaTypes(List<MediaType> consumes, List<MediaType> produces) {
    RouteMediaTypes(Class<?> resource, Method method) {
        this(consumes(resource, method), produces(resource, method));
    }

    private static List<MediaType> consumes(Class<?> resource, Method method) {
        var declared = method.getAnnotation(Consumes.class);
        if (declared == null) declared = resource.getAnnotation(Consumes.class);
        return parse(declared == null ? null : declared.value());
    }

    private static List<MediaType> produces(Class<?> resource, Method method) {
        var declared = method.getAnnotation(Produces.class);
        if (declared == null) declared = resource.getAnnotation(Produces.class);
        return parse(declared == null ? null : declared.value());
    }

    private static List<MediaType> parse(String[] values) {
        if (values == null || values.length == 0) return List.of(MediaType.WILDCARD_TYPE);
        return Arrays.stream(values).flatMap(value -> Arrays.stream(value.split(",")))
                .map(String::trim).map(MediaType::valueOf).toList();
    }

    Match consume(MediaType entity) {
        return consumes.stream().filter(entity::isCompatible)
                .map(type -> Match.combine(entity, type)).max(Match.ORDER).orElse(null);
    }

    Match produce(List<MediaType> accepted) {
        return produces.stream().flatMap(type -> accepted.stream().filter(type::isCompatible)
                        .map(accept -> Match.combine(accept, type)))
                .filter(match -> match.quality() > 0 && match.serverQuality() > 0)
                .max(Match.ORDER).orElse(null);
    }

    record Match(MediaType result, int specificity, double quality, double serverQuality, int distance) {
        static final Comparator<Match> ORDER = Comparator.comparingInt(Match::specificity)
                .thenComparingDouble(Match::quality).thenComparingDouble(Match::serverQuality)
                .thenComparingInt(match -> -match.distance());

        static Match combine(MediaType client, MediaType server) {
            String type = server.isWildcardType() ? client.getType() : server.getType();
            String subtype = server.isWildcardSubtype() ? client.getSubtype() : server.getSubtype();
            var parameters = new LinkedHashMap<>(client.getParameters());
            parameters.putAll(server.getParameters());
            parameters.remove("q");
            parameters.remove("qs");
            var result = new MediaType(type, subtype, parameters);
            return new Match(result, mediaSpecificity(result), weight(client, "q"), weight(server, "qs"),
                    Math.abs(mediaSpecificity(client) - mediaSpecificity(server)));
        }

        private static int mediaSpecificity(MediaType type) {
            if (type.isWildcardType()) return 0;
            return type.isWildcardSubtype() ? 1 : 2;
        }

        private static double weight(MediaType type, String parameter) {
            String value = type.getParameters().get(parameter);
            return value == null ? 1 : Double.parseDouble(value);
        }
    }
}
