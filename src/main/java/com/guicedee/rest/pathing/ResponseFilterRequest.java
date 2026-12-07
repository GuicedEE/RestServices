package com.guicedee.rest.pathing;

import io.vertx.ext.web.RoutingContext;
import jakarta.ws.rs.core.HttpHeaders;
import jakarta.ws.rs.core.MultivaluedMap;
import jakarta.ws.rs.core.UriBuilder;
import org.jboss.resteasy.core.Headers;
import org.jboss.resteasy.plugins.server.BaseHttpRequest;
import org.jboss.resteasy.specimpl.ResteasyHttpHeaders;
import org.jboss.resteasy.specimpl.ResteasyUriInfo;
import org.jboss.resteasy.spi.ResteasyAsynchronousContext;

import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.util.Collections;
import java.util.Enumeration;
import java.util.LinkedHashMap;
import java.util.Map;

/** Adapts the current Vert.x request for the read-only request side of a response filter. */
final class ResponseFilterRequest extends BaseHttpRequest {
    private final RoutingContext context;
    private final ResteasyHttpHeaders headers;
    private final Map<String, Object> properties = new LinkedHashMap<>();
    private InputStream entity;

    ResponseFilterRequest(RoutingContext context) {
        super(uriInfo(context));
        this.context = context;
        var values = new Headers<String>();
        context.request().headers().forEach(entry -> values.add(entry.getKey(), entry.getValue()));
        headers = new ResteasyHttpHeaders(values);
        var body = context.body();
        var buffer = body == null ? null : body.buffer();
        entity = buffer == null ? InputStream.nullInputStream() : new ByteArrayInputStream(buffer.getBytes());
    }

    private static ResteasyUriInfo uriInfo(RoutingContext context) {
        String basePath = context.get(OperationRegistry.APPLICATION_PATH, "/");
        var uri = new ResteasyUriInfo(context.request().absoluteURI(), PathHandler.normalizePath(basePath));
        context.pathParams().forEach((name, value) -> {
            String encoded = UriBuilder.fromPath("{value}").build(value).toString();
            uri.addEncodedPathParameter(name, encoded);
        });
        return uri;
    }

    @Override public HttpHeaders getHttpHeaders() { return headers; }
    @Override public MultivaluedMap<String, String> getMutableHeaders() { return headers.getMutableHeaders(); }
    @Override public InputStream getInputStream() { return entity; }
    @Override public void setInputStream(InputStream entity) { this.entity = entity; }
    @Override public String getHttpMethod() { return context.request().method().name(); }
    @Override public Object getAttribute(String name) { return properties.get(name); }
    @Override public void setAttribute(String name, Object value) { properties.put(name, value); }
    @Override public void removeAttribute(String name) { properties.remove(name); }
    @Override public Enumeration<String> getAttributeNames() { return Collections.enumeration(properties.keySet()); }
    @Override public String getRemoteAddress() { return context.request().remoteAddress().hostAddress(); }
    @Override public String getRemoteHost() { return context.request().remoteAddress().host(); }
    @Override public boolean wasForwarded() { return false; }

    @Override
    public void setHttpMethod(String method) {
        throw new IllegalStateException("Request method is fixed during response filtering");
    }

    @Override
    public void forward(String path) {
        throw new IllegalStateException("Cannot forward a request during response filtering");
    }

    @Override
    public ResteasyAsynchronousContext getAsyncContext() {
        throw new UnsupportedOperationException("Response filters run before the Vert.x response is written");
    }
}
