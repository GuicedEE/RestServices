package com.guicedee.rest.pathing;

import com.guicedee.client.IGuiceContext;
import com.guicedee.client.utils.ClassLoading;
import com.guicedee.client.utils.Discovery;
import com.guicedee.client.Environment;

import com.guicedee.rest.services.GuiceRestInjectionProvider;
import io.github.classgraph.ClassInfo;
import io.github.classgraph.ClassInfoList;
import io.github.classgraph.ScanResult;
import jakarta.ws.rs.ApplicationPath;
import jakarta.ws.rs.Path;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;
import java.util.LinkedHashSet;

/**
 * Discovers Jakarta REST resources through SPI and the optional ClassGraph scan.
 *
 * <p>This helper uses ClassGraph results produced by the Guice context to
 * locate resource classes and HTTP methods annotated with Jakarta REST
 * annotations.</p>
 */
public class JakartaWsScanner {

    private static final Logger log = LogManager.getLogger(JakartaWsScanner.class);

    /** Discovers registered resources, augmented by ClassGraph in scan mode. */
    public static List<Class<?>> discoverResourceClasses(String packageFilter) {
        var resources = new LinkedHashSet<>(Discovery.annotatedClasses(ApplicationPath.class));
        resources.addAll(Discovery.annotatedClasses(Path.class));
        return resources.stream()
                .filter(Discovery::isConcrete)
                .filter(type -> type.getEnclosingClass() == null)
                .filter(type -> matchesPackage(type.getPackageName(), packageFilter))
                .toList();
    }

    /** Discovers resource registrations with their Jakarta REST application paths. */
    public static List<ResourceInfo> discoverResources(String packageFilter) {
        return discoverApplicationRoutes(packageFilter).resources();
    }

    static ApplicationRoutes discoverApplicationRoutes(String packageFilter) {
        var discovered = discoverResourceClasses(null);
        List<ResourceInfo> registrations;
        List<RestApplications.Mount> mounts;
        if (RestApplications.configuredApplicationName().isEmpty()
                && discovered.stream().noneMatch(RestApplications::isApplication)) {
            var providerTypes = RestProviders.discover();
            registrations = discovered.stream().filter(type -> matchesPackage(type.getPackageName(), packageFilter))
                    .map(type -> getResourceInfo(type, RestProviders.implicit(providerTypes, type))).toList();
            mounts = List.of();
        } else {
            var applications = IGuiceContext.get(RestApplications.class);
            registrations = applications.resources().stream()
                    .filter(resource -> matchesPackage(resource.getResourceClass().getPackageName(), packageFilter))
                    .toList();
            mounts = applications.mounts();
        }
        String context = PathHandler.normalizePath(Environment.getSystemPropertyOrEnvironment("REST_CONTEXT_PATH", "/"));
        return context.equals("/") ? new ApplicationRoutes(registrations, mounts) : new ApplicationRoutes(
                registrations.stream().map(resource -> resource.atContext(context)).toList(),
                mounts.stream().map(mount -> mount.atContext(context)).toList());
    }

    record ApplicationRoutes(List<ResourceInfo> resources, List<RestApplications.Mount> mounts) {}

    private static boolean matchesPackage(String name, String filter) {
        if (filter == null || filter.isEmpty()) return true;
        String prefix = filter.endsWith(".") ? filter.substring(0, filter.length() - 1) : filter;
        return name.equals(prefix) || name.startsWith(prefix + ".");
    }

    /**
     * Finds resource classes annotated with {@link ApplicationPath} or {@link Path}.
     *
     * @param scanResult The ClassGraph scan result
     * @return A list of concrete, non-inner, non-static resource classes
     */
    public static List<Class<?>> scanForResourceClasses(ScanResult scanResult) {
        return scanForResourceClasses(scanResult, null);
    }

    /**
     * Finds resource classes annotated with {@link ApplicationPath} or {@link Path},
     * optionally filtered by package.
     *
     * @param scanResult The ClassGraph scan result
     * @param packageFilter Optional package prefix to filter resources
     * @return A list of concrete, non-inner, non-static resource classes
     */
    public static List<Class<?>> scanForResourceClasses(ScanResult scanResult, String packageFilter) {
        List<Class<?>> resourceClasses = new ArrayList<>();

        // Get classes with @ApplicationPath or @Path annotations
        // ClassInfoList is immutable, so we need to create a new list and add all elements
        ClassInfoList applicationPathClasses = scanResult.getClassesWithAnnotation(ApplicationPath.class);
        ClassInfoList pathClasses = scanResult.getClassesWithAnnotation(Path.class);

        // Filter and add to combined list
        for (ClassInfo classInfo : applicationPathClasses) {
            if (matchesPackage(classInfo.getPackageName(), packageFilter)) {
                if (!classInfo.isAbstract()
                        && !classInfo.isInterface()
                        && !classInfo.isNestedClass()
                        && !classInfo.isStatic()) {
                    try {
                        resourceClasses.add(ClassLoading.loadClass(classInfo));
                    } catch (Exception ignored) {
                    }
                }
            }
        }
        for (ClassInfo classInfo : pathClasses) {
            if (matchesPackage(classInfo.getPackageName(), packageFilter)) {
                if (!classInfo.isAbstract()
                        && !classInfo.isInterface()
                        && !classInfo.isNestedClass()
                        && !classInfo.isStatic()) {
                    try {
                        Class<?> resourceClass = ClassLoading.loadClass(classInfo);
                        if (!resourceClasses.contains(resourceClass)) {
                            resourceClasses.add(resourceClass);
                        }
                    } catch (Exception ignored) {
                    }
                }
            }
        }

        return resourceClasses;
    }

