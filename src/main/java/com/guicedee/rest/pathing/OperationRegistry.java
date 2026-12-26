// SPDX-License-Identifier: Apache-2.0
package com.guicedee.rest.pathing;

import com.google.inject.Inject;
import com.guicedee.client.Environment;
import com.guicedee.client.IGuiceContext;
import com.guicedee.client.scopes.CallScoper;
import com.guicedee.client.scopes.CallScopeProperties;
import com.guicedee.client.scopes.CallScopeSource;
import com.guicedee.telemetry.GuicedTelemetry;
import com.guicedee.vertx.web.spi.VertxRouterConfigurator;
import io.vertx.core.Vertx;
import io.vertx.ext.web.Router;
import io.vertx.ext.web.RoutingContext;
import jakarta.ws.rs.NotAcceptableException;
import jakarta.ws.rs.NotAllowedException;
import jakarta.ws.rs.NotFoundException;
import jakarta.ws.rs.NotSupportedException;
import jakarta.ws.rs.core.Response;

import java.lang.reflect.Method;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

/**
 * Discovers and registers Jakarta REST endpoint methods with a Vert.x router.
 *
 * <p>The registry scans for resource classes via {@link JakartaWsScanner}, maps
 * HTTP method annotations to Vert.x routes, and wires request handling through
 * {@link ParameterExtractor} and {@link ResponseHandler}.</p>
 */
public class OperationRegistry implements VertxRouterConfigurator<OperationRegistry> {
    private static final Logger logger = LogManager.getLogger(OperationRegistry.class);
    private static final String SELECTION = OperationRegistry.class.getName() + ".selection";
    /** Every value a path template variable matched, in order, for variables that occur more than once. */
    static final String PATH_VALUES = OperationRegistry.class.getName() + ".pathValues";
    private static final String PATH_PARAMETERS = OperationRegistry.class.getName() + ".pathParameters";
    static final String LOCATED_INSTANCE = OperationRegistry.class.getName() + ".locatedInstance";
    private static final String LOCATOR_POSITIONS = OperationRegistry.class.getName() + ".locatorPositions";
    static final String NEGOTIATED_MEDIA_TYPE = OperationRegistry.class.getName() + ".mediaType";
    static final String APPLICATION_PATH = OperationRegistry.class.getName() + ".applicationPath";
    private static final String PROVIDERS = OperationRegistry.class.getName() + ".providers";
    private static final String PRE_MATCHED = OperationRegistry.class.getName() + ".preMatched";

    @Inject
    private Vertx vertx;

    /**
     * Returns the sort order for router configuration.
     *
     * @return the sort order value
     */
    @Override
    public Integer sortOrder() {
        return 200;
    }

    private String packageFilter;

    /**
     * Sets the package filter to restrict resource scanning.
     *
     * @param packageFilter the package prefix to filter by
     * @return this instance for chaining
     */
    public OperationRegistry setPackageFilter(String packageFilter) {
        this.packageFilter = packageFilter;
        return this;
    }

    /**
     * Builds a router by registering all discovered resource classes.
     *
     * @param builder The router to configure
     * @return The configured router
     */
    @Override
    public Router builder(Router builder) {
        var application = JakartaWsScanner.discoverApplicationRoutes(packageFilter);
        var matcher = new RouteMatcher(application.resources());
        if (matcher.isEmpty() && application.mounts().isEmpty()) return builder;
        String deploymentPath = PathHandler.normalizePath(Environment.getSystemPropertyOrEnvironment("REST_CONTEXT_PATH", "/"));

        var dispatcher = Router.router(vertx);
        dispatcher.route()
                .handler(this::authenticate)
                .handler(context -> dispatch(context, dispatcher));
        MultipartEntity.install(builder, matcher);
        builder.route().handler(context -> route(context, matcher, application, deploymentPath, dispatcher));
        return builder;
    }

    static Method selectedMethod(RoutingContext context) {
        RouteMatcher.Selection selection = context.get(SELECTION);
        return selection == null || selection.match().route().locator() ? null : selection.match().route().method();
    }

