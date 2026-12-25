// SPDX-License-Identifier: Apache-2.0
package com.guicedee.rest.implementations;

import jakarta.ws.rs.core.CacheControl;
import jakarta.ws.rs.core.Cookie;
import jakarta.ws.rs.core.EntityTag;
import jakarta.ws.rs.core.GenericType;
import jakarta.ws.rs.core.Link;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.MultivaluedHashMap;
import jakarta.ws.rs.core.MultivaluedMap;
import jakarta.ws.rs.core.NewCookie;
import jakarta.ws.rs.core.Response;
import jakarta.ws.rs.ext.RuntimeDelegate;

import java.io.InputStream;
import java.lang.annotation.Annotation;
import java.net.URI;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/** The Guiced outbound response: status, entity and a mutable, case-insensitive header map. */
final class GuicedResponse extends Response {
    private final StatusType status;
    private final Object entity;
    private final Annotation[] entityAnnotations;
    private final HeaderMultivaluedMap headers;
    private boolean closed;
    private java.lang.reflect.Type entityType;

    GuicedResponse(int status, String reasonPhrase, Object entity, Annotation[] entityAnnotations,
                   HeaderMultivaluedMap headers) {
        Status standard = Status.fromStatusCode(status);
        this.status = standard != null && (reasonPhrase == null || reasonPhrase.equals(standard.getReasonPhrase())) ? standard
                : new CustomStatus(status, reasonPhrase == null ? "" : reasonPhrase);
        this.entity = entity;
        this.entityAnnotations = entityAnnotations;
        this.headers = headers;
    }

    GuicedResponse withEntityType(java.lang.reflect.Type type) {
        this.entityType = type;
        return this;
    }

    java.lang.reflect.Type entityType() {
        return entityType;
    }

    Annotation[] entityAnnotations() {
        return entityAnnotations.clone();
    }

    private void checkOpen() {
        if (closed) throw new IllegalStateException("The response has been closed");
    }

    @Override public int getStatus() { return status.getStatusCode(); }
    @Override public StatusType getStatusInfo() { return status; }

    @Override
    public Object getEntity() {
        checkOpen();
        return entity;
    }

    @Override
    public <T> T readEntity(Class<T> entityType) {
        return readEntity(entityType, null);
    }

    @Override
    public <T> T readEntity(GenericType<T> entityType) {
        return readEntity(entityType, null);
    }

    @Override
    public <T> T readEntity(Class<T> entityType, Annotation[] annotations) {
        checkOpen();
        if (entity != null && entityType.isInstance(entity)) return entityType.cast(entity);
        if (entity instanceof InputStream && entityType == String.class) {
            try (var stream = (InputStream) entity) {
                return entityType.cast(new String(stream.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8));
            } catch (java.io.IOException failure) {
                throw new jakarta.ws.rs.ProcessingException(failure);
            }
        }
        throw new IllegalStateException("Method not supported on an outbound message");
    }

    @Override
    @SuppressWarnings("unchecked")
    public <T> T readEntity(GenericType<T> entityType, Annotation[] annotations) {
        return (T) readEntity(entityType.getRawType(), annotations);
    }

    @Override
    public boolean hasEntity() {
        checkOpen();
        return entity != null;
    }

    @Override
    public boolean bufferEntity() {
        checkOpen();
        return false;
    }

    @Override
    public void close() {
        closed = true;
    }

    @Override
    public MediaType getMediaType() {
        Object value = headers.getFirst("Content-Type");
        return switch (value) {
            case null -> null;
            case MediaType type -> type;
            default -> MediaType.valueOf(value.toString());
        };
    }

    @Override
    public Locale getLanguage() {
        Object value = headers.getFirst("Content-Language");
        return switch (value) {
            case null -> null;
            case Locale locale -> locale;
            default -> Locale.forLanguageTag(value.toString().trim().replace('_', '-'));
        };
    }

    @Override
    public int getLength() {
        Object value = headers.getFirst("Content-Length");
        if (value == null) return -1;
        try {
            return value instanceof Number number ? number.intValue() : Integer.parseInt(value.toString().trim());
        } catch (NumberFormatException invalid) {
            return -1;
        }
    }

