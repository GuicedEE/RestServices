// SPDX-License-Identifier: Apache-2.0
package com.guicedee.rest.implementations;

import jakarta.ws.rs.Path;
import jakarta.ws.rs.core.UriBuilder;
import jakarta.ws.rs.core.UriBuilderException;

import java.lang.reflect.AnnotatedElement;
import java.lang.reflect.Method;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.function.Function;
import java.util.regex.MatchResult;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

final class GuicedUriBuilder extends UriBuilder {
    private static final Pattern TEMPLATE = Pattern.compile("\\{\\s*([\\w.-]+)\\s*(?::(?:[^{}]|\\{[^{}]*})*)?}");
    private static final String PATH = "/:@!$&'()*+,;=";
    private static final String QUERY = PATH + "?";
    private static final String PARAMETER = "/:@!$'()*,;";
    private static final String MATRIX = ":@!$&'()*+,";
    private static final String HEX = "0123456789ABCDEF";

    private String scheme;
    private String authority;
    private String userInfo;
    private String host;
    private int port = -1;
    private String path = "";
    private String query;
    private String fragment;
    private String opaque;

    @Override
    public GuicedUriBuilder clone() {
        var copy = new GuicedUriBuilder();
        copy.scheme = scheme;
        copy.authority = authority;
        copy.userInfo = userInfo;
        copy.host = host;
        copy.port = port;
        copy.path = path;
        copy.query = query;
        copy.fragment = fragment;
        copy.opaque = opaque;
        return copy;
    }

    @Override
    public UriBuilder uri(URI uri) {
        required(uri, "uri");
        if (uri.getScheme() != null) scheme = uri.getScheme();
        if (uri.isOpaque()) {
            opaque = uri.getRawSchemeSpecificPart();
        } else {
            opaque = null;
            if (uri.getRawAuthority() != null) {
                authority = uri.getHost() == null ? uri.getRawAuthority() : null;
                userInfo = uri.getRawUserInfo();
                host = uri.getHost();
                port = uri.getPort();
            }
            if (!uri.getRawPath().isEmpty()) path = uri.getRawPath();
            if (uri.getRawQuery() != null) query = uri.getRawQuery();
        }
        if (uri.getRawFragment() != null) fragment = uri.getRawFragment();
        return this;
    }

    @Override
    public UriBuilder uri(String value) {
        required(value, "uri");
        // Hide template expressions from URI's syntax parser, including delimiters within regexes.
        var tokens = new LinkedHashMap<String, String>();
        var matcher = TEMPLATE.matcher(value);
        String escaped = matcher.replaceAll(match -> {
            String token = "guiced-template-" + tokens.size() + "-";
            while (value.contains(token)) token += "-";
            tokens.put(token, match.group());
            return token;
        });
        uri(URI.create(escaped.replace(" ", "%20")));
        for (var entry : tokens.entrySet()) {
            String token = entry.getKey();
            String template = entry.getValue();
            scheme = restore(scheme, token, template);
            authority = restore(authority, token, template);
            userInfo = restore(userInfo, token, template);
            host = restore(host, token, template);
            path = restore(path, token, template);
            query = restore(query, token, template);
            fragment = restore(fragment, token, template);
            opaque = restore(opaque, token, template);
        }
        return this;
    }

    private static String restore(String value, String token, String template) {
        return value == null ? null : value.replace(token, template);
    }

    @Override public UriBuilder scheme(String value) { scheme = value; return this; }

    @Override
    public UriBuilder schemeSpecificPart(String value) {
        var parsed = new GuicedUriBuilder();
        parsed.uri((scheme == null ? "x" : scheme) + ":" + required(value, "scheme specific part"));
        authority = parsed.authority;
        userInfo = parsed.userInfo;
        host = parsed.host;
        port = parsed.port;
        path = parsed.path;
        query = parsed.query;
        opaque = parsed.opaque;
        return this;
    }

    @Override public UriBuilder userInfo(String value) { userInfo = optional(value, ":!$&'()*+,;="); return this; }

    @Override
    public UriBuilder host(String value) {
        if ("".equals(value)) throw new IllegalArgumentException("Empty URI host");
        host = value;
        authority = null;
        return this;
    }

    @Override
    public UriBuilder port(int value) {
        if (value < -1) throw new IllegalArgumentException("Invalid URI port " + value);
        port = value;
        return this;
    }

    @Override public UriBuilder replacePath(String value) { path = value == null ? "" : literal(value, PATH); return this; }

    @Override
    public UriBuilder path(String value) {
        String next = literal(value, PATH);
        if (path.isEmpty()) path = next;
        else if (!next.isEmpty()) {
            if (path.endsWith("/") && next.startsWith("/")) path += next.substring(1);
            else path += path.endsWith("/") || next.startsWith("/") ? next : "/" + next;
        }
        return this;
    }

