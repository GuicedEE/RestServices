// SPDX-License-Identifier: Apache-2.0
package com.guicedee.rest.implementations;

import jakarta.ws.rs.core.Link;
import jakarta.ws.rs.core.UriBuilder;

import java.net.URI;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.regex.Pattern;

final class GuicedLinkBuilder implements Link.Builder {
    private static final Pattern LINK = Pattern.compile("\\s*<([^>]*)>\\s*(.*)", Pattern.DOTALL);
    private static final Pattern PARAMETER = Pattern.compile("\\s*;\\s*([^=;\\s]+)\\s*=\\s*(?:\"((?:[^\"\\\\]|\\\\.)*)\"|([^;\\s]+))\\s*");
    private static final Pattern ESCAPE = Pattern.compile("\\\\(.)");

    private final Map<String, String> params = new LinkedHashMap<>();
    private UriBuilder target;
    private URI base;

    @Override
    public Link.Builder link(Link link) {
        uri(required(link, "link").getUri());
        params.putAll(link.getParams());
        return this;
    }

    @Override
    public Link.Builder link(String value) {
        var link = LINK.matcher(required(value, "link"));
        if (!link.matches()) throw new IllegalArgumentException("Invalid Link " + value);
        var parameters = PARAMETER.matcher(link.group(2));
        int end = 0;
        uri(link.group(1));
        while (parameters.find() && parameters.start() == end) {
            String quoted = parameters.group(2);
            param(parameters.group(1), quoted == null ? parameters.group(3) : ESCAPE.matcher(quoted).replaceAll("$1"));
            end = parameters.end();
        }
        if (end != link.group(2).length()) throw new IllegalArgumentException("Invalid Link parameters " + value);
        return this;
    }

    @Override public Link.Builder uri(URI uri) { return uriBuilder(UriBuilder.fromUri(required(uri, "uri"))); }
    @Override public Link.Builder uri(String uri) { return uriBuilder(UriBuilder.fromUri(required(uri, "uri"))); }
    @Override public Link.Builder baseUri(URI uri) { base = uri; return this; }
    @Override public Link.Builder baseUri(String uri) { return baseUri(uri == null ? null : URI.create(uri)); }
    @Override public Link.Builder uriBuilder(UriBuilder builder) { target = required(builder, "uri builder").clone(); return this; }
    @Override public Link.Builder title(String title) { return param(Link.TITLE, title); }
    @Override public Link.Builder type(String type) { return param(Link.TYPE, type); }

    @Override
    public Link.Builder rel(String relation) {
        required(relation, "relation");
        params.merge(Link.REL, relation, (current, next) -> current + " " + next);
        return this;
    }

    @Override
    public Link.Builder param(String name, String value) {
        params.put(required(name, "parameter name"), required(value, "parameter value"));
        return this;
    }

    @Override
    public Link build(Object... values) {
        URI uri = target == null ? URI.create("") : target.build(values);
        return new GuicedLink(base == null ? uri : base.resolve(uri), Map.copyOf(params));
    }

    @Override
    public Link buildRelativized(URI uri, Object... values) {
        return new GuicedLink(uri.relativize(build(values).getUri()), Map.copyOf(params));
    }

    private static <T> T required(T value, String name) {
        if (value == null) throw new IllegalArgumentException("A " + name + " is required");
        return value;
    }

    private static final class GuicedLink extends Link {
        private final URI uri;
        private final Map<String, String> params;

        private GuicedLink(URI uri, Map<String, String> params) {
            this.uri = uri;
            this.params = params;
        }

        @Override public URI getUri() { return uri; }
        @Override public UriBuilder getUriBuilder() { return UriBuilder.fromUri(uri); }
        @Override public String getRel() { return params.get(REL); }
        @Override public List<String> getRels() { return getRel() == null ? List.of() : List.of(getRel().split("\\s+")); }
        @Override public String getTitle() { return params.get(TITLE); }
        @Override public String getType() { return params.get(TYPE); }
        @Override public Map<String, String> getParams() { return params; }

        @Override
        public String toString() {
            var result = new StringBuilder("<").append(uri).append('>');
            params.forEach((name, value) -> result.append("; ").append(name).append("=\"")
                    .append(value.replace("\\", "\\\\").replace("\"", "\\\"")).append('"'));
            return result.toString();
        }

        @Override
        public boolean equals(Object value) {
            return value instanceof Link other && uri.equals(other.getUri()) && params.equals(other.getParams());
        }

        @Override public int hashCode() { return Objects.hash(uri, params); }
    }
}