    /**
     * Scans a resource class for resource methods and subresource locators.
     *
     * @param resourceClass The resource class
     * @return A list of resource methods
     */
    public static List<Method> scanForResourceMethods(Class<?> resourceClass) {
        List<Method> resourceMethods = new ArrayList<>();

        // Get all public methods
        Method[] methods = resourceClass.getMethods();

        for (Method method : methods) {
            if (!method.isBridge() && !method.isSynthetic()
                    && (HttpMethodHandler.hasHttpMethodAnnotation(method) || method.isAnnotationPresent(Path.class))) {
                resourceMethods.add(method);
            }
        }

        return resourceMethods;
    }

    /**
     * Creates a resource instance via the Guice context.
     *
     * @param resourceClass The resource class
     * @return The resource instance
     */
    public static Object createResourceInstance(Class<?> resourceClass) {
        // Use GuiceRestInjectionProvider to get an instance of the resource class
        try {
            return GuiceRestInjectionProvider.getInstance(resourceClass);
        } catch (Throwable T) {
            log.error("Failed to create resource instance for class: " + resourceClass.getName(), T);
            return null;
        }
    }

    /**
     * Creates a {@link ResourceInfo} descriptor for a resource class.
     *
     * @param resourceClass The resource class
     * @return The resource information used for registration and invocation
     */
    public static ResourceInfo getResourceInfo(Class<?> resourceClass) {
        return getResourceInfo(resourceClass, RestProviders.EMPTY);
    }

    static ResourceInfo getResourceInfo(Class<?> resourceClass, RestProviders providers) {
        String basePath = PathHandler.getBasePath(resourceClass);
        List<Method> resourceMethods = scanForResourceMethods(resourceClass);

        return new ResourceInfo(resourceClass, basePath, resourceMethods, null, null, providers);
    }

    /**
     * Resource metadata describing class-level paths, methods, and instance.
     */
    public static class ResourceInfo {
        private final Class<?> resourceClass;
        private final String basePath;
        private final List<Method> resourceMethods;
        private final Class<?> applicationClass;
        private final Object singleton;
        private final RestProviders providers;

        /**
         * Creates a new resource info object.
         *
         * @param resourceClass The resource class
         * @param basePath The base path for the resource class
         * @param resourceMethods The methods annotated with HTTP verbs
         */
        public ResourceInfo(Class<?> resourceClass, String basePath, List<Method> resourceMethods) {
            this(resourceClass, basePath, resourceMethods, null, null, RestProviders.EMPTY);
        }

        ResourceInfo(Class<?> resourceClass, String basePath, List<Method> resourceMethods,
                     Class<?> applicationClass, Object singleton, RestProviders providers) {
            this.resourceClass = resourceClass;
            this.basePath = basePath;
            this.resourceMethods = resourceMethods;
            this.applicationClass = applicationClass;
            this.singleton = singleton;
            this.providers = providers;
        }

        private ResourceInfo atContext(String context) {
            return new ResourceInfo(resourceClass, PathHandler.appendPath(context, basePath), resourceMethods,
                    applicationClass, singleton, providers);
        }

        /**
         * @return The resource class
         */
        public Class<?> getResourceClass() {
            return resourceClass;
        }

        /**
         * @return The base path for the resource class
         */
        public String getBasePath() {
            return basePath;
        }

        public Class<?> getApplicationClass() {
            return applicationClass;
        }

        /**
         * @return The resource methods discovered on the class
         */
        public List<Method> getResourceMethods() {
            return resourceMethods;
        }

        /**
         * @return The instantiated resource object
         */
        public Object getResourceInstance() {
            return singleton == null ? createResourceInstance(resourceClass) : singleton;
        }

        JsonbResolvers jsonbResolvers() {
            return providers.jsonb();
        }

        RestProviders providers() {
            return providers;
        }
    }
}
