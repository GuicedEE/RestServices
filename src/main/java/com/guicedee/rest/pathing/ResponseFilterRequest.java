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

/**
 * The Vert.x request as seen by a Jakarta REST filter. Pre-matching filters may change the method and URI, post-matching
 * filters may abort and replace the entity stream, and response filters see a request that has already run.
 */
final class ResponseFilterRequest implements ContainerRequestContext {
    /** The point in the request lifecycle a filter runs at. */
    enum Phase { PRE_MATCH, POST_MATCH, RESPONSE }

    private static final String ENTITY_STREAM = ResponseFilterRequest.class.getName() + ".entityStream";
    private static final String SECURITY = ResponseFilterRequest.class.getName() + ".security";

    private static final Pattern TAG = Pattern.compile("\\*|(?:W/)?\"[^\"]*\"");
    private final RoutingContext context;
    private final FilterHeaders<String> headers = new FilterHeaders<>();
    private final Map<String, Object> properties;
    private final Phase phase;
    private InputStream entity;
    private SecurityContext securityContext;
    private Response aborted;
    private boolean securityReplaced;
    private String method;
    private URI requestUri;

    ResponseFilterRequest(RoutingContext context, SecurityContext securityContext) {
        this(context, securityContext, Phase.RESPONSE);
    }

    ResponseFilterRequest(RoutingContext context, SecurityContext securityContext, Phase phase) {
        this.context = context;
        this.securityContext = securityContext;
        this.phase = phase;
        this.properties = RequestProperties.of(context);
        InputStream replaced = context.get(ENTITY_STREAM);
        context.request().headers().forEach(entry -> headers.add(entry.getKey(), entry.getValue()));
        if (replaced != null) {
            entity = replaced;
        } else {
            var body = context.body();
            var buffer = body == null ? null : body.buffer();
            if (buffer != null && buffer.length() > 0) entity = new ByteArrayInputStream(buffer.getBytes());
        }
    }

    /** The response a filter aborted the request with, or null. */
    Response aborted() { return aborted; }

    /** The method a pre-matching filter selected, or null when it did not change it. */
    String newMethod() { return method; }

    /** The request URI a pre-matching filter selected, or null when it did not change it. */
    URI newRequestUri() { return requestUri; }

    /** Publishes the entity stream and security context a post-matching filter left behind. */
    void commit() {
        if (entity != null) context.put(ENTITY_STREAM, entity);
        if (securityReplaced) context.put(SECURITY, securityContext);
    }

    /** The entity stream a filter replaced, or null. */
    static InputStream replacedEntity(RoutingContext context) { return context.get(ENTITY_STREAM); }

    /** The security context a filter replaced, or null. */
    static SecurityContext replacedSecurity(RoutingContext context) { return context.get(SECURITY); }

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
    @Override public String getMethod() { return method == null ? context.request().method().name() : method; }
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

    @Override
    public void setEntityStream(InputStream value) {
        if (phase == Phase.RESPONSE) throw requestCommitted();
        entity = value;
    }

    @Override public SecurityContext getSecurityContext() { return securityContext; }

    @Override
    public void setRequestUri(URI uri) {
        if (phase != Phase.PRE_MATCH) throw requestCommitted();
        requestUri = uri;
    }

    @Override
    public void setRequestUri(URI base, URI request) {
        if (phase != Phase.PRE_MATCH) throw requestCommitted();
        requestUri = request.isAbsolute() ? request : base.resolve(request);
    }

    @Override
    public void setMethod(String value) {
        if (phase != Phase.PRE_MATCH) throw requestCommitted();
        method = value;
    }

    @Override
    public void setSecurityContext(SecurityContext value) {
        if (phase == Phase.RESPONSE) throw requestCommitted();
        securityContext = value;
        securityReplaced = true;
    }

    @Override
    public void abortWith(Response response) {
        if (phase == Phase.RESPONSE) throw requestCommitted();
        aborted = response;
    }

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