    private void route(RoutingContext context, RouteMatcher matcher, JakartaWsScanner.ApplicationRoutes application,
                       String deploymentPath, Router dispatcher) {
        RouteMatcher.Decision decision;
        MultipartEntity.restore(context);
        String path = RouteMatcher.requestPath(context);
        try {
            decision = matcher.select(context, path);
        } catch (IllegalArgumentException malformed) {
            context.response().setStatusCode(400).end();
            return;
        }
        RestApplications.Mount mounted = null;
        for (var candidate : application.mounts()) {
            if (candidate.contains(path) && (decision == null || decision.providers() == candidate.providers())) {
                mounted = candidate;
                break;
            }
        }
        var mount = java.util.Optional.ofNullable(mounted);
        if (decision == null && mount.isEmpty()) {
            context.next();
            return;
        }
        String applicationPath = mount.map(RestApplications.Mount::path).orElse(deploymentPath);
        context.put(APPLICATION_PATH, PathHandler.appendPath(PathHandler.normalizePath(context.mountPoint()), applicationPath));
        var providers = decision != null ? decision.providers() : mount.get().providers();
        if (providers != null) context.put(PROVIDERS, providers);
        if (providers != null && providers.registry().hasPreMatching() && context.get(PRE_MATCHED) == null) {
            context.put(PRE_MATCHED, true);
            preMatch(context, providers, () -> route(context, matcher, application, deploymentPath, dispatcher));
            return;
        }
        if (decision == null) {
            if (!mapRoutingFailure(context, 404, null, mount.get().providers())) {
                context.next();
            }
        } else {
            applyDecision(context, decision, dispatcher);
        }
    }

    /**
     * Runs the pre-matching request filters off the event loop, then continues routing: with the request the filters
     * rewrote, with the response they aborted with, or unchanged.
     */
    private void preMatch(RoutingContext context, RestProviders providers, Runnable unchanged) {
        vertx.<ResponseFilterRequest>executeBlocking(() -> {
            var holder = new ResponseFilterRequest[1];
            invokeInRequestScope(context, () -> holder[0] = RequestFilters.run(context,
                    providers.registry().preMatching(), ResponseFilterRequest.Phase.PRE_MATCH));
            return holder[0];
        }, false).onComplete(outcome -> {
            if (outcome.failed()) {
                ResponseHandler.handleException(context, outcome.cause(), providers);
                return;
            }
            var request = outcome.result();
            if (request.aborted() != null) {
                ResponseHandler.writeAborted(context, request.aborted(), providers, null);
                return;
            }
            String method = request.newMethod();
            var uri = request.newRequestUri();
            if (method == null && uri == null) {
                unchanged.run();
                return;
            }
            var verb = method == null ? context.request().method() : io.vertx.core.http.HttpMethod.valueOf(method);
            String target = uri == null ? context.normalizedPath() : uri.getRawPath();
            context.reroute(verb, target);
        });
    }

    /** The filters and interceptors of the matched resource method, or the application's global ones. */
    static ProviderRegistry.RouteChain selectedChain(RoutingContext context, ProviderRegistry registry) {
        RouteMatcher.Selection selection = context.get(SELECTION);
        if (selection == null || selection.match().route().locator()) return registry.globalChain();
        return selection.match().route().chain();
    }

    /** The providers of the application that owns the matched route, or the empty providers before a match. */
    static RestProviders selectedProviders(RoutingContext context) {
        RouteMatcher.Selection selection = context.get(SELECTION);
        if (selection != null) {
            var providers = selection.match().route().resource().providers();
            if (providers != null) return providers;
        }
        RestProviders providers = context.get(PROVIDERS);
        return providers == null ? RestProviders.EMPTY : providers;
    }

    static Class<?> selectedResource(RoutingContext context) {
        RouteMatcher.Selection selection = context.get(SELECTION);
        return selection == null || selection.match().route().locator() ? null
                : selection.match().route().resource().getResourceClass();
    }

    static Class<?> selectedApplication(RoutingContext context) {
        RouteMatcher.Selection selection = context.get(SELECTION);
        return selection == null ? null : selection.match().route().resource().getApplicationClass();
    }