    @Override public UriBuilder path(Class resource) { return annotatedPath(resource); }
    @Override public UriBuilder path(Method method) { return annotatedPath(method); }

    @Override
    public UriBuilder path(Class resource, String methodName) {
        required(resource, "resource");
        required(methodName, "method name");
        var matches = Arrays.stream(resource.getMethods())
                .filter(method -> method.getName().equals(methodName) && method.isAnnotationPresent(Path.class)).toList();
        if (matches.size() != 1) throw new IllegalArgumentException("Expected one @Path method named " + methodName);
        return path(matches.getFirst());
    }

    private UriBuilder annotatedPath(AnnotatedElement resource) {
        required(resource, "resource");
        Path route = resource.getAnnotation(Path.class);
        if (route == null) throw new IllegalArgumentException("Missing @Path on " + resource);
        return path(route.value());
    }

    @Override
    public UriBuilder segment(String... segments) {
        required(segments, "segments");
        for (String segment : segments) path(literal(segment, PATH.replace("/", "")));
        return this;
    }

    @Override
    public UriBuilder replaceMatrix(String value) {
        int start = path.indexOf(';', path.lastIndexOf('/') + 1);
        if (start >= 0) path = path.substring(0, start);
        if (value != null && !value.isEmpty()) path += ";" + literal(value, PATH.replace("/", ""));
        return this;
    }

    @Override
    public UriBuilder matrixParam(String name, Object... values) {
        path += parameters(name, values, ";", MATRIX);
        return this;
    }

    @Override
    public UriBuilder replaceMatrixParam(String name, Object... values) {
        int start = path.indexOf(';', path.lastIndexOf('/') + 1);
        if (start >= 0) {
            path = path.substring(0, start) + remove(path.substring(start), literal(name, MATRIX), ";");
        }
        return values == null ? this : matrixParam(name, values);
    }

    @Override public UriBuilder replaceQuery(String value) { query = optional(value, QUERY); return this; }

    @Override
    public UriBuilder queryParam(String name, Object... values) {
        String addition = parameters(name, values, "&", PARAMETER + "?");
        if (!addition.isEmpty()) query = query == null || query.isEmpty() ? addition.substring(1) : query + addition;
        return this;
    }

    @Override
    public UriBuilder replaceQueryParam(String name, Object... values) {
        String key = literal(name, PARAMETER + "?");
        if (query != null) {
            String retained = remove("&" + query, key, "&");
            query = retained.isEmpty() ? null : retained.substring(1);
        }
        return values == null ? this : queryParam(name, values);
    }

    private static String remove(String parameters, String name, String separator) {
        var retained = new StringBuilder();
        for (String parameter : parameters.substring(1).split(separator, -1)) {
            if (!parameter.equals(name) && !parameter.startsWith(name + "=")) retained.append(separator).append(parameter);
        }
        return retained.toString();
    }

    private static String parameters(String name, Object[] values, String separator, String allowed) {
        boolean query = separator.equals("&");
        String key = literal(name, allowed, query);
        var result = new StringBuilder();
        for (Object value : values) {
            result.append(separator).append(key).append('=').append(literal(requireValue(value).toString(), allowed, query));
        }
        return result.toString();
    }

    @Override public UriBuilder fragment(String value) { fragment = optional(value, QUERY); return this; }

    @Override public UriBuilder resolveTemplate(String name, Object value) { return resolveTemplate(name, value, true); }
    @Override public UriBuilder resolveTemplate(String name, Object value, boolean slash) { return resolveTemplates(Map.of(requireValue(name).toString(), requireValue(value)), slash); }
    @Override public UriBuilder resolveTemplateFromEncoded(String name, Object value) { return resolveTemplatesFromEncoded(Map.of(requireValue(name).toString(), requireValue(value))); }
    @Override public UriBuilder resolveTemplates(Map<String, Object> values) { return resolveTemplates(values, true); }
    @Override public UriBuilder resolveTemplates(Map<String, Object> values, boolean slash) { return substitute(values, false, slash, false); }
    @Override public UriBuilder resolveTemplatesFromEncoded(Map<String, Object> values) { return substitute(values, true, true, false); }

    @Override public URI buildFromMap(Map<String, ?> values) { return buildFromMap(values, true); }
    @Override public URI buildFromMap(Map<String, ?> values, boolean slash) { return build(values, false, slash); }
    @Override public URI buildFromEncodedMap(Map<String, ?> values) { return build(values, true, true); }
    @Override public URI build(Object... values) { return build(values, true); }
    @Override public URI build(Object[] values, boolean slash) { return build(positional(values), false, slash); }
    @Override public URI buildFromEncoded(Object... values) { return build(positional(values), true, true); }

    private Map<String, Object> positional(Object[] values) {
        required(values, "template values");
        var names = TEMPLATE.matcher(toTemplate()).results().map(match -> match.group(1)).distinct().toList();
        if (values.length < names.size()) throw new IllegalArgumentException("Missing URI template values");
        var mapped = new LinkedHashMap<String, Object>();
        for (int index = 0; index < names.size(); index++) mapped.put(names.get(index), values[index]);
        return mapped;
    }

