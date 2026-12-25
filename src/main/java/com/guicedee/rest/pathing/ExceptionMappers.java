// SPDX-License-Identifier: Apache-2.0
package com.guicedee.rest.pathing;

import com.google.inject.TypeLiteral;
import com.guicedee.client.IGuiceContext;
import com.guicedee.client.utils.Discovery;
import jakarta.annotation.Priority;
import jakarta.ws.rs.Priorities;
import jakarta.ws.rs.core.Response;
import jakarta.ws.rs.ext.ExceptionMapper;

import java.lang.reflect.ParameterizedType;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;

/** Resolves a mapper by exception class and then by provider priority. */
final class ExceptionMappers {
    static final ExceptionMappers EMPTY = new ExceptionMappers(Map.of(), IGuiceContext::get);

    private final Map<Class<?>, Registration> mappers;

    ExceptionMappers(Map<Class<?>, Object> registrations, Function<Class<?>, Object> factory) {
        var selected = new LinkedHashMap<Class<?>, Registration>();
        registrations.forEach((type, instance) -> {
            if (!ExceptionMapper.class.isAssignableFrom(type) || !Discovery.isConcrete(type)) return;
            var contract = TypeLiteral.get(type).getSupertype(ExceptionMapper.class).getType();
            if (contract instanceof ParameterizedType parameterized
                    && parameterized.getActualTypeArguments()[0] instanceof Class<?> handled
                    && Throwable.class.isAssignableFrom(handled)) {
                var priority = type.getAnnotation(Priority.class);
                var registration = new Registration(type, instance, priority == null ? Priorities.USER : priority.value(), factory,
                        new AtomicReference<>(instance));
                selected.merge(handled, registration, (first, second) ->
                        first.priority() <= second.priority() ? first : second);
            }
        });
        mappers = Map.copyOf(selected);
    }

    Registration find(Class<?> type) {
        for (Class<?> candidate = type; candidate != null; candidate = candidate.getSuperclass()) {
            var mapper = mappers.get(candidate);
            if (mapper != null) return mapper;
        }
        return null;
    }

    boolean isEmpty() {
        return mappers.isEmpty();
    }

    /** A mapper registration; the mapper is created by the application's provider registry on first use. */
    record Registration(Class<?> type, Object instance, int priority, Function<Class<?>, Object> factory,
                        AtomicReference<Object> created) {
        @SuppressWarnings("unchecked")
        ExceptionMapper<Throwable> mapper() {
            Object current = created.get();
            if (current == null) {
                synchronized (created) {
                    current = created.get();
                    if (current == null) {
                        current = factory.apply(type);
                        created.set(current);
                    }
                }
            }
            return (ExceptionMapper<Throwable>) current;
        }

        Response toResponse(Throwable failure) {
            return mapper().toResponse(failure);
        }
    }
}