    static String selectedResourceTemplate(RoutingContext context) {
        RouteMatcher.Selection selection = context.get(SELECTION);
        if (selection == null) return null;
        var route = selection.match().route();
        return PathHandler.getFullPath(route.resource().getBasePath(), route.method());
    }

    private static void applyDecision(RoutingContext context, RouteMatcher.Decision decision, Router dispatcher) {
        var selected = decision.selection();
        if (selected == null) {
            endRoutingDecision(context, decision.status(), decision.allow(), decision.providers());
            return;
        }

        ResourceMatches.matchPath(context, selected.match().path());
        Map<String, String> parameters = context.get(PATH_PARAMETERS);
        if (parameters == null) {
            parameters = new LinkedHashMap<>();
            context.put(PATH_PARAMETERS, parameters);
        }
        parameters.putAll(selected.match().path().parameters());
        Map<String, List<String>> repeated = context.get(PATH_VALUES);
        if (repeated == null) {
            repeated = new LinkedHashMap<>();
            context.put(PATH_VALUES, repeated);
        }
        repeated.putAll(selected.match().path().allValues());
        context.put(SELECTION, selected);
        if (selected.produced() != null) {
            var type = selected.produced().result();
            if (!type.isWildcardType() && !type.isWildcardSubtype()) {
                context.put(NEGOTIATED_MEDIA_TYPE, type.toString());
            }
        }
        dispatcher.handleContext(context);
    }

    private static void endRoutingDecision(RoutingContext context, int status, String allow, RestProviders providers) {
        if (status != 200 && mapRoutingFailure(context, status, allow, providers)) return;
        if (allow != null) context.response().putHeader("Allow", allow);
        context.response().setStatusCode(status).end();
    }

    private static boolean mapRoutingFailure(RoutingContext context, int status, String allow, RestProviders providers) {
        if (providers.exceptions().isEmpty()) return false;
        var failure = switch (status) {
            case 404 -> new NotFoundException();
            case 405 -> new NotAllowedException(Response.status(405).header("Allow", allow).build());
            case 406 -> new NotAcceptableException();
            case 415 -> new NotSupportedException();
            default -> throw new IllegalArgumentException("Unexpected routing failure " + status);
        };
        var mapper = providers.exceptions().find(failure.getClass());
        if (mapper == null) return false;
        ResponseHandler.writeMappedResponse(context, failure, providers, mapper);
        return true;
    }

    private void authenticate(RoutingContext context) {
        RouteMatcher.Selection selection = context.get(SELECTION);
        var route = selection.match().route();
        context.pathParams().putAll(context.get(PATH_PARAMETERS));
        var handler = SecurityHandler.createAuthenticationHandler(route.resource().getResourceClass(), route.method());
        if (handler == null) {
            context.next();
        } else {
            handler.handle(context);
        }
    }

    private void dispatch(RoutingContext context, Router dispatcher) {
        RouteMatcher.Selection selection = context.get(SELECTION);
        var route = selection.match().route();
        if (!authorize(context, route.resource().getResourceClass(), route.method())) return;
        if (route.locator()) {
            locate(context, selection, dispatcher);
        } else {
            handleRequest(context, route.resource(), route.method());
        }
    }

    private static boolean authorize(RoutingContext context, Class<?> resource, Method method) {
        if (!SecurityHandler.requiresAuthentication(resource, method)) return true;
        if (context.user() == null) {
            context.response().setStatusCode(401).end("Authentication required");
            return false;
        }
        if (!SecurityHandler.isAuthorized(context, resource, method)) {
            context.response().setStatusCode(403).end("Not authorized");
            return false;
        }
        return true;
    }

