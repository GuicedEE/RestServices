// SPDX-License-Identifier: Apache-2.0
package com.guicedee.rest.pathing;

import com.guicedee.rest.implementations.GuicedRuntimeDelegate;
import jakarta.ws.rs.container.ContainerResponseContext;
import jakarta.ws.rs.core.EntityTag;
import jakarta.ws.rs.core.GenericEntity;
import jakarta.ws.rs.core.Link;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.MultivaluedMap;
import jakarta.ws.rs.core.NewCookie;
import jakarta.ws.rs.core.Response;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.lang.annotation.Annotation;
import java.lang.reflect.Type;
import java.net.URI;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Predicate;

final class ResponseFilterResponse implements ContainerResponseContext {
    private final FilterHeaders<Object> headers = new FilterHeaders<>();
    private final ByteArrayOutputStream body = new ByteArrayOutputStream();
    private final Annotation[] methodAnnotations;
    private OutputStream stream = body;
    private int status;
    private String reason;
    private Object entity;
    private Annotation[] annotations;
    /** True once a filter has supplied the annotations with the entity, which then describe the entity alone. */
    private boolean annotationsReplaced;

    ResponseFilterResponse(Response response, String contentType, Annotation[] methodAnnotations) {
        this.methodAnnotations = methodAnnotations;
        status = response.getStatus();
        var statusInfo = response.getStatusInfo();
        reason = statusInfo == null ? null : statusInfo.getReasonPhrase();
        entity = response.getEntity();
        annotations = GuicedRuntimeDelegate.responseEntityAnnotations(response);
        if (response.getHeaders() != null) {
            response.getHeaders().forEach((name, values) -> headers.put(name, new ArrayList<>(values)));
        }
        if (contentType != null && (response.hasEntity() || response.getMediaType() != null)
                && !headers.containsKey("Content-Type")) {
            headers.putSingle("Content-Type", contentType);
        }
    }

    Response response() {
        return Response.status(status, reason).entity(getEntity(), annotations).type(getMediaType())
                .replaceAll(headers).build();
    }

    byte[] finish(byte[] entityBytes) throws IOException {
        if (entityBytes != null) stream.write(entityBytes);
        stream.flush();
        return body.size() == 0 && entityBytes == null ? null : body.toByteArray();
    }

    @Override public int getStatus() { return status; }
    @Override public void setStatus(int code) { status = code; reason = null; }

    @Override
    public Response.StatusType getStatusInfo() {
        return Response.status(status, reason).build().getStatusInfo();
    }

    @Override
    public void setStatusInfo(Response.StatusType value) {
        status = value.getStatusCode();
        reason = value.getReasonPhrase();
    }

    @Override public MultivaluedMap<String, Object> getHeaders() { return headers; }

    @Override
    public MultivaluedMap<String, String> getStringHeaders() {
        var values = new FilterHeaders<String>();
        headers.forEach((name, entries) -> values.addAll(name, entries.stream().map(FilterHeaders::format).toList()));
        return values;
    }

    @Override public String getHeaderString(String name) { return headers.joined(name); }

    @Override
    public boolean containsHeaderString(String name, String value, Predicate<String> predicate) {
        return headers.contains(name, value, predicate);
    }

    @Override
    public Set<String> getAllowedMethods() {
        String allow = getHeaderString("Allow");
        return allow == null ? Set.of() : new LinkedHashSet<>(Arrays.asList(allow.split("\\s*,\\s*")));
    }

    @Override public Date getDate() { return headers.date("Date"); }
    @Override public Locale getLanguage() { return headers.language(); }
    @Override public int getLength() { return headers.length(); }
    @Override public MediaType getMediaType() { return headers.mediaType(); }

    @Override
    public Map<String, NewCookie> getCookies() {
        var cookies = new LinkedHashMap<String, NewCookie>();
        for (Object value : headers.getOrDefault("Set-Cookie", List.of())) {
            NewCookie cookie = value instanceof NewCookie typed ? typed : NewCookie.valueOf(value.toString());
            cookies.put(cookie.getName(), cookie);
        }
        return cookies;
    }

    @Override public EntityTag getEntityTag() { return headers.first("ETag", EntityTag.class); }
    @Override public Date getLastModified() { return headers.date("Last-Modified"); }

    @Override
    public URI getLocation() {
        String value = getHeaderString("Location");
        return value == null ? null : URI.create(value);
    }

    @Override
    public Set<Link> getLinks() {
        var links = new LinkedHashSet<Link>();
        for (Object value : headers.getOrDefault("Link", List.of())) {
            links.add(value instanceof Link typed ? typed : Link.valueOf(value.toString()));
        }
        return links;
    }

    @Override public boolean hasLink(String relation) { return getLink(relation) != null; }

    @Override
    public Link getLink(String relation) {
        return getLinks().stream().filter(link -> link.getRels().contains(relation)).findFirst().orElse(null);
    }

    @Override
    public Link.Builder getLinkBuilder(String relation) {
        Link link = getLink(relation);
        return link == null ? null : Link.fromLink(link);
    }

    @Override public boolean hasEntity() { return entity != null; }
    @Override public Object getEntity() { return entity instanceof GenericEntity<?> generic ? generic.getEntity() : entity; }
    @Override public Class<?> getEntityClass() { return getEntity() == null ? null : getEntity().getClass(); }
    @Override public Type getEntityType() { return entity instanceof GenericEntity<?> generic ? generic.getType() : getEntityClass(); }
    @Override public void setEntity(Object value) { entity = value; }

    @Override
    public void setEntity(Object value, Annotation[] annotations, MediaType mediaType) {
        entity = value;
        this.annotations = annotations == null ? new Annotation[0] : annotations.clone();
        this.annotationsReplaced = true;
        if (mediaType == null) headers.remove("Content-Type");
        else headers.putSingle("Content-Type", mediaType);
    }

    @Override
    public Annotation[] getEntityAnnotations() {
        var combined = new LinkedHashMap<Class<? extends Annotation>, Annotation>();
        if (!annotationsReplaced) for (Annotation annotation : methodAnnotations) combined.put(annotation.annotationType(), annotation);
        for (Annotation annotation : annotations) combined.put(annotation.annotationType(), annotation);
        return combined.values().toArray(Annotation[]::new);
    }

    @Override public OutputStream getEntityStream() { return stream; }
    @Override public void setEntityStream(OutputStream value) { stream = Objects.requireNonNull(value); }
}
