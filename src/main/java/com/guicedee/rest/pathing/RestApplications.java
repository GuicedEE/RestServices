// SPDX-License-Identifier: Apache-2.0
package com.guicedee.rest.pathing;

import com.google.inject.Singleton;
import com.guicedee.client.Environment;
import com.guicedee.client.IGuiceContext;
import jakarta.ws.rs.ApplicationPath;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.core.Application;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;

@Singleton
final class RestApplications {
    private final List<JakartaWsScanner.ResourceInfo> resources;
    private final List<Mount> mounts;

    RestApplications() {
        var discovered = JakartaWsScanner.discoverResourceClasses(null);
        var explicitApplication = configuredApplication();
        var applications = new LinkedHashSet<Class<? extends Application>>();
        if (explicitApplication != null) applications.add(explicitApplication);
        for (var type : discovered) {
            if (isApplication(type)) applications.add(type.asSubclass(Application.class));
        }
        var providerTypes = RestProviders.discover();
        var serviceTypes = RestProviders.services();
        var registered = new ArrayList<JakartaWsScanner.ResourceInfo>();
        var mounted = new ArrayList<Mount>();
        var claimed = new HashSet<Class<?>>();

        for (var type : applications) {
            var candidates = discovered.stream()
                    .filter(resource -> resource.isAnnotationPresent(Path.class) && sameDeployment(type, resource))
                    .toList();
            claimed.addAll(candidates);

            var application = IGuiceContext.get(type);
            var classes = application.getClasses();
            var singletons = application.getSingletons();
            try {
                RestUriInfo.inject(application);
                for (var singleton : singletons) RestUriInfo.inject(singleton);
            } catch (IllegalAccessException failure) {
                throw new IllegalStateException("Cannot inject the context into " + type.getName(), failure);
            }
            String prefix = type == explicitApplication
                    ? Environment.getSystemPropertyOrEnvironment("REST_APPLICATION_PATH", "/")
                    : type.getAnnotation(ApplicationPath.class).value();
            RestProviders providers;
            if (classes.isEmpty() && singletons.isEmpty()) {
                providers = RestProviders.registered(implicitRegistrations(providerTypes, serviceTypes, type), application.getProperties());
                for (var resource : candidates) {
                    registered.add(registration(resource, type, prefix, null, providers));
                }
            } else {
                var explicit = new LinkedHashMap<Class<?>, Object>();
                classes.forEach(resource -> explicit.put(resource, null));
                singletons.forEach(singleton -> explicit.put(singleton.getClass(), singleton));
                serviceTypes.forEach(service -> explicit.putIfAbsent(service, null));
                providers = RestProviders.registered(explicit, application.getProperties());
                explicit.forEach((resource, singleton) -> {
                    if (resource.isAnnotationPresent(Path.class)) {
                        claimed.add(resource);
                        registered.add(registration(resource, type, prefix, singleton, providers));
                    }
                });
            }
            providers.registry().bind(application);
            mounted.add(new Mount(PathHandler.normalizePath(prefix), providers));
        }

        for (var resource : discovered) {
            if (!claimed.contains(resource) && !applications.contains(resource)) {
                registered.add(JakartaWsScanner.getResourceInfo(resource, RestProviders.implicit(providerTypes, resource)));
            }
        }
        resources = List.copyOf(registered);
        mounts = mounted.stream().sorted(Comparator.comparingInt((Mount mount) -> mount.path().length()).reversed()).toList();
    }

    private static java.util.Map<Class<?>, Object> implicitRegistrations(List<Class<?>> discovered,
                                                                         List<Class<?>> services, Class<?> deployment) {
        var registrations = new LinkedHashMap<Class<?>, Object>();
        discovered.stream().filter(type -> sameDeployment(deployment, type)).forEach(type -> registrations.put(type, null));
        services.forEach(type -> registrations.putIfAbsent(type, null));
        return registrations;
    }

    List<JakartaWsScanner.ResourceInfo> resources() {
        return resources;
    }

    List<Mount> mounts() {
        return mounts;
    }

    record Mount(String path, RestProviders providers) {
        Mount atContext(String context) {
            return new Mount(PathHandler.normalizePath(PathHandler.appendPath(context, path)), providers);
        }

        boolean contains(String requestPath) {
            return path.equals("/") || requestPath.equals(path) || requestPath.startsWith(path + "/");
        }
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
                                                              String prefix, Object singleton, RestProviders providers) {
        String basePath = PathHandler.appendPath(PathHandler.normalizePath(prefix), type.getAnnotation(Path.class).value());
        return new JakartaWsScanner.ResourceInfo(type, basePath, JakartaWsScanner.scanForResourceMethods(type),
                application, singleton, providers);
    }
}