    private void locate(RoutingContext context, RouteMatcher.Selection selection, Router dispatcher) {
        var route = selection.match().route();
        var providers = route.resource().providers();
        String remaining = selection.match().path().remaining();
        Set<LocatorPosition> positions = context.get(LOCATOR_POSITIONS);
        if (positions == null) {
            positions = new HashSet<>();
            context.put(LOCATOR_POSITIONS, positions);
        }
        if (!positions.add(new LocatorPosition(route.resource().getResourceClass(), remaining, route.method()))) {
            endRoutingDecision(context, 404, null, providers);
            return;
        }

        vertx.runOnContext(ignored -> {
            try {
                invokeInRequestScope(context, () -> {
                    Object[] parameters = ParameterExtractor.extractParameters(
                            route.method(), context, route.resource().jsonbResolvers());
                    Object locator = route.resource().getResourceInstance(context);
                    ResourceMatches.get(context).matchResource(locator);
                    RestUriInfo.inject(locator);
                    ParamBinder.inject(locator, context);
                    Object instance = route.method().invoke(locator, parameters);
                    if (instance instanceof Class<?> type) instance = IGuiceContext.get(type);
                    if (instance == null) {
                        endRoutingDecision(context, 404, null, providers);
                        return;
                    }
                    var type = instance.getClass();
                    // the scan and the route templates belong to the resolved class, so they are built once for it;
                    // the instance the locator returned for this request travels in the routing context
                    context.put(LOCATED_INSTANCE, instance);
                    var applicationClass = route.resource().getApplicationClass();
                    var matcher = (RouteMatcher) providers.registry().located(type, applicationClass, () ->
                            new RouteMatcher(List.of(new JakartaWsScanner.ResourceInfo(type, "/",
                                    JakartaWsScanner.scanForResourceMethods(type), applicationClass, null, providers).located())));
                    var decision = matcher.select(context, remaining);
                    if (decision == null) {
                        endRoutingDecision(context, 404, null, providers);
                    } else {
                        applyDecision(context, decision, dispatcher);
                    }
                });
            } catch (Exception failure) {
                logger.error("Error invoking subresource locator", failure);
                ResponseHandler.handleException(context, failure, providers);
            }
        });
    }

    private record LocatorPosition(Class<?> type, String path, Method method) {}

    /**
     * Executes the resource method and renders a response.
     *
     * <p>Execution is dispatched by return type. Reactive methods (returning {@code Uni}
     * or {@code Future}) run on the Vert.x event-loop thread through
     * {@code vertx.runOnContext()}, which keeps context-local state (e.g. Hibernate
     * Reactive sessions, Mutiny subscriptions) associated with the current request.
     * Every other method runs on the Vert.x worker pool through
     * {@code vertx.executeBlocking()}, so that it may block. The request scope,
     * routing context, telemetry span and security context are entered on whichever
     * thread runs the method. {@link #BLOCKING_PROPERTY} may force the event loop.</p>
     *
     * @param context      The routing context
     * @param resourceInfo The resource metadata
     * @param method       The resource method to invoke
     */
    private void handleRequest(
            RoutingContext context,
            JakartaWsScanner.ResourceInfo resourceInfo,
            Method method) {
        long startTime = System.currentTimeMillis();
        var span = GuicedTelemetry.startServerSpan(
                context.request().method().name(),
                context.request().path(),
                context.request().headers());
        logger.trace(
                "Handling request: {} {}",
                context.request().method(),
                context.request().path());

        context.response().endHandler(v -> {
            long duration = System.currentTimeMillis() - startTime;
            span.setAttribute("http.response.status_code", context.response().getStatusCode());
            GuicedTelemetry.end(span, null);
            logger.trace(
                    "Finished response for {} {} in {}ms",
                    context.request().method(),
                    context.request().path(),
                    duration);
        });

        Runnable invocation = () -> {
            try (var ignored = GuicedTelemetry.makeCurrent(span)) {
                try {
                    invokeInRequestScope(context, () -> {
                        logger.trace(
                                "Executing method: {} on class: {}",
                                method.getName(),
                                resourceInfo.getResourceClass().getName());

                        var providers = resourceInfo.providers();
                        var chain = selectedChain(context, providers.registry());
                        if (chain.requestFilters().length > 0) {
                            var filtered = RequestFilters.run(context, chain.requestFilters(),
                                    ResponseFilterRequest.Phase.POST_MATCH);
                            if (filtered.aborted() != null) {
                                ResponseHandler.writeAborted(context, filtered.aborted(), providers, method);
                                return;
                            }
                        }

                        // Extract parameters
                        logger.trace("Extracting parameters for method: {}", method.getName());
                        Object[] parameters = ParameterExtractor.extractParameters(method, context, resourceInfo.jsonbResolvers());

                        // Get resource instance
                        Object instance = resourceInfo.getResourceInstance(context);
                        ResourceMatches.get(context).matchResource(instance);
                        RestUriInfo.inject(instance);
                        // the creator of a sub-resource initializes it; the runtime does not modify its fields
                        if (!resourceInfo.isLocated()) ParamBinder.inject(instance, context);
                        logger.trace(
                                "Resource instance: {}",
                                instance != null ? instance.getClass().getName() : "null");

                        // Invoke the method
                        logger.trace("Invoking method: {}", method.getName());
                        Object result = method.invoke(instance, parameters);
                        logger.trace("Method execution completed, result: {}", result);

                        // Process the response
                        logger.trace("Processing response");
                        if (result instanceof io.smallrye.mutiny.Uni<?> uni) {
                            result = GuicedTelemetry.withSpan(span, uni);
                        }
                        ResponseHandler.processResponse(context, result, method, resourceInfo.providers());
                    });
                } catch (Exception e) {
                    logger.error("Error handling request", e);
                    ResponseHandler.handleException(context, e, resourceInfo.providers());
                }
            }
        };
        if (dispatchToWorker(method)) {
            // Blocking resource method: worker pool. Ordered = false so that concurrent requests do not queue behind a
            // slow blocking resource method.
            vertx.<Void>executeBlocking(() -> {
                invocation.run();
                return null;
            }, false).onFailure(failure -> ResponseHandler.handleException(context, failure, resourceInfo.providers()));
        } else {
            vertx.runOnContext(v -> invocation.run());
        }
    }

