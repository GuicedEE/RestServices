// SPDX-License-Identifier: Apache-2.0
package com.guicedee.rest.implementations;

import jakarta.ws.rs.core.CacheControl;
import jakarta.ws.rs.core.Cookie;
import jakarta.ws.rs.core.EntityTag;
import jakarta.ws.rs.core.Link;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.NewCookie;
import jakarta.ws.rs.ext.RuntimeDelegate.HeaderDelegate;

import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.Function;
import java.util.regex.Pattern;

final class GuicedHeaderDelegates {
    private static final DateTimeFormatter HTTP_DATE =
            DateTimeFormatter.ofPattern("EEE, dd MMM yyyy HH:mm:ss 'GMT'", Locale.US).withZone(ZoneOffset.UTC);
    private static final DateTimeFormatter RFC_850 =
            DateTimeFormatter.ofPattern("EEEE, dd-MMM-yy HH:mm:ss 'GMT'", Locale.US);
    private static final DateTimeFormatter ASCTIME =
            DateTimeFormatter.ofPattern("EEE MMM d HH:mm:ss yyyy", Locale.US);
    private static final Pattern ENTITY_TAG = Pattern.compile("(W/)?\"([^\"\\r\\n]*)\"");
    private static final Pattern TOKEN = Pattern.compile("[!#$%&'*+.^_`|~0-9A-Za-z-]+");

    private GuicedHeaderDelegates() {}

    /** Wraps a parser and formatter so that a null value is an {@link IllegalArgumentException}. */
    static <T> HeaderDelegate<T> of(Function<String, T> parse, Function<T, String> format) {
        return new HeaderDelegate<>() {
            @Override
            public T fromString(String value) {
                if (value == null) throw new IllegalArgumentException("A header value is required");
                try {
                    return parse.apply(value);
                } catch (IllegalArgumentException invalid) {
                    throw invalid;
                } catch (RuntimeException invalid) {
                    throw new IllegalArgumentException("Invalid header value " + value, invalid);
                }
            }

            @Override
            public String toString(T value) {
                if (value == null) throw new IllegalArgumentException("A header value is required");
                return format.apply(value);
            }
        };
    }

    // ─── MediaType ───────────────────────────────────────────────────────────────

    static MediaType mediaType(String value) {
        String text = value.trim();
        if (text.isEmpty()) throw new IllegalArgumentException("Empty media type");
        var parts = splitOutsideQuotes(text, ';');
        String range = parts.get(0).trim();
        String type;
        String subtype;
        if (range.equals("*")) {
            type = "*";
            subtype = "*";
        } else {
            int slash = range.indexOf('/');
            if (slash <= 0 || slash == range.length() - 1) throw new IllegalArgumentException("Invalid media type " + value);
            type = range.substring(0, slash).trim();
            subtype = range.substring(slash + 1).trim();
            if (!(TOKEN.matcher(type).matches() || type.equals("*")) || !(TOKEN.matcher(subtype).matches() || subtype.equals("*"))) {
                throw new IllegalArgumentException("Invalid media type " + value);
            }
        }
        Map<String, String> parameters = new LinkedHashMap<>();
        for (int index = 1; index < parts.size(); index++) {
            String parameter = parts.get(index).trim();
            if (parameter.isEmpty()) continue;
            int equals = parameter.indexOf('=');
            if (equals <= 0) throw new IllegalArgumentException("Invalid media type parameter " + parameter);
            String content = parameter.substring(equals + 1).trim();
            if (content.length() >= 2 && content.startsWith("\"") && content.endsWith("\"")) {
                content = content.substring(1, content.length() - 1).replaceAll("\\\\(.)", "$1");
            }
            parameters.put(parameter.substring(0, equals).trim(), content);
        }
        return new MediaType(type, subtype, parameters);
    }

    static String formatMediaType(MediaType value) {
        var result = new StringBuilder(value.getType()).append('/').append(value.getSubtype());
        value.getParameters().forEach((name, content) -> {
            result.append(';').append(name).append('=');
            if (TOKEN.matcher(content).matches()) result.append(content);
            else result.append('"').append(content.replace("\\", "\\\\").replace("\"", "\\\"")).append('"');
        });
        return result.toString();
    }

    // ─── EntityTag, Date ─────────────────────────────────────────────────────────

    static EntityTag entityTag(String value) {
        if (value == null) throw new IllegalArgumentException("An entity tag is required");
        var match = ENTITY_TAG.matcher(value.trim());
        if (!match.matches()) throw new IllegalArgumentException("Invalid entity tag " + value);
        return new EntityTag(match.group(2), match.group(1) != null);
    }

    static String formatTag(EntityTag tag) {
        return (tag.isWeak() ? "W/\"" : "\"") + tag.getValue() + '"';
    }

