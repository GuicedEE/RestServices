// SPDX-License-Identifier: Apache-2.0
package com.guicedee.rest.implementations;

import com.guicedee.client.Environment;
import com.guicedee.rest.pathing.JakartaWsScanner;
import com.guicedee.rest.pathing.PathHandler;
import com.guicedee.rest.services.Cors;
import io.vertx.core.Handler;
import io.vertx.core.http.HttpMethod;
import io.vertx.ext.web.Router;
import io.vertx.ext.web.RoutingContext;
import io.vertx.ext.web.handler.CorsHandler;
import jakarta.ws.rs.Path;
import lombok.extern.log4j.Log4j2;

import java.lang.reflect.Method;
import java.util.*;
import java.util.stream.Collectors;

/**
 * Configures CORS handling for REST services.
 *
 * <p>Configuration can be supplied via {@link Cors} annotations or overridden
 * by environment variables and system properties. When multiple annotations are
 * present, the most specific annotation (method, resource, package, application, verticle) is used.</p>
 */
@Log4j2
public class CorsHandlerConfigurator {
    private static final String CORS_ENABLED = "REST_CORS_ENABLED";
    private static final String CORS_HANDLED = CorsHandlerConfigurator.class.getName() + ".handled";
    private static final String SUBPATH_WILDCARD = "/*";

    /**
     * Configures CORS handling for the given router based on the Cors annotations found at different levels.
     *
     * @param router The router to configure
     * @param verticleAnnotation The Cors annotation on the verticle class, if present
     */
    public static void configureCors(Router router, Cors verticleAnnotation) {
        configureCors(router, verticleAnnotation, JakartaWsScanner.discoverResources(null));
    }

    /** Configure policies for the resource registrations mounted on this router. */
    public static void configureCors(Router router, Cors verticleAnnotation,
                                     List<JakartaWsScanner.ResourceInfo> resources) {

        // Collect all CORS annotations from different levels
        Map<String, Cors> corsAnnotations = collectCorsAnnotations(verticleAnnotation, resources);

        // If no CORS annotations were found, check if CORS is enabled via environment variables
        if (corsAnnotations.isEmpty()) {
            configureDefaultCors(router, resources);
            return;
        }

        // Register child paths before their parents. Ordinary requests continue through
        // the router after CORS, so only the first matching policy may process them.
        corsAnnotations.entrySet().stream()
                .sorted(Map.Entry.comparingByKey(Comparator.comparingInt(String::length).reversed()))
                .forEach(entry -> configureCorsHandler(router, entry.getValue(), entry.getKey()));
    }

    private static void configureDefaultCors(Router router, List<JakartaWsScanner.ResourceInfo> resources) {
        if (!isCorsEnabled(null)) {
            log.debug("CORS is disabled (no annotations found and not enabled via environment)");
            return;
        }

        Set<String> basePaths = new HashSet<>();
        for (var resource : resources) {
            String basePath = resource.getBasePath();
            if (basePath == null || basePath.isEmpty()) continue;
            String path = basePath.startsWith("/") ? basePath : "/" + basePath;
            basePaths.add(path);
        }
        if (!basePaths.isEmpty()) {
            configureCorsHandler(router, null, basePaths.toArray(String[]::new));
        }
    }

    /**
     * Configures a CORS handler for the given router and annotation.
     *
     * @param router The router to configure
     * @param corsAnnotation The Cors annotation, if present
     * @param path Base paths covered by the policy
     */
    private static void configureCorsHandler(Router router, Cors corsAnnotation, String... path) {
        CorsHandler cors = isCorsEnabled(corsAnnotation) ? createHandler(corsAnnotation) : null;
        Handler<RoutingContext> handler = ctx -> {
            // A disabled child policy must also suppress its parent's wildcard handler.
            if (ctx.data().putIfAbsent(CORS_HANDLED, true) != null || cors == null) {
                ctx.next();
            } else {
                cors.handle(ctx);
            }
        };
        for (String p : path) {
            String base = PathHandler.normalizePath(p);
            if (!base.equals("/")) router.route(base).order(-1).handler(handler);
            router.route(base.equals("/") ? SUBPATH_WILDCARD : base + SUBPATH_WILDCARD).order(-1).handler(handler);
        }
    }

    private static CorsHandler createHandler(Cors corsAnnotation) {
        // Get allowed origins
        Set<String> allowedOrigins = getAllowedOrigins(corsAnnotation);

        // Get allowed methods
        Set<HttpMethod> allowedMethods = getAllowedMethods(corsAnnotation);

        // Get allowed headers
        Set<String> allowedHeaders = getAllowedHeaders(corsAnnotation);

        // Get allow credentials
        boolean allowCredentials = getAllowCredentials(corsAnnotation);

        // Get max age
        int maxAgeSeconds = getMaxAgeSeconds(corsAnnotation);

        // Create the CORS handler
        CorsHandler corsHandler = CorsHandler.create()
                .allowedHeaders(allowedHeaders)
                .allowedMethods(allowedMethods)
                .allowCredentials(allowCredentials)
                .maxAgeSeconds(maxAgeSeconds);

        // Add allowed origins
        for (String origin : allowedOrigins) {
            corsHandler.addOrigin(origin);
            log.debug("Added CORS origin: {}", origin);
        }

        return corsHandler;
    }

    /**
     * Collects CORS annotations from different levels (verticle, application, package, class, method).
     *
     * @param verticleAnnotation The Cors annotation on the verticle class, if present
     * @param resources The resource registrations to check for CORS annotations
     * @return A map of paths to CORS annotations
     */
    private static Map<String, Cors> collectCorsAnnotations(Cors verticleAnnotation, List<JakartaWsScanner.ResourceInfo> resources) {
        Map<String, Cors> corsAnnotations = new HashMap<>();

        // Add verticle annotation (applies to all paths)
        if (verticleAnnotation != null) {
            corsAnnotations.put("", verticleAnnotation);
        }

        for (var resource : resources) {
            collectResourceAnnotations(resource, corsAnnotations);
        }

        return corsAnnotations;
    }

