// SPDX-License-Identifier: Apache-2.0
package com.guicedee.rest.pathing;

import io.vertx.core.http.HttpMethod;
import io.vertx.ext.web.RoutingContext;
import jakarta.ws.rs.core.MediaType;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.TreeSet;

/** Matches the URI before filtering HTTP method and media capabilities. */
final class RouteMatcher {
    private static final Comparator<Route> PATH_ORDER = Comparator.comparing(Route::root, RouteTemplate.SPECIFICITY)
            .thenComparing(Route::template, RouteTemplate.SPECIFICITY)
            .thenComparing(route -> !route.locator());
    private static final Comparator<Selection> MEDIA_ORDER =
            Comparator.comparing(Selection::consumed, RouteMediaTypes.Match.ORDER)
                    .thenComparing(Selection::produced, RouteMediaTypes.Match.ORDER);

    private final List<Route> routes;

    RouteMatcher(List<JakartaWsScanner.ResourceInfo> resources) {
        var endpoints = new ArrayList<Route>();
        for (var resource : resources) {
            var root = RouteTemplate.compile(resource.getBasePath());
            for (Method method : resource.getResourceMethods()) {
                var verb = HttpMethodHandler.getHttpMethod(method);
                boolean locator = verb == null;
                var template = RouteTemplate.compile(resource.getBasePath(), method, locator);
                var chain = locator || resource.providers() == null ? ProviderRegistry.RouteChain.NONE
                        : resource.providers().registry().chain(resource.getResourceClass(),
                        resource.getApplicationClass(), method);
                endpoints.add(new Route(resource, method, verb, root, template,
                        locator ? null : new RouteMediaTypes(resource.getResourceClass(), method), chain));
            }
        }
        routes = List.copyOf(endpoints);
    }

    boolean isEmpty() {
        return routes.isEmpty();
    }

    static String requestPath(RoutingContext context) {
        String path = RouteTemplate.requestPath(context.normalizedPath());
        int start = mountedPathStart(context, path);
        return start == path.length() ? "/" : path.substring(start);
    }

    static int mountedPathStart(RoutingContext context, String path) {
        String mount = PathHandler.normalizePath(context.mountPoint());
        return !mount.equals("/") && (path.equals(mount) || path.startsWith(mount + "/")) ? mount.length() : 0;
    }

    Decision select(RoutingContext context, String path) {
        var candidates = new ArrayList<PathMatch>();
        for (var route : routes) {
            var matched = route.template().match(path, route.locator());
            if (matched == null) continue;
            int order = candidates.isEmpty() ? 1 : PATH_ORDER.compare(route, candidates.getFirst().route());
            if (order > 0) candidates.clear();
            if (order >= 0) candidates.add(new PathMatch(route, matched));
        }
        if (candidates.isEmpty()) return null;
        var first = candidates.getFirst();
        if (first.route().locator()) return Decision.selected(new Selection(first, null, null));
        var providers = first.route().resource().providers();

        HttpMethod method = context.request().method();
        var methods = methods(candidates, method);
        if (methods.isEmpty() && method.equals(HttpMethod.HEAD)) methods = methods(candidates, HttpMethod.GET);
        if (methods.isEmpty()) {
            var allowed = new TreeSet<String>();
            for (var candidate : candidates) allowed.add(candidate.route().verb().name());
            if (allowed.contains("GET")) allowed.add("HEAD");
            allowed.add("OPTIONS");
            return new Decision(null, method.equals(HttpMethod.OPTIONS) ? 200 : 405, String.join(", ", allowed), providers);
        }

        String contentType = context.request().getHeader("Content-Type");
        var entity = contentType == null || contentType.isBlank()
                ? MediaType.WILDCARD_TYPE : MediaType.valueOf(contentType);
        var accepted = context.parsedHeaders().accept().stream()
                .map(header -> MediaType.valueOf(header.rawValue())).toList();
        if (accepted.isEmpty()) accepted = List.of(MediaType.WILDCARD_TYPE);

        boolean consumes = false;
        Selection best = null;
        for (var candidate : methods) {
            var media = candidate.route().media();
            var consumed = media.consume(entity);
            if (consumed == null) continue;
            consumes = true;
            var produced = media.produce(accepted);
            if (produced == null) continue;
            var selection = new Selection(candidate, consumed, produced);
            if (best == null || MEDIA_ORDER.compare(selection, best) > 0) best = selection;
        }
        if (best == null) return new Decision(null, consumes ? 406 : 415, null, providers);
        return Decision.selected(best);
    }

    private static List<PathMatch> methods(List<PathMatch> candidates, HttpMethod verb) {
        return candidates.stream().filter(candidate -> candidate.route().verb().equals(verb)).toList();
    }

    record Route(JakartaWsScanner.ResourceInfo resource, Method method, HttpMethod verb, RouteTemplate root,
                 RouteTemplate template, RouteMediaTypes media, ProviderRegistry.RouteChain chain) {
        boolean locator() {
            return verb == null;
        }
    }
    record PathMatch(Route route, RouteTemplate.Match path) {}
    record Selection(PathMatch match, RouteMediaTypes.Match consumed, RouteMediaTypes.Match produced) {}
    record Decision(Selection selection, int status, String allow, RestProviders providers) {
        static Decision selected(Selection selection) {
            return new Decision(selection, 0, null, selection.match().route().resource().providers());
        }
    }
}
