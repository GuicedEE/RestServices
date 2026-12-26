// SPDX-License-Identifier: Apache-2.0
package com.guicedee.rest.implementations;

import jakarta.ws.rs.SeBootstrap;
import jakarta.ws.rs.core.*;
import jakarta.ws.rs.core.Response.ResponseBuilder;
import jakarta.ws.rs.core.Variant.VariantListBuilder;
import jakarta.ws.rs.ext.RuntimeDelegate;

import java.lang.annotation.Annotation;
import java.net.URI;
import java.util.*;
import java.util.concurrent.CompletionStage;

/**
 * Lightweight {@link RuntimeDelegate} for Guiced's Vert.x REST pipeline.
 * <p>
 * Supports {@link Response} building (status, entity, headers, media type) without
 * requiring a full JAX-RS implementation. Methods not needed by the Vert.x pipeline
 * throw {@link UnsupportedOperationException}.
 */
public class GuicedRuntimeDelegate extends RuntimeDelegate {

    @Override
    public ResponseBuilder createResponseBuilder() {
        return new GuicedResponseBuilder();
    }

    @Override
    public UriBuilder createUriBuilder() {
        return new GuicedUriBuilder();
    }

    @Override
    public VariantListBuilder createVariantListBuilder() {
        return new GuicedVariantListBuilder();
    }

    @Override
    public <T> T createEndpoint(Application application, Class<T> endpointType) {
        if (application == null) throw new IllegalArgumentException("An application is required");
        if (endpointType == null) throw new IllegalArgumentException("An endpoint type is required");
        // Guiced routes through Vert.x, so no endpoint type is available to create.
        throw new IllegalArgumentException("Unsupported endpoint type " + endpointType.getName()
                + ": use Vert.x routing directly.");
    }

    @SuppressWarnings("unchecked")
    @Override
    public <T> HeaderDelegate<T> createHeaderDelegate(Class<T> type) {
        if (type == null) throw new IllegalArgumentException("A header type is required");
        if (type == MediaType.class) {
            return (HeaderDelegate<T>) GuicedHeaderDelegates.of(GuicedHeaderDelegates::mediaType, GuicedHeaderDelegates::formatMediaType);
        }
        if (type == Date.class) {
            return (HeaderDelegate<T>) GuicedHeaderDelegates.of(GuicedHeaderDelegates::date, GuicedHeaderDelegates::formatDate);
        }
        if (type == CacheControl.class) {
            return (HeaderDelegate<T>) GuicedHeaderDelegates.of(GuicedHeaderDelegates::cacheControl, GuicedHeaderDelegates::formatCacheControl);
        }
        if (type == Link.class) {
            return (HeaderDelegate<T>) GuicedHeaderDelegates.of(GuicedHeaderDelegates::link, Link::toString);
        }
        if (type == EntityTag.class) {
            return (HeaderDelegate<T>) GuicedHeaderDelegates.of(GuicedHeaderDelegates::entityTag, GuicedHeaderDelegates::formatTag);
        }
        if (type == NewCookie.class) {
            return (HeaderDelegate<T>) GuicedHeaderDelegates.of(GuicedHeaderDelegates::newCookie, GuicedHeaderDelegates::formatNewCookie);
        }
        if (type == java.util.Locale.class) {
            // a language tag is the header form, such as fr-CA; Locale.toString would give fr_CA. A locale whose
            // language is not a valid subtag, such as new Locale("en-us") or the "*" range, has no tag ("und"), so
            // it is written as it was built
            return (HeaderDelegate<T>) GuicedHeaderDelegates.of(
                    text -> java.util.Locale.forLanguageTag(text.trim().replace('_', '-')),
                    locale -> locale.toLanguageTag().equals("und") && !locale.toString().isEmpty()
                            ? locale.toString().replace('_', '-') : locale.toLanguageTag());
        }
        if (type == Cookie.class) {
            return (HeaderDelegate<T>) GuicedHeaderDelegates.of(GuicedHeaderDelegates::cookie, GuicedHeaderDelegates::formatCookie);
        }
        // Types without a dedicated delegate render through toString. Unknown types whose toString delegates back to
        // RuntimeDelegate.createHeaderDelegate must be added above, or the call would recurse.
        return new HeaderDelegate<>() {
            @Override
            public T fromString(String value) {
                if (value == null) throw new IllegalArgumentException("A header value is required");
                throw new UnsupportedOperationException("Header parsing not supported for " + type.getName());
            }

            @Override
            public String toString(T value) {
                if (value == null) throw new IllegalArgumentException("A header value is required");
                return value.toString();
            }
        };
    }

    @Override
    public Link.Builder createLinkBuilder() {
        return new GuicedLinkBuilder();
    }

    @Override
    public SeBootstrap.Configuration.Builder createConfigurationBuilder() {
        throw new UnsupportedOperationException("SeBootstrap is not supported in Guiced REST — use Vert.x web server.");
    }

    @Override
    public CompletionStage<SeBootstrap.Instance> bootstrap(
            Application application, SeBootstrap.Configuration configuration) {
        throw new UnsupportedOperationException("SeBootstrap is not supported in Guiced REST — use Vert.x web server.");
    }

    @Override
    public CompletionStage<SeBootstrap.Instance> bootstrap(
            Class<? extends Application> clazz, SeBootstrap.Configuration configuration) {
        throw new UnsupportedOperationException("SeBootstrap is not supported in Guiced REST — use Vert.x web server.");
    }

    @Override
    public EntityPart.Builder createEntityPartBuilder(String partName) {
        throw new UnsupportedOperationException("EntityPart is not supported in Guiced REST.");
    }

    // ─── Response ────────────────────────────────────────────────────────────────

    /** Returns the annotations explicitly supplied to the Guiced response builder. */
    public static Annotation[] responseEntityAnnotations(Response response) {
        return response instanceof GuicedResponse guiced ? guiced.entityAnnotations() : new Annotation[0];
    }

    /** The generic type carried by a {@code GenericEntity} supplied to the response builder, or null. */
    public static java.lang.reflect.Type responseEntityType(Response response) {
        return response instanceof GuicedResponse guiced ? guiced.entityType() : null;
    }
}
