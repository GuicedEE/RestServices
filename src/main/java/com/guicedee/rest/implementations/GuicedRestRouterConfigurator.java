// SPDX-License-Identifier: Apache-2.0
package com.guicedee.rest.implementations;

import com.guicedee.rest.pathing.JakartaWsScanner;
import com.guicedee.vertx.web.spi.VertxRouterConfigurator;
import io.vertx.ext.web.Router;
import lombok.extern.log4j.Log4j2;

import java.util.HashSet;
import java.util.Set;

/**
 * Configures the Vert.x router for REST services.
 * This includes setting up CORS and request logging.
 */
@Log4j2
public class GuicedRestRouterConfigurator implements VertxRouterConfigurator<GuicedRestRouterConfigurator> {

    private String packageFilter;

    /**
     * Sets the package filter to restrict resource scanning.
     *
     * @param packageFilter the package prefix to filter by
     * @return this instance for chaining
     */
    public GuicedRestRouterConfigurator setPackageFilter(String packageFilter) {
        this.packageFilter = packageFilter;
        return this;
    }

    /**
     * Configures the router with REST-specific logging and CORS handlers.
     *
     * @param router the router to configure
     * @return the configured router
     */
    @Override
    public Router builder(Router router) {
        log.debug("Configuring Rest Router (package filter: {})", packageFilter);

        // Scan for resource classes to find the base paths
        Set<String> basePaths = new HashSet<>();
        var resources = JakartaWsScanner.discoverResources(packageFilter);
        for (var resource : resources) {
            addRequestLogPaths(basePaths, resource.getBasePath());
        }

        // Add a request logger to log only REST requests
        if (basePaths.isEmpty()) {
            log.debug("No REST resource classes found, skipping logger and CORS configuration");
        } else {
            for (String path : basePaths) {
                log.debug("🔗 Adding REST logger and CORS for path: {}", path);
                router.route(path).order(-1).handler(ctx -> {
                    log.debug(
                            "REST Request received: {} {}",
                            ctx.request().method(),
                            ctx.request().path());
                    ctx.next();
                });
            }
            // Configure CORS
            CorsHandlerConfigurator.configureCors(router, null, resources);
        }

        return router;
    }

    private static void addRequestLogPaths(Set<String> paths, String basePath) {
        if (basePath == null || basePath.isEmpty()) return;
        String path = basePath.startsWith("/") ? basePath : "/" + basePath;
        if (path.endsWith("/")) {
            paths.add(path + "*");
        } else {
            paths.add(path);
            paths.add(path + "/*");
        }
    }

    /**
     * Returns the sort order for router configuration.
     *
     * @return the sort order value
     */
    @Override
    public Integer sortOrder() {
        // Infrastructure level
        return 100;
    }
}