    static Date date(String value) {
        if (value == null) throw new IllegalArgumentException("A date is required");
        String text = value.trim();
        try {
            return Date.from(ZonedDateTime.parse(text, DateTimeFormatter.RFC_1123_DATE_TIME).toInstant());
        } catch (DateTimeParseException notRfc1123) {
            try {
                return Date.from(LocalDateTime.parse(text, RFC_850).toInstant(ZoneOffset.UTC));
            } catch (DateTimeParseException notRfc850) {
                try {
                    return Date.from(LocalDateTime.parse(text, ASCTIME).toInstant(ZoneOffset.UTC));
                } catch (DateTimeParseException invalid) {
                    throw new IllegalArgumentException("Invalid HTTP date " + value, invalid);
                }
            }
        }
    }

    static String formatDate(Date value) {
        return HTTP_DATE.format(value.toInstant());
    }

    // ─── Cookie ──────────────────────────────────────────────────────────────────

    static Cookie cookie(String value) {
        if (value == null) throw new IllegalArgumentException("A cookie is required");
        int version = 0;
        String name = null;
        String content = null;
        String path = null;
        String domain = null;
        for (String part : value.split("[;,]")) {
            if (part.isBlank()) continue;
            String[] pair = pair(part);
            switch (pair[0].toLowerCase(Locale.ROOT)) {
                case "$path" -> path = pair[1];
                case "$domain" -> domain = pair[1];
                case "$version" -> version = Integer.parseInt(pair[1]);
                default -> {
                    if (name == null) {
                        name = pair[0];
                        content = pair[1];
                    }
                }
            }
        }
        if (name == null) throw new IllegalArgumentException("Invalid cookie " + value);
        return new Cookie.Builder(name).value(content).path(path).domain(domain).version(version).build();
    }

    static NewCookie newCookie(String value) {
        if (value == null) throw new IllegalArgumentException("A cookie is required");
        String[] parts = value.split(";");
        String[] pair = pair(parts[0]);
        if (pair[0].isEmpty()) throw new IllegalArgumentException("Invalid cookie " + value);
        var builder = new NewCookie.Builder(pair[0]).value(pair[1]);
        for (int index = 1; index < parts.length; index++) {
            if (parts[index].isBlank()) continue;
            String[] attribute = pair(parts[index]);
            String content = attribute[1];
            switch (attribute[0].toLowerCase(Locale.ROOT)) {
                case "path" -> builder.path(content);
                case "domain" -> builder.domain(content);
                case "version" -> builder.version(Integer.parseInt(content));
                case "comment" -> builder.comment(content);
                case "max-age" -> builder.maxAge(Integer.parseInt(content));
                case "expires" -> builder.expiry(date(content));
                case "secure" -> builder.secure(true);
                case "httponly" -> builder.httpOnly(true);
                case "samesite" -> builder.sameSite(NewCookie.SameSite.valueOf(content.toUpperCase(Locale.ROOT)));
                default -> { }
            }
        }
        return builder.build();
    }

    private static String[] pair(String value) {
        int equals = value.indexOf('=');
        if (equals == -1) return new String[]{value.trim(), ""};
        String content = value.substring(equals + 1).trim();
        if (content.length() >= 2 && content.startsWith("\"") && content.endsWith("\"")) {
            content = content.substring(1, content.length() - 1);
        }
        return new String[]{value.substring(0, equals).trim(), content};
    }

    static String formatCookie(Cookie cookie) {
        var result = new StringBuilder();
        result.append("$Version=").append(cookie.getVersion()).append(';');
        result.append(cookie.getName()).append('=').append(cookie.getValue());
        attribute(result, "$Path", cookie.getPath());
        attribute(result, "$Domain", cookie.getDomain());
        return result.toString();
    }

    static String formatNewCookie(NewCookie cookie) {
        var result = new StringBuilder(cookie.getName()).append('=').append(cookie.getValue());
        result.append(";Version=").append(cookie.getVersion());
        attribute(result, "Comment", cookie.getComment());
        attribute(result, "Domain", cookie.getDomain());
        if (cookie.getMaxAge() != -1) attribute(result, "Max-Age", Integer.toString(cookie.getMaxAge()));
        attribute(result, "Path", cookie.getPath());
        if (cookie.isSecure()) result.append(";Secure");
        if (cookie.isHttpOnly()) result.append(";HttpOnly");
        if (cookie.getExpiry() != null) attribute(result, "Expires", formatDate(cookie.getExpiry()));
        if (cookie.getSameSite() != null) attribute(result, "SameSite", switch (cookie.getSameSite()) {
            case STRICT -> "Strict";
            case LAX -> "Lax";
            case NONE -> "None";
        });
        return result.toString();
    }

