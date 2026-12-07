package com.guicedee.rest.implementations;

import jakarta.ws.rs.SeBootstrap;
import jakarta.ws.rs.core.*;
import jakarta.ws.rs.core.Response.ResponseBuilder;
import jakarta.ws.rs.core.Variant.VariantListBuilder;
import jakarta.ws.rs.ext.RuntimeDelegate;
import org.jboss.resteasy.plugins.delegates.EntityTagDelegate;
import org.jboss.resteasy.plugins.delegates.LinkDelegate;
import org.jboss.resteasy.plugins.delegates.NewCookieHeaderDelegate;
import org.jboss.resteasy.specimpl.LinkBuilderImpl;
import org.jboss.resteasy.specimpl.ResteasyUriBuilderImpl;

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
        return new ResteasyUriBuilderImpl();
    }

    @Override
    public VariantListBuilder createVariantListBuilder() {
        return new GuicedVariantListBuilder();
    }

    @Override
    public <T> T createEndpoint(Application application, Class<T> endpointType) {
        throw new UnsupportedOperationException(
                "createEndpoint is not supported in Guiced REST — use Vert.x routing directly.");
    }

    @SuppressWarnings("unchecked")
    @Override
    public <T> HeaderDelegate<T> createHeaderDelegate(Class<T> type) {
        if (type == MediaType.class) {
            return (HeaderDelegate<T>) new MediaTypeHeaderDelegate();
        }
        if (type == Date.class) {
            return (HeaderDelegate<T>) new DateHeaderDelegate();
        }
        if (type == CacheControl.class) {
            return (HeaderDelegate<T>) new CacheControlHeaderDelegate();
        }
        if (type == Link.class) {
            return (HeaderDelegate<T>) LinkDelegate.INSTANCE;
        }
        if (type == EntityTag.class) {
            return (HeaderDelegate<T>) EntityTagDelegate.INSTANCE;
        }
        if (type == NewCookie.class) {
            return (HeaderDelegate<T>) NewCookieHeaderDelegate.INSTANCE;
        }
        // Fallback: toString/fromString pass-through
        // NOTE: Do NOT call value.toString() here for types whose toString() delegates back to
        // RuntimeDelegate.createHeaderDelegate — that causes
        // infinite recursion. Unknown types that follow this pattern must be added above.
        return new HeaderDelegate<>() {
            @Override
            public T fromString(String value) {
                throw new UnsupportedOperationException("Header parsing not supported for " + type.getName());
            }

            @Override
            public String toString(T value) {
                return value == null ? "" : value.toString();
            }
        };
    }

    @Override
    public Link.Builder createLinkBuilder() {
        return new LinkBuilderImpl();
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

    // ─── ResponseBuilder ─────────────────────────────────────────────────────────

    /** Returns the annotations explicitly supplied to the Guiced response builder. */
    public static Annotation[] responseEntityAnnotations(Response response) {
        return response instanceof GuicedResponse guiced ? guiced.entityAnnotations.clone() : new Annotation[0];
    }

    private static class GuicedResponseBuilder extends ResponseBuilder {
        private int status = 200;
        private String reasonPhrase;
        private Object entity;
        private Annotation[] entityAnnotations = new Annotation[0];
        private final MultivaluedMap<String, Object> headers = new MultivaluedHashMap<>();
        private MediaType mediaType;

        @Override
        public Response build() {
            return new GuicedResponse(status, reasonPhrase, entity, entityAnnotations, headers, mediaType);
        }

        @Override
        public ResponseBuilder clone() {
            GuicedResponseBuilder copy = new GuicedResponseBuilder();
            copy.status = this.status;
            copy.reasonPhrase = this.reasonPhrase;
            copy.entity = this.entity;
            copy.entityAnnotations = this.entityAnnotations;
            copy.headers.putAll(this.headers);
            copy.mediaType = this.mediaType;
            return copy;
        }

        @Override
        public ResponseBuilder status(int status) {
            return status(status, null);
        }

        @Override
        public ResponseBuilder status(int status, String reasonPhrase) {
            if (status < 100 || status > 599) {
                throw new IllegalArgumentException("Invalid HTTP status code " + status);
            }
            this.status = status;
            this.reasonPhrase = reasonPhrase;
            return this;
        }

        @Override
        public ResponseBuilder entity(Object entity) {
            return entity(entity, null);
        }

        @Override
        public ResponseBuilder entity(Object entity, Annotation[] annotations) {
            this.entity = entity;
            this.entityAnnotations = annotations == null ? new Annotation[0] : annotations.clone();
            return this;
        }

        @Override
        public ResponseBuilder allow(String... methods) {
            headers.put("Allow", Arrays.stream(methods).map(m -> (Object) m).toList());
            return this;
        }

        @Override
        public ResponseBuilder allow(Set<String> methods) {
            headers.put("Allow", methods.stream().map(m -> (Object) m).toList());
            return this;
        }

        @Override
        public ResponseBuilder cacheControl(CacheControl cacheControl) {
            headers.putSingle("Cache-Control", cacheControl);
            return this;
        }

        @Override
        public ResponseBuilder encoding(String encoding) {
            headers.putSingle("Content-Encoding", encoding);
            return this;
        }

        @Override
        public ResponseBuilder header(String name, Object value) {
            if (value == null) {
                headers.remove(name);
            } else {
                headers.add(name, value);
            }
            return this;
        }

        @Override
        public ResponseBuilder replaceAll(MultivaluedMap<String, Object> headers) {
            this.headers.clear();
            if (headers != null) {
                this.headers.putAll(headers);
            }
            return this;
        }

        @Override
        public ResponseBuilder language(String language) {
            headers.putSingle("Content-Language", language);
            return this;
        }

        @Override
        public ResponseBuilder language(Locale language) {
            headers.putSingle("Content-Language", language);
            return this;
        }

        @Override
        public ResponseBuilder type(MediaType type) {
            this.mediaType = type;
            if (type != null) {
                headers.putSingle("Content-Type", type);
            }
            return this;
        }

        @Override
        public ResponseBuilder type(String type) {
            if (type == null) {
                this.mediaType = null;
            } else {
                // Parse manually — avoid MediaType.valueOf which recurses through RuntimeDelegate
                this.mediaType = parseMediaType(type);
            }
            if (type != null) {
                headers.putSingle("Content-Type", type);
            }
            return this;
        }

        private static MediaType parseMediaType(String value) {
            if (value == null || value.isEmpty()) return MediaType.WILDCARD_TYPE;
            String[] parts = value.split(";");
            String mediaRange = parts[0].trim();
            String type = "*", subtype = "*";
            int slash = mediaRange.indexOf('/');
            if (slash > 0) {
                type = mediaRange.substring(0, slash).trim();
                subtype = mediaRange.substring(slash + 1).trim();
            }
            Map<String, String> params = new LinkedHashMap<>();
            for (int i = 1; i < parts.length; i++) {
                String param = parts[i].trim();
                int eq = param.indexOf('=');
                if (eq > 0)
                    params.put(
                            param.substring(0, eq).trim(),
                            param.substring(eq + 1).trim());
            }
            return new MediaType(type, subtype, params);
        }

        @Override
        public ResponseBuilder variant(Variant variant) {
            return this;
        }

        @Override
        public ResponseBuilder contentLocation(URI location) {
            headers.putSingle("Content-Location", location);
            return this;
        }

        @Override
        public ResponseBuilder cookie(NewCookie... cookies) {
            if (cookies != null) {
                for (NewCookie cookie : cookies) {
                    headers.add("Set-Cookie", cookie);
                }
            }
            return this;
        }

        @Override
        public ResponseBuilder expires(Date expires) {
            headers.putSingle("Expires", expires);
            return this;
        }

        @Override
        public ResponseBuilder lastModified(Date lastModified) {
            headers.putSingle("Last-Modified", lastModified);
            return this;
        }

        @Override
        public ResponseBuilder location(URI location) {
            headers.putSingle("Location", location);
            return this;
        }

        @Override
        public ResponseBuilder tag(EntityTag tag) {
            headers.putSingle("ETag", tag);
            return this;
        }

        @Override
        public ResponseBuilder tag(String tag) {
            headers.putSingle("ETag", tag);
            return this;
        }

        @Override
        public ResponseBuilder variants(Variant... variants) {
            return this;
        }

        @Override
        public ResponseBuilder variants(List<Variant> variants) {
            return this;
        }

        @Override
        public ResponseBuilder links(Link... links) {
            if (links != null) {
                for (Link link : links) {
                    headers.add("Link", link);
                }
            }
            return this;
        }

        @Override
        public ResponseBuilder link(URI uri, String rel) {
            headers.add("Link", "<" + uri + ">; rel=\"" + rel + "\"");
            return this;
        }

        @Override
        public ResponseBuilder link(String uri, String rel) {
            headers.add("Link", "<" + uri + ">; rel=\"" + rel + "\"");
            return this;
        }
    }

    // ─── Response implementation ─────────────────────────────────────────────────

    private static class GuicedResponse extends Response {
        private final StatusType status;
        private final Object entity;
        private final Annotation[] entityAnnotations;
        private final MultivaluedMap<String, Object> headers;
        private final MediaType mediaType;

        GuicedResponse(int status, String reasonPhrase, Object entity, Annotation[] entityAnnotations,
                       MultivaluedMap<String, Object> headers, MediaType mediaType) {
            Status standard = Status.fromStatusCode(status);
            this.status = standard != null && (reasonPhrase == null || reasonPhrase.equals(standard.getReasonPhrase())) ? standard
                    : new CustomStatus(status, reasonPhrase == null ? "" : reasonPhrase);
            this.entity = entity;
            this.entityAnnotations = entityAnnotations;
            this.headers = new MultivaluedHashMap<>(headers);
            this.mediaType = mediaType;
        }

        @Override
        public int getStatus() {
            return status.getStatusCode();
        }

        @Override
        public StatusType getStatusInfo() {
            return status;
        }

        @Override
        public Object getEntity() {
            return entity;
        }

        @Override
        public <T> T readEntity(Class<T> entityType) {
            throw new UnsupportedOperationException("readEntity not supported — use getEntity().");
        }

        @Override
        public <T> T readEntity(GenericType<T> entityType) {
            throw new UnsupportedOperationException("readEntity not supported — use getEntity().");
        }

        @Override
        public <T> T readEntity(Class<T> entityType, Annotation[] annotations) {
            throw new UnsupportedOperationException("readEntity not supported — use getEntity().");
        }

        @Override
        public <T> T readEntity(GenericType<T> entityType, Annotation[] annotations) {
            throw new UnsupportedOperationException("readEntity not supported — use getEntity().");
        }

        @Override
        public boolean hasEntity() {
            return entity != null;
        }

        @Override
        public boolean bufferEntity() {
            return false;
        }

        @Override
        public void close() {
            // No-op
        }

        @Override
        public MediaType getMediaType() {
            return mediaType;
        }

        @Override
        public Locale getLanguage() {
            Object lang = headers.getFirst("Content-Language");
            return lang instanceof Locale l ? l : null;
        }

        @Override
        public int getLength() {
            return -1;
        }

        @Override
        public Set<String> getAllowedMethods() {
            List<Object> allow = headers.get("Allow");
            if (allow == null) return Set.of();
            Set<String> methods = new HashSet<>();
            for (Object o : allow) methods.add(o.toString());
            return methods;
        }

        @Override
        public Map<String, NewCookie> getCookies() {
            return Map.of();
        }

        @Override
        public EntityTag getEntityTag() {
            return null;
        }

        @Override
        public Date getDate() {
            return null;
        }

        @Override
        public Date getLastModified() {
            Object lm = headers.getFirst("Last-Modified");
            return lm instanceof Date d ? d : null;
        }

        @Override
        public URI getLocation() {
            Object loc = headers.getFirst("Location");
            if (loc instanceof URI u) return u;
            if (loc != null) return URI.create(loc.toString());
            return null;
        }

        @Override
        public Set<Link> getLinks() {
            return Set.of();
        }

        @Override
        public boolean hasLink(String relation) {
            return false;
        }

        @Override
        public Link getLink(String relation) {
            return null;
        }

        @Override
        public Link.Builder getLinkBuilder(String relation) {
            return null;
        }

        @Override
        public MultivaluedMap<String, Object> getMetadata() {
            return headers;
        }

        @Override
        public MultivaluedMap<String, Object> getHeaders() {
            return headers;
        }

        @Override
        public MultivaluedMap<String, String> getStringHeaders() {
            MultivaluedMap<String, String> result = new MultivaluedHashMap<>();
            headers.forEach((k, v) -> {
                List<String> stringValues = new ArrayList<>();
                for (Object o : v) stringValues.add(o == null ? "" : o.toString());
                result.put(k, stringValues);
            });
            return result;
        }

        @Override
        public String getHeaderString(String name) {
            List<Object> values = headers.get(name);
            if (values == null || values.isEmpty()) return null;
            return values.stream()
                    .map(String::valueOf)
                    .reduce((a, b) -> a + "," + b)
                    .orElse(null);
        }
    }

    private record CustomStatus(int statusCode, String reasonPhrase) implements Response.StatusType {
        @Override
        public int getStatusCode() {
            return statusCode;
        }

        @Override
        public Response.Status.Family getFamily() {
            return Response.Status.Family.familyOf(statusCode);
        }

        @Override
        public String getReasonPhrase() {
            return reasonPhrase;
        }
    }

    // ─── HeaderDelegate implementations ──────────────────────────────────────────

    private static class MediaTypeHeaderDelegate implements HeaderDelegate<MediaType> {
        @Override
        public MediaType fromString(String value) {
            if (value == null || value.isEmpty()) {
                return MediaType.WILDCARD_TYPE;
            }
            // Parse manually to avoid circular call to MediaType.valueOf -> HeaderDelegate.fromString
            String type = "*";
            String subtype = "*";
            Map<String, String> params = new LinkedHashMap<>();

            // Split off parameters (e.g. "application/json;charset=utf-8")
            String[] parts = value.split(";");
            String mediaRange = parts[0].trim();

            int slash = mediaRange.indexOf('/');
            if (slash > 0) {
                type = mediaRange.substring(0, slash).trim();
                subtype = mediaRange.substring(slash + 1).trim();
            } else if (!mediaRange.equals("*")) {
                type = mediaRange;
            }

            for (int i = 1; i < parts.length; i++) {
                String param = parts[i].trim();
                int eq = param.indexOf('=');
                if (eq > 0) {
                    params.put(
                            param.substring(0, eq).trim(),
                            param.substring(eq + 1).trim());
                }
            }

            return new MediaType(type, subtype, params);
        }

        @Override
        public String toString(MediaType value) {
            if (value == null) return "";
            // Format manually — avoid MediaType.toString() which recurses through RuntimeDelegate
            StringBuilder sb = new StringBuilder();
            sb.append(value.getType()).append('/').append(value.getSubtype());
            Map<String, String> params = value.getParameters();
            if (params != null && !params.isEmpty()) {
                for (Map.Entry<String, String> entry : params.entrySet()) {
                    sb.append(';').append(entry.getKey()).append('=').append(entry.getValue());
                }
            }
            return sb.toString();
        }
    }

    private static class DateHeaderDelegate implements HeaderDelegate<Date> {
        @Override
        public Date fromString(String value) {
            throw new UnsupportedOperationException("Date header parsing not supported.");
        }

        @Override
        public String toString(Date value) {
            return value == null ? "" : value.toString();
        }
    }

    private static class CacheControlHeaderDelegate implements HeaderDelegate<CacheControl> {
        @Override
        public CacheControl fromString(String value) {
            throw new UnsupportedOperationException("Cache-Control header parsing not supported.");
        }

        @Override
        public String toString(CacheControl cc) {
            if (cc == null) return "";
            StringBuilder sb = new StringBuilder();
            if (cc.isNoCache()) {
                appendDirective(sb, "no-cache");
                for (String field : cc.getNoCacheFields()) {
                    sb.append("=\"").append(field).append('"');
                }
            }
            if (cc.isNoStore()) appendDirective(sb, "no-store");
            if (cc.isNoTransform()) appendDirective(sb, "no-transform");
            if (cc.isMustRevalidate()) appendDirective(sb, "must-revalidate");
            if (cc.isProxyRevalidate()) appendDirective(sb, "proxy-revalidate");
            if (cc.isPrivate()) {
                appendDirective(sb, "private");
                for (String field : cc.getPrivateFields()) {
                    sb.append("=\"").append(field).append('"');
                }
            }
            if (!cc.isPrivate() && !cc.isNoCache()) appendDirective(sb, "public");
            if (cc.getMaxAge() != -1) appendDirective(sb, "max-age=" + cc.getMaxAge());
            if (cc.getSMaxAge() != -1) appendDirective(sb, "s-maxage=" + cc.getSMaxAge());
            for (Map.Entry<String, String> ext : cc.getCacheExtension().entrySet()) {
                String key = ext.getKey();
                String val = ext.getValue();
                appendDirective(sb, val == null || val.isEmpty() ? key : key + "=" + val);
            }
            return sb.toString();
        }

        private static void appendDirective(StringBuilder sb, String directive) {
            if (!sb.isEmpty()) sb.append(", ");
            sb.append(directive);
        }
    }
}