    private static void collectResourceAnnotations(JakartaWsScanner.ResourceInfo resource, Map<String, Cors> annotations) {
        Class<?> resourceClass = resource.getResourceClass();
        Cors classAnnotation = resourceClass.getAnnotation(Cors.class);
        if (classAnnotation == null) {
            classAnnotation = resourceClass.getPackage().getAnnotation(Cors.class);
        }
        if (classAnnotation == null && resource.getApplicationClass() != null) {
            classAnnotation = resource.getApplicationClass().getAnnotation(Cors.class);
        }

        String basePath = PathHandler.normalizePath(resource.getBasePath());
        if (classAnnotation != null) annotations.put(basePath, classAnnotation);
        for (Method method : resourceClass.getMethods()) {
            Cors methodAnnotation = method.getAnnotation(Cors.class);
            if (methodAnnotation != null && method.isAnnotationPresent(Path.class)) {
                annotations.put(PathHandler.getFullPath(basePath, method), methodAnnotation);
            }
        }
    }

    /**
     * Checks if CORS is enabled based on the annotation or environment variables.
     *
     * @param corsAnnotation The Cors annotation, if present
     * @return {@code true} if CORS is enabled
     */
    private static boolean isCorsEnabled(Cors corsAnnotation) {
        boolean enabledByAnnotation = corsAnnotation != null && corsAnnotation.enabled();
        return Boolean.parseBoolean(Environment.getSystemPropertyOrEnvironment(CORS_ENABLED, String.valueOf(enabledByAnnotation)));
    }

    /**
     * Gets the allowed origins based on the annotation or environment variables.
     *
     * @param corsAnnotation The Cors annotation, if present
     * @return The set of allowed origins
     */
    private static Set<String> getAllowedOrigins(Cors corsAnnotation) {
        String originsStr;
        if (corsAnnotation != null) {
            originsStr = Environment.getSystemPropertyOrEnvironment(
                    "REST_CORS_ALLOWED_ORIGINS", ",", corsAnnotation.allowedOrigins());
        } else {
            originsStr = Environment.getSystemPropertyOrEnvironment("REST_CORS_ALLOWED_ORIGINS", "*");
        }

        return Arrays.stream(originsStr.split(",")).map(String::trim).collect(Collectors.toSet());
    }

    /**
     * Gets the allowed methods based on the annotation or environment variables.
     *
     * @param corsAnnotation The Cors annotation, if present
     * @return The set of allowed methods
     */
    private static Set<HttpMethod> getAllowedMethods(Cors corsAnnotation) {
        String methodsStr;
        if (corsAnnotation != null) {
            methodsStr = Environment.getSystemPropertyOrEnvironment(
                    "REST_CORS_ALLOWED_METHODS", ",", corsAnnotation.allowedMethods());
        } else {
            methodsStr = Environment.getSystemPropertyOrEnvironment(
                    "REST_CORS_ALLOWED_METHODS", "GET,POST,PUT,DELETE,PATCH,OPTIONS");
        }

        Set<HttpMethod> methods = new HashSet<>();
        for (String method : methodsStr.split(",")) {
            try {
                methods.add(HttpMethod.valueOf(method.trim()));
            } catch (IllegalArgumentException e) {
                log.warn("Invalid HTTP method: {}", method);
            }
        }
        return methods;
    }

    /**
     * Gets the allowed headers based on the annotation or environment variables.
     *
     * @param corsAnnotation The Cors annotation, if present
     * @return The set of allowed headers
     */
    private static Set<String> getAllowedHeaders(Cors corsAnnotation) {
        String headersStr;
        if (corsAnnotation != null) {
            headersStr = Environment.getSystemPropertyOrEnvironment(
                    "REST_CORS_ALLOWED_HEADERS", ",", corsAnnotation.allowedHeaders());
        } else {
            headersStr = Environment.getSystemPropertyOrEnvironment(
                    "REST_CORS_ALLOWED_HEADERS",
                    "x-requested-with,Access-Control-Allow-Origin,origin,Content-Type,accept,Authorization");
        }

        return Arrays.stream(headersStr.split(",")).map(String::trim).collect(Collectors.toSet());
    }

    /**
     * Gets the allow credentials setting based on the annotation or environment variables.
     *
     * @param corsAnnotation The Cors annotation, if present
     * @return {@code true} if credentials are allowed
     */
    private static boolean getAllowCredentials(Cors corsAnnotation) {
        if (corsAnnotation != null) {
            return Boolean.parseBoolean(Environment.getSystemPropertyOrEnvironment(
                    "REST_CORS_ALLOW_CREDENTIALS", String.valueOf(corsAnnotation.allowCredentials())));
        }
        return Boolean.parseBoolean(Environment.getSystemPropertyOrEnvironment("REST_CORS_ALLOW_CREDENTIALS", "true"));
    }

    /**
     * Gets the max age in seconds based on the annotation or environment variables.
     *
     * @param corsAnnotation The Cors annotation, if present
     * @return The max age in seconds
     */
    private static int getMaxAgeSeconds(Cors corsAnnotation) {
        if (corsAnnotation != null) {
            return Integer.parseInt(Environment.getSystemPropertyOrEnvironment(
                    "REST_CORS_MAX_AGE", String.valueOf(corsAnnotation.maxAgeSeconds())));
        }
        return Integer.parseInt(Environment.getSystemPropertyOrEnvironment("REST_CORS_MAX_AGE", "3600"));
    }
}
