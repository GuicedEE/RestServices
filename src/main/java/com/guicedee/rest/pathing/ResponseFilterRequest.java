// SPDX-License-Identifier: Apache-2.0
package com.guicedee.rest.pathing;

import io.vertx.ext.web.RoutingContext;
import jakarta.ws.rs.container.ContainerRequestContext;
import jakarta.ws.rs.core.Cookie;
import jakarta.ws.rs.core.EntityTag;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.MultivaluedMap;
import jakarta.ws.rs.core.Request;
import jakarta.ws.rs.core.Response;
import jakarta.ws.rs.core.SecurityContext;
import jakarta.ws.rs.core.UriInfo;
import jakarta.ws.rs.core.Variant;

import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.net.URI;
import java.util.Collection;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.Predicate;
import java.util.regex.Pattern;

/** The Vert.x request as seen by a Jakarta REST response filter. */
final class ResponseFilterRequest implements ContainerRequestContext {
    private static final Pattern TAG = Pattern.compile("\\*|(?:W/)?\"[^\"]*\"");
    private final RoutingContext context;
    private final FilterHeaders<String> headers = new FilterHeaders<>();
    private final Map<String, Object> properties = new LinkedHashMap<>();
    private InputStream entity;
    private SecurityContext securityContext;

    ResponseFilterRequest(RoutingContext context, SecurityContext securityContext) {
        this.context = context;
        this.securityContext = securityContext;
        context.request().headers().forEach(entry -> headers.add(entry.getKey(), entry.getValue()));
        var body = context.body();
        var buffer = body == null ? null : body.buffer();
        if (buffer != null && buffer.length() > 0) entity = new ByteArrayInputStream(buffer.getBytes());
    }

    @Override public Object getProperty(String name) { return properties.get(name); }
    @Override public Collection<String> getPropertyNames() { return List.copyOf(properties.keySet()); }

    @Override
    public void setProperty(String name, Object value) {
        if (value == null) removeProperty(name);
        else properties.put(name, value);
    }

    @Override public void removeProperty(String name) { properties.remove(name); }
    @Override public UriInfo getUriInfo() { return RestUriInfo.forRequest(context); }
    @Override public Request getRequest() { return new Preconditions(); }
    @Override public String getMethod() { return context.request().method().name(); }
    @Override public MultivaluedMap<String, String> getHeaders() { return headers; }
    @Override public String getHeaderString(String name) { return headers.joined(name); }

    @Override
    public boolean containsHeaderString(String name, String value, Predicate<String> predicate) {
        return headers.contains(name, value, predicate);
    }

    @Override public Date getDate() { return headers.date("Date"); }
    @Override public Locale getLanguage() { return headers.language(); }
    @Override public int getLength() { return headers.length(); }
    @Override public MediaType getMediaType() { return headers.mediaType(); }

    @Override
    public List<MediaType> getAcceptableMediaTypes() {
        var values = context.parsedHeaders().accept().stream().map(header -> MediaType.valueOf(header.rawValue())).toList();
        return values.isEmpty() ? List.of(MediaType.WILDCARD_TYPE) : values;
    }

    @Override
    public List<Locale> getAcceptableLanguages() {
        return context.parsedHeaders().acceptLanguage().stream()
                .map(header -> Locale.forLanguageTag(header.value())).toList();
    }

    @Override
    public Map<String, Cookie> getCookies() {
        var cookies = new LinkedHashMap<String, Cookie>();
        context.request().cookies().forEach(cookie -> cookies.putIfAbsent(cookie.getName(),
                new Cookie.Builder(cookie.getName()).value(cookie.getValue()).build()));
        return cookies;
    }

    @Override public boolean hasEntity() { return entity != null; }
    @Override public InputStream getEntityStream() { return entity == null ? InputStream.nullInputStream() : entity; }
    @Override public void setEntityStream(InputStream value) { entity = value; }
    @Override public SecurityContext getSecurityContext() { return securityContext; }

    @Override public void setRequestUri(URI uri) { throw requestCommitted(); }
    @Override public void setRequestUri(URI base, URI request) { throw requestCommitted(); }
    @Override public void setMethod(String method) { throw requestCommitted(); }
    @Override public void setSecurityContext(SecurityContext value) { throw requestCommitted(); }
    @Override public void abortWith(Response response) { throw requestCommitted(); }

