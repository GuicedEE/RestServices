// SPDX-License-Identifier: Apache-2.0
package com.guicedee.rest.implementations;

import jakarta.ws.rs.core.AbstractMultivaluedMap;
import jakarta.ws.rs.core.MultivaluedMap;

import java.util.ArrayList;
import java.util.List;
import java.util.TreeMap;

/** A mutable multivalued map whose header names compare without regard to case. */
final class HeaderMultivaluedMap extends AbstractMultivaluedMap<String, Object> {
    HeaderMultivaluedMap() {
        super(new TreeMap<>(java.util.Comparator.nullsFirst(String.CASE_INSENSITIVE_ORDER)));
    }

    HeaderMultivaluedMap(MultivaluedMap<String, Object> source) {
        this();
        if (source != null) source.forEach((name, values) -> put(name, values == null ? new ArrayList<>() : new ArrayList<>(values)));
    }

    /** Replaces the values of a header, or removes the header when the value is null. */
    void replace(String name, Object value) {
        if (value == null) remove(name);
        else putSingle(name, value);
    }

    List<Object> values(String name) {
        var values = get(name);
        return values == null ? List.of() : values;
    }
}