    private static void attribute(StringBuilder result, String name, String value) {
        if (value != null && !value.isEmpty()) result.append(';').append(name).append('=').append(value);
    }

    // ─── CacheControl ────────────────────────────────────────────────────────────

    static CacheControl cacheControl(String value) {
        if (value == null) throw new IllegalArgumentException("A cache control value is required");
        var control = new CacheControl();
        control.setNoTransform(false);
        for (String directive : splitOutsideQuotes(value, ',')) {
            String text = directive.trim();
            if (text.isEmpty()) continue;
            int equals = text.indexOf('=');
            String name = (equals == -1 ? text : text.substring(0, equals)).trim().toLowerCase(Locale.ROOT);
            String content = equals == -1 ? null : unquote(text.substring(equals + 1).trim());
            switch (name) {
                case "no-cache" -> {
                    control.setNoCache(true);
                    if (content != null) {
                        for (String field : content.split(",")) control.getNoCacheFields().add(field.trim());
                    }
                }
                case "private" -> {
                    control.setPrivate(true);
                    if (content != null) {
                        for (String field : content.split(",")) control.getPrivateFields().add(field.trim());
                    }
                }
                case "no-store" -> control.setNoStore(true);
                case "no-transform" -> control.setNoTransform(true);
                case "must-revalidate" -> control.setMustRevalidate(true);
                case "proxy-revalidate" -> control.setProxyRevalidate(true);
                case "max-age" -> control.setMaxAge(Integer.parseInt(content));
                case "s-maxage" -> control.setSMaxAge(Integer.parseInt(content));
                default -> control.getCacheExtension().put(text.substring(0, equals == -1 ? text.length() : equals).trim(),
                        content == null ? "" : content);
            }
        }
        return control;
    }

    static String formatCacheControl(CacheControl cc) {
        var result = new StringBuilder();
        if (cc.isNoCache()) directive(result, "no-cache" + fields(cc.getNoCacheFields()));
        if (cc.isPrivate()) directive(result, "private" + fields(cc.getPrivateFields()));
        if (cc.isNoStore()) directive(result, "no-store");
        if (cc.isNoTransform()) directive(result, "no-transform");
        if (cc.isMustRevalidate()) directive(result, "must-revalidate");
        if (cc.isProxyRevalidate()) directive(result, "proxy-revalidate");
        if (cc.getMaxAge() != -1) directive(result, "max-age=" + cc.getMaxAge());
        if (cc.getSMaxAge() != -1) directive(result, "s-maxage=" + cc.getSMaxAge());
        cc.getCacheExtension().forEach((key, content) -> {
            if (content == null || content.isEmpty()) directive(result, key);
            else directive(result, key + "=" + (TOKEN.matcher(content).matches() ? content : '"' + content + '"'));
        });
        return result.toString();
    }

    private static String fields(List<String> fields) {
        return fields.isEmpty() ? "" : "=\"" + String.join(",", fields) + '"';
    }

    private static void directive(StringBuilder result, String directive) {
        if (!result.isEmpty()) result.append(", ");
        result.append(directive);
    }

    // ─── Link ────────────────────────────────────────────────────────────────────

    static Link link(String value) {
        if (value == null) throw new IllegalArgumentException("A link is required");
        return new GuicedLinkBuilder().link(value).build();
    }

    /** Parses a Link header value that may carry several comma separated links. */
    static List<Link> links(String value) {
        var links = new ArrayList<Link>();
        for (String text : splitOutsideQuotes(value, ',')) {
            if (!text.isBlank()) links.add(link(text.trim()));
        }
        return links;
    }

    // ─── Helpers ─────────────────────────────────────────────────────────────────

    private static String unquote(String content) {
        return content.length() >= 2 && content.startsWith("\"") && content.endsWith("\"")
                ? content.substring(1, content.length() - 1) : content;
    }

    /** Splits on a separator, ignoring separators inside double quotes and angle brackets. */
    static List<String> splitOutsideQuotes(String value, char separator) {
        var parts = new ArrayList<String>();
        var current = new StringBuilder();
        boolean quoted = false;
        boolean angle = false;
        for (int index = 0; index < value.length(); index++) {
            char character = value.charAt(index);
            if (character == '\\' && quoted && index + 1 < value.length()) {
                current.append(character).append(value.charAt(++index));
                continue;
            }
            if (character == '"') quoted = !quoted;
            else if (!quoted && character == '<') angle = true;
            else if (!quoted && character == '>') angle = false;
            if (character == separator && !quoted && !angle) {
                parts.add(current.toString());
                current.setLength(0);
            } else {
                current.append(character);
            }
        }
        parts.add(current.toString());
        return parts;
    }
}