    /**
     * Optional override (property, or environment variable {@code GUICEDEE_REST_BLOCKING}) for where resource methods
     * run. By default a method is dispatched by its return type: {@code Uni} and {@code Future} methods run on the
     * event loop and every other method runs on the Vert.x worker pool through {@code vertx.executeBlocking()}.
     * {@code event-loop} forces every method onto the event loop. {@code worker} and {@code true} select the default
     * return-type dispatch. Any other value is ignored and the default applies.
     */
    public static final String BLOCKING_PROPERTY = "guicedee.rest.blocking";

    /** Value of {@link #BLOCKING_PROPERTY} that runs every resource method on the event loop. */
    public static final String EVENT_LOOP = "event-loop";

    static boolean dispatchToWorker(Method method) {
        String mode = System.getProperty(BLOCKING_PROPERTY, System.getenv("GUICEDEE_REST_BLOCKING"));
        if (mode != null && mode.strip().equalsIgnoreCase(EVENT_LOOP)) return false;
        return EventLoopHandler.shouldRunOnWorkerThread(method);
    }

    static void invokeInRequestScope(RoutingContext context, ScopedAction action) throws Exception {
        CallScoper scoper = IGuiceContext.get(CallScoper.class);
        // The scope is shared by every request on this Vert.x context and closes when the last participant leaves,
        // so each invocation must register itself, whether or not another request already opened the scope.
        // CallScoper.enter and exit are not atomic, so concurrent requests on one context are serialised around them.
        Object guard = io.vertx.core.Vertx.currentContext() == null ? SCOPE_GUARD : io.vertx.core.Vertx.currentContext();
        synchronized (guard) {
            scoper.enter();
        }
        try {
            var properties = IGuiceContext.get(CallScopeProperties.class);
            if (properties.getSource() == null || properties.getSource() == CallScopeSource.Unknown) {
                properties.setSource(CallScopeSource.Rest);
            }
            properties.getProperties().put("RoutingContext", context);
            properties.getProperties().put("HttpServerRequest", context.request());
            properties.getProperties().put("HttpServerResponse", context.response());
            RestUriInfo.inScope(context, action);
        } finally {
            synchronized (guard) {
                scoper.exit();
            }
        }
    }

    private static final Object SCOPE_GUARD = new Object();

    @FunctionalInterface
    interface ScopedAction {
        void run() throws Exception;
    }
}
