// SPDX-License-Identifier: Apache-2.0
package com.guicedee.rest.implementations;

import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Variant;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Locale;

final class GuicedVariantListBuilder extends Variant.VariantListBuilder {
    private List<Variant> variants = new ArrayList<>();
    private List<MediaType> mediaTypes = List.of();
    private List<Locale> languages = List.of();
    private List<String> encodings = List.of();

    @Override
    public Variant.VariantListBuilder mediaTypes(MediaType... values) {
        mediaTypes = copy(values);
        return this;
    }

    @Override
    public Variant.VariantListBuilder languages(Locale... values) {
        languages = copy(values);
        return this;
    }

    @Override
    public Variant.VariantListBuilder encodings(String... values) {
        encodings = copy(values);
        return this;
    }

    @Override
    public Variant.VariantListBuilder add() {
        if (!hasMetadata()) {
            throw new IllegalStateException("A variant requires a media type, language or encoding");
        }
        for (MediaType mediaType : optional(mediaTypes)) {
            for (Locale language : optional(languages)) {
                for (String encoding : optional(encodings)) {
                    variants.add(new Variant(mediaType, language, encoding));
                }
            }
        }
        mediaTypes = List.of();
        languages = List.of();
        encodings = List.of();
        return this;
    }

    @Override
    public List<Variant> build() {
        if (hasMetadata()) {
            add();
        }
        var result = variants;
        variants = new ArrayList<>();
        return result;
    }

    private boolean hasMetadata() {
        return !mediaTypes.isEmpty() || !languages.isEmpty() || !encodings.isEmpty();
    }

    private static <T> List<T> copy(T[] values) {
        return values == null ? List.of() : Arrays.asList(values.clone());
    }

    private static <T> List<T> optional(List<T> values) {
        return values.isEmpty() ? Collections.singletonList(null) : values;
    }
}
