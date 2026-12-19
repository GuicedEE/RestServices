// SPDX-License-Identifier: Apache-2.0
package com.guicedee.rest.pathing;

import jakarta.ws.rs.core.AbstractMultivaluedMap;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.ext.RuntimeDelegate;

import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.TreeMap;
import java.util.function.Predicate;

final class FilterHeaders<T> extends AbstractMultivaluedMap<String, T> {
    FilterHeaders() {
        super(new TreeMap<>(String.CASE_INSENSITIVE_ORDER));
    }

    String joined(String name) {
        var values = get(name);
        return values == null ? null : String.join(",", values.stream().map(FilterHeaders::format).toList());
    }

    boolean contains(String name, String value, Predicate<String> predicate) {
        return getOrDefault(name, List.of()).stream().map(FilterHeaders::format)
                .anyMatch(header -> (value == null || header.contains(value)) && predicate.test(header));
    }

    Date date(String name) { return first(name, Date.class); }
    MediaType mediaType() { return first("Content-Type", MediaType.class); }

    Locale language() {
        String value = joined("Content-Language");
        return value == null ? null : Locale.forLanguageTag(value);
    }

    int length() {
        String value = joined("Content-Length");
        return value == null ? -1 : Integer.parseInt(value);
    }

    <V> V first(String name, Class<V> type) {
        Object value = getFirst(name);
        return value == null ? null : type.isInstance(value) ? type.cast(value)
                : RuntimeDelegate.getInstance().createHeaderDelegate(type).fromString(value.toString());
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    static String format(Object value) {
        if (value == null) return "";
        if (value instanceof Locale locale) return locale.toLanguageTag();
        var delegate = RuntimeDelegate.getInstance().createHeaderDelegate((Class) value.getClass());
        return delegate == null ? value.toString() : delegate.toString(value);
    }
}
