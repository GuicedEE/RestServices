package com.guicedee.rest.pathing;

import com.google.inject.TypeLiteral;
import com.guicedee.client.IGuiceContext;
import com.guicedee.client.utils.Discovery;
import jakarta.annotation.Priority;
import jakarta.json.bind.Jsonb;
import jakarta.ws.rs.Priorities;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.ext.ContextResolver;
import jakarta.ws.rs.ext.Provider;

import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/** Selects an application JSON-B context for a particular JSON entity. */
final class JsonbResolvers {
    private static final TypeLiteral<ContextResolver<Jsonb>> CONTRACT = new TypeLiteral<>() {};
    static final JsonbResolvers EMPTY = new JsonbResolvers(List.of());

    private final List<Resolver> resolvers;

    private JsonbResolvers(List<Resolver> resolvers) {
        this.resolvers = resolvers;
    }

    static List<Class<?>> discover() {
        return Discovery.annotatedClasses(Provider.class).stream().filter(JsonbResolvers::isResolver).toList();
    }

    static JsonbResolvers implicit(List<Class<?>> discovered, Class<?> deployment) {
        return new JsonbResolvers(discovered.stream()
                .filter(type -> RestApplications.sameDeployment(deployment, type))
                .map(type -> new Resolver(type, null)).toList());
    }

    static JsonbResolvers explicit(Map<Class<?>, Object> registrations) {
        return new JsonbResolvers(registrations.entrySet().stream()
                .filter(entry -> isResolver(entry.getKey()))
                .map(entry -> new Resolver(entry.getKey(), entry.getValue())).toList());
    }

    private static boolean isResolver(Class<?> type) {
        return Discovery.isConcrete(type) && ContextResolver.class.isAssignableFrom(type)
                && CONTRACT.equals(TypeLiteral.get(type).getSupertype(ContextResolver.class));
    }

    Jsonb resolve(Class<?> entityType, String contentType) {
        if (resolvers.isEmpty() || contentType == null) return null;
        MediaType mediaType = MediaType.valueOf(contentType);
        String subtype = mediaType.getSubtype().toLowerCase(Locale.ROOT);
        if (!subtype.equals("json") && !subtype.endsWith("+json")) return null;

        var matches = resolvers.stream()
                .map(resolver -> new Match(resolver, resolver.specificity(mediaType)))
                .filter(match -> match.specificity() >= 0)
                .sorted(Comparator.comparingInt(Match::specificity).reversed()
                        .thenComparingInt(match -> match.resolver().priority()))
                .toList();
        for (Match match : matches) {
            Jsonb context = match.resolver().resolve(entityType);
            if (context != null) return context;
        }
        return null;
    }

    private record Match(Resolver resolver, int specificity) {}

    private record Resolver(Class<?> type, Object instance, List<MediaType> produces, int priority) {
        Resolver(Class<?> type, Object instance) {
            this(type, instance, mediaTypes(type), type.isAnnotationPresent(Priority.class)
                    ? type.getAnnotation(Priority.class).value() : Priorities.USER);
        }

        private static List<MediaType> mediaTypes(Class<?> type) {
            var annotation = type.getAnnotation(Produces.class);
            return annotation == null ? List.of(MediaType.WILDCARD_TYPE)
                    : Arrays.stream(annotation.value()).map(MediaType::valueOf).toList();
        }

        int specificity(MediaType actual) {
            return produces.stream().filter(media -> media.isCompatible(actual))
                    .mapToInt(media -> media.isWildcardType() ? 0 : media.isWildcardSubtype() ? 1 : 2)
                    .max().orElse(-1);
        }

        Jsonb resolve(Class<?> entityType) {
            var resolver = (ContextResolver<?>) (instance == null ? IGuiceContext.get(type) : instance);
            return (Jsonb) resolver.getContext(entityType);
        }
    }
}
