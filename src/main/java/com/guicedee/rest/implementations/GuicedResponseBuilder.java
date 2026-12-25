// SPDX-License-Identifier: Apache-2.0
package com.guicedee.rest.implementations;

import jakarta.ws.rs.core.CacheControl;
import jakarta.ws.rs.core.EntityTag;
import jakarta.ws.rs.core.Link;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.MultivaluedMap;
import jakarta.ws.rs.core.NewCookie;
import jakarta.ws.rs.core.Response;
import jakarta.ws.rs.core.Response.ResponseBuilder;
import jakarta.ws.rs.core.Variant;

import java.lang.annotation.Annotation;
import java.net.URI;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Date;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/** Builds {@link GuicedResponse} instances. */
final class GuicedResponseBuilder extends ResponseBuilder {
    private int status = -1;
    private String reasonPhrase;
    private Object entity;
    private Annotation[] entityAnnotations = new Annotation[0];
    private java.lang.reflect.Type entityType;
    private HeaderMultivaluedMap headers = new HeaderMultivaluedMap();

    @Override
    public Response build() {
        // A response without a status is the 204 of a no-entity response, or the 200 of one with an entity.
        int code = status != -1 ? status : entity == null ? 204 : 200;
        return new GuicedResponse(code, reasonPhrase, entity, entityAnnotations, new HeaderMultivaluedMap(headers))
                .withEntityType(entityType);
    }

    @Override
    public ResponseBuilder clone() {
        var copy = new GuicedResponseBuilder();
        copy.status = status;
        copy.reasonPhrase = reasonPhrase;
        copy.entity = entity;
        copy.entityAnnotations = entityAnnotations;
        copy.entityType = entityType;
        copy.headers = new HeaderMultivaluedMap(headers);
        return copy;
    }

    @Override public ResponseBuilder status(int status) { return status(status, null); }

    @Override
    public ResponseBuilder status(int status, String reasonPhrase) {
        if (status < 100 || status > 599) throw new IllegalArgumentException("Invalid HTTP status code " + status);
        this.status = status;
        this.reasonPhrase = reasonPhrase;
        return this;
    }

    @Override public ResponseBuilder entity(Object entity) { return entity(entity, null); }

    @Override
    public ResponseBuilder entity(Object entity, Annotation[] annotations) {
        this.entity = entity instanceof jakarta.ws.rs.core.GenericEntity<?> generic ? generic.getEntity() : entity;
        this.entityType = entity instanceof jakarta.ws.rs.core.GenericEntity<?> generic ? generic.getType() : null;
        this.entityAnnotations = annotations == null ? new Annotation[0] : annotations.clone();
        return this;
    }

    @Override
    public ResponseBuilder allow(String... methods) {
        if (methods == null || (methods.length == 1 && methods[0] == null)) return allow((Set<String>) null);
        return allow(new LinkedHashSet<>(Arrays.asList(methods)));
    }

    @Override
    public ResponseBuilder allow(Set<String> methods) {
        if (methods == null) {
            headers.remove("Allow");
            return this;
        }
        var values = new ArrayList<Object>();
        for (String method : methods) values.add(method);
        headers.put("Allow", values);
        return this;
    }

    @Override
    public ResponseBuilder cacheControl(CacheControl cacheControl) {
        headers.replace("Cache-Control", cacheControl);
        return this;
    }

    @Override
    public ResponseBuilder encoding(String encoding) {
        headers.replace("Content-Encoding", encoding);
        return this;
    }

    @Override
    public ResponseBuilder header(String name, Object value) {
        if (name == null) throw new IllegalArgumentException("A header name is required");
        if (value == null) headers.remove(name);
        else headers.add(name, value);
        return this;
    }

    @Override
    public ResponseBuilder replaceAll(MultivaluedMap<String, Object> replacement) {
        headers.clear();
        if (replacement != null) replacement.forEach((name, values) -> {
            if (values != null) headers.put(name, new ArrayList<>(values));
        });
        return this;
    }

    @Override
    public ResponseBuilder language(String language) {
        headers.replace("Content-Language", language);
        return this;
    }

    @Override
    public ResponseBuilder language(Locale language) {
        headers.replace("Content-Language", language);
        return this;
    }

    @Override
    public ResponseBuilder type(MediaType type) {
        headers.replace("Content-Type", type);
        return this;
    }

    @Override
    public ResponseBuilder type(String type) {
        headers.replace("Content-Type", type == null ? null : MediaType.valueOf(type));
        return this;
    }

    @Override
    public ResponseBuilder variant(Variant variant) {
        if (variant == null) {
            headers.remove("Content-Type");
            headers.remove("Content-Language");
            headers.remove("Content-Encoding");
            return this;
        }
        type(variant.getMediaType());
        language(variant.getLanguage());
        encoding(variant.getEncoding());
        return this;
    }

    @Override
    public ResponseBuilder variants(Variant... variants) {
        return variants(variants == null ? null : Arrays.asList(variants));
    }

    @Override
    public ResponseBuilder variants(List<Variant> variants) {
        if (variants == null) {
            headers.remove("Vary");
            return this;
        }
        if (variants.isEmpty()) return this;
        boolean type = false;
        boolean language = false;
        boolean encoding = false;
        for (Variant variant : variants) {
            type |= variant.getMediaType() != null;
            language |= variant.getLanguage() != null;
            encoding |= variant.getEncoding() != null;
        }
        var vary = new ArrayList<Object>();
        if (type) vary.add("Accept");
        if (language) vary.add("Accept-Language");
        if (encoding) vary.add("Accept-Encoding");
        if (!vary.isEmpty()) headers.put("Vary", vary);
        return this;
    }

    @Override
    public ResponseBuilder contentLocation(URI location) {
        headers.replace("Content-Location", location);
        return this;
    }

    @Override
    public ResponseBuilder cookie(NewCookie... cookies) {
        if (cookies == null) {
            headers.remove("Set-Cookie");
            return this;
        }
        for (NewCookie cookie : cookies) {
            if (cookie != null) headers.add("Set-Cookie", cookie);
        }
        return this;
    }

    @Override
    public ResponseBuilder expires(Date expires) {
        headers.replace("Expires", expires);
        return this;
    }

    @Override
    public ResponseBuilder lastModified(Date lastModified) {
        headers.replace("Last-Modified", lastModified);
        return this;
    }

    @Override
    public ResponseBuilder location(URI location) {
        headers.replace("Location", location);
        return this;
    }

    @Override
    public ResponseBuilder tag(EntityTag tag) {
        headers.replace("ETag", tag);
        return this;
    }

    @Override
    public ResponseBuilder tag(String tag) {
        headers.replace("ETag", tag == null ? null : new EntityTag(tag));
        return this;
    }

    @Override
    public ResponseBuilder links(Link... links) {
        if (links == null) {
            headers.remove("Link");
            return this;
        }
        for (Link link : links) {
            if (link != null) headers.add("Link", link);
        }
        return this;
    }

    @Override
    public ResponseBuilder link(URI uri, String rel) {
        headers.add("Link", Link.fromUri(uri).rel(rel).build());
        return this;
    }

    @Override
    public ResponseBuilder link(String uri, String rel) {
        headers.add("Link", Link.fromUri(uri).rel(rel).build());
        return this;
    }
}
