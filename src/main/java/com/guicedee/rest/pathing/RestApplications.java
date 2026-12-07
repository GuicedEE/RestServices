package com.guicedee.rest.pathing;

import com.google.inject.Singleton;
import com.guicedee.client.Environment;
import com.guicedee.client.IGuiceContext;
import jakarta.ws.rs.ApplicationPath;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.core.Application;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;

@Singleton
final class RestApplications {
    private final List<JakartaWsScanner.ResourceInfo> resources;

    RestApplications() {
        var discovered = JakartaWsScanner.discoverResourceClasses(null);
        var explicitApplication = configuredApplication();
        var applications = new LinkedHashSet<Class<? extends Application>>();
        if (explicitApplication != null) applications.add(explicitApplication);
        for (var type : discovered) {
            if (isApplication(type)) applications.add(type.asSubclass(Application.class));
        }
        var providerTypes = JsonbResolvers.discover();
        var registered = new ArrayList<JakartaWsScanner.ResourceInfo>();
        var claimed = new HashSet<Class<?>>();

        for (var type : applications) {
            var candidates = discovered.stream()
                    .filter(resource -> resource.isAnnotationPresent(Path.class) && sameDeployment(type, resource))
                    .toList();
            claimed.addAll(candidates);

            var application = IGuiceContext.get(type);
            var classes = application.getClasses();
            var singletons = application.getSingletons();
            String prefix = type == explicitApplication
                    ? Environment.getSystemPropertyOrEnvironment("REST_APPLICATION_PATH", "/")
                    : type.getAnnotation(ApplicationPath.class).value();
            if (classes.isEmpty() && singletons.isEmpty()) {
                var resolvers = JsonbResolvers.implicit(providerTypes, type);
                for (var resource : candidates) {
                    registered.add(registration(resource, type, prefix, null, resolvers));
                }
            } else {
                var explicit = new LinkedHashMap<Class<?>, Object>();
                classes.forEach(resource -> explicit.put(resource, null));
                singletons.forEach(singleton -> explicit.put(singleton.getClass(), singleton));
                var resolvers = JsonbResolvers.explicit(explicit);
                explicit.forEach((resource, singleton) -> {
                    if (resource.isAnnotationPresent(Path.class)) {
                        claimed.add(resource);
                        registered.add(registration(resource, type, prefix, singleton, resolvers));
                    }
                });
            }
        }

        for (var resource : discovered) {
            if (!claimed.contains(resource) && !applications.contains(resource)) {
                registered.add(JakartaWsScanner.getResourceInfo(resource, JsonbResolvers.implicit(providerTypes, resource)));
            }
        }
        resources = List.copyOf(registered);
    }

    List<JakartaWsScanner.ResourceInfo> resources() {
        return resources;
    }

    static boolean isApplication(Class<?> type) {
        return Application.class.isAssignableFrom(type) && type.isAnnotationPresent(ApplicationPath.class);
    }

    static String configuredApplicationName() {
        return Environment.getSystemPropertyOrEnvironment("REST_APPLICATION_CLASS", "").trim();
    }

    private static Class<? extends Application> configuredApplication() {
        String name = configuredApplicationName();
        if (name.isEmpty()) return null;
        try {
            var loader = Thread.currentThread().getContextClassLoader();
            return Class.forName(name, false, loader).asSubclass(Application.class);
        } catch (ClassNotFoundException | ClassCastException failure) {
            throw new IllegalArgumentException("Invalid REST_APPLICATION_CLASS " + name, failure);
        }
    }

    static boolean sameDeployment(Class<?> application, Class<?> resource) {
        Module module = application.getModule();
        if (module != resource.getModule()) return false;
        return module.isNamed() || Objects.equals(application.getProtectionDomain().getCodeSource(),
                resource.getProtectionDomain().getCodeSource());
    }

    private static JakartaWsScanner.ResourceInfo registration(Class<?> type, Class<?> application,
                                                              String prefix, Object singleton, JsonbResolvers resolvers) {
        String basePath = PathHandler.appendPath(PathHandler.normalizePath(prefix), type.getAnnotation(Path.class).value());
        return new JakartaWsScanner.ResourceInfo(type, basePath, JakartaWsScanner.scanForResourceMethods(type),
                application, singleton, resolvers);
    }
}
