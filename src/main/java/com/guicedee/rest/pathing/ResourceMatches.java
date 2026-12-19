// SPDX-License-Identifier: Apache-2.0
package com.guicedee.rest.pathing;

import io.vertx.core.internal.net.RFC3986;
import io.vertx.ext.web.RoutingContext;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/** Tracks the selected route boundaries and instances for one request. */
final class ResourceMatches {
    private static final String KEY = ResourceMatches.class.getName();

    private final String rawPath;
    private final int pathLength;
    private final int applicationEnd;
    private final List<Integer> boundaries = new ArrayList<>();
    private final List<Object> resources = new ArrayList<>();
    private int offset;
    private List<String> encodedUris;

    private ResourceMatches(RoutingContext context) {
        rawPath = Objects.requireNonNullElse(context.request().path(), "/");
        String path = RouteTemplate.requestPath(context.normalizedPath());
        pathLength = path.length();
        offset = RouteMatcher.mountedPathStart(context, path);
        String base = PathHandler.normalizePath(context.get(OperationRegistry.APPLICATION_PATH, "/"));
        applicationEnd = base.equals("/") ? 0 : base.length();
    }

    static ResourceMatches get(RoutingContext context) {
        return context.get(KEY);
    }

    static void matchPath(RoutingContext context, RouteTemplate.Match match) {
        var tracker = get(context);
        if (tracker == null) {
            tracker = new ResourceMatches(context);
            context.put(KEY, tracker);
            tracker.addBoundary(tracker.offset + match.rootEnd());
        }
        tracker.offset = Math.min(tracker.pathLength, tracker.offset + match.matchedEnd());
        tracker.addBoundary(tracker.offset);
    }

    private void addBoundary(int boundary) {
        int end = Math.min(pathLength, boundary);
        if (boundaries.isEmpty() || boundaries.getLast() != end) {
            boundaries.add(end);
            encodedUris = null;
        }
    }

    void matchResource(Object instance) {
        resources.add(instance);
    }

    List<Object> resources() {
        return List.copyOf(resources.reversed());
    }

    List<String> uris(boolean decode) {
        if (encodedUris == null) encodedUris = collectUris();
        return decode ? encodedUris.stream().map(uri -> RFC3986.decodeURIComponent(uri, false)).toList() : encodedUris;
    }

    private List<String> collectUris() {
        // Matching uses Vert.x's normalized path without matrix parameters. Rebuild the
        // same segment boundaries while retaining each matched segment's original text.
        var segments = new ArrayList<String>();
        for (String segment : rawPath.split("/")) {
            String dots = segment.replace("%2e", ".").replace("%2E", ".");
            switch (dots) {
                case "", "." -> {}
                case ".." -> {
                    if (!segments.isEmpty()) segments.removeLast();
                }
                default -> segments.add(segment);
            }
        }

        var matched = new ArrayList<String>();
        var relative = new StringBuilder();
        int index = 0;
        int end = 0;
        for (int boundary : boundaries) {
            while (index < segments.size()) {
                String segment = segments.get(index);
                int nextEnd = end + RouteTemplate.requestPath(RFC3986.normalizePath("/" + segment)).length();
                if (nextEnd > boundary) break;
                if (nextEnd > applicationEnd) {
                    if (!relative.isEmpty()) relative.append('/');
                    relative.append(segment);
                }
                end = nextEnd;
                index++;
            }
            String uri = relative.toString();
            if (matched.isEmpty() || !matched.getLast().equals(uri)) matched.add(uri);
        }
        return List.copyOf(matched.reversed());
    }
}