    private static IllegalStateException requestCommitted() {
        return new IllegalStateException("The resource has already run");
    }

    private final class Preconditions implements Request {
        @Override public String getMethod() { return ResponseFilterRequest.this.getMethod(); }

        @Override
        public Variant selectVariant(List<Variant> variants) {
            if (variants == null || variants.isEmpty()) throw new IllegalArgumentException("No variants supplied");
            var accepted = getAcceptableMediaTypes();
            var languages = context.parsedHeaders().acceptLanguage();
            var encodings = context.parsedHeaders().acceptEncoding();
            Variant preferred = null;
            double best = 0;
            for (Variant variant : variants) {
                MediaType media = variant.getMediaType();
                var match = new RouteMediaTypes(List.of(), List.of(media == null ? MediaType.WILDCARD_TYPE : media))
                        .produce(accepted);
                if (match == null) continue;
                double quality = match.quality();
                if (variant.getLanguage() != null && !languages.isEmpty()) {
                    String language = variant.getLanguage().toLanguageTag().toLowerCase(Locale.ROOT);
                    quality *= languages.stream().filter(header -> {
                        String range = header.value().toLowerCase(Locale.ROOT);
                        return range.equals("*") || language.equals(range) || language.startsWith(range + "-");
                    }).mapToDouble(header -> header.weight()).findFirst().orElse(0);
                }
                if (variant.getEncoding() != null && !encodings.isEmpty()) {
                    quality *= encodings.stream().filter(header -> header.value().equals("*")
                                    || header.value().equalsIgnoreCase(variant.getEncoding()))
                            .mapToDouble(header -> header.weight()).findFirst().orElse(0);
                }
                if (quality > best) {
                    best = quality;
                    preferred = variant;
                }
            }
            return preferred;
        }

        @Override public Response.ResponseBuilder evaluatePreconditions(EntityTag tag) { return evaluatePreconditions(null, tag); }
        @Override public Response.ResponseBuilder evaluatePreconditions(Date modified) { return evaluatePreconditions(modified, null); }

        @Override
        public Response.ResponseBuilder evaluatePreconditions(Date modified, EntityTag tag) {
            boolean safe = getMethod().equals("GET") || getMethod().equals("HEAD");
            String ifMatch = getHeaderString("If-Match");
            if (ifMatch != null && !matches(ifMatch, tag, false)) return Response.status(412);
            var unmodifiedSince = ifMatch == null ? date("If-Unmodified-Since") : null;
            if (modifiedAfter(modified, unmodifiedSince)) return Response.status(412);

            String ifNoneMatch = getHeaderString("If-None-Match");
            if (ifNoneMatch != null && matches(ifNoneMatch, tag, true)) {
                return safe ? Response.notModified().tag(tag) : Response.status(412);
            }
            var modifiedSince = ifNoneMatch == null && safe ? date("If-Modified-Since") : null;
            return modified != null && modifiedSince != null && !modifiedAfter(modified, modifiedSince)
                    ? Response.notModified().lastModified(modified) : null;
        }

        @Override
        public Response.ResponseBuilder evaluatePreconditions() {
            return getHeaderString("If-Match") == null ? null : Response.status(412);
        }

        private Date date(String name) {
            try {
                return headers.date(name);
            } catch (IllegalArgumentException | java.time.DateTimeException invalidDate) {
                return null;
            }
        }

        private boolean modifiedAfter(Date modified, Date condition) {
            return modified != null && condition != null && modified.getTime() / 1000 > condition.getTime() / 1000;
        }

        private boolean matches(String header, EntityTag tag, boolean weak) {
            return TAG.matcher(header).results().map(match -> match.group()).anyMatch(value -> {
                if (value.equals("*")) return true;
                if (tag == null) return false;
                EntityTag candidate = EntityTag.valueOf(value);
                return candidate.getValue().equals(tag.getValue()) && (weak || !tag.isWeak() && !candidate.isWeak());
            });
        }
    }
}
