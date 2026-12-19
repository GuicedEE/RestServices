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

/** Resolves a mapper by exception class and then by provider priority. */
final class ExceptionMappers {
    static final ExceptionMappers EMPTY = new ExceptionMappers(Map.of());

    private final Map<Class<?>, Registration> mappers;

    ExceptionMappers(Map<Class<?>, Object> registrations) {
        var selected = new LinkedHashMap<Class<?>, Registration>();
        registrations.forEach((type, instance) -> {
            if (!ExceptionMapper.class.isAssignableFrom(type) || !Discovery.isConcrete(type)) return;
            var contract = TypeLiteral.get(type).getSupertype(ExceptionMapper.class).getType();
            if (contract instanceof ParameterizedType parameterized
                    && parameterized.getActualTypeArguments()[0] instanceof Class<?> handled
                    && Throwable.class.isAssignableFrom(handled)) {
                var priority = type.getAnnotation(Priority.class);
                var registration = new Registration(type, instance, priority == null ? Priorities.USER : priority.value());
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

    record Registration(Class<?> type, Object instance, int priority) {
        @SuppressWarnings("unchecked")
        Response toResponse(Throwable failure) {
            var mapper = (ExceptionMapper<Throwable>) (instance == null ? IGuiceContext.get(type) : instance);
            return mapper.toResponse(failure);
        }
    }
}