    private URI build(Map<String, ?> values, boolean encoded, boolean slash) {
        required(values, "template values");
        String uri = clone().substitute(values, encoded, slash, true).toTemplate();
        try {
            URI built = URI.create(uri);
            if (built.getRawAuthority() != null && built.getHost() == null && built.getRawAuthority().indexOf('@') >= 0) {
                throw new UriBuilderException("The URI has no host: " + uri);
            }
            return built;
        } catch (IllegalArgumentException failure) {
            throw new UriBuilderException(failure);
        }
    }

    private GuicedUriBuilder substitute(Map<String, ?> values, boolean encoded, boolean slash, boolean complete) {
        required(values, "template values");
        for (var name : values.keySet()) required(name, "template name");
        Function<MatchResult, String> lookup = match -> {
            String name = match.group(1);
            if (values.containsKey(name)) return requireValue(values.get(name)).toString();
            if (complete) throw new IllegalArgumentException("Missing URI template value for " + name);
            return null;
        };
        scheme = substitute(scheme, lookup, "+", encoded);
        authority = substitute(authority, lookup, ":@[]", encoded);
        userInfo = substitute(userInfo, lookup, ":!$&'()*+,;=", encoded);
        host = substitute(host, lookup, ":[]", encoded);
        path = substitute(path, lookup, slash && !encoded ? PATH.substring(1) : PATH, encoded);
        query = substitute(query, lookup, PARAMETER + "?", encoded);
        fragment = substitute(fragment, lookup, QUERY, encoded);
        opaque = substitute(opaque, lookup, QUERY, encoded);
        return this;
    }

    private static String substitute(String text, Function<MatchResult, String> lookup, String allowed, boolean encoded) {
        if (text == null) return null;
        return TEMPLATE.matcher(text).replaceAll(match -> {
            String value = lookup.apply(match);
            return Matcher.quoteReplacement(value == null ? match.group() : encode(value, allowed, encoded));
        });
    }

    @Override
    public String toTemplate() {
        var result = new StringBuilder();
        if (scheme != null) result.append(scheme).append(':');
        if (opaque != null) result.append(opaque);
        else {
            if (authority != null) result.append("//").append(authority);
            else if (host != null) {
                result.append("//");
                if (userInfo != null) result.append(userInfo).append('@');
                result.append(host);
                if (port != -1) result.append(':').append(port);
            }
            if ((authority != null || host != null) && !path.isEmpty() && !path.startsWith("/")) result.append('/');
            result.append(path);
            if (query != null) result.append('?').append(query);
        }
        if (fragment != null) result.append('#').append(fragment);
        return result.toString();
    }

    private static <T> T required(T value, String name) {
        if (value == null) throw new IllegalArgumentException("A " + name + " is required");
        return value;
    }

    private static Object requireValue(Object value) {
        if (value == null) throw new IllegalArgumentException("URI value cannot be null");
        return value;
    }

    private static String optional(String value, String allowed) {
        return value == null ? null : literal(value, allowed);
    }

    private static String literal(String value, String allowed) {
        return literal(value, allowed, false);
    }

    private static String literal(String value, String allowed, boolean plusForSpace) {
        var matcher = TEMPLATE.matcher(requireValue(value).toString());
        var result = new StringBuilder();
        int end = 0;
        while (matcher.find()) {
            result.append(encode(value.substring(end, matcher.start()), allowed, true, plusForSpace)).append(matcher.group());
            end = matcher.end();
        }
        return result.append(encode(value.substring(end), allowed, true, plusForSpace)).toString();
    }

    private static String encode(String value, String allowed, boolean preserveEscapes) {
        return encode(value, allowed, preserveEscapes, false);
    }

    private static String encode(String value, String allowed, boolean preserveEscapes, boolean plusForSpace) {
        var result = new StringBuilder();
        byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
        for (int index = 0; index < bytes.length; index++) {
            int next = bytes[index] & 0xff;
            if (next >= 'a' && next <= 'z' || next >= 'A' && next <= 'Z' || next >= '0' && next <= '9'
                    || "-._~".indexOf(next) >= 0 || allowed.indexOf(next) >= 0) {
                result.append((char) next);
            } else if (plusForSpace && next == ' ') {
                result.append('+');
            } else if (preserveEscapes && next == '%' && index + 2 < bytes.length
                    && Character.digit(bytes[index + 1], 16) >= 0 && Character.digit(bytes[index + 2], 16) >= 0) {
                result.append('%').append((char) bytes[++index]).append((char) bytes[++index]);
            } else {
                result.append('%').append(HEX.charAt(next >>> 4)).append(HEX.charAt(next & 0xf));
            }
        }
        return result.toString();
    }
}
