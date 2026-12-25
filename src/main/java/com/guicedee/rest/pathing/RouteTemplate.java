// SPDX-License-Identifier: Apache-2.0
package com.guicedee.rest.pathing;

import java.lang.reflect.Method;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/** Compiles Jakarta REST URI templates and keeps template metadata for matching order. */
record RouteTemplate(Pattern pattern, List<String> parameters, int literals, int expressions,
                     int rootParameters, int rootSuffixLength) {
    private static final Pattern VARIABLE =
            Pattern.compile("\\{\\s*([\\w.-]+)\\s*(?::\\s*((?:\\\\.|[^{}\\\\]|\\{[^{}]*})+?))?}");
    private static final Pattern MATRIX = Pattern.compile(";[^/]*");

    static final Comparator<RouteTemplate> SPECIFICITY = Comparator.comparingInt(RouteTemplate::literals)
            .thenComparingInt(template -> template.parameters().size())
            .thenComparingInt(RouteTemplate::expressions);

    static RouteTemplate compile(String path) {
        String normalized = PathHandler.normalizePath(path);
        return compile(normalized, normalized.length(), false);
    }

    static RouteTemplate compile(String basePath, Method method, boolean locator) {
        String base = PathHandler.normalizePath(basePath);
        String path = PathHandler.normalizePath(PathHandler.getFullPath(basePath, method));
        return compile(path, base.equals("/") ? 0 : base.length(), locator);
    }

    private static RouteTemplate compile(String path, int rootEnd, boolean locator) {
        var expression = new StringBuilder("^");
        var parameters = new ArrayList<String>();
        var root = appendTemplate(path.substring(0, rootEnd), expression, parameters);
        int rootParameters = parameters.size();
        var endpoint = appendTemplate(path.substring(rootEnd), expression, parameters);
        if (locator) {
            expression.append(path.equals("/") ? "(?<tail>.*)$" : "(?<tail>/.*)?$");
        } else {
            expression.append(path.equals("/") ? "$" : "/?$");
        }
        return new RouteTemplate(Pattern.compile(expression.toString()), List.copyOf(parameters),
                root.literals() + endpoint.literals(), root.expressions() + endpoint.expressions(),
                rootParameters, root.suffixLength());
    }

    private static Specificity appendTemplate(String path, StringBuilder expression, List<String> parameters) {
        var variables = VARIABLE.matcher(path);
        int offset = 0;
        int literals = 0;
        int expressions = 0;
        while (variables.find()) {
            String literal = canonical(path.substring(offset, variables.start()));
            expression.append(Pattern.quote(literal));
            literals += literal.length();
            String regex = variables.group(2);
            if (regex != null) expressions++;
            expression.append("(?<p").append(parameters.size()).append('>')
                    .append(regex == null ? "[^/]+?" : regex.trim()).append(')');
            parameters.add(variables.group(1));
            offset = variables.end();
        }
        String suffix = canonical(path.substring(offset));
        expression.append(Pattern.quote(suffix));
        return new Specificity(literals + suffix.length(), expressions, suffix.length());
    }

    /**
     * The form in which a template literal and a request path are compared: a percent-encoded character that stands
     * for a path character with no special meaning is replaced by the character, and every other escape stays
     * encoded with upper-case hexadecimal digits, so {@code %21} and {@code !} match while {@code %20} and
     * {@code %2F} are never confused with a space or a separator.
     */
    static String canonical(String path) {
        if (path.indexOf('%') < 0) return path;
        var out = new StringBuilder(path.length());
        for (int index = 0; index < path.length(); index++) {
            char current = path.charAt(index);
            if (current == '%' && index + 2 < path.length()
                    && Character.digit(path.charAt(index + 1), 16) >= 0 && Character.digit(path.charAt(index + 2), 16) >= 0) {
                int value = Integer.parseInt(path.substring(index + 1, index + 3), 16);
                if (value < 0x80 && plain((char) value)) {
                    out.append((char) value);
                } else {
                    out.append('%').append(Character.toUpperCase(path.charAt(index + 1)))
                            .append(Character.toUpperCase(path.charAt(index + 2)));
                }
                index += 2;
            } else {
                out.append(current);
            }
        }
        return out.toString();
    }

    private static boolean plain(char value) {
        return value >= 'a' && value <= 'z' || value >= 'A' && value <= 'Z' || value >= '0' && value <= '9'
                || "-._~!$&'()*+,;=:@".indexOf(value) >= 0;
    }

    private record Specificity(int literals, int expressions, int suffixLength) {}

    static String requestPath(String path) {
        return MATRIX.matcher(path).replaceAll("");
    }

    Match match(String path, boolean locator) {
        path = canonical(path);
        var match = pattern.matcher(path);
        if (!match.matches()) return null;
        String tail = locator ? match.group("tail") : null;
        String remaining = tail == null || tail.isEmpty() ? "/" : (tail.startsWith("/") ? tail : "/" + tail);
        int matchedEnd = tail == null ? path.length() : path.length() - remaining.length();
        int rootEnd = rootParameters == 0 ? rootSuffixLength
                : match.end("p" + (rootParameters - 1)) + rootSuffixLength;
        if (parameters.isEmpty()) return new Match(Map.of(), Map.of(), remaining, rootEnd, matchedEnd);
        var values = new LinkedHashMap<String, String>();
        var all = new LinkedHashMap<String, java.util.List<String>>();
        for (int index = 0; index < parameters.size(); index++) {
            String value = URLDecoder.decode(match.group("p" + index).replace("+", "%2B"), StandardCharsets.UTF_8);
            values.put(parameters.get(index), value);
            all.computeIfAbsent(parameters.get(index), name -> new java.util.ArrayList<>()).add(value);
        }
        return new Match(values, all, remaining, rootEnd, matchedEnd);
    }

    record Match(Map<String, String> parameters, Map<String, java.util.List<String>> allValues, String remaining, int rootEnd, int matchedEnd) {}
}
