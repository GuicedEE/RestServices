package com.guicedee.rest.pathing;

import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/** Compiles Jakarta REST URI templates and keeps template metadata for matching order. */
record RouteTemplate(Pattern pattern, List<String> parameters, int literals, int expressions) {
    private static final Pattern VARIABLE =
            Pattern.compile("\\{\\s*([\\w.-]+)\\s*(?::\\s*((?:\\\\.|[^{}\\\\]|\\{[^{}]*})+?))?}");
    private static final Pattern MATRIX = Pattern.compile(";[^/]*");

    static final Comparator<RouteTemplate> SPECIFICITY = Comparator.comparingInt(RouteTemplate::literals)
            .thenComparingInt(template -> template.parameters().size())
            .thenComparingInt(RouteTemplate::expressions);

    static RouteTemplate compile(String path) {
        return compile(path, false);
    }

    static RouteTemplate compile(String path, boolean locator) {
        path = PathHandler.normalizePath(path);
        var expression = new StringBuilder("^");
        var parameters = new ArrayList<String>();
        var variables = VARIABLE.matcher(path);
        int offset = 0;
        int literals = 0;
        int expressions = 0;
        while (variables.find()) {
            String literal = path.substring(offset, variables.start());
            expression.append(Pattern.quote(literal));
            literals += literal.length();
            String regex = variables.group(2);
            if (regex != null) expressions++;
            expression.append("(?<p").append(parameters.size()).append('>')
                    .append(regex == null ? "[^/]+?" : regex.trim()).append(')');
            parameters.add(variables.group(1));
            offset = variables.end();
        }
        String suffix = path.substring(offset);
        expression.append(Pattern.quote(suffix));
        if (locator) {
            expression.append(path.equals("/") ? "(?<tail>.*)$" : "(?<tail>/.*)?$");
        } else {
            expression.append(path.equals("/") ? "$" : "/?$");
        }
        return new RouteTemplate(Pattern.compile(expression.toString()), List.copyOf(parameters),
                literals + suffix.length(), expressions);
    }

    static String requestPath(String path) {
        return MATRIX.matcher(path).replaceAll("");
    }

    Match match(String path, boolean locator) {
        var match = pattern.matcher(path);
        if (!match.matches()) return null;
        String tail = locator ? match.group("tail") : null;
        String remaining = tail == null || tail.isEmpty() ? "/" : (tail.startsWith("/") ? tail : "/" + tail);
        if (parameters.isEmpty()) return new Match(Map.of(), remaining);
        var values = new LinkedHashMap<String, String>();
        for (int index = 0; index < parameters.size(); index++) {
            String value = match.group("p" + index);
            values.put(parameters.get(index), URLDecoder.decode(value.replace("+", "%2B"), StandardCharsets.UTF_8));
        }
        return new Match(values, remaining);
    }

    record Match(Map<String, String> parameters, String remaining) {}
}
