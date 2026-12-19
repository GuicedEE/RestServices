// SPDX-License-Identifier: Apache-2.0
package com.guicedee.rest.implementations;

import jakarta.ws.rs.core.Cookie;
import jakarta.ws.rs.core.EntityTag;
import jakarta.ws.rs.core.NewCookie;
import jakarta.ws.rs.ext.RuntimeDelegate.HeaderDelegate;

import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.Date;
import java.util.Locale;
import java.util.function.Function;
import java.util.regex.Pattern;

final class GuicedHeaderDelegates {
    private static final DateTimeFormatter HTTP_DATE =
            DateTimeFormatter.ofPattern("EEE, dd MMM yyyy HH:mm:ss 'GMT'", Locale.US)
                    .withZone(java.time.ZoneOffset.UTC);
    private static final Pattern ENTITY_TAG = Pattern.compile("(W/)?\"([^\"\\r\\n]*)\"");

    private GuicedHeaderDelegates() {}

    static <T> HeaderDelegate<T> of(Function<String, T> parse, Function<T, String> format) {
        return new HeaderDelegate<>() {
            @Override public T fromString(String value) { return parse.apply(value); }
            @Override public String toString(T value) { return format.apply(value); }
        };
    }

    static EntityTag entityTag(String value) {
        var match = ENTITY_TAG.matcher(value.trim());
        if (!match.matches()) throw new IllegalArgumentException("Invalid entity tag " + value);
        return new EntityTag(match.group(2), match.group(1) != null);
    }

    static String formatTag(EntityTag tag) {
        return (tag.isWeak() ? "W/\"" : "\"") + tag.getValue() + '"';
    }

    static Date date(String value) {
        return Date.from(ZonedDateTime.parse(value, DateTimeFormatter.RFC_1123_DATE_TIME).toInstant());
    }

    static String formatDate(Date value) {
        return HTTP_DATE.format(value.toInstant());
    }

    static Cookie cookie(String value) {
        String[] parts = value.split(";\\s*");
        String[] pair = pair(parts[0]);
        var builder = new Cookie.Builder(pair[0]).value(pair[1]);
        for (int index = 1; index < parts.length; index++) {
            String[] attribute = pair(parts[index]);
            switch (attribute[0].toLowerCase(Locale.ROOT)) {
                case "$path" -> builder.path(attribute[1]);
                case "$domain" -> builder.domain(attribute[1]);
                case "$version" -> builder.version(Integer.parseInt(attribute[1]));
                default -> { }
            }
        }
        return builder.build();
    }

    static NewCookie newCookie(String value) {
        String[] parts = value.split(";\\s*");
        String[] pair = pair(parts[0]);
        var builder = new NewCookie.Builder(pair[0]).value(pair[1]);
        for (int index = 1; index < parts.length; index++) {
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
        var result = new StringBuilder(cookie.getName()).append('=').append(cookie.getValue());
        attribute(result, "$Path", cookie.getPath());
        attribute(result, "$Domain", cookie.getDomain());
        attribute(result, "$Version", Integer.toString(cookie.getVersion()));
        return result.toString();
    }

    static String formatNewCookie(NewCookie cookie) {
        var result = new StringBuilder(cookie.getName()).append('=').append(cookie.getValue());
        attribute(result, "Path", cookie.getPath());
        attribute(result, "Domain", cookie.getDomain());
        attribute(result, "Comment", cookie.getComment());
        if (cookie.getMaxAge() >= 0) attribute(result, "Max-Age", Integer.toString(cookie.getMaxAge()));
        if (cookie.getExpiry() != null) attribute(result, "Expires", formatDate(cookie.getExpiry()));
        if (cookie.isSecure()) result.append(";Secure");
        if (cookie.isHttpOnly()) result.append(";HttpOnly");
        if (cookie.getSameSite() != null) attribute(result, "SameSite", switch (cookie.getSameSite()) {
            case STRICT -> "Strict";
            case LAX -> "Lax";
            case NONE -> "None";
        });
        return result.toString();
    }

    private static void attribute(StringBuilder result, String name, String value) {
        if (value != null) result.append(';').append(name).append('=').append(value);
    }
}