    @Override
    public Set<String> getAllowedMethods() {
        var methods = new LinkedHashSet<String>();
        for (Object value : headers.values("Allow")) {
            for (String method : value.toString().split(",")) {
                if (!method.isBlank()) methods.add(method.trim().toUpperCase(Locale.ROOT));
            }
        }
        return Collections.unmodifiableSet(methods);
    }

    @Override
    public Map<String, NewCookie> getCookies() {
        var cookies = new LinkedHashMap<String, NewCookie>();
        for (Object value : headers.values("Set-Cookie")) {
            NewCookie cookie = value instanceof NewCookie typed ? typed : GuicedHeaderDelegates.newCookie(value.toString());
            cookies.put(cookie.getName(), cookie);
        }
        return Collections.unmodifiableMap(cookies);
    }

    @Override
    public EntityTag getEntityTag() {
        Object value = headers.getFirst("ETag");
        return switch (value) {
            case null -> null;
            case EntityTag tag -> tag;
            default -> GuicedHeaderDelegates.entityTag(value.toString());
        };
    }

    @Override
    public Date getDate() {
        return date("Date");
    }

    @Override
    public Date getLastModified() {
        return date("Last-Modified");
    }

    private Date date(String name) {
        Object value = headers.getFirst(name);
        return switch (value) {
            case null -> null;
            case Date date -> date;
            default -> GuicedHeaderDelegates.date(value.toString());
        };
    }

    @Override
    public URI getLocation() {
        Object value = headers.getFirst("Location");
        return switch (value) {
            case null -> null;
            case URI uri -> uri;
            default -> URI.create(value.toString());
        };
    }

    @Override
    public Set<Link> getLinks() {
        var links = new LinkedHashSet<Link>();
        for (Object value : headers.values("Link")) {
            if (value instanceof Link link) links.add(link);
            else GuicedHeaderDelegates.links(value.toString()).forEach(links::add);
        }
        return Collections.unmodifiableSet(links);
    }

    @Override
    public boolean hasLink(String relation) {
        return getLink(relation) != null;
    }

    @Override
    public Link getLink(String relation) {
        for (Link link : getLinks()) {
            if (link.getRels().contains(relation)) return link;
        }
        return null;
    }

    @Override
    public Link.Builder getLinkBuilder(String relation) {
        Link link = getLink(relation);
        return link == null ? null : Link.fromLink(link);
    }

    @Override public MultivaluedMap<String, Object> getMetadata() { return headers; }
    @Override public MultivaluedMap<String, Object> getHeaders() { return headers; }

    @Override
    public MultivaluedMap<String, String> getStringHeaders() {
        var result = new MultivaluedHashMap<String, String>();
        headers.forEach((name, values) -> {
            var strings = new ArrayList<String>(values.size());
            for (Object value : values) strings.add(headerString(value));
            result.put(name, strings);
        });
        return result;
    }

    @Override
    public String getHeaderString(String name) {
        List<Object> values = headers.get(name);
        if (values == null || values.isEmpty()) return null;
        var joined = new StringBuilder();
        for (Object value : values) {
            if (!joined.isEmpty()) joined.append(',');
            joined.append(headerString(value));
        }
        return joined.toString();
    }

    /** Renders a header value through its registered header delegate, or its string form. */
    static String headerString(Object value) {
        if (value == null) return "";
        if (value instanceof String text) return text;
        if (value instanceof CacheControl || value instanceof Cookie || value instanceof NewCookie
                || value instanceof EntityTag || value instanceof Link || value instanceof MediaType
                || value instanceof Date) {
            return delegateString(value);
        }
        if (value instanceof Locale locale) return locale.toLanguageTag();
        if (value instanceof CharSequence) return value.toString();
        return delegateString(value);
    }

    @SuppressWarnings("unchecked")
    private static String delegateString(Object value) {
        var delegate = (RuntimeDelegate.HeaderDelegate<Object>) RuntimeDelegate.getInstance()
                .createHeaderDelegate(value.getClass());
        return delegate.toString(value);
    }

    private record CustomStatus(int statusCode, String reasonPhrase) implements StatusType {
        @Override public int getStatusCode() { return statusCode; }
        @Override public Status.Family getFamily() { return Status.Family.familyOf(statusCode); }
        @Override public String getReasonPhrase() { return reasonPhrase; }
    }
}
