package com.guicedee.rest.pathing;

import com.google.inject.Inject;
import com.guicedee.client.IGuiceContext;
import com.guicedee.client.scopes.CallScoper;
import com.guicedee.client.scopes.CallScopeProperties;
import com.guicedee.client.scopes.CallScopeSource;
import com.guicedee.telemetry.GuicedTelemetry;
import com.guicedee.vertx.web.spi.VertxRouterConfigurator;
import io.vertx.core.Vertx;
import io.vertx.core.http.HttpMethod;
import io.vertx.ext.web.Route;
import io.vertx.ext.web.Router;
import io.vertx.ext.web.RoutingContext;
import io.vertx.ext.web.handler.AuthenticationHandler;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.core.MediaType;

import java.lang.reflect.Method;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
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
    private final Set<String> registeredRoutes = new HashSet<>();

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
        for (var resource : JakartaWsScanner.discoverResources(packageFilter)) {
            registerResourceClass(builder, resource);
        }

        return builder;
    }

    /**
     * Registers every resource method from the provided resource class.
     *
     * @param router        The router to register with
     * @param resourceInfo The resource registration
     */
    private void registerResourceClass(Router router, JakartaWsScanner.ResourceInfo resourceInfo) {
        try {
            // Register each resource method
            // Reflection order is unspecified. Register the most literal paths first so
            // /buckets wins over /{resource} before any path-parameter conversion occurs.
            List<Method> methods = resourceInfo.getResourceMethods().stream()
                    .sorted(Comparator.comparingInt((Method method) -> PathHandler.getFullPath(resourceInfo.getBasePath(), method)
                                    .replaceAll("\\{[^}]+\\}", "")
                                    .length())
                            .reversed()
                            .thenComparing(Method::toGenericString))
                    .toList();
            for (Method method : methods) {
                registerResourceMethod(router, resourceInfo, method);
            }
        } catch (Exception e) {
            logger.error("Error registering resource class: " + resourceInfo.getResourceClass().getName(), e);
        }
    }

    /**
     * Registers a single resource method and binds the request handler.
     *
     * @param router       The router to register with
     * @param resourceInfo The resource metadata
     * @param method       The resource method to register
     */
    private void registerResourceMethod(Router router, JakartaWsScanner.ResourceInfo resourceInfo, Method method) {
        try {
            // Get HTTP method
            HttpMethod httpMethod = HttpMethodHandler.getHttpMethod(method);
            if (httpMethod == null) {
                logger.warn("No HTTP method annotation found for method: " + method.getName());
                return;
            }

            // Get full path
            String fullPath = PathHandler.getFullPath(resourceInfo.getBasePath(), method);

            // Create a unique key for this route
            String routeKey = httpMethod.name() + ":" + fullPath;

            // Check if this route has already been registered
            if (registeredRoutes.contains(routeKey)) {
                logger.trace("Route already registered, skipping: " + httpMethod + " " + fullPath);
                return;
            }

            logger.trace(
                    "📡 Registering REST route: {} {} -> {}.{}()",
                    httpMethod,
                    fullPath,
                    resourceInfo.getResourceClass().getSimpleName(),
                    method.getName());

            // Add to the set of registered routes
            registeredRoutes.add(routeKey);

            // Convert Jakarta WS path parameters {name} to Vert.x path parameters :name
            String vertxPath = fullPath.replaceAll("\\{([^/]+?)\\}", ":$1");

            // Create route
            Route route = router.route(httpMethod, vertxPath);
            Produces produces = method.getAnnotation(Produces.class);
            if (produces == null) produces = resourceInfo.getResourceClass().getAnnotation(Produces.class);
            if (produces != null) {
                for (String value : produces.value()) {
                    for (String mediaType : value.split(",")) registerProducedMediaType(route, mediaType.trim());
                }
            }

            // When the resource requires authentication, run the configured authentication handler
            // first so it can populate the routing context's user before the request is dispatched.
            // If a secured resource has no authentication handler configured, handleRequest fails the
            // request closed (401) because context.user() will be null.
            AuthenticationHandler authenticationHandler =
                    SecurityHandler.createAuthenticationHandler(resourceInfo.getResourceClass(), method);
            if (authenticationHandler != null) {
                route.handler(authenticationHandler);
            }

            ConsumedMediaTypes consumedMediaTypes = new ConsumedMediaTypes(resourceInfo.getResourceClass(), method);
            route.handler(context -> handleRequest(context, resourceInfo, method, consumedMediaTypes));

            logger.debug("✅ Registered route: " + httpMethod + " " + fullPath);
        } catch (Exception e) {
            logger.error("Error registering resource method: " + method.getName(), e);
        }
    }

    private static void registerProducedMediaType(Route route, String value) {
        MediaType mediaType = MediaType.valueOf(value);
        if (!mediaType.getParameters().containsKey("qs")) {
            route.produces(value);
            return;
        }
        var parameters = new LinkedHashMap<>(mediaType.getParameters());
        // qs is a server preference and does not constrain the request or appear in Content-Type.
        parameters.remove("qs");
        route.produces(new MediaType(mediaType.getType(), mediaType.getSubtype(), parameters).toString());
    }

    /**
     * Executes the resource method and renders a response.
     *
     * <p>Execution is dispatched via {@code vertx.runOnContext()} to ensure the
     * method runs on the Vert.x event-loop thread. This keeps context-local state
     * (e.g. Hibernate Reactive sessions, Mutiny subscriptions) properly associated
     * with the current request.</p>
     *
     * <p>When the resource class belongs to a package annotated with
     * {@code @Verticle}, blocking methods are dispatched to that verticle's
     * named worker pool. Reactive methods (returning {@code Uni} or {@code Future})
     * run on the event loop.</p>
     *
     * @param context      The routing context
     * @param resourceInfo The resource metadata
     * @param method       The resource method to invoke
     */
    private void handleRequest(
            RoutingContext context,
            JakartaWsScanner.ResourceInfo resourceInfo,
            Method method,
            ConsumedMediaTypes consumedMediaTypes) {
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

        // Check authentication and authorization
        if (SecurityHandler.requiresAuthentication(resourceInfo.getResourceClass(), method)) {
            if (context.user() == null) {
                context.response().setStatusCode(401).end("Authentication required");
                return;
            }

            if (!SecurityHandler.isAuthorized(context, resourceInfo.getResourceClass(), method)) {
                context.response().setStatusCode(403).end("Not authorized");
                return;
            }
        }

        // Reject unsupported entities before parameter conversion or application invocation.
        if (!consumedMediaTypes.accepts(context)) {
            context.response().setStatusCode(415).end("Unsupported Media Type");
            return;
        }

        vertx.runOnContext(v -> {
            try (var ignored = GuicedTelemetry.makeCurrent(span)) {
                CallScoper callScoper = null;
                boolean started = false;
                try {
                    callScoper = IGuiceContext.get(CallScoper.class);
                    if (!callScoper.isStartedScope()) {
                        callScoper.enter();
                        started = true;
                    }

                    CallScopeProperties props = IGuiceContext.get(CallScopeProperties.class);
                    if (props.getSource() == null || props.getSource() == CallScopeSource.Unknown) {
                        props.setSource(CallScopeSource.Rest);
                    }
                    props.getProperties().put("RoutingContext", context);
                    props.getProperties().put("HttpServerRequest", context.request());
                    props.getProperties().put("HttpServerResponse", context.response());

                    logger.trace(
                            "Executing method: {} on class: {}",
                            method.getName(),
                            resourceInfo.getResourceClass().getName());

                    // Extract parameters
                    logger.trace("Extracting parameters for method: {}", method.getName());
                    Object[] parameters = ParameterExtractor.extractParameters(method, context, resourceInfo.jsonbResolvers());

                    // Get resource instance
                    Object instance = resourceInfo.getResourceInstance();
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
                    ResponseHandler.processResponse(context, result, method, resourceInfo.jsonbResolvers());
                } catch (Throwable e) {
                    logger.error("Error handling request", e);
                    ResponseHandler.handleException(context, e);
                } finally {
                    if (started && callScoper != null) {
                        callScoper.exit();
                    }
                }
            }
        });
    }
}
